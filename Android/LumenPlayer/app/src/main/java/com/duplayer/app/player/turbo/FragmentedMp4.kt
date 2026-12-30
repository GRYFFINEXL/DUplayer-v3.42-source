package com.duplayer.app.player.turbo

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.duplayer.app.data.MediaFormats
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.min

/**
 * 分片 MP4（moof/mdat）随机访问支持。
 *
 * 这类文件常见于 YouTube / DASH 高码率片源，moov 里的 duration 为 0、没有 stsz，
 * Android MediaExtractor 在没有 sidx 时会从文件头顺序扫描到目标位置：
 * 5GB / 200Mb/s 的片子一次拖动要读几 GB，表现就是进度条拖了没反应、随后黑屏卡死。
 *
 * 这里做两件事：
 * 1. 只读每个 moof 头，建立 tfdt 时间 -> moof 文件偏移索引，并算出真实总时长；
 * 2. seek 时用 [FragmentMediaDataSource] 把「初始化段 + 目标 moof 起的文件尾部」
 *    拼成一个新的虚拟数据源，MediaExtractor 只需在当前 GOP 内定位，不再从 0 扫全片。
 *
 * 数据源使用 FileChannel 的 positional read，不复制 5GB 媒体，也不会改变原文件。
 */
internal object FragmentedMp4 {

    private const val TAG = "FragmentedMp4"

    data class FragmentInfo(
        val offset: Long,
        val startUs: Long,
        val durationUs: Long
    )

    class Index(
        val initBytes: ByteArray,
        val fragments: List<FragmentInfo>,
        val durationUs: Long,
        val mediaLength: Long,
        /** 探测到的最大视频样本字节数：用于给 MediaCodec 预留足够大的输入缓冲。 */
        val maxSampleBytes: Int,
        /** 每个 moof 在原文件中的 [起点, 长度]，用于修正 base_data_offset。 */
        val moofOffsets: LongArray,
        val moofSizes: IntArray
    ) {
        /** 目标时间对应的 moof 起点；多带一个前一 GOP，保证有可解码的同步帧。 */
        fun windowStartOffset(targetUs: Long): Long {
            if (fragments.isEmpty()) return 0L
            var idx = fragments.indexOfLast { it.startUs <= targetUs }
            if (idx < 0) idx = 0
            if (idx > 0) idx--
            return fragments[idx].offset
        }

        /** 返回包含该文件位置（原文件坐标）的 moof 下标，没有则 -1。 */
        fun moofIndexAt(filePos: Long): Int {
            var lo = 0
            var hi = moofOffsets.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val start = moofOffsets[mid]
                if (filePos < start) {
                    hi = mid - 1
                } else if (filePos >= start + moofSizes[mid]) {
                    lo = mid + 1
                } else {
                    return mid
                }
            }
            return -1
        }

        /**
         * 该 moof 起点对应的绝对时间。MediaExtractor 在截断后的分片文件里，
         * 样本时间从窗口首片重新从 0 开始计，所以播放层要把它加回来。
         */
        fun startUsAt(offset: Long): Long =
            fragments.firstOrNull { it.offset == offset }?.startUs ?: 0L
    }

    private data class TrackInfo(
        val id: Int,
        val handler: String,
        val timescale: Int,
        val mime: String
    )

    fun probe(context: Context, uri: Uri): Index? {
        val reader = openReader(context, uri)
        try {
            if (reader.length <= 0L) return null
            // v3.20：QuickTime MOV（iPhone）不是 MP4 分片容器。
            // 它的样本表用绝对文件偏移，走「初始化段 + 尾部」虚拟窗口会把偏移全部改坏，
            // 表现为 MediaExtractor 读不出轨 / readSampleData 返回 -1 / 完全播不了。
            if (MediaFormats.isQuickTimeUri(uri)) return null
            val brand = ByteArray(12)
            val brandLen = reader.readAt(0L, brand, 0, brand.size)
            if (MediaFormats.isQuickTimeBrand(brand, brandLen)) return null
            var pos = 0L
            var firstMoof = -1L
            var moov: ByteArray? = null
            val moofList = ArrayList<Pair<Long, ByteArray>>()
            val moofSizes = ArrayList<Int>()

            while (pos + 8 <= reader.length) {
                val header = readHeader(reader, pos, reader.length) ?: break
                if (header.size <= 0L) break
                when (header.type) {
                    "moov" -> {
                        if (header.size <= 64L * 1024 * 1024) {
                            moov = reader.readFully(pos + header.headerSize, header.size - header.headerSize)
                        }
                    }
                    "moof" -> {
                        if (firstMoof < 0) firstMoof = pos
                        if (header.size <= 16L * 1024 * 1024) {
                            moofList.add(pos to reader.readFully(
                                pos + header.headerSize, header.size - header.headerSize
                            ))
                            moofSizes.add(header.size.toInt())
                        }
                    }
                }
                pos += header.size
                if (pos < 0 || pos > reader.length) break
            }

            if (firstMoof <= 0L || moofList.isEmpty()) return null
            val m = moov ?: return null
            val tracks = parseTracks(m)
            val video = tracks.firstOrNull { it.handler == "vide" && it.timescale > 0 }
                ?: run {
                    Log.d(TAG, "probe: no video track in moov")
                    return null
                }
            if (moofList.size < 2) return null

            val raw = ArrayList<FragmentInfo>(moofList.size)
            var prevEnd = 0L
            var maxSample = 0
            for ((offset, bytes) in moofList) {
                val traf = parseVideoTraf(bytes, video.id) ?: continue
                if (traf.sampleCount <= 0) continue
                if (traf.maxSampleBytes > maxSample) maxSample = traf.maxSampleBytes
                val start = if (traf.baseTimeTicks >= 0) {
                    traf.baseTimeTicks * 1_000_000L / video.timescale
                } else prevEnd
                val durTicks = if (traf.durationTicks > 0) {
                    traf.durationTicks
                } else {
                    (traf.defaultDurationTicks.coerceAtLeast(0L) * traf.sampleCount)
                }
                val durUs = durTicks * 1_000_000L / video.timescale
                val safeStart = start.coerceAtLeast(prevEnd)
                raw.add(FragmentInfo(offset, safeStart, durUs.coerceAtLeast(0L)))
                prevEnd = safeStart + durUs.coerceAtLeast(0L)
            }
            if (raw.isEmpty()) return null

            // 后一个分片的起点是前一个分片最可靠的结束时间；末片才用 trun 时长。
            val normalized = ArrayList<FragmentInfo>(raw.size)
            for (i in raw.indices) {
                val cur = raw[i]
                val end = if (i + 1 < raw.size) raw[i + 1].startUs else cur.startUs + cur.durationUs
                normalized.add(
                    FragmentInfo(
                        offset = cur.offset,
                        startUs = cur.startUs,
                        durationUs = (end - cur.startUs).coerceAtLeast(0L)
                    )
                )
            }
            val duration = (normalized.last().startUs + normalized.last().durationUs)
                .coerceAtLeast(normalized.last().startUs)
            if (duration <= 0L) return null
            val init = reader.readFully(0L, firstMoof)
            return Index(
                initBytes = init,
                fragments = normalized,
                durationUs = duration,
                mediaLength = reader.length,
                maxSampleBytes = maxSample,
                moofOffsets = LongArray(moofList.size) { moofList[it].first },
                moofSizes = IntArray(moofSizes.size) { moofSizes[it] }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "probe failed: ${t.javaClass.simpleName} ${t.message}")
            return null
        } finally {
            runCatching { reader.close() }
        }
    }

    fun newSource(
        context: Context,
        uri: Uri,
        index: Index,
        startOffset: Long
    ): MediaDataSource = FragmentMediaDataSource(context, uri, index, startOffset)

    // ------------------------------------------------------------ 虚拟数据源

    /**
     * 虚拟文件 = 初始化段（ftyp+moov）+ 目标 moof 起的文件尾部。
     *
     * 关键点：分片 MP4 的 `tfhd` 里常带 `base_data_offset`（本文件里就是 moof 的绝对
     * 文件偏移）。截断后虚拟文件坐标整体前移，若不修正，MediaExtractor 算出的样本
     * 地址会越界，`readSampleData` 直接返回 -1 —— 表现为黑屏、拖动无效。
     *
     * 所以读取落在 moof 内的字节时，把其中的 `base_data_offset` 统一加上
     * `initBytes.size - startOffset`，让样本地址与新坐标一致。moof 很小（几百字节），
     * 按需读入并缓存最近几个，不会复制媒体数据。
     */
    private class FragmentMediaDataSource(
        context: Context,
        uri: Uri,
        private val index: Index,
        private val startOffset: Long
    ) : MediaDataSource(), Closeable {

        private val reader = openReader(context, uri)
        private val initBytes = index.initBytes
        private val delta = initBytes.size.toLong() - startOffset
        private val tailLength = (index.mediaLength - startOffset).coerceAtLeast(0L)
        private val virtualSize = initBytes.size.toLong() + tailLength
        private val patchCache = HashMap<Long, ByteArray>()

        init {
            if (startOffset < 0L || startOffset >= index.mediaLength) {
                throw IOException("fragment offset out of range")
            }
        }

        override fun getSize(): Long = virtualSize

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0 || position >= virtualSize) return -1
            var pos = position
            var dst = offset
            var remain = min(size.toLong(), virtualSize - position).toInt()
            val requested = remain

            if (pos < initBytes.size) {
                val n = min(remain, (initBytes.size - pos).toInt())
                System.arraycopy(initBytes, pos.toInt(), buffer, dst, n)
                pos += n
                dst += n
                remain -= n
            }
            while (remain > 0) {
                val filePos = startOffset + (pos - initBytes.size)
                val mi = index.moofIndexAt(filePos)
                if (mi < 0) {
                    val n = reader.readAt(filePos, buffer, dst, remain)
                    if (n <= 0) break
                    pos += n
                    dst += n
                    remain -= n
                } else {
                    val moofStart = index.moofOffsets[mi]
                    val moofSize = index.moofSizes[mi]
                    val patched = patchedMoof(mi, moofStart, moofSize) ?: break
                    val inMoof = (filePos - moofStart).toInt()
                    val n = min(remain, moofSize - inMoof)
                    System.arraycopy(patched, inMoof, buffer, dst, n)
                    pos += n
                    dst += n
                    remain -= n
                }
            }
            val read = requested - remain
            return if (read == 0) -1 else read
        }

        private fun patchedMoof(mi: Int, moofStart: Long, moofSize: Int): ByteArray? {
            patchCache[moofStart]?.let { return it }
            val raw = ByteArray(moofSize)
            var done = 0
            while (done < moofSize) {
                val n = reader.readAt(moofStart + done, raw, done, moofSize - done)
                if (n <= 0) return null
                done += n
            }
            patchBaseOffsets(raw, delta)
            if (patchCache.size >= 8) patchCache.clear()
            patchCache[moofStart] = raw
            return raw
        }

        /** 把 moof 里所有 tfhd 的 base_data_offset 平移到虚拟坐标。 */
        private fun patchBaseOffsets(moof: ByteArray, delta: Long) {
            if (delta == 0L) return
            for (top in children(moof, 8, moof.size)) {
                if (top.type != "traf") continue
                for (b in children(moof, top.payload, top.end)) {
                    if (b.type != "tfhd") continue
                    val p = b.payload
                    if (p + 16 > b.end) continue
                    val flags = ((moof[p + 1].toInt() and 0xff) shl 16) or
                        ((moof[p + 2].toInt() and 0xff) shl 8) or
                        (moof[p + 3].toInt() and 0xff)
                    if (flags and 0x01 == 0) continue
                    val old = u64(moof, p + 8)
                    val next = old + delta
                    moof[p + 8] = (next ushr 56).toByte()
                    moof[p + 9] = (next ushr 48).toByte()
                    moof[p + 10] = (next ushr 40).toByte()
                    moof[p + 11] = (next ushr 32).toByte()
                    moof[p + 12] = (next ushr 24).toByte()
                    moof[p + 13] = (next ushr 16).toByte()
                    moof[p + 14] = (next ushr 8).toByte()
                    moof[p + 15] = next.toByte()
                }
            }
        }

        override fun close() {
            runCatching { reader.close() }
        }
    }

    // ------------------------------------------------------------ 文件随机读

    private class Reader(
        private val stream: FileInputStream,
        private val baseOffset: Long,
        val length: Long
    ) : Closeable {
        private val channel: FileChannel = stream.channel

        fun readAt(filePosition: Long, dest: ByteArray, offset: Int, length: Int): Int {
            if (filePosition < 0 || filePosition >= this.length) return -1
            val want = min(length.toLong(), this.length - filePosition).toInt()
            var total = 0
            while (total < want) {
                val bb = ByteBuffer.wrap(dest, offset + total, want - total)
                val n = channel.read(bb, baseOffset + filePosition + total)
                if (n <= 0) break
                total += n
            }
            return if (total == 0) -1 else total
        }

        fun readFully(filePosition: Long, length: Long): ByteArray {
            if (length <= 0L || length > Int.MAX_VALUE) return ByteArray(0)
            val out = ByteArray(length.toInt())
            var done = 0
            while (done < out.size) {
                val n = readAt(filePosition + done, out, done, out.size - done)
                if (n <= 0) throw IOException("unexpected EOF")
                done += n
            }
            return out
        }

        override fun close() {
            // FileInputStream.close() 同时关闭它的 FileChannel；不要重复 close 同一 fd。
            runCatching { stream.close() }
        }
    }

    private fun openReader(context: Context, uri: Uri): Reader {
        if (uri.scheme == null || uri.scheme == "file") {
            val path = uri.path ?: throw IOException("missing file path")
            val stream = FileInputStream(File(path))
            val len = stream.channel.size()
            return Reader(stream, 0L, len)
        }
        val afd = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw IOException("open fd failed")
        try {
            val pfd = afd.parcelFileDescriptor ?: throw IOException("no pfd")
            val dup = ParcelFileDescriptor.dup(pfd.fileDescriptor)
            val stream = ParcelFileDescriptor.AutoCloseInputStream(dup)
            val declared = afd.declaredLength
            val start = afd.startOffset
            val len = if (declared >= 0) declared else stream.channel.size() - start
            return Reader(stream, start, len.coerceAtLeast(0L))
        } finally {
            runCatching { afd.close() }
        }
    }

    // ------------------------------------------------------------ MP4 box 解析

    private data class Header(val type: String, val size: Long, val headerSize: Long)

    private data class Traf(
        val sampleCount: Long,
        val baseTimeTicks: Long,
        val durationTicks: Long,
        val defaultDurationTicks: Long,
        val maxSampleBytes: Int
    )

    private fun readHeader(reader: Reader, pos: Long, end: Long): Header? {
        val head = ByteArray(16)
        var n = 0
        while (n < head.size) {
            val got = reader.readAt(pos + n, head, n, head.size - n)
            if (got <= 0) break
            n += got
        }
        if (n < 8) return null
        var size = u32(head, 0)
        val type = String(head, 4, 4, Charsets.ISO_8859_1)
        var headerSize = 8L
        if (size == 1L) {
            if (n < 16) return null
            size = u64(head, 8)
            headerSize = 16
        } else if (size == 0L) {
            size = end - pos
        }
        if (size < headerSize || pos + size > end) return null
        return Header(type, size, headerSize)
    }

    private fun parseTracks(moov: ByteArray): List<TrackInfo> {
        val out = ArrayList<TrackInfo>()
        // moov 已是 box 载荷（不含 size/type），子 box 从 0 开始。
        for (trak in children(moov, 0, moov.size)) {
            if (trak.type != "trak") continue
            var id = -1
            var handler = ""
            var timescale = 0
            var mime = ""
            for (b in children(moov, trak.payload, trak.end)) {
                when (b.type) {
                    "tkhd" -> {
                        val p = b.payload
                        val v = moov[p].toInt() and 0xff
                        val off = p + if (v == 1) 20 else 12
                        if (off + 4 <= b.end) id = u32(moov, off).toInt()
                    }
                    "mdia" -> {
                        for (m in children(moov, b.payload, b.end)) {
                            when (m.type) {
                                "mdhd" -> {
                                    val p = m.payload
                                    val v = moov[p].toInt() and 0xff
                                    val off = p + if (v == 1) 20 else 12
                                    if (off + 4 <= m.end) timescale = u32(moov, off).toInt()
                                }
                                "hdlr" -> {
                                    val off = m.payload + 8
                                    if (off + 4 <= m.end) {
                                        handler = String(moov, off, 4, Charsets.ISO_8859_1)
                                    }
                                }
                                "minf" -> {
                                    for (mi in children(moov, m.payload, m.end)) {
                                        if (mi.type != "stbl") continue
                                        for (st in children(moov, mi.payload, mi.end)) {
                                            if (st.type != "stsd") continue
                                            val off = st.payload + 12
                                            if (off + 4 <= st.end) {
                                                mime = codecMime(
                                                    String(moov, off, 4, Charsets.ISO_8859_1)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (id > 0 && handler.isNotEmpty()) {
                out.add(TrackInfo(id, handler, timescale, mime))
            }
        }
        return out
    }

    private fun parseVideoTraf(moof: ByteArray, trackId: Int): Traf? {
        // moof 同样是载荷，子 box 从 0 开始。
        for (top in children(moof, 0, moof.size)) {
            if (top.type != "traf") continue
            var tid = -1
            var count = 0L
            var base = -1L
            var explicitDur = 0L
            var defaultDur = 0L
            var defaultSize = 0L
            var maxSize = 0L
            var sawDurationFlag = false
            for (b in children(moof, top.payload, top.end)) {
                when (b.type) {
                    "tfhd" -> {
                        val p = b.payload
                        val flags = ((moof[p + 1].toInt() and 0xff) shl 16) or
                            ((moof[p + 2].toInt() and 0xff) shl 8) or
                            (moof[p + 3].toInt() and 0xff)
                        if (p + 8 > b.end) continue
                        tid = u32(moof, p + 4).toInt()
                        var off = p + 8
                        if (flags and 0x01 != 0) off += 8
                        if (flags and 0x02 != 0) off += 4
                        if (flags and 0x08 != 0 && off + 4 <= b.end) {
                            defaultDur = u32(moof, off).toLong()
                            off += 4
                        }
                        if (flags and 0x10 != 0 && off + 4 <= b.end) {
                            defaultSize = u32(moof, off).toLong()
                            off += 4
                        }
                    }
                    "tfdt" -> {
                        val p = b.payload
                        val v = moof[p].toInt() and 0xff
                        if (v == 1) {
                            if (p + 12 <= b.end) base = u64(moof, p + 4)
                        } else {
                            if (p + 8 <= b.end) base = u32(moof, p + 4).toLong()
                        }
                    }
                    "trun" -> {
                        val p = b.payload
                        if (p + 8 > b.end) continue
                        val flags = ((moof[p + 1].toInt() and 0xff) shl 16) or
                            ((moof[p + 2].toInt() and 0xff) shl 8) or
                            (moof[p + 3].toInt() and 0xff)
                        val trunCount = u32(moof, p + 4).toLong()
                        count += trunCount
                        if (flags and 0x100 != 0) {
                            sawDurationFlag = true
                            var off = p + 8
                            if (flags and 0x01 != 0) off += 4
                            if (flags and 0x04 != 0) off += 4
                            var i = 0L
                            while (i < trunCount && off + 4 <= b.end) {
                                explicitDur += u32(moof, off).toLong()
                                off += 4
                                if (flags and 0x200 != 0 && off + 4 <= b.end) {
                                    val sz = u32(moof, off).toLong()
                                    if (sz > maxSize) maxSize = sz
                                    off += 4
                                }
                                if (flags and 0x400 != 0) off += 4
                                if (flags and 0x800 != 0) off += 4
                                i++
                            }
                        } else if (flags and 0x200 != 0) {
                            var off = p + 8
                            if (flags and 0x01 != 0) off += 4
                            if (flags and 0x04 != 0) off += 4
                            var i = 0L
                            while (i < trunCount && off + 4 <= b.end) {
                                val sz = u32(moof, off).toLong()
                                if (sz > maxSize) maxSize = sz
                                off += 4
                                if (flags and 0x400 != 0) off += 4
                                if (flags and 0x800 != 0) off += 4
                                i++
                            }
                        }
                    }
                }
            }
            if (tid == trackId) {
                return Traf(
                    sampleCount = count,
                    baseTimeTicks = base,
                    durationTicks = if (sawDurationFlag) explicitDur
                    else defaultDur * count,
                    defaultDurationTicks = defaultDur,
                    maxSampleBytes = maxOf(maxSize, defaultSize).toInt()
                )
            }
        }
        return null
    }

    private data class Box(
        val type: String,
        val start: Int,
        val header: Int,
        val size: Int
    ) {
        val payload: Int get() = start + header
        val end: Int get() = start + size
    }

    private fun children(data: ByteArray, start: Int, end: Int): List<Box> {
        val out = ArrayList<Box>()
        var p = start
        while (p + 8 <= end) {
            var size = u32(data, p).toLong()
            val type = String(data, p + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (p + 16 > end) break
                size = u64(data, p + 8)
                header = 16
            } else if (size == 0L) {
                size = (end - p).toLong()
            }
            if (size < header || p + size > end || size > Int.MAX_VALUE) break
            out.add(Box(type, p, header, size.toInt()))
            p += size.toInt()
        }
        return out
    }

    private fun codecMime(fourcc: String): String = when (fourcc) {
        "hvc1", "hev1" -> "video/hevc"
        "avc1", "avc3" -> "video/avc"
        "av01" -> "video/av01"
        "vp09" -> "video/x-vnd.on2.vp9"
        "Opus" -> "audio/opus"
        else -> fourcc
    }

    private fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xff) shl 24) or
            ((b[off + 1].toLong() and 0xff) shl 16) or
            ((b[off + 2].toLong() and 0xff) shl 8) or
            (b[off + 3].toLong() and 0xff)

    private fun u64(b: ByteArray, off: Int): Long =
        (u32(b, off) shl 32) or u32(b, off + 4)
}
