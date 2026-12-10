package com.leo.bookself.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView

/**
 * 键盘收尾的统一入口。
 *
 * 电子墨水设备（如 Onyx Neo3）上，输入法面板隐藏后窗口 inset 有时不会立刻回收；
 * 如果还保留焦点，下一次测量仍按「键盘可见」排版，看起来就是键盘收起后仍留下半屏空白。
 * 所以所有确定的输入终点（键盘 Search/Done、点搜索结果、提交设置项）都显式：
 *  1. 清焦点（force = true，连编辑器自身的焦点一起清）；
 *  2. 主动 hide IME（不依赖系统动画/焦点卸载）；
 *  3. 让根 View 重新请求 insets，下一次布局回到全屏。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun rememberImeDismiss(): () -> Unit {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    return {
        focusManager.clearFocus(force = true)
        keyboard?.hide()
        view.clearFocus()
        view.requestApplyInsets()
    }
}

/**
 * 把窗口软键盘模式钉成 `adjustResize`。
 *
 * `AndroidManifest.xml` 不在本轮改动范围，而部分墨水屏 ROM 默认走 `adjustPan`：
 * 键盘收起后窗口滚动偏移/inset 残留，正文仍被推掉半屏。这里在输入型页面进入时
 * 显式设置一次 resize（不还原：全局一致，避免页面切换时又回到 pan）。
 */
@Composable
internal fun EnsureImeResize() {
    val context = LocalContext.current
    val activity = remember(context) { context.findHostActivity() }
    DisposableEffect(activity) {
        activity?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        onDispose { }
    }
}

/** 当前 IME 是否可见（用于只在真正输入时给底部留位）。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun isImeVisibleNow(): Boolean = WindowInsets.isImeVisible

private fun Context.findHostActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
