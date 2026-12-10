package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `Book.progressText` 的显示契约（首页「继续阅读」卡、书库/搜索/详情的进度都读它）。
 *
 * 四态：已读完 / 未读 / <1% / N%。
 *
 * 与 iOS `Book.progressText` 的对照：
 * - 已读完、未读、N% 的边界与 iOS 一致（`progress <= 0` → 未读；`.rounded()` 四舍五入）。
 * - 唯一有意的差异：`0 < progress < 0.5%` 时 iOS 显示 `0%`，Android 显示 `<1%`。
 *   继续阅读卡只会出现 `progress > 0 && !isFinished` 的书，`0%` 在该卡上会和「未读」
 *   混淆，所以 Android 选择说实话；iOS 侧对齐后才能改成同一文案
 *   （见 docs/AGENT-ANDROID-CARD-P2-REPORT.md）。
 */
class BookProgressTextTest {

    private fun text(progress: Double, finished: Boolean = false) =
        Book(title = "测试书", progress = progress, isFinished = finished).progressText

    @Test
    fun zeroProgressIsUnread() {
        assertEquals("未读", text(0.0))
    }

    @Test
    fun tinyPositiveProgressIsLessThanOnePercent() {
        // 0.004 → 0.4%：四舍五入为 0，但书确实读过了，不能显示成 0%。
        assertEquals("<1%", text(0.004))
        // 任何小于半个百分点的正进度都落在这个档。
        assertEquals("<1%", text(1e-9))
        assertEquals("<1%", text(0.001))
    }

    @Test
    fun halfPercentRoundsUpToOneLikeIos() {
        // 0.005 → 0.5%：Swift 的 `.rounded()` 对正数 .5 向上进位，得到 1%。
        assertEquals("1%", text(0.005))
        assertEquals("1%", text(0.0149))
    }

    @Test
    fun halfPercentIntermediateValuesUseHalfUpRounding() {
        // 0.045 → 4.5%，iOS `.rounded()` = 5%；kotlin.math.round 的 ties-to-even
        // 会给出 4%，所以实现用 floor(x + 0.5)。
        assertEquals("5%", text(0.045))
        assertEquals("13%", text(0.125))
    }

    @Test
    fun midProgressRendersPercent() {
        assertEquals("50%", text(0.5))
        assertEquals("38%", text(0.38))
    }

    @Test
    fun almostDoneStillRendersFullPercentWhenRounded() {
        // 0.999 → 99.9% → 100%。未标记已读完时文案仍是数字，不冒充「已读完」。
        assertEquals("100%", text(0.999))
    }

    @Test
    fun finishedFlagWinsOverNumericProgress() {
        assertEquals("已读完", text(1.0, finished = true))
        assertEquals("100%", text(1.0, finished = false))
        // 已读完状态优先，不受 progress 取值影响。
        assertEquals("已读完", text(0.0, finished = true))
        assertEquals("已读完", text(Double.NaN, finished = true))
    }

    @Test
    fun nonFiniteAndOutOfRangeProgressAreClamped() {
        assertEquals("未读", text(Double.NaN))
        assertEquals("未读", text(Double.POSITIVE_INFINITY))
        assertEquals("未读", text(Double.NEGATIVE_INFINITY))
        assertEquals("未读", text(-0.2))
        assertEquals("100%", text(1.5))
    }
}
