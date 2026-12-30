package com.duplayer.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings

/**
 * Android 11+ 的“所有文件访问权限”（MANAGE_EXTERNAL_STORAGE）。
 *
 * 默认不申请；只有用户在设置里主动开启“可访问部分文件和完整访问权限”时，
 * 才跳转系统的“允许访问管理所有文件”页面。返回 App 后再由调用方刷新权限并重扫。
 * 未授权时仍沿用原来的 MediaStore 部分文件访问，两者互不覆盖。
 */
object StorageAccess {

    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    /** 优先打开本应用的“所有文件访问权限”页，失败再退回全量权限列表。 */
    fun allFilesSettingsIntent(context: Context): Intent {
        val app = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        return if (context.packageManager.resolveActivity(app, 0) != null) app
        else Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    }
}
