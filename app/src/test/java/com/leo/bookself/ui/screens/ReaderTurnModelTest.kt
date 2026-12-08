package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 可打断的横向翻页模型（纯 JVM）。
 *
 * 需求：横向分页只能左右翻；竖直拖动不翻页也不滚正文；转场中再横拖要「接管当前
 * 可见位置」，支持同向连续翻、半途反拖回来；未过阈值/取消时平滑落定；
 * 每次手势只提交一次。
 */
class ReaderTurnModelTest {

    @Test fun dragFollowsFingerAndClampsToNeighbourPages() {
        // 页宽 1080，向左拖 540px = 半页 → offset 0.5（下一页露一半）。
        assertEquals(0.5f, turnOffsetAfterDrag(dxPx = -540f, widthPx = 1080, startOffset = 0f), 0.001f)
        // 向右拖 270px → -0.25（上一页露出四分之一）。
        assertEquals(-0.25f, turnOffsetAfterDrag(dxPx = 270f, widthPx = 1080, startOffset = 0f), 0.001f)
        // 拖过头也不越过相邻页，避免一拖跨多页（跨页只能靠连续手势）。
        assertEquals(1f, turnOffsetAfterDrag(dxPx = -4000f, widthPx = 1080, startOffset = 0f), 0.001f)
        assertEquals(-1f, turnOffsetAfterDrag(dxPx = 4000f, widthPx = 1080, startOffset = 0f), 0.001f)
    }

    @Test fun newDragTakesOverTheVisibleOffsetInsteadOfRestarting() {
        // 转场动画停在 0.62 时新横拖接管：起点是 0.62，不是 0 —— 否则画面会跳回整页。
        assertEquals(0.82f, turnOffsetAfterDrag(dxPx = -216f, widthPx = 1080, startOffset = 0.62f), 0.001f)
        // 半途反拖：从 0.62 往右拖 300px → 0.342，仍是「下一页方向」，但已经往回走了。
        assertEquals(0.342f, turnOffsetAfterDrag(dxPx = 300f, widthPx = 1080, startOffset = 0.62f), 0.001f)
        // 继续反拖到负值 → 上一页开始入场。
        assertEquals(-0.195f, turnOffsetAfterDrag(dxPx = 880f, widthPx = 1080, startOffset = 0.62f), 0.001f)
    }

    @Test fun releaseUnderThresholdSnapsBackWithoutCommitting() {
        assertEquals(TurnSettle.SnapBack, turnSettleFor(offset = 0.2f, velocityX = 0f))
        assertEquals(TurnSettle.SnapBack, turnSettleFor(offset = -0.2f, velocityX = 0f))
        // 取消（位移没动）同样落定，不提交。
        assertEquals(TurnSettle.SnapBack, turnSettleFor(offset = 0f, velocityX = 0f))
    }

    @Test fun releasePastThresholdCommitsInThatDirection() {
        assertEquals(TurnSettle.Forward, turnSettleFor(offset = 0.45f, velocityX = 0f))
        assertEquals(TurnSettle.Backward, turnSettleFor(offset = -0.45f, velocityX = 0f))
        // 刚好等于阈值算过线（>=）。
        assertEquals(TurnSettle.Forward, turnSettleFor(offset = 0.30f, velocityX = 0f))
    }

    @Test fun flingCommitsWithoutReachingTheThreshold() {
        // 快速轻扫（卡片滑动）只移动 12% 页宽，但速度够快：仍要翻页，否则「轻扫」失效。
        assertEquals(TurnSettle.Forward, turnSettleFor(offset = 0.12f, velocityX = -1600f))
        assertEquals(TurnSettle.Backward, turnSettleFor(offset = -0.12f, velocityX = 1600f))
    }

    @Test fun reverseFlingOnlyCancelsWhenThePositionIsBack() {
        // 半途反拖回原点（offset≈0）后松手：不能因为最后一下甩动就把页翻回去 → SnapBack。
        assertEquals(TurnSettle.SnapBack, turnSettleFor(offset = 0.046f, velocityX = 2000f))
        // 反拖过原点（offset 已经到上一页方向）+ 向右甩 → 按反向提交（回到上一页）。
        assertEquals(TurnSettle.Backward, turnSettleFor(offset = -0.05f, velocityX = 1600f))
        // 还停在下一页方向（0.5）时向右甩：位置仍是下一页，按位置提交 Forward，不会「甩一下就翻回去」。
        assertEquals(TurnSettle.Forward, turnSettleFor(offset = 0.5f, velocityX = 1500f))
        assertEquals(TurnSettle.Backward, turnSettleFor(offset = -0.5f, velocityX = -1500f))
    }

    @Test fun verticalDragIsNeverATurn() {
        // 竖直位移压过水平位移：既不是横拖（不跟手翻页），也不会被判成点击。
        assertEquals(DragVerdict.Vertical, classifyProgressDrag(dxPx = 12f, dyPx = 80f, slopPx = 24f))
        assertEquals(DragVerdict.Vertical, classifyProgressDrag(dxPx = -40f, dyPx = 120f, slopPx = 24f))
        assertFalse(DragVerdict.Vertical == DragVerdict.Horizontal)
    }

    @Test fun tappingDuringTransitionQueuesSameDirection() {
        // 转场中同向连点：排队继续翻，不会互相取消。
        assertEquals(1, queuedTurnsAfterTap(queued = 0, direction = 1))
        assertEquals(2, queuedTurnsAfterTap(queued = 1, direction = 1))
        assertEquals(3, queuedTurnsAfterTap(queued = 2, direction = 1))
        // 反向点一下：清掉正向排队，改成反向一页（不会正反同时提交）。
        assertEquals(-1, queuedTurnsAfterTap(queued = 3, direction = -1))
        assertEquals(1, queuedTurnsAfterTap(queued = -2, direction = 1))
        // 无方向（0）保持原状。
        assertEquals(2, queuedTurnsAfterTap(queued = 2, direction = 0))
    }

    @Test fun queuedTurnsConvertToPageIndexWithoutOvershoot() {
        // 排队页数在页尾夹住（连续五连点不会越过最后一页）。
        assertEquals(5, clampPageIndex(0 + 5, 6))
        assertEquals(5, clampPageIndex(8, 6))
        assertTrue(turnTarget(currentIndex = 4, pageCount = 6, direction = 1, spread = false) == 5)
    }
}
