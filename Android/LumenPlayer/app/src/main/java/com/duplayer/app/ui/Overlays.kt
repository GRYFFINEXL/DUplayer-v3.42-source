package com.duplayer.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.duplayer.app.data.MediaItem

/**
 * 全局浮层路由（v3.8 新增）。
 *
 * 为什么要单例而不是给每个屏幕加参数：三套界面（经典 / NEO / 虚幻流体）的
 * HomeScreen / PlayerScreen 签名都不一样，为了加「历史记录」「完整属性」两个入口
 * 去改 6 个函数的签名，风险远大于收益。这里用一个不可变的 StateFlow 做「请求」，
 * MainActivity 统一在根布局里渲染浮层 —— 页面侧只要一行 `MediaInfoLauncher.show(item)`。
 */
object MediaInfoLauncher {
    private val _item = MutableStateFlow<MediaItem?>(null)
    val item: StateFlow<MediaItem?> get() = _item

    fun show(target: MediaItem) { _item.value = target }
    fun dismiss() { _item.value = null }
}

object HistoryLauncher {
    private val _open = MutableStateFlow(false)

    /** Compose 里直接 collectAsState() */
    val openState: StateFlow<Boolean> get() = _open
    val open: Boolean get() = _open.value

    fun show() { _open.value = true }
    fun dismiss() { _open.value = false }
}

object AboutLauncher {
    private val _open = MutableStateFlow(false)
    val openState: StateFlow<Boolean> get() = _open
    fun show() { _open.value = true }
    fun dismiss() { _open.value = false }
}
