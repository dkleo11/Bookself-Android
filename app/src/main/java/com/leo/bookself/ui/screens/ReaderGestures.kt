package com.leo.bookself.ui.screens

/**
 * 阅读页手势判定（纯逻辑，不依赖 Compose / Android，可直接 JVM 单测）。
 *
 * 这些判定必须在「页面内坐标」上做：`AnimatedContent` 换页转场时页面被横向平移，
 * `MotionEvent.x` 是 view 内坐标、会跟位移同步变化，于是连点右 1/6 会落到中间区
 * （变成开关工具栏），看起来像「快速连点漏翻页」；`rawX`（屏幕坐标）不受影响。
 */
internal enum class ReaderTapZone { Previous, Chrome, Next }

/** 页面内 x 坐标 → 左侧翻页 / 中间工具栏 / 右侧翻页。 */
internal fun tapZoneFor(xInPagePx: Float, pageWidthPx: Int): ReaderTapZone {
    val width = pageWidthPx.coerceAtLeast(1).toFloat()
    val sixth = width / 6f
    return when {
        xInPagePx < sixth -> ReaderTapZone.Previous
        xInPagePx > width - sixth -> ReaderTapZone.Next
        else -> ReaderTapZone.Chrome
    }
}

/** 一次手势的结论。Swipe 的 direction：+1 下一页，-1 上一页。 */
internal sealed class PageGesture {
    object Tap : PageGesture()
    data class Swipe(val direction: Int) : PageGesture()
    object None : PageGesture()
}

/**
 * 触摸起点（屏幕坐标）。必须放在 `AndroidView.update` 之外：update 每次重组都会重跑，
 * 手势中途被重置（downAt=0）会让这一下既不算点击也不算滑动，直接丢页。
 */
internal class PageTapTracker {
    var downRawX = 0f
    var downRawY = 0f
    var downAt = 0L
    /** 最近一次 MOVE 的屏幕坐标与时间：用来估手势速度（轻扫提交靠它）。 */
    var lastRawX = 0f
    var lastAtMs = 0L
    var velocityX = 0f
    /** 这一下已经变成横拖（跟手翻页），UP 时按 offset 结算，不再当点击。 */
    var dragging = false
    /** 这一下已经变成竖滑：吃掉事件，正文不滚、也不翻页。 */
    var verticalLocked = false
}

/** 轻点最长按住时长；更久的一律当长按（交给 TextView 做选区）。 */
internal const val TAP_MAX_HOLD_MS = 300L

/**
 * 由「位移 + 按住时长」判定手势。
 * 位移优先：横滑距离够大且压过竖直位移时算翻页滑动（左滑下一页 / 右滑上一页）。
 */
internal fun classifyPageGesture(
    dxPx: Float,
    dyPx: Float,
    holdMs: Long,
    touchSlopPx: Float,
    swipeThresholdPx: Float,
): PageGesture {
    val absDx = kotlin.math.abs(dxPx)
    val absDy = kotlin.math.abs(dyPx)
    if (absDx > swipeThresholdPx && absDx > absDy) {
        return PageGesture.Swipe(if (dxPx < 0f) 1 else -1)
    }
    if (holdMs < TAP_MAX_HOLD_MS && absDx < touchSlopPx && absDy < touchSlopPx) {
        return PageGesture.Tap
    }
    return PageGesture.None
}

// ---------------------------------------------------------------------------
// 进度条拖动（阅读页点出工具栏后可拖；隐藏时只读）
// ---------------------------------------------------------------------------

/** 进度条拖动方向判定：空点不动、横拖预览、竖滑取消（不跳页）。 */
internal enum class DragVerdict { Idle, Horizontal, Vertical }

internal fun classifyProgressDrag(dxPx: Float, dyPx: Float, slopPx: Float): DragVerdict {
    val absDx = kotlin.math.abs(dxPx)
    val absDy = kotlin.math.abs(dyPx)
    if (absDx <= slopPx && absDy <= slopPx) return DragVerdict.Idle
    return if (absDx > absDy) DragVerdict.Horizontal else DragVerdict.Vertical
}

/** 进度条上的 x 坐标 → 目标页（0 基），夹在书内，空点与越界都不跳。 */
internal fun progressPageForX(xPx: Float, widthPx: Int, pageCount: Int): Int {
    if (pageCount <= 0) return 0
    val width = widthPx.coerceAtLeast(1).toFloat()
    val fraction = (xPx / width).coerceIn(0f, 1f)
    return (fraction * pageCount).toInt().coerceIn(0, pageCount - 1)
}

/**
 * 拖动预览的章节标签：EPUB 有章节元数据时显示「第 N 章」，有真实标题就附上；
 * PDF / 无章节元数据返回 null，只保留页码（不把「第 N 页」伪装成章节）。
 * 与 iOS `ReaderPageLogic.scrubChapterHint` 同一口径。
 */
internal fun scrubChapterHint(
    chapterTitle: String,
    chapterIndex: Int,
    hasChapterMetadata: Boolean,
): String? {
    if (!hasChapterMetadata || chapterIndex < 0) return null
    val title = chapterTitle.trim()
    if (title.isEmpty()) return "第 ${chapterIndex + 1} 章"
    if (title.startsWith("第") && title.contains("章")) return title
    return "第 ${chapterIndex + 1} 章 · $title"
}

/** 拖动预览页脚：保留原页码，有章节标签时放在页码之前（iOS 同一口径）。 */
internal fun scrubPreviewLabel(pageNumber: Int, pageCount: Int, chapterHint: String?): String {
    val count = pageCount.coerceAtLeast(1)
    val page = pageNumber.coerceIn(1, count)
    val pages = "$page / $count"
    return if (chapterHint.isNullOrEmpty()) pages else "$chapterHint · $pages"
}

/** 松手提交：目标与当前页相同就不跳（避免空拖一次写一次进度）。 */
internal fun progressCommitTarget(previewPage: Int, currentPage: Int): Int? =
    previewPage.takeIf { it != currentPage }

/** 一次拖动只允许提交一次；取消/竖滑回到 [Idle]。 */
internal sealed class ProgressDragState {
    open fun takeCommit(): Int? = null

    fun cancel(): ProgressDragState = Idle

    data object Idle : ProgressDragState()

    data class Dragging(val fromPage: Int, val previewPage: Int) : ProgressDragState() {
        override fun takeCommit(): Int? = progressCommitTarget(previewPage, fromPage)
    }
}

// ---------------------------------------------------------------------------
// 可打断的横向翻页模型
// ---------------------------------------------------------------------------

/** 横拖跟手时 offset 的语义：0 = 当前页，+1 = 下一页就位，-1 = 上一页就位。 */
internal const val TURN_COMMIT_THRESHOLD = 0.30f

/** 快速轻扫的速度阈值（px/s）。超过即按方向提交，不必拖过 30% 页宽。 */
internal const val TURN_FLING_VELOCITY = 900f

internal enum class TurnSettle { Forward, Backward, SnapBack }

/**
 * 跟手位移 → 新 offset。
 *
 * [startOffset] 是这次拖动开始时**屏幕上真实可见**的 offset：上一段转场动画如果还在跑，
 * 新横拖从当前位置接管（不会跳回 0，也不会白屏），这是「可打断」的关键。
 */
internal fun turnOffsetAfterDrag(dxPx: Float, widthPx: Int, startOffset: Float): Float {
    val width = widthPx.coerceAtLeast(1).toFloat()
    return (startOffset - dxPx / width).coerceIn(-1f, 1f)
}

/**
 * 松手结论：先看位移阈值；没到阈值才看速度，而且速度只在「与当前落点同向」时才提交
 * —— 半途反拖回原点后松手（offset ≈ 0）不该因为最后一下甩动就把页翻回去。
 * 都没过阈值就平滑落回（SnapBack），不提交、不写进度。
 */
internal fun turnSettleFor(
    offset: Float,
    velocityX: Float,
    threshold: Float = TURN_COMMIT_THRESHOLD,
    fling: Float = TURN_FLING_VELOCITY,
): TurnSettle = when {
    offset >= threshold -> TurnSettle.Forward
    offset <= -threshold -> TurnSettle.Backward
    velocityX <= -fling && offset >= 0f -> TurnSettle.Forward
    velocityX >= fling && offset <= 0f -> TurnSettle.Backward
    else -> TurnSettle.SnapBack
}

/** 转场中连点：同向继续排队，反向取消排队（不会两页同时提交）。 */
internal fun queuedTurnsAfterTap(queued: Int, direction: Int): Int = when {
    direction > 0 -> if (queued >= 0) queued + 1 else 1
    direction < 0 -> if (queued <= 0) queued - 1 else -1
    else -> queued
}
