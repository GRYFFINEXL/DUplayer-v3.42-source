package com.duplayer.app.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.duplayer.app.player.VlcEngine
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * v3.40：四套 UI（Classic / NEO / Fluid / iOS）共用的唯一视频渲染层。
 *
 * 以前四套界面各自复制一份 VideoSurface，任何 PiP/Surface 修复都容易只改到一套。
 * 现在统一在这里：
 *  - key(mirror, gen) 只在镜像切换或内核换代（Turbo ↔ libVLC）时重建 layout；
 *  - 普通 Compose 重组、进入/退出 PiP 控件显隐不会销毁正在出帧的 AndroidView；
 *  - onRelease 交给引擎的 detachIfCurrent()：若正处于 PiP 流程，只解绑视图、
 *    保留视频解码/音频/时钟，新 layout attach 后自动恢复输出。
 */
@Composable
fun DuVideoSurface(engine: VlcEngine, mirror: Boolean = false, gen: Int = 0) {
    key(mirror, gen) {
        AndroidView(
            factory = { c -> VLCVideoLayout(c).also { engine.attach(it) } },
            modifier = Modifier.fillMaxSize(),
            // 镜像态由 VlcEngine 切到 TextureView；正常态仍是 SurfaceView。
            update = { engine.applyMirror(mirror) },
            onRelease = { layout -> engine.detachIfCurrent(layout) }
        )
    }
}