package com.duplayer.app.data.manifest

/**
 * 统一清单编译器：收集全部来源 → 合并去重 → 探测校验 → 统一排序。
 *
 * 关键约束：绝不「第一个提取器返回点东西就结束」。所有 CollectedSources（yt-dlp 主提取、
 * 平台补全、通用网页、多次提取 pass）一起喂进来，按稳定媒体身份去重后再排序。
 */
object ManifestCompiler {

    /** 单次解析的探测总预算：超出后剩余候选保留为 UNPROBED，交给播放器实播验证。 */
    private const val PROBE_BUDGET_MS = 12_000L

    data class QualityOption(
        val id: String,
        val label: String,
        val candidate: VideoCandidate?,
        val resolution: String,
        val detail: String,
        val estimatedBytes: Long?,
        val isAuto: Boolean
    )

    fun compile(
        sources: List<CollectedSources>,
        transport: ProbeTransport? = null,
        resolverUsed: String = "",
        proxyPath: String = "",
        ytDlpVersion: String = "",
        durationSec: Double? = null
    ): MediaManifest {
        val diag = ArrayList<DiagnosticStage>()
        var t0 = System.currentTimeMillis()
        val refusals = sources.mapNotNull { it.refused }
        val usable = sources.filter { it.refused == null }
        diag += DiagnosticStage("collect", usable.isNotEmpty(),
            "sources=${sources.size} usable=${usable.size} items=${usable.sumOf { it.items.size }} " +
                "refusals=${refusals.joinToString("; ")}", System.currentTimeMillis() - t0, resolverUsed)

        // ---------- 合并去重（保持第一次出现的顺序） ----------
        t0 = System.currentTimeMillis()
        val videoMap = LinkedHashMap<String, VideoCandidate>()
        val galleryMap = LinkedHashMap<String, GalleryItem>()
        var videoDuplicates = 0
        var galleryDuplicates = 0
        for (s in usable) for (item in s.items) {
            for (v in item.videos) {
                val key = MediaIdentity.of(v)
                val old = videoMap[key]
                if (old == null) videoMap[key] = v.copy(sourceExtractors = v.sourceExtractors + s.extractor)
                else {
                    videoDuplicates++
                    videoMap[key] = old.copy(
                        headers = old.headers + v.headers,
                        sourceExtractors = old.sourceExtractors + v.sourceExtractors + s.extractor,
                        backups = (old.backups + v.backups + v.url).distinct().filter { it != old.url },
                        width = old.width ?: v.width, height = old.height ?: v.height,
                        fps = old.fps ?: v.fps, bitrateKbps = old.bitrateKbps ?: v.bitrateKbps,
                        vcodec = old.vcodec?.takeIf { it != "none" && it != "unknown" } ?: v.vcodec,
                        acodec = old.acodec?.takeIf { it != "none" && it != "unknown" } ?: v.acodec,
                        sizeBytes = old.sizeBytes ?: v.sizeBytes,
                        audioUrl = old.audioUrl ?: v.audioUrl,
                        audioHeaders = old.audioHeaders.ifEmpty { v.audioHeaders },
                        audioMime = old.audioMime ?: v.audioMime,
                        requiresSeparateAudio = old.requiresSeparateAudio || v.requiresSeparateAudio
                    )
                }
            }
            val g = item.gallery?.normalized()
            if (g != null) {
                val key = MediaIdentity.of(g)
                val old = galleryMap[key]
                if (old == null) galleryMap[key] = g.copy(sourceExtractors = g.sourceExtractors + s.extractor)
                else {
                    galleryDuplicates++
                    galleryMap[key] = old.copy(
                        stillUrl = old.stillUrl ?: g.stillUrl,
                        motionUrl = old.motionUrl ?: g.motionUrl,
                        headers = old.headers + g.headers,
                        motionHeaders = old.motionHeaders + g.motionHeaders,
                        width = old.width ?: g.width, height = old.height ?: g.height,
                        description = old.description ?: g.description,
                        video = old.video ?: g.video,
                        sourceExtractors = old.sourceExtractors + g.sourceExtractors + s.extractor
                    ).normalized()
                }
            }
        }
        diag += DiagnosticStage("merge", true,
            "videos=${videoMap.size} gallery=${galleryMap.size} dupV=$videoDuplicates dupG=$galleryDuplicates",
            System.currentTimeMillis() - t0)

        // ---------- 探测校验（v3.36：按排序优先级探测 + 总预算，避免慢网络拖垮整次解析） ----------
        t0 = System.currentTimeMillis()
        val probeDeadline = t0 + PROBE_BUDGET_MS
        val orderedForProbe = videoMap.values.sortedWith(ranking())
        var probedCount = 0
        val probed = orderedForProbe.map { v ->
            if (transport == null || System.currentTimeMillis() > probeDeadline) v
            else {
                probedCount += 1
                CandidateProbe.probe(v, transport)
            }
        }
        val invalid = probed.count { it.compatibility == CompatibilityTier.INVALID }
        val skippedProbe = probed.size - probedCount
        diag += DiagnosticStage("probe", true,
            "probed=$probedCount skipped=$skippedProbe invalid=$invalid transport=${if (transport == null) "none" else "range"}",
            System.currentTimeMillis() - t0)
        val valid = probed.filter { it.compatibility != CompatibilityTier.INVALID }

        // ---------- 统一排序 ----------
        val ranked = valid.sortedWith(ranking())
        val gallery = galleryMap.values.sortedBy { it.order }.mapIndexed { i, g -> g.copy(order = i + 1) }
        val kind = when {
            gallery.isNotEmpty() && ranked.isNotEmpty() -> ManifestKind.MIXED
            gallery.isNotEmpty() -> ManifestKind.GALLERY
            else -> ManifestKind.VIDEO
        }
        val title = usable.firstOrNull { it.title.isNotBlank() }?.title.orEmpty()
        val author = usable.firstOrNull { it.author.isNotBlank() }?.author.orEmpty()
        val cover = usable.firstNotNullOfOrNull { it.coverUrl }
        val dur = durationSec ?: usable.firstNotNullOfOrNull { it.durationSec }
        val maxRes = ranked.firstOrNull()?.let { "${it.width ?: 0}×${it.height ?: 0} (${it.tierLabel})" } ?: ""
        val extractors = usable.map { it.extractor }.distinct().joinToString("+").ifBlank { resolverUsed }

        return MediaManifest(
            kind = kind,
            videoCandidates = ranked,
            galleryItems = gallery,
            sourceExtractor = extractors,
            title = title,
            author = author,
            coverUrl = cover,
            durationSec = dur,
            diagnostics = Diagnostics(
                stages = diag + DiagnosticStage("rank", ranked.isNotEmpty() || gallery.isNotEmpty(),
                    "kind=$kind top=$maxRes candidates=${ranked.size} gallery=${gallery.size}"),
                resolverUsed = resolverUsed.ifBlank { extractors },
                proxyPath = proxyPath,
                ytDlpVersion = ytDlpVersion,
                maxResolution = maxRes,
                notes = refusals + (if (invalid > 0) listOf("$invalid 个候选被探测判定为无效（已剔除）") else emptyList())
            )
        )
    }

    /** 探测明确失败（401/403/429/5xx/超时）的候选降序排到已验证或未探测候选之后，避免首播命中 403。 */
    private fun probeFailurePenalty(c: VideoCandidate): Int {
        val p = c.probe ?: return 0
        return if (p.valid) 0 else 1
    }

    /** 真实像素分辨率、帧率、码率与播放兼容性共同决定顺序；同分辨率优先 H.264/AAC MP4。 */
    fun ranking(): Comparator<VideoCandidate> = compareBy<VideoCandidate> { probeFailurePenalty(it) }
        .thenByDescending { it.shortSide }
        .thenByDescending { it.longSide }
        .thenBy { h264AacMp4Penalty(it) }
        .thenByDescending { it.fps ?: 0.0 }
        .thenByDescending { it.bitrateKbps ?: 0 }
        .thenBy { it.compatibility.rank }
        .thenByDescending { it.pixelCount }
        .thenBy { it.url }

    private fun h264AacMp4Penalty(c: VideoCandidate): Int {
        val avc = CandidateProbe.isAvc(c)
        val aac = c.acodec == null || CandidateProbe.isAac(c)
        val mp4 = c.container == "mp4" || c.mime == "video/mp4"
        return when {
            avc && aac && mp4 && !c.requiresSeparateAudio -> 0
            // 分离音轨的 H.264/AAC 仍优先于同分辨率的 H.265/AV1/VP9
            avc && aac && mp4 -> 1
            else -> 2
        }
    }

    /** 全部真实画质选项：首项永远是当前实际最高档的 Auto。 */
    fun qualityOptions(m: MediaManifest): List<QualityOption> {
        val opts = ArrayList<QualityOption>()
        val top = m.videoCandidates.firstOrNull()
        val topTier = top?.tierLabel ?: "未知"
        opts += QualityOption(
            id = "auto", label = "自动（最高：$topTier）", candidate = top,
            resolution = top?.let { "${it.width ?: 0}×${it.height ?: 0}" } ?: "",
            detail = top?.describe() ?: "", estimatedBytes = top?.estimatedSizeBytes(m.durationSec), isAuto = true
        )
        m.videoCandidates.forEachIndexed { i, c ->
            opts += QualityOption(
                id = "v${i + 1}", label = "${c.tierLabel} · ${c.describe()}", candidate = c,
                resolution = if (c.width != null && c.height != null) "${c.width}×${c.height}" else c.tierLabel,
                detail = c.describe(), estimatedBytes = c.estimatedSizeBytes(m.durationSec), isAuto = false
            )
        }
        return opts
    }
}

/** 统一清单（对外契约）。 */
data class MediaManifest(
    val kind: ManifestKind,
    val videoCandidates: List<VideoCandidate>,
    val galleryItems: List<GalleryItem>,
    val sourceExtractor: String,
    val title: String,
    val author: String,
    val coverUrl: String? = null,
    val durationSec: Double? = null,
    val diagnostics: Diagnostics = Diagnostics()
) {
    val isEmpty: Boolean get() = videoCandidates.isEmpty() && galleryItems.isEmpty()
}
