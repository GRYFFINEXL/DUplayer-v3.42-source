package com.duplayer.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首次启动免责声明：原样渲染用户提供的 HTML（assets/disclaimer.html）。
 * 点击页面里的「我已知晓并同意」后由 JS 桥回调 native，写入已同意标记并回到主页面；
 * 之后再次启动 App 不再显示。HTML 内容一行未改。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DisclaimerScreen(onAgree: () -> Unit) {
    val currentOnAgree = rememberUpdatedState(onAgree).value
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF08080C))) {
        AndroidView(
            factory = { c ->
                WebView(c).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    setBackgroundColor(Color.TRANSPARENT)
                    addJavascriptInterface(
                        DisclaimerBridge(Handler(Looper.getMainLooper())) { currentOnAgree() },
                        "DuPlayerBridge"
                    )
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            // 不改动原 HTML：注入一行桥接，让按钮点击与 window.close()
                            // 都能通知 native（HTML 自带 window.close 在 WebView 里无效）
                            view?.evaluateJavascript(
                                """
                                (function(){
                                  try {
                                    window.close = function(){ DuPlayerBridge.onAgree(); };
                                    var b = document.getElementById('agree');
                                    if (b) b.addEventListener('click',
                                      function(){ DuPlayerBridge.onAgree(); });
                                  } catch(e) {}
                                })();
                                """.trimIndent(), null
                            )
                        }
                    }
                    loadUrl("file:///android_asset/disclaimer.html")
                }
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

/** JS → native 桥；fired 防抖避免按钮 click 与 window.close 重复回调 */
private class DisclaimerBridge(
    private val handler: Handler,
    private val action: () -> Unit
) {
    private val fired = AtomicBoolean(false)

    @JavascriptInterface
    fun onAgree() {
        if (!fired.compareAndSet(false, true)) return
        handler.post { action() }
    }
}
