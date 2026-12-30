package com.duplayer.app.ui

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * v3.21：相册浏览 / 在线解析两个全屏功能页的统一入口状态。
 *
 * 四套设置页不需要各自新增回调参数，直接调 show() 即可；
 * 返回键与浮层渲染统一由 MainActivity 处理，和已有的
 * HistoryLauncher / AboutLauncher 保持同一套约定。
 */
object PhotoLauncher {
    private val _open = MutableStateFlow(false)
    val openState: StateFlow<Boolean> = _open
    fun show() { _open.value = true }
    fun dismiss() { _open.value = false }
}

object OnlineLauncher {
    private val _open = MutableStateFlow(false)
    val openState: StateFlow<Boolean> = _open
    fun show() { _open.value = true }
    fun dismiss() { _open.value = false }
}
