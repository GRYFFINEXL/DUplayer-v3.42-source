package com.duplayer.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * 媒体权限请求（v3.17）。
 *
 * 旧实现只在首次组合时 `launch()` 一次。首启时系统会先弹通知权限，媒体权限请求
 * 会被这个弹窗顶掉并不再重试 —— 用户看到的就是「首次安装必须重启才出文件」。
 *
 * 这里做两件事：
 * 1. 首次组合就请求；
 * 2. 每次回到前台（ON_RESUME）如果仍未授权就再请求一次（1.5s 节流，避免连点）。
 */
@Composable
fun MediaPermissionEffect(granted: Boolean, request: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val latestRequest by rememberUpdatedState(request)
    val latestGranted by rememberUpdatedState(granted)
    val lastAskAt = remember { longArrayOf(0L) }

    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !latestGranted) {
                val now = System.currentTimeMillis()
                if (now - lastAskAt[0] > 1_500L) {
                    lastAskAt[0] = now
                    latestRequest()
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (!latestGranted) {
            lastAskAt[0] = System.currentTimeMillis()
            latestRequest()
        }
    }
}
