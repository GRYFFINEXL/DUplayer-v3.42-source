package com.duplayer.app.ui.online

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.duplayer.app.data.BiliAuth
import com.duplayer.app.data.BiliCookies
import com.duplayer.app.data.LumenExtractors
import com.duplayer.app.data.LumenServer
import com.duplayer.app.data.YtDlpUpdater
import kotlinx.coroutines.delay

private const val TITLE = "Duplayer 在线视频解析播放器"
private const val TAG = "DuplayerOnline"

/** WebChromeClient 与 JS 桥共享的全屏状态（跨线程可读）。 */
private object FsState {
    @Volatile var customView = false
    @Volatile var cssFullscreen = false
}

private fun accent(style: Int) = when (style) {
    1 -> Color(0xFFC6FF3D)
    2 -> Color(0xFF20D6C7)
    3 -> Color(0xFF0A84FF)
    else -> Color(0xFF43E0FF)
}

/**
 * v3.26b：在线解析播放器容器 —— 修复白屏 / 无响应。
 *
 * 白屏根因：v3.26 给 WebView 强制设置了 [View.setLayerType] 硬件层并开启
 * offscreenPreRaster。WebView 自己管理绘制层，外部强制指定会导致部分系统
 * WebView 只绘制背景色、网页内容完全不画（截图里的整片米色空白）。
 * 这里全部移除，并补上加载状态、错误回调、超时自动重试与可操作的兜底界面，
 * 保证任何情况下都不会是「白屏且没有任何反应」。
 *
 * 全屏：[WebChromeClient.onShowCustomView] 接管 WebView 全屏视频层，
 * JS 桥提供 CSS 伪全屏兜底 + 隐藏系统栏 + 横屏。
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun OnlineVideoScreen(uiStyle: Int, port: Int, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val ac = accent(uiStyle.coerceIn(0, 3))
    var reloadKey by remember { mutableIntStateOf(0) }
    var retrySeq by remember { mutableIntStateOf(0) }
    var webEpoch by remember { mutableIntStateOf(0) }
    var progress by remember { mutableIntStateOf(0) }
    // loading | ready | error —— 由 WebView 真实回调驱动，不靠猜
    var pageState by remember { mutableStateOf("loading") }
    var errorMsg by remember { mutableStateOf("") }
    // v3.29：真正全屏时隐藏原生标题栏与系统栏，让 WebView 铺满整屏（嵌入播放器也能放大）
    var nativeFullscreen by remember { mutableStateOf(false) }
    val immersiveOn = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val savedOrientation = remember { intArrayOf(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) }
    val mainFailed = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val main = remember { Handler(Looper.getMainLooper()) }
    // v3.34：Media3 原生播放层（单一播放器承载视频 + 分离音轨），随页面生命周期释放
    val media3 = remember(ctx) { com.duplayer.app.player.LumenMedia3(ctx) }
    DisposableEffect(media3) { onDispose { media3.dispose() } }
    var biliLoginOpen by remember { mutableStateOf(false) }

    val fullscreenHost = remember(ctx) {
        android.widget.FrameLayout(ctx).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }
    var customCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }

    val activity = ctx.findActivity()
    fun setImmersive(on: Boolean) {
        val a = activity ?: return
        runCatching {
            val controller = WindowCompat.getInsetsController(a.window, a.window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) {
                if (immersiveOn.compareAndSet(false, true)) {
                    savedOrientation[0] = a.requestedOrientation
                }
                controller.hide(WindowInsetsCompat.Type.systemBars())
                a.window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
                a.window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
                if (immersiveOn.compareAndSet(true, false)) {
                    a.requestedOrientation = savedOrientation[0]
                }
            }
        }
    }

    val web = remember(ctx, webEpoch) {
        // v3.29：根因修复「左右两侧滑动完全没反应」
        // 1) 不再给根节点/页面元素加 touch-action: pan-y；2) WebView 自己声明系统手势排除区域，
        // 让 Android 12+ 的左右边缘返回手势不再抢走从屏幕两侧起手的上下滑动；
        // 3) 触摸开始后禁止任何父容器拦截，滑动全程交给 Chromium 自己的滚动器。
        object : WebView(ctx) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) runCatching {
                    setSystemGestureExclusionRects(listOf(Rect(0, 0, w, h)))
                }
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        parent?.requestDisallowInterceptTouchEvent(false)
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(AndroidColor.parseColor("#F2EDE2"))
            // 禁止 setLayerType / offscreenPreRaster —— WebView 自管绘制层，外部强制会白屏。
            isScrollbarFadingEnabled = false
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                loadsImagesAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = false
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                offscreenPreRaster = false
            }
            // 不与 Compose 做嵌套滚动协商：事件直接交给 Chromium 的滚动处理。
            androidx.core.view.ViewCompat.setNestedScrollingEnabled(this, false)
            addJavascriptInterface(object {
                @JavascriptInterface
                fun enterFullscreen() { main.post { nativeFullscreen = true; setImmersive(true) } }
                @JavascriptInterface
                fun exitFullscreen() { main.post { nativeFullscreen = false; setImmersive(false) } }
                @JavascriptInterface
                fun setCssFullscreen(on: Boolean) {
                    FsState.cssFullscreen = on
                    main.post { nativeFullscreen = on; setImmersive(on) }
                }
                @JavascriptInterface
                fun isFullscreen(): Boolean = FsState.customView || FsState.cssFullscreen || nativeFullscreen
                @JavascriptInterface
                fun platform(): String = "android-webview"
                /** 只在本机读取剪贴板文本（最多 2KB）用于粘贴/自动识别，不上传。 */
                @JavascriptInterface
                fun clipboardText(): String = runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    if (!cm.hasPrimaryClip()) return@runCatching ""
                    val clip = cm.primaryClip ?: return@runCatching ""
                    if (clip.itemCount <= 0) return@runCatching ""
                    clip.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().take(2048)
                }.getOrDefault("")
                /** 只在本机读取剪贴板并提取链接；非链接返回空串。 */
                @JavascriptInterface
                fun clipboardLink(): String = runCatching {
                    LumenExtractors.extractUrl(clipboardText()) ?: ""
                }.getOrDefault("")
                @JavascriptInterface
                fun openBilibiliLogin() {
                    main.post { biliLoginOpen = true }
                }
                @JavascriptInterface
                fun openGithub() {
                    main.post {
                        runCatching {
                            ctx.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(YtDlpUpdater.GITHUB_URL))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                }
            }, "DuplayerNative")
            // v3.34：单一 Media3 播放器处理视频与分离音轨，取代前端手工同步的 <audio>
            addJavascriptInterface(media3.bridge(), "LumenMedia3")
            media3.attachWebView(this)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?, request: android.webkit.WebResourceRequest?
                ): Boolean = false

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    mainFailed.set(false)
                    main.post { pageState = "loading" }
                    Log.d(TAG, "page started: $url")
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    main.post {
                        if (mainFailed.get()) {
                            pageState = "error"
                            if (errorMsg.isBlank()) errorMsg = "页面加载失败"
                        } else {
                            pageState = "ready"
                            retrySeq = 0
                            // 页面就绪后立即检查剪贴板；部分 ROM 要等窗口焦点稳定 200ms 才可读
                            view?.postDelayed({
                                runCatching {
                                    view.evaluateJavascript(
                                        "window.DuplayerClipboardCheck && window.DuplayerClipboardCheck(true)",
                                        null
                                    )
                                }
                            }, 220)
                        }
                        Log.d(TAG, "page finished: $url -> $pageState")
                    }
                }
                override fun onReceivedError(
                    view: WebView?, request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame != true) return
                    mainFailed.set(true)
                    val desc = error?.description?.toString().orEmpty()
                    main.post { pageState = "error"; errorMsg = "网页加载失败：$desc" }
                    Log.e(TAG, "main frame error: $desc")
                }
                override fun onReceivedHttpError(
                    view: WebView?, request: android.webkit.WebResourceRequest?,
                    errorResponse: android.webkit.WebResourceResponse?
                ) {
                    if (request?.isForMainFrame != true) return
                    val code = errorResponse?.statusCode ?: 0
                    if (code < 400) return
                    mainFailed.set(true)
                    main.post { pageState = "error"; errorMsg = "本地服务返回 HTTP $code" }
                    Log.e(TAG, "main frame http error: $code")
                }
                override fun onRenderProcessGone(
                    view: WebView?, detail: android.webkit.RenderProcessGoneDetail?
                ): Boolean {
                    Log.e(TAG, "render process gone, didCrash=${detail?.didCrash()}")
                    // 崩溃后的 WebView 实例不可再用，换一个实例并自动重新加载
                    main.post {
                        FsState.customView = false
                        FsState.cssFullscreen = false
                        nativeFullscreen = false
                        setImmersive(false)
                        pageState = "loading"
                        errorMsg = ""
                        retrySeq = 0
                        webEpoch++
                    }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progress = newProgress
                }
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null || customCallback != null) { callback?.onCustomViewHidden(); return }
                    customCallback = callback
                    FsState.customView = true
                    fullscreenHost.setBackgroundColor(AndroidColor.BLACK)
                    fullscreenHost.addView(
                        view,
                        android.widget.FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Gravity.CENTER
                        )
                    )
                    fullscreenHost.visibility = View.VISIBLE
                    activity?.window?.decorView?.let { decor ->
                        (decor as? ViewGroup)?.addView(
                            fullscreenHost,
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    nativeFullscreen = true
                    setImmersive(true)
                }
                override fun onHideCustomView() {
                    val cb = customCallback ?: return
                    customCallback = null
                    FsState.customView = false
                    fullscreenHost.removeAllViews()
                    fullscreenHost.visibility = View.GONE
                    (fullscreenHost.parent as? ViewGroup)?.removeView(fullscreenHost)
                    nativeFullscreen = false
                    setImmersive(false)
                    runCatching { cb.onCustomViewHidden() }
                }
            }
        }
    }

    fun exitFullscreenUi() {
        FsState.cssFullscreen = false
        FsState.customView = false
        nativeFullscreen = false
        setImmersive(false)
    }

    /** 统一重试入口：必要时重启本地服务，然后强制重新 loadUrl。 */
    fun reload(restartService: Boolean) {
        exitFullscreenUi()
        val p = if (restartService) LumenServer.start(ctx) else port
        mainFailed.set(false)
        pageState = "loading"
        errorMsg = ""
        retrySeq = 0
        if (p > 0) {
            web.stopLoading()
            web.loadUrl("http://127.0.0.1:$p/")
        } else {
            pageState = "error"
            errorMsg = "本地解析服务启动失败，请重新进入本功能页"
        }
    }

    // 首次与每次显式重载：真实加载 + 超时自动重试（最多 2 次），避免卡在纯空白
    LaunchedEffect(port, reloadKey, retrySeq, webEpoch) {
        if (port <= 0) {
            pageState = "error"
            errorMsg = "本地解析服务没有启动"
            return@LaunchedEffect
        }
        mainFailed.set(false)
        pageState = "loading"
        web.loadUrl("http://127.0.0.1:$port/")
        delay(8000)
        if (pageState == "loading") {
            if (retrySeq < 2) {
                Log.w(TAG, "load timeout, auto retry #${retrySeq + 1}")
                retrySeq++          // 重新触发本 effect 再次 loadUrl
            } else {
                pageState = "error"
                errorMsg = "页面加载超时，点「重新加载」再试一次"
            }
        }
    }

    DisposableEffect(web) {
        // 从其它 App 复制链接切回来时，窗口重新获得焦点 — 立刻触发一次剪贴板自动检测
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) {
                web.postDelayed({
                    runCatching {
                        web.evaluateJavascript(
                            "window.DuplayerClipboardCheck && window.DuplayerClipboardCheck(true)",
                            null
                        )
                    }
                }, 160)
            }
        }
        runCatching { web.viewTreeObserver.addOnWindowFocusChangeListener(focusListener) }
        onDispose {
            runCatching {
                web.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
                FsState.customView = false
                FsState.cssFullscreen = false
                nativeFullscreen = false
                web.stopLoading()
                web.removeAllViews()
                fullscreenHost.removeAllViews()
                (fullscreenHost.parent as? ViewGroup)?.removeView(fullscreenHost)
                setImmersive(false)
                web.destroy()
            }
        }
    }

    BackHandler(enabled = true) {
        when {
            customCallback != null -> web.webChromeClient?.onHideCustomView() ?: exitFullscreenUi()
            FsState.cssFullscreen || nativeFullscreen || immersiveOn.get() -> {
                web.evaluateJavascript("window.DuplayerNativeExit && window.DuplayerNativeExit()", null)
                exitFullscreenUi()
            }
            web.canGoBack() -> web.goBack()
            else -> onBack()
        }
    }

    val fullscreen = nativeFullscreen
    Column(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF070A12), Color(0xFF0A1020))))
            .then(
                if (fullscreen) Modifier
                else Modifier.statusBarsPadding().navigationBarsPadding()
            )
    ) {
        if (!fullscreen) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(38.dp).clip(CircleShape)
                        .background(ac.copy(0.14f))
                        .border(1.dp, ac.copy(0.35f), CircleShape)
                        .clickable { onBack() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.ArrowBack, "返回", tint = ac, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(TITLE, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(
                        if (port > 0) "本地解析服务已就绪 · 127.0.0.1:$port" else "解析服务未启动",
                        color = if (port > 0) ac.copy(0.85f) else Color(0xFFFF8A80),
                        fontSize = 9.sp, maxLines = 1
                    )
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.size(34.dp).clip(CircleShape).background(ac.copy(0.12f))
                        .clickable { reload(restartService = true) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Refresh, "重新加载", tint = ac, modifier = Modifier.size(16.dp))
                }
            }

            if (progress in 1..99 && pageState == "loading") {
                Box(Modifier.fillMaxWidth().height(2.dp).background(ac.copy(0.12f))) {
                    Box(Modifier.fillMaxWidth(progress / 100f).height(2.dp).background(ac))
                }
            }
        }

        // Box 内给 AndroidView 明确的 fillMaxSize 约束，避免 Column 测量竞争；
        // key(webEpoch) 保证 WebView 渲染进程崩溃重建后 AndroidView 真正挂入新实例。
        Box(Modifier.weight(1f).fillMaxWidth()) {
            androidx.compose.runtime.key(webEpoch) {
                AndroidView(
                    factory = { web },
                    modifier = Modifier.fillMaxSize()
                )
            }

            when (pageState) {
                "loading" -> Box(
                    Modifier.fillMaxSize().background(Color(0xFFF2EDE2)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("正在接通本地解析服务…", color = Color(0xFF33302A),
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(6.dp))
                        Text("127.0.0.1:$port", color = Color(0xFF8A857A), fontSize = 10.sp)
                    }
                }
                "error" -> Box(
                    Modifier.fillMaxSize().background(Color(0xFF0A1020)),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        Modifier.padding(26.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("页面没能加载出来", color = Color.White, fontSize = 17.sp,
                            fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(10.dp))
                        Text(errorMsg.ifBlank { "本地服务暂时没有响应" },
                            color = Color.White.copy(0.65f), fontSize = 12.sp,
                            textAlign = TextAlign.Center)
                        Spacer(Modifier.height(20.dp))
                        Box(
                            Modifier.clip(RoundedCornerShape(12.dp))
                                .background(ac.copy(0.16f))
                                .border(1.dp, ac.copy(0.55f), RoundedCornerShape(12.dp))
                                .clickable { reload(restartService = true) }
                                .padding(horizontal = 26.dp, vertical = 11.dp)
                        ) {
                            Text("重新加载", color = ac, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.height(10.dp))
                        Text("也可以退出本页后重新进入", color = Color.White.copy(0.4f), fontSize = 10.sp)
                    }
                }
            }
        }
    }

    if (biliLoginOpen) {
        Dialog(
            onDismissRequest = { biliLoginOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            val dctx = LocalContext.current
            Column(
                Modifier.fillMaxSize().background(Color(0xFFF7F4EE)).statusBarsPadding().navigationBarsPadding()
            ) {
                Row(
                    Modifier.fillMaxWidth().background(Color(0xFF13161C)).padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("登录哔哩哔哩", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("登录成功后自动加密保存，下次解析 B 站视频无需再次登录",
                            color = Color.White.copy(0.65f), fontSize = 10.sp)
                    }
                    Box(
                        Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF2B3240))
                            .clickable {
                                val cm = CookieManager.getInstance()
                                val raw = listOf(
                                    "https://www.bilibili.com", "https://passport.bilibili.com",
                                    "https://api.bilibili.com"
                                ).mapNotNull { cm.getCookie(it) }.joinToString("; ")
                                val clean = BiliCookies.sanitize(raw)
                                if (!BiliCookies.isLoggedIn(clean)) {
                                    Toast.makeText(dctx, "尚未检测到完整登录态，请先在页面完成登录", Toast.LENGTH_SHORT).show()
                                } else {
                                    val ok = BiliAuth.save(dctx.applicationContext, clean)
                                    if (ok) {
                                        runCatching { cm.flush() }
                                        biliLoginOpen = false
                                        Toast.makeText(dctx, "哔哩哔哩登录已保存，下次自动复用", Toast.LENGTH_SHORT).show()
                                        web.post {
                                            web.evaluateJavascript(
                                                "window.__biliLoginDone && window.__biliLoginDone()", null
                                            )
                                        }
                                    } else {
                                        Toast.makeText(dctx, "登录态加密保存失败，请重试", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("已完成", color = Color(0xFFFF7A59), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF2B3240))
                            .clickable { biliLoginOpen = false }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("关闭", color = Color.White.copy(0.8f), fontSize = 12.sp)
                    }
                }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.databaseEnabled = true
                            settings.loadsImagesAutomatically = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            settings.javaScriptCanOpenWindowsAutomatically = true
                            settings.setSupportMultipleWindows(false)
                            runCatching {
                                CookieManager.getInstance().setAcceptCookie(true)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            }
                            webViewClient = object : WebViewClient() {
                                private var lastCheck = 0L
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    val now = System.currentTimeMillis()
                                    if (now - lastCheck < 800) return
                                    lastCheck = now
                                    // 登录成功跳转后立即收集一次；只保存 HttpOnly 会话 Cookie，不读取页面内容
                                    val cm = CookieManager.getInstance()
                                    val raw = listOf(
                                        "https://www.bilibili.com", "https://passport.bilibili.com",
                                        "https://api.bilibili.com"
                                    ).mapNotNull { cm.getCookie(it) }.joinToString("; ")
                                    val clean = BiliCookies.sanitize(raw)
                                    if (BiliCookies.isLoggedIn(clean) && BiliAuth.save(c, clean)) {
                                        runCatching { cm.flush() }
                                        main.post { biliLoginOpen = false }
                                        Toast.makeText(c, "哔哩哔哩登录成功，已加密保存", Toast.LENGTH_SHORT).show()
                                        web.post {
                                            web.evaluateJavascript(
                                                "window.__biliLoginDone && window.__biliLoginDone()", null
                                            )
                                        }
                                    }
                                }
                            }
                            loadUrl("https://passport.bilibili.com/login")
                        }
                    },
                    onRelease = { wv ->
                        runCatching {
                            wv.stopLoading()
                            wv.webViewClient = WebViewClient()
                            wv.loadUrl("about:blank")
                            wv.destroy()
                        }
                    }
                )
            }
        }
    }
}

private fun android.content.Context.findActivity(): Activity? {
    var c: android.content.Context? = this
    while (c != null) {
        if (c is Activity) return c
        c = (c as? android.content.ContextWrapper)?.baseContext
    }
    return null
}
