package com.leo.bookself.services

/**
 * E-Ink 的动画预算：所有时长都从这里取。
 *
 * [EInkMode.isBootEnabled] 为真（重启生效的启动快照）时，[duration] 返回 0：
 * Compose 的 tween/动画在 0ms 内直接落到终点，视觉上是直切、不做补间，
 * 避免墨水屏上的整屏重绘拖影。翻页本身的转场由 `instantTurn` 控制，不走这里。
 */
object EinkMotion {
    /** 当前进程是否启用 E-Ink 动效归零（启动快照，见 [EInkMode.initAtBoot]）。 */
    val enabled: Boolean get() = EInkMode.isBootEnabled

    /** E-Ink 开启 → 0ms（直切）；否则原样返回 baseMs。 */
    fun duration(baseMs: Int): Int = if (enabled) 0 else baseMs
}
