package com.duplayer.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.duplayer.app.R
import kotlinx.coroutines.delay

/**
 * v3.6 开屏页：在 4 张纯 CSS 开屏页里随机挑一张展示，2 秒后无条件进入正常 App 页面。
 *
 * 行为约定（与用户要求一致）：
 * - 每次冷启动随机一张（`splash.html` / `splash_pulse.html` / `splash_grid.html` / `splash_beam.html`），
 *   同一台设备不会连续两次撞同一张；
 * - 总时长恒定 2 秒（从组合开始计），与 WebView 首帧快慢无关 —— 这是硬上限，不是「大约」；
 * - 无点击跳过、无交互，整屏吞掉触摸（透明层在 WebView 之上）；
 * - 首帧防灰底：WebView 初始 alpha=0，等 onPageCommitVisible 再置 1，
 *   期间只露出深色底（#03050B），不会闪出 WebView 未绘制时的灰/白帧；
 * - 页面加载失败（模板缺文件 / 极端 ROM）直接提前进 App，绝不停在空屏；
 * - 组件被移出组合时 WebView 随 Compose 一起销毁，不会在后台继续跑动画。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SplashScreen(
    onFinish: () -> Unit,
    durationMs: Long = 2000L,
    onPrepare: () -> Unit = {}
) {
    val finishNow by rememberUpdatedState(onFinish)
    val prepareNow by rememberUpdatedState(onPrepare)
    val splashCtx = androidx.compose.ui.platform.LocalContext.current
    // 每次启动随机挑一张开屏页（同一台机器上不会连续两次撞同一张）
    val asset = remember { pickSplashAsset(context = splashCtx) }
    // 计时从组合开始：开屏页只是「展示 2 秒的门面」，绝不能因为 WebView 首帧晚到而把用户
    // 卡在开屏里。总时长恒定 = durationMs（默认 2s），到点无条件切 App。
    LaunchedEffect(Unit) {
        val lead = PREPARE_LEAD_MS.coerceIn(0L, durationMs / 4)
        delay((durationMs - lead).coerceAtLeast(0L))
        prepareNow()
        delay(lead)
        finishNow()
    }
    var firstFrameVisible by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(UiColor(0xFF03050B))) {
        // WebView 首帧提交（onPageCommitVisible）之前，窗口里只有纯深色底，
        // 冷启动时观感像「启动空屏」。这里垫一个系统同一个应用图标做原生占位：
        // 系统启动画面（深底 + 图标）→ 我们的窗口（同底同图标）→ 开屏动画，视觉连续。
        // 只用图标，不加文字/进度条/动效；首帧可见后本 if 直接移除，无过渡动画。
        if (!firstFrameVisible) {
            Image(
                painter = painterResource(R.mipmap.ic_launcher),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(96.dp)
            )
        }
        AndroidView(
            factory = { c ->
                WebView(c).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(Color.parseColor("#03050B"))
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    settings.mediaPlaybackRequiresUserGesture = true
                    // 开屏页是纯本地资源：禁掉一切网络加载，避免弱网/无网时等待超时拖长开屏
                    settings.blockNetworkLoads = true
                    isVerticalScrollBarEnabled = false
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = WebView.OVER_SCROLL_NEVER
                    isLongClickable = false
                    setOnLongClickListener { true }
                    // 首帧防灰底：WebView 在第一次 commit 之前显示的是它自己的空白帧，
                    // 直接置 0 让下面的深色底透出来，等真的画出来了再显示。
                    alpha = 0f
                    webViewClient = object : WebViewClient() {
                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            super.onPageCommitVisible(view, url)
                            // 首帧已真正绘制：显示出来（计时早已在组合时启动，这里只管可见性）
                            view?.alpha = 1f
                            firstFrameVisible = true
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: android.webkit.WebResourceRequest?,
                            error: android.webkit.WebResourceError?
                        ) {
                            super.onReceivedError(view, request, error)
                            // 资源缺失时宁可早 1 秒进 App，也不要留一块空白屏
                            if (request?.isForMainFrame == true) finishNow()
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            // 原版 splash.html 自带一个「开屏结束」的占位主界面（.player-shell），
                            // 会在 load+2s 由页面脚本露出。这里运行时隐藏（不改 HTML 本身），
                            // 保证切到真 App 前始终是开屏画面；新版三个模板没有该节点，try 兜住即可。
                            view?.evaluateJavascript(
                                // 1) 隐藏原版 splash.html 的占位播放器界面；
                                // 2) 去掉大面积 filter:blur 与 mix-blend-mode —— WebView 硬件合成时，
                                //    这两类图层偶尔会在屏幕边缘漏出一块灰色矩形（只在原版页面上出现过）。
                                //    只精确处理这两个类，其余样式与动画完全不动。
                                "try{document.querySelectorAll('.player-shell')" +
                                    ".forEach(function(e){e.style.visibility='hidden'})}catch(e){};" +
                                    "try{var s=document.createElement('style');" +
                                    "s.textContent='.glow{filter:none !important}.scan{mix-blend-mode:normal !important}';" +
                                    "document.head.appendChild(s)}catch(e){}",
                                null
                            )
                        }
                    }
                    loadUrl("file:///android_asset/$asset")
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        // 无点击跳过：透明层吞掉所有触摸，避免误触 WebView 里的链接/长按选择
        Box(
            Modifier.fillMaxSize().clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { /* 开屏期间忽略一切点击 */ }
        )
    }
}

/** 首页提前组合的提前量：只影响首帧绘制是否与开屏重叠，不影响开屏总时长 */
private const val PREPARE_LEAD_MS = 320L

/** 4 张开屏页（全部纯 CSS、无外链）。新增模板时只改这里，代码无需其它改动。 */
private val SPLASH_ASSETS = arrayOf(
    "splash.html",        // 原版：霓虹环 + 播放入口
    "splash_pulse.html",  // 心电脉冲 + 逐字品牌
    "splash_grid.html",   // 3D 线框地平线 + 工业排版
    "splash_beam.html"    // 纵向光束 + 描边错位字
)

/**
 * 随机挑一张，且不与上一次重复（用独立的小 SP 文件记录，不污染设置）。
 * 任何异常都退回第一张，保证开屏一定有东西可显示。
 */
private fun pickSplashAsset(context: android.content.Context): String {
    if (SPLASH_ASSETS.size <= 1) return SPLASH_ASSETS.first()
    return try {
        val sp = context.getSharedPreferences("splash_rotation", android.content.Context.MODE_PRIVATE)
        val last = sp.getInt("last", -1)
        val pool = SPLASH_ASSETS.indices.filter { it != last }.ifEmpty { SPLASH_ASSETS.indices.toList() }
        val pick = pool[kotlin.random.Random.nextInt(pool.size)]
        sp.edit().putInt("last", pick).apply()
        SPLASH_ASSETS[pick]
    } catch (_: Throwable) {
        SPLASH_ASSETS[0]
    }
}
