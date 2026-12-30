package com.duplayer.app.ui

import android.graphics.Color
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/** 情人节表白信：直接渲染用户提供的 HTML，返回后回到正常播放器主页面 */
@Composable
fun ValentineScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF12040C))) {
        AndroidView(
            factory = {
                WebView(it).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    setBackgroundColor(Color.TRANSPARENT)
                    webViewClient = WebViewClient()
                    loadUrl("file:///android_asset/valentine.html")
                }
            },
            modifier = Modifier.fillMaxSize()
        )
        // 固定返回按钮：随时回到播放器主页
        Box(
            Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp)
                .size(40.dp)
                .background(androidx.compose.ui.graphics.Color.Black.copy(0.45f),
                    androidx.compose.foundation.shape.CircleShape)
                .clickable { onBack() },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.ArrowBack, I18n.l("返回"), tint = androidx.compose.ui.graphics.Color.White)
        }
    }
}
