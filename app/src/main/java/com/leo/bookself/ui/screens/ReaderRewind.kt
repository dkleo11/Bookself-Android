package com.leo.bookself.ui.screens

/**
 * 快速翻页后的「小回跳」状态机（纯逻辑，可直接 JVM 单测）。
 *
 * 规则：
 *  - 10 秒**滚动窗口**内，用户自己翻过的页数累计**严格大于 10** 才出现回跳钮；
 *  - 目标锚点是「这一批操作之前」那一页的正文位置（章节 key + 章内偏移 + 定位串），
 *    不是某个页号——换字号重排后仍然回到同一段文字；
 *  - 程序化落页（恢复、重排、退出）不经过这里，单次目录/搜索/链接跳转也不计入；
 *  - 用掉一次就清空，同一批操作不会反复触发；
 *  - 进度条拖动提交也复用同一个按钮（[RewindCause.ProgressJump]）。
 */
internal data class ReaderAnchor(
    val pageIndex: Int,
    val chapterKey: String,
    val chapterStartOffset: Int,
    val locator: String?,
)

internal enum class RewindCause { FastTurns, ProgressJump }

/** 落页来源：只有 UserTurn 计入「快速翻页」窗口并写进度，其它都是程序化落页。 */
internal enum class PageChangeOrigin {
    /** 用户点击 / 轻扫翻页：计入快速翻页窗口，并写阅读记录。 */
    UserTurn,

    /** 用户主动跳转（目录 / 内链 / 搜索 / 进度条 / 页码 / 回跳）：写记录，但不计入翻页窗口。 */
    UserJump,

    /** 程序化落页（启动恢复 / 旋转重排 / 排版完成补落）：绝不写记录。 */
    Programmatic,
}

internal const val REWIND_WINDOW_MS = 10_000L
internal const val REWIND_PAGE_THRESHOLD = 10

internal class RewindTracker(
    private val windowMs: Long = REWIND_WINDOW_MS,
    private val pageThreshold: Int = REWIND_PAGE_THRESHOLD,
) {
    private data class Turn(val atMs: Long, val before: ReaderAnchor, val pages: Int)

    private val turns = ArrayList<Turn>()
    private var pending: ReaderAnchor? = null
    private var pendingCause: RewindCause? = null

    val offered: Boolean get() = pending != null
    val cause: RewindCause? get() = pendingCause
    val offeredTarget: ReaderAnchor? get() = pending
    /** 当前窗口内累计翻过的页数（调试与验收读数）。 */
    val turnsInWindowPages: Int get() = turns.sumOf { it.pages }

    fun onUserTurn(nowMs: Long, before: ReaderAnchor, afterPageIndex: Int) {
        prune(nowMs)
        val pages = kotlin.math.abs(afterPageIndex - before.pageIndex)
        if (pages <= 0) return
        turns.add(Turn(nowMs, before, pages))
        // 触发后冻结目标：用户想回到的是「这一批之前」，不是不断后移的窗口起点。
        if (pending == null && turnsInWindowPages > pageThreshold) {
            pending = turns.first().before
            pendingCause = RewindCause.FastTurns
        }
    }

    /** 程序化落页（打开时恢复、重排后补页码、退出保存）：只清空窗口，不产生按钮。 */
    fun onProgrammaticLanding(@Suppress("UNUSED_PARAMETER") anchor: ReaderAnchor) {
        turns.clear()
    }

    /** 进度条拖动提交：目标 = 拖动前那一页的锚点，单次有效。 */
    fun onJumpCommitted(nowMs: Long, before: ReaderAnchor) {
        prune(nowMs)
        pending = before
        pendingCause = RewindCause.ProgressJump
        turns.clear()
    }

    /** 取走目标并清空：回跳只发生一次，同一批操作不会再次触发。 */
    fun take(): ReaderAnchor? {
        val target = pending
        pending = null
        pendingCause = null
        turns.clear()
        return target
    }

    fun clear() {
        pending = null
        pendingCause = null
        turns.clear()
    }

    private fun prune(nowMs: Long) {
        turns.removeAll { nowMs - it.atMs > windowMs }
    }
}
