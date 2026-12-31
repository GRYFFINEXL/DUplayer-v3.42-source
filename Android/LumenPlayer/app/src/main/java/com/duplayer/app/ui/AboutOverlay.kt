package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 「关于 App」（v3.9 新增）。
 *
 * 内容按用户给定文案逐条落地，并列出实际使用的技术框架/开源组件。
 * 视觉中性（近黑 + 细线），三套界面下都能用；由 MainActivity 统一挂载，
 * 返回键由根布局的 BackHandler 处理，不会出现「按返回键直接退到桌面」。
 */
@Composable
fun AboutOverlay(versionName: String, onClose: () -> Unit) {
    val glassOn = com.duplayer.app.ui.glass.LocalGlassConfig.current.mode == com.duplayer.app.ui.glass.GlassMode.LIQUID
    val ink = Color(0xFF07080B)
    val panel = if (glassOn) Color(0xFF141B2D).copy(alpha = 0.70f) else Color(0xFF111318)
    val line = if (glassOn) Color.White.copy(alpha = 0.14f) else Color(0xFF23262D)
    val text = Color(0xFFF2F4F7)
    val dim = Color(0xFF8A8F9A)
    val accent = Color(0xFF5AE6FF)

    Box(
        Modifier.fillMaxSize().background(
            if (glassOn) Brush.verticalGradient(listOf(Color(0xFF070E22), Color(0xFF060812), Color(0xFF0A0D1A)))
            else Brush.verticalGradient(listOf(ink, ink))
        )
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth()
                    .background(if (glassOn) Color.White.copy(0.05f) else Color.Transparent)
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(50))
                        .background(Color.White.copy(if (glassOn) 0.10f else 0.06f))
                        .then(if (glassOn) Modifier.border(1.dp, Color.White.copy(0.20f), RoundedCornerShape(50)) else Modifier)
                        .clickable { onClose() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ArrowBack, "back", tint = text, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(I18n.l("关于 App"), color = text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text("DuPlayer · v$versionName", color = dim, fontSize = 8.5.sp,
                        fontFamily = FontFamily.Monospace)
                }
            }

            Column(
                Modifier.fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 32.dp)
            ) {
                // 头部
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(
                            com.duplayer.app.R.drawable.ic_brand),
                        contentDescription = null,
                        modifier = Modifier.size(64.dp)
                            .clip(RoundedCornerShape(20.dp))
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(I18n.l("DuPlayer 视频播放器"), color = text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(I18n.l("兼容所有格式 · 建议 Android 12 及以上使用"), color = dim, fontSize = 10.sp)
                }

                AboutCard(I18n.l("开发者"), listOf(
                    I18n.l("杜奥奇"),
                    I18n.l("本 App 由个人独立开发与维护")
                ), panel, line, text, dim)

                Spacer(Modifier.height(10.dp))

                AboutCard(I18n.l("关于收费与安全"), listOf(
                    I18n.l("本 App 完全免费。如果您是付费购买或从其他非正规渠道下载的，请立即卸载以免造成损失。"),
                    I18n.l("本 App 永久免费，无广告、无内购、无会员。"),
                    I18n.l("不联网、只本地使用，无需联网即可使用全部功能。"),
                    I18n.l("本 App 无任何病毒，请放心使用：不收集任何信息与隐私，不上传任何数据，不联网。")
                ), panel, line, text, dim)

                Spacer(Modifier.height(10.dp))

                AboutCard(I18n.l("技术框架"), listOf(
                    I18n.l("播放内核：LibVLC 3.6（VideoLAN，LGPL-2.1+，动态链接）"),
                    I18n.l("界面框架：Kotlin + Jetpack Compose（AndroidX，Apache-2.0）"),
                    I18n.l("媒体元数据：MediaInfo / MediaInfoLib（BSD-2-Clause，MediaArea.net SARL）"),
                    I18n.l("系统集成：AndroidX Media（媒体通知/MediaSession）、DataStore（偏好存储）"),
                    I18n.l("原生库：libvlc / libmediainfo / libzen（arm64-v8a）")
                ), panel, line, text, dim)

                Spacer(Modifier.height(10.dp))

                Spacer(Modifier.height(10.dp))

                // v3.41：液态玻璃移植来源署名（GPL-3.0 附加条款要求）
                AboutCard(I18n.l("开源致谢"), listOf(
                    "Based on SimpMusic by maxrave-dev - https://github.com/maxrave-dev/SimpMusic",
                    I18n.l("AndroidLiquidGlass（Kyant，Apache-2.0）：https://github.com/Kyant0/AndroidLiquidGlass"),
                    I18n.l("两份许可证全文见源码包 文档/licenses：SimpMusic-GPL-3.0-LICENSE.txt、AndroidLiquidGlass-Apache-2.0-LICENSE.txt")
                ), panel, line, text, dim)

                Spacer(Modifier.height(10.dp))

                AboutCard(I18n.l("版本信息"), listOf(
                    I18n.l("版本号：v$versionName"),
                    I18n.l("构建类型：Release（arm64-v8a）"),
                    I18n.l("最低系统：Android 12（API 31）"),
                    I18n.l("目标系统：Android 14（API 34）"),
                    I18n.l("发布日期：2026/11/25")
                ), panel, line, text, dim)

                Spacer(Modifier.height(16.dp))
                Text(
                    I18n.l("感谢您的使用 —— 2026/11/25"),
                    color = dim, fontSize = 10.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.l("MediaInfo 元数据解析 · BSD-2-Clause · Copyright (c) MediaArea.net SARL\n") +
                        "LibVLC · LGPL-2.1+ · Copyright (c) VideoLAN\n" +
                        "Based on SimpMusic by maxrave-dev · GPL-3.0 (with additional terms)\n" +
                        "AndroidLiquidGlass by Kyant · Apache-2.0",
                    color = dim.copy(0.75f), fontSize = 8.5.sp,
                    lineHeight = 13.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(14.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                        .background(accent.copy(0.14f))
                        .border(1.dp, accent.copy(0.4f), RoundedCornerShape(50))
                        .clickable { onClose() }
                        .padding(vertical = 13.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(I18n.l("返回"), color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun AboutCard(
    title: String,
    lines: List<String>,
    panel: Color,
    line: Color,
    text: Color,
    dim: Color
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(panel)
    ) {
        Text(
            title, color = text, fontSize = 11.5.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)
        )
        lines.forEachIndexed { i, l ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp)) {
                Box(
                    Modifier.padding(top = 5.dp).size(4.dp)
                        .clip(RoundedCornerShape(50)).background(dim.copy(0.7f))
                )
                Spacer(Modifier.width(9.dp))
                Text(l, color = if (i == 0) text.copy(0.92f) else dim, fontSize = 10.5.sp,
                    lineHeight = 16.sp, modifier = Modifier.weight(1f))
            }
            if (i != lines.lastIndex) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(line))
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}
