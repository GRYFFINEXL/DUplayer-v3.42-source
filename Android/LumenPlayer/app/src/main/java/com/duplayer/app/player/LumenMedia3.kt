package com.duplayer.app.player

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * v3.36 原生播放层（统一播放引擎）：
 *
 * 根因修复（v3.35 真机反馈）：
 *  1) 进度条无法拖动 / 时长恒为 0：旧 JS 桥在 JavaBridge 线程直接访问 ExoPlayer
 *     （position()/duration()/isPlaying() 等），会抛 "Player is accessed on the wrong thread"，
 *     导致 JS 永远读到 0/false。现在桥方法只返回主线程轮询缓存的 volatile 字段，
 *     并新增一次调用返回全部状态的 snapshot()。
 *  2) 全屏只有小屏 / 非全屏显示异常：旧实现把 PlayerView 底边按 DOM 控件高度裁掉，
 *     且 bounds 字段跨线程不可见；现改为 PlayerView 始终铺满舞台（全屏即整个视口），
 *     使用 RESIZE_MODE_FIT 保持原始比例（letterbox，不拉伸不裁剪），
 *     同时启用 Media3 自带控制器（原生可拖动进度条/播放暂停/全屏按钮），
 *     DOM 的叠加控制条在原生播放期间隐藏，避免被原生层遮挡。
 *  3) 所有站点（MP4 / HLS / DASH / 分离音轨）统一走此单一播放器；
 *     页面把舞台矩形（物理像素）传给 setBounds，窗口方向/全屏变化时重新对齐。
 *  4) 错误一律写入 lastError 供 JS 读取并触发自动换源/降档。
 */
@UnstableApi
class LumenMedia3(private val ctx: Context) {

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var player: ExoPlayer? = null
    private var view: PlayerView? = null
    private var attachedWeb: WeakReference<WebView>? = null

    @Volatile private var lastResolution = ""
    @Volatile private var lastError = ""
    @Volatile private var isPlaying = false
    @Volatile private var isBuffering = false
    @Volatile private var ended = false
    @Volatile private var ready = false
    @Volatile private var durationMs = 0L
    @Volatile private var positionMs = 0L
    @Volatile private var bufferedMs = 0L
    @Volatile private var hasMedia = false

    private data class RectPx(val l: Int, val t: Int, val r: Int, val b: Int)
    @Volatile private var bounds: RectPx? = null

    /** 主线程定时把 ExoPlayer 真实状态写入 volatile 字段，JS 桥线程只读这些缓存。 */
    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            positionMs = p.currentPosition.coerceAtLeast(0)
            bufferedMs = p.bufferedPosition.coerceAtLeast(0)
            isPlaying = p.isPlaying
            isBuffering = p.playbackState == Player.STATE_BUFFERING
            val d = p.duration
            if (d > 0 && d != C.TIME_UNSET) durationMs = d
            main.postDelayed(this, 200)
        }
    }

    inner class Bridge {
        @JavascriptInterface fun available(): Boolean = true

        /**
         * 单次调用返回全部状态，避免多次跨线程调用。
         * 只读取 volatile 缓存，绝不在此线程触碰 ExoPlayer。
         */
        @JavascriptInterface fun snapshot(): String = JSONObject()
            .put("has", hasMedia)
            .put("resolution", lastResolution)
            .put("error", lastError)
            .put("position", positionMs)
            .put("duration", durationMs)
            .put("buffered", bufferedMs)
            .put("isPlaying", isPlaying)
            .put("buffering", isBuffering)
            .put("ended", ended)
            .put("ready", ready)
            .toString()

        @JavascriptInterface
        fun play(
            videoUrl: String, audioUrl: String?, videoMime: String?,
            audioMime: String?, startMs: Long, autoplay: Boolean
        ) {
            main.post { start(videoUrl, audioUrl, videoMime, audioMime, startMs, autoplay) }
        }
        @JavascriptInterface fun pause() { main.post { player?.playWhenReady = false } }
        @JavascriptInterface fun resume() { main.post { player?.playWhenReady = true } }
        @JavascriptInterface fun seek(ms: Long) {
            val target = ms.coerceAtLeast(0)
            positionMs = target
            ended = false
            main.post { player?.seekTo(target) }
        }
        @JavascriptInterface fun release() { main.post { stop() } }
        @JavascriptInterface fun setMuted(muted: Boolean) {
            main.post { player?.volume = if (muted) 0f else 1f }
        }
        @JavascriptInterface fun setVolume(v: Float) {
            main.post { player?.volume = v.coerceIn(0f, 1f) }
        }
        @JavascriptInterface fun setBounds(l: Int, t: Int, r: Int, b: Int) {
            bounds = RectPx(l, t, r, b)
            main.post { applyBounds() }
        }
        @JavascriptInterface fun resolution(): String = lastResolution
        @JavascriptInterface fun error(): String = lastError
        @JavascriptInterface fun position(): Long = positionMs
        @JavascriptInterface fun duration(): Long = durationMs
        @JavascriptInterface fun buffered(): Long = bufferedMs
        @JavascriptInterface fun isPlaying(): Boolean = isPlaying
        @JavascriptInterface fun ended(): Boolean = ended
        @JavascriptInterface fun ready(): Boolean = ready
    }

    fun bridge(): Bridge = Bridge()

    fun attachWebView(web: WebView?) {
        attachedWeb = web?.let { WeakReference(it) }
    }

    private fun buildMediaItem(url: String, mime: String?): MediaItem {
        val builder = MediaItem.Builder().setUri(Uri.parse(url))
        if (!mime.isNullOrBlank()) builder.setMimeType(mime)
        return builder.build()
    }

    private fun lower(mime: String?): String = mime.orEmpty().lowercase()
    private fun isDashMime(mime: String?): Boolean {
        val m = lower(mime)
        return m.contains("dash") || m.contains("mpd")
    }
    private fun isHlsMime(mime: String?, url: String): Boolean {
        val m = lower(mime)
        return m.contains("mpegurl") || m.contains("m3u8") ||
            url.substringBefore('?').lowercase().endsWith(".m3u8")
    }

    private fun start(
        videoUrl: String, audioUrl: String?, videoMime: String?,
        audioMime: String?, startMs: Long, autoplay: Boolean
    ) {
        stop()
        if (videoUrl.isBlank()) return
        if (videoUrl.startsWith("/")) {
            lastError = "INVALID_LOCAL_URL: 需要绝对本地代理地址"
            return
        }
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(25_000)
        val ds = DefaultDataSource.Factory(ctx, http)
        val videoItem = buildMediaItem(videoUrl, videoMime)
        val hls = isHlsMime(videoMime, videoUrl)
        val dash = !hls && isDashMime(videoMime)
        val videoSource = when {
            hls -> HlsMediaSource.Factory(ds).createMediaSource(videoItem)
            dash -> DashMediaSource.Factory(ds).createMediaSource(videoItem)
            else -> ProgressiveMediaSource.Factory(ds).createMediaSource(videoItem)
        }
        val source = if (!audioUrl.isNullOrBlank() && !hls && !dash) {
            val aMime = audioMime?.takeIf { it.isNotBlank() } ?: "audio/mp4"
            val audioItem = buildMediaItem(audioUrl, aMime)
            MergingMediaSource(videoSource, ProgressiveMediaSource.Factory(ds).createMediaSource(audioItem))
        } else videoSource

        lastResolution = ""
        lastError = ""
        isPlaying = false
        isBuffering = false
        ended = false
        ready = false
        durationMs = 0L
        positionMs = startMs.coerceAtLeast(0)
        bufferedMs = 0L
        hasMedia = true

        val p = ExoPlayer.Builder(ctx).build()
        p.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(size: VideoSize) {
                if (size.width > 0 && size.height > 0) lastResolution = "${size.width}×${size.height}"
            }
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY) {
                    ready = true
                    val d = p.duration
                    if (d > 0 && d != C.TIME_UNSET) durationMs = d
                }
                if (state == Player.STATE_ENDED) { ended = true; isPlaying = false; ready = false }
            }
            override fun onPlayerError(error: PlaybackException) {
                lastError = error.errorCodeName + ":" + (error.message ?: "")
                isPlaying = false
                ready = false
            }
        })
        p.setMediaSource(source)
        p.prepare()
        if (startMs > 0) p.seekTo(startMs)
        p.playWhenReady = autoplay
        player = p
        main.removeCallbacks(ticker)
        main.post(ticker)

        val v = PlayerView(ctx).apply {
            // 保持原始宽高比（letterbox），不拉伸、不裁剪
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            useController = true
            controllerAutoShow = true
            controllerShowTimeoutMs = 3500
            controllerHideOnTouch = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            setShutterBackgroundColor(Color.BLACK)
            setKeepContentOnPlayerReset(false)
            setFullscreenButtonClickListener {
                main.post {
                    runCatching {
                        attachedWeb?.get()?.evaluateJavascript(
                            "window.DuplayerToggleFullscreen && window.DuplayerToggleFullscreen()", null
                        )
                    }
                }
            }
            layoutParams = FrameLayout.LayoutParams(1, 1).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            visibility = View.GONE
        }
        v.player = p
        view = v
        val decor = decorView()
        if (decor != null) {
            if (v.parent != null) (v.parent as? ViewGroup)?.removeView(v)
            decor.addView(v)
        }
        applyBounds()
    }

    private fun decorView(): ViewGroup? {
        val activity = ctx as? Activity
            ?: (ctx as? android.content.ContextWrapper)?.baseContext as? Activity
        return runCatching { activity?.window?.decorView as? ViewGroup }.getOrNull()
    }

    private fun applyBounds() {
        val v = view ?: return
        val b = bounds
        val web = attachedWeb?.get()
        val decor = decorView()
        if (b == null || web == null || decor == null || v.parent == null) {
            v.visibility = View.GONE
            return
        }
        val wl = IntArray(2)
        val dl = IntArray(2)
        web.getLocationInWindow(wl)
        decor.getLocationInWindow(dl)
        // v3.37：JS 传来的舞台矩形是 WebView 视口内坐标（物理像素）。
        // 页面滚动后 rect.top 可为负，若直接叠加到窗口坐标会把原生层画到
        // Compose 标题栏/系统状态栏上（截图 2 的错位根因）；这里统一裁剪到
        // WebView 自身的可见矩形内，再换算成 decorView 坐标。
        val webLeft = wl[0] - dl[0]
        val webTop = wl[1] - dl[1]
        val webW = web.width.coerceAtLeast(0)
        val webH = web.height.coerceAtLeast(0)
        val left = maxOf(webLeft + b.l, webLeft)
        val top = maxOf(webTop + b.t, webTop)
        val right = minOf(webLeft + b.r, webLeft + webW)
        val bottom = minOf(webTop + b.b, webTop + webH)
        val clampedW = right - left
        val clampedH = bottom - top
        if (webW < 8 || webH < 8 || clampedW < 8 || clampedH < 8) {
            v.visibility = View.GONE
            return
        }
        val lp = (v.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(clampedW, clampedH)
        lp.width = clampedW
        lp.height = clampedH
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = left.coerceAtLeast(0)
        lp.topMargin = top.coerceAtLeast(0)
        v.layoutParams = lp
        v.visibility = View.VISIBLE
        v.requestLayout()
    }

    private fun stop() {
        main.removeCallbacks(ticker)
        val v = view
        if (v != null) {
            v.player = null
            runCatching { (v.parent as? ViewGroup)?.removeView(v) }
        }
        view = null
        player?.let { runCatching { it.release() } }
        player = null
        hasMedia = false
        isPlaying = false
        isBuffering = false
        ready = false
        ended = false
        positionMs = 0L
        durationMs = 0L
        bufferedMs = 0L
        lastError = ""
        lastResolution = ""
    }

    /** 页面销毁时调用。 */
    fun dispose() = main.post { stop() }
}
