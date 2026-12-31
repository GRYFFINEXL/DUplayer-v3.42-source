package com.duplayer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.player.VlcEngine
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.RoutePreference
import kotlinx.coroutines.delay

@Composable
fun UsbExclusiveSettingsSection(vlc: VlcEngine) {
    val controller = vlc.usbController() ?: return
    val state by controller.uiState.collectAsState()
    var logsExpanded by remember { mutableStateOf(false) }
    var logs by remember { mutableStateOf(listOf<String>()) }
    LaunchedEffect(logsExpanded) {
        while (logsExpanded) {
            logs = BitPerfectLogger.getRecentLogs().takeLast(8)
            delay(1000L)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF0D1117), RoundedCornerShape(16.dp))
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    str("USB 独占输出（Bit-perfect）", "USB Exclusive Output (Bit-perfect)"),
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold
                )
                Text(
                    str("绕过系统混音与 SRC，按歌曲原生采样率/位深直通 USB DAC；仅音频模式生效", "Bypass system mixer/SRC; native sample rate/bit depth to USB DAC; audio only"),
                    color = Color.White.copy(0.6f), fontSize = 10.sp
                )
            }
            Switch(
                checked = state.enabled,
                onCheckedChange = { checked ->
                    if (checked) {
                        controller.setEnabled(true)
                        vlc.onUsbExclusiveTurnedOn()
                    } else {
                        controller.setEnabled(false)
                        vlc.onUsbExclusiveTurnedOff()
                    }
                },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.Black,
                    checkedTrackColor = Color(0xFF00E5FF)
                )
            )
        }

        Spacer(Modifier.height(8.dp))
        val dac = state.connectedDac
        Text(
            if (dac != null) "DAC: ${dac.productName} (${dac.vidPidHex}) | " +
                (if (dac.hasUsbPermission) str("USB 已授权", "USB granted") else str("USB 未授权", "USB not granted"))
            else str("未检测到外接 USB DAC", "No USB DAC detected"),
            color = Color.White.copy(0.85f), fontSize = 12.sp
        )
        if (dac != null && !dac.hasUsbPermission) {
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = { controller.requestUsbPermission() }) {
                Text(str("请求 USB DAC 权限（开启真·全局独占）", "Request USB DAC permission"))
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(str("输出路线策略", "Output route"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        RoutePreference.entries.forEach { pref ->
            val desc = when (pref) {
                RoutePreference.AUTO_STABLE -> str("不夺取 USB 接口：官方 BIT_PERFECT → AAudio → AudioTrack；耳机必定出声，兼容/安全首选", "No interface claim: API34 -> AAudio -> AudioTrack; headphones always audible")
                RoutePreference.AUTO -> str("USBDAC 决策：USB Direct 真独占首选（已授权）→ 官方 BIT_PERFECT → AAudio → AudioTrack；不出声会自动归还降级", "USBDAC: DIRECT_USB first (granted) -> API34 -> AAudio -> AudioTrack; auto fallback if silent")
                RoutePreference.USB_DIRECT -> str("真·全局硬件独占（usbdevfs，支持 Native DSD / 硬件音量）", "Global hardware exclusive (usbdevfs, Native DSD / hardware volume)")
                RoutePreference.OFFICIAL_BIT_PERFECT -> str("Android 14+ 官方位完美（未开放时自动降级并提示）", "Android 14+ official BIT_PERFECT (honest fallback)")
                RoutePreference.AAUDIO_EXCLUSIVE -> str("AAudio EXCLUSIVE（AudioFlinger 仍在链路，非全局独占）", "AAudio EXCLUSIVE (AudioFlinger still in path)")
            }
            Row(
                Modifier.fillMaxWidth().clickable { controller.setRoutePreference(pref) }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = state.routePreference == pref, onClick = { controller.setRoutePreference(pref) })
                Column {
                    Text(pref.displayName, color = Color.White.copy(0.9f), fontSize = 12.sp)
                    Text(desc, color = Color.White.copy(0.5f), fontSize = 9.sp)
                }
            }
        }

        // ===== DSD 传输模式（对标海贝：可手动 Native / DoP）=====
        Spacer(Modifier.height(10.dp))
        Text(str("DSD 传输模式", "DSD mode"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        com.musicplayer.usbexclusive.config.DsdModePreference.entries.forEach { mode ->
            Row(
                Modifier.fillMaxWidth().clickable { controller.setDsdModePreference(mode) }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = state.dsdModePreference == mode, onClick = { controller.setDsdModePreference(mode) })
                Text(mode.displayName, color = Color.White.copy(0.9f), fontSize = 12.sp)
            }
        }

        // ===== 输出采样率（默认跟随文件=位完美；手动=兼容重采样，非位完美）=====
        Spacer(Modifier.height(10.dp))
        Text(str("输出采样率", "Output sample rate"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        val rateOptions = listOf(0) + com.musicplayer.usbexclusive.config.UsbExclusivePreferences.SUPPORTED_SAMPLE_RATES
        rateOptions.forEach { rate ->
            val label = if (rate == 0) str("跟随文件（位完美，推荐）", "Follow source (bit-perfect)") else "${rate / 1000}kHz" +
                (if (rate % 1000 != 0) ".${(rate % 1000) / 100}" else "")
            Row(
                Modifier.fillMaxWidth().clickable { controller.setSampleRateOverride(rate) }.padding(vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = state.sampleRateOverride == rate, onClick = { controller.setSampleRateOverride(rate) })
                Text(label, color = Color.White.copy(0.85f), fontSize = 11.sp)
            }
        }
        if (state.sampleRateOverride != 0) {
            Text(str("手动采样率为兼容模式：与文件原生不同时会重采样，非位完美。", "Manual rate = compatibility mode: resampled when different from source, not bit-perfect."), color = Color(0xFFF59E0B), fontSize = 9.sp)
        }

        // ===== 音量（跨切歌/重启持久化，不再每首歌重置）=====
        Spacer(Modifier.height(10.dp))
        Text(str("音量（持久化）", "Volume (persistent)"), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        var vol by remember { mutableStateOf(controller.userVolumeFraction() * 100f) }
        Slider(
            value = vol,
            onValueChange = { v -> vol = v; controller.setUserVolume(v / 100f) },
            valueRange = 0f..100f,
            colors = SliderDefaults.colors(thumbColor = Color(0xFF00E5FF), activeTrackColor = Color(0xFF00E5FF))
        )
        Text(
            if (state.volumeRamping) str("♪ 音量渐入中：从安全阈值缓慢抬升，避免突然最大声", "♪ Fading in from safe threshold")
            else str("开流默认安全阈值；需要更响请拖动上面滑条逐步调大", "Starts at safe threshold; drag to raise gradually"),
            color = if (state.volumeRamping) Color(0xFF4ADE80) else Color.White.copy(0.5f),
            fontSize = 9.sp
        )
        state.safeVolumeNote?.takeIf { it.isNotBlank() }?.let {
            Text(it, color = Color(0xFF93C5FD).copy(0.85f), fontSize = 9.sp)
        }

        Spacer(Modifier.height(8.dp))
        val report = state.activeReport
        if (report != null) {
            Text(str("当前路线：", "Route: ") + report.routeTier.displayName, color = Color(0xFF00E5FF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(str("实际输出：", "Output: ") + report.formattedRate() + " | " + report.actualEncodingName, color = Color.White.copy(0.85f), fontSize = 11.sp)
            val verifiedBp = report.isStrictlyBitPerfect && report.bitPerfectBlocker == null
            val unverifiableBp = report.bitPerfectBlocker == "unverifiable"
            val bp = when {
                verifiedBp -> str("已验证", "verified")
                unverifiableBp && report.isStrictlyBitPerfect -> str("平台声明(未验证)", "platform(unverifiable)")
                else -> str("否", "no")
            }
            val byp = if (report.bypassedMixer) str("是", "yes") else str("否", "no")
            val mat = if (report.isSampleRateMatched) str("是", "yes") else str("否", "no")
            Text(
                "BIT_PERFECT=$bp | " + str("绕过混音器=", "mixer bypassed=") + byp + " | " + str("采样率匹配=", "rate matched=") + mat,
                color = if (verifiedBp) Color(0xFF4ADE80) else Color(0xFFF59E0B),
                fontSize = 11.sp
            )
            Text(str("音量策略：", "Volume: ") + report.volumeMode.displayName, color = Color.White.copy(0.75f), fontSize = 10.sp)
            Text(str("输出设备：", "Device: ") + report.deviceName, color = Color.White.copy(0.6f), fontSize = 10.sp)
            // USBDAC 红线：Bit-perfect, or the reason。绝不对 Unverifiable 路线展示绿色 ✓。
            report.bitPerfectDetail?.takeIf { it.isNotBlank() }?.let {
                val prefix = when {
                    verifiedBp -> "✓ "
                    unverifiableBp -> "i "
                    else -> "! "
                }
                Text(
                    prefix + it,
                    color = if (verifiedBp) Color(0xFF4ADE80) else Color(0xFFF59E0B),
                    fontSize = 10.sp
                )
            }
            report.verdictCounters?.takeIf { it.isNotBlank() }?.let {
                Text(str("总线审计：", "Bus audit: ") + it, color = Color.White.copy(0.55f), fontSize = 9.sp)
            }
            if (!report.downgradeReason.isNullOrBlank()) {
                Text(str("降级原因：", "Downgrade: ") + report.downgradeReason, color = Color(0xFFF59E0B), fontSize = 10.sp)
            }
            report.warnings.forEach { w -> Text("• $w", color = Color(0xFFF59E0B), fontSize = 10.sp) }
        } else {
            Text(
                if (state.enabled) str("当前路线：待播放（独占已就绪，起播音频时自动接管）", "Route: idle (ready; engages on audio playback)")
                else str("当前路线：系统默认输出", "Route: system default"),
                color = Color.White.copy(0.75f), fontSize = 11.sp
            )
        }
        state.routeDecisionNote?.takeIf { it.isNotBlank() }?.let {
            Text(str("路线决策：", "Decision: ") + it, color = Color(0xFF93C5FD).copy(0.9f), fontSize = 9.sp)
        }
        if (!state.isAudioModeCompatible) {
            Text(state.audioModeNote ?: str("当前非纯音频模式，USB 独占已暂停", "Not MODE_NORMAL; USB exclusive paused"), color = Color(0xFFF59E0B), fontSize = 10.sp)
        }
        state.lastError?.takeIf { it.isNotBlank() }?.let {
            Text(str("错误：", "Error: ") + it, color = Color(0xFFF87171), fontSize = 10.sp)
        }

        Row(Modifier.fillMaxWidth().clickable { logsExpanded = !logsExpanded }.padding(top = 8.dp, bottom = 2.dp)) {
            Text(
                if (logsExpanded) str("收起诊断日志", "Hide diagnostics") else str("查看诊断日志（adb: UsbExclusiveAudio）", "Show diagnostics (adb: UsbExclusiveAudio)"),
                color = Color(0xFF93C5FD), fontSize = 10.sp
            )
        }
        if (logsExpanded) {
            if (logs.isEmpty()) Text("...", color = Color.White.copy(0.5f), fontSize = 9.sp)
            logs.forEach { line -> Text(line, color = Color(0xFF93C5FD).copy(0.9f), fontSize = 8.sp) }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            str("默认稳定优先（不夺取 USB 接口，耳机始终可用）；切到真独占后若总线无音频载荷会自动归还并降级。开流默认安全音量阈值，2.5 秒内缓慢渐入且自动目标有上限，关闭/交还时也不会突然回到满幅。位完美由总线载荷审计实时判决（Bit-perfect, or the reason）；FLAC/ALAC/MP3/AAC/OGG/Opus 经 MediaCodec 原生采样率零重采样解码后进入链路；EQ/增益在独占期间不生效。", "Stable route by default (no interface claim, headphones always audible); true-exclusive auto-releases and falls back if no bus payload. Safe volume threshold with slow fade-in and capped auto target; hand-back never jumps to full scale. Live verdict from bus payload audit; compressed formats decoded at native rate; EQ/gain bypassed."),
            color = Color.White.copy(0.45f), fontSize = 9.sp
        )
    }
}
