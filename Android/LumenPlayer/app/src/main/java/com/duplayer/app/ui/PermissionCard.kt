package com.duplayer.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

/**
 * 权限管理卡片（v3.17）。
 *
 * Android 不允许应用自己「撤销」运行时权限，所以：
 * - 未授权 → 点开关直接拉起系统授权框；
 * - 已授权 → 点开关跳到本应用的系统详情页，由用户在那里关闭（并给出明确提示）。
 *
 * 这样三档状态（已授予 / 未授予 / 被永久拒绝）都能落地，不会出现“开关点了没反应”。
 */
@Composable
fun PermissionCard(
    onOpenAppSettings: (() -> Unit)? = null
) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { tick++ }

    fun granted(perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    fun openSystemSettings() {
        if (onOpenAppSettings != null) {
            onOpenAppSettings()
            return
        }
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${ctx.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }
            .onFailure { Toast.makeText(ctx, I18n.l("无法打开系统设置"), Toast.LENGTH_SHORT).show() }
    }

    val sdk33 = Build.VERSION.SDK_INT >= 33
    val photoPerm = if (sdk33) Manifest.permission.READ_MEDIA_IMAGES
        else Manifest.permission.READ_EXTERNAL_STORAGE
    val videoPerm = if (sdk33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE
    val audioPerm = if (sdk33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    val photoOn = remember(tick) { granted(photoPerm) }
    val videoOn = remember(tick) { granted(videoPerm) }
    val audioOn = remember(tick) { granted(audioPerm) }

    GlassCard(I18n.l("权限管理"), Icons.Default.Security) {
        Text(
            I18n.l("可随时手动开启或关闭照片 / 视频 / 音频的访问权限。关闭后对应类型的文件不再出现在媒体库。"),
            fontSize = 10.sp, color = Muted, modifier = Modifier.padding(bottom = 8.dp)
        )
        PermissionRow(I18n.l("照片"), photoOn) { want ->
            if (want) launcher.launch(arrayOf(photoPerm)) else openSystemSettings()
        }
        PermissionRow(I18n.l("视频"), videoOn) { want ->
            if (want) launcher.launch(arrayOf(videoPerm)) else openSystemSettings()
        }
        PermissionRow(I18n.l("音频"), audioOn) { want ->
            if (want) launcher.launch(arrayOf(audioPerm)) else openSystemSettings()
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (sdk33) I18n.l("关闭权限需要到系统详情页操作；Android 不允许应用自行撤销已授予的权限。")
            else I18n.l("当前系统版本的照片/视频/音频权限合并为「存储」权限。"),
            fontSize = 9.sp, color = Muted
        )
    }
}

@Composable
private fun PermissionRow(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Medium)
            Text(
                if (checked) I18n.l("已授予") else I18n.l("未授予，点击开启"),
                fontSize = 9.sp, color = if (checked) Cyan else Muted
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = Cyan,
                uncheckedThumbColor = Color.White.copy(0.7f),
                uncheckedTrackColor = Color.White.copy(0.15f)
            )
        )
    }
}
