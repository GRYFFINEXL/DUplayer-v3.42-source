package com.duplayer.app.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 本地相册中的一张照片（只读 Uri，不复制、不导出）。 */
data class PhotoItem(
    val id: Long,
    val uri: String,
    val name: String,
    val dateAdded: Long,
    val size: Long,
    val bucket: String,
    val width: Int,
    val height: Int,
    /** v3.25：真实 MIME（分享时按原图格式发送，不再猜 image 通配类型）。 */
    val mime: String = ""
)

/**
 * v3.21：本地相册浏览的数据来源。
 *
 * 直接复用 APP「权限管理」里已有的「照片」权限（READ_MEDIA_IMAGES /
 * Android 12 上的 READ_EXTERNAL_STORAGE），不再申请任何新权限，
 * 也不写任何文件，只在内存里保存 MediaStore 的只读索引。
 */
object PhotoRepository {

    /** 与 PermissionCard 的「照片」开关完全同一个权限。 */
    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE

    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, permission()) == PackageManager.PERMISSION_GRANTED

    /**
     * Android 14 起支持「仅授予部分照片」，此时 READ_MEDIA_IMAGES 未授予但
     * READ_MEDIA_VISUAL_USER_SELECTED 已授予，仍能读到用户选中的那些照片。
     */
    fun hasPartialPermission(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 34 &&
            ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED

    suspend fun load(ctx: Context): List<PhotoItem> = withContext(Dispatchers.IO) {
        if (!hasPermission(ctx) && !hasPartialPermission(ctx)) return@withContext emptyList()
        val out = ArrayList<PhotoItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.MIME_TYPE
        )
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        runCatching {
            ctx.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, null, null, sort
            )?.use { c ->
                fun idx(name: String) = c.getColumnIndex(name).takeIf { it >= 0 }
                val iId = idx(MediaStore.Images.Media._ID)
                val iName = idx(MediaStore.Images.Media.DISPLAY_NAME)
                val iDate = idx(MediaStore.Images.Media.DATE_ADDED)
                val iSize = idx(MediaStore.Images.Media.SIZE)
                val iBucket = idx(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val iW = idx(MediaStore.Images.Media.WIDTH)
                val iH = idx(MediaStore.Images.Media.HEIGHT)
                val iMime = idx(MediaStore.Images.Media.MIME_TYPE)
                while (c.moveToNext() && out.size < 5000) {
                    val id = if (iId != null) c.getLong(iId) else continue
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id
                    ).toString()
                    out.add(
                        PhotoItem(
                            id = id,
                            uri = uri,
                            name = (if (iName != null) c.getString(iName) else null)
                                ?: "IMG_$id",
                            dateAdded = if (iDate != null) c.getLong(iDate) else 0L,
                            size = if (iSize != null) c.getLong(iSize) else 0L,
                            bucket = (if (iBucket != null) c.getString(iBucket) else null)
                                ?: "Photos",
                            width = if (iW != null) c.getInt(iW) else 0,
                            height = if (iH != null) c.getInt(iH) else 0,
                            mime = (if (iMime != null) c.getString(iMime) else null) ?: ""
                        )
                    )
                }
            }
        }
        out
    }
}
