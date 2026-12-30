package com.musicplayer.usbexclusive.storage

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android 12+（API 31+）分区存储兼容本地音频扫描器：
 *
 * - 不再直接扫描其他 App 私有目录或依赖旧式全盘路径。
 * - 使用 MediaStore.Audio.Media 扫描标准音频（WAV/FLAC/ALAC/MP3 等）。
 * - 由于部分 ROM 的 MediaStore 不索引 .dsf / .dff DSD 文件，额外提供 SAF 目录树
 *   （ACTION_OPEN_DOCUMENT_TREE）递归扫描支持，并持久化读写权限。
 */
object MediaStoreAudioScanner {

    data class ScannedTrack(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val durationMs: Long,
        val isDsdByExtension: Boolean
    )

    /** 返回当前系统版本所需的音频读取权限名称。 */
    fun requiredAudioPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    /** 通过 MediaStore 扫描本机公共音乐目录中的无损与标准音频。 */
    suspend fun scanViaMediaStore(context: Context): List<ScannedTrack> = withContext(Dispatchers.IO) {
        val result = mutableListOf<ScannedTrack>()
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 OR " +
            "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ? OR " +
            "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ? OR " +
            "${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%.wav", "%.dsf", "%.dff")
        val sortOrder = "${MediaStore.Audio.Media.DISPLAY_NAME} ASC"

        context.contentResolver.query(collection, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "unknown"
                val mime = cursor.getString(mimeCol) ?: "audio/*"
                val size = cursor.getLong(sizeCol)
                val dur = cursor.getLong(durCol)
                val uri = ContentUris.withAppendedId(collection, id)
                val lower = name.lowercase()
                result += ScannedTrack(
                    uri = uri,
                    displayName = name,
                    mimeType = mime,
                    sizeBytes = size,
                    durationMs = dur,
                    isDsdByExtension = lower.endsWith(".dsf") || lower.endsWith(".dff")
                )
            }
        }
        result
    }

    /** 创建 SAF 选择单首音频文件的 Intent（支持 .dsf / .dff / .wav / .flac）。 */
    fun createOpenDocumentIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "application/octet-stream"))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    /** 创建 SAF 选择本地音乐目录树 Intent（用于扫描未入库 MediaStore 的 DSD 文件夹）。 */
    fun createOpenTreeIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    /** 持久化 SAF 授权，重启 App 后依然可读。 */
    fun persistReadPermission(context: Context, uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** 递归扫描用户通过 SAF 选中的目录树。 */
    suspend fun scanSafTree(context: Context, treeUri: Uri): List<ScannedTrack> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext emptyList()
        val result = mutableListOf<ScannedTrack>()
        walkDocumentTree(root, result)
        result
    }

    private fun walkDocumentTree(dir: DocumentFile, out: MutableList<ScannedTrack>) {
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (file in children) {
            if (file.isDirectory) {
                walkDocumentTree(file, out)
            } else if (file.isFile) {
                val name = file.name ?: continue
                val lower = name.lowercase()
                val isDsd = lower.endsWith(".dsf") || lower.endsWith(".dff")
                val isSupportedAudio = isDsd || lower.endsWith(".wav") ||
                    lower.endsWith(".flac") || lower.endsWith(".alac") ||
                    lower.endsWith(".ape") || lower.endsWith(".m4a") || lower.endsWith(".mp3")
                if (isSupportedAudio) {
                    out += ScannedTrack(
                        uri = file.uri,
                        displayName = name,
                        mimeType = file.type ?: "audio/*",
                        sizeBytes = file.length(),
                        durationMs = 0L,
                        isDsdByExtension = isDsd
                    )
                }
            }
        }
    }
}
