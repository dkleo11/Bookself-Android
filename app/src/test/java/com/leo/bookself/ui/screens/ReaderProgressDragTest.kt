package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 阅读页进度条拖动（只在工具栏显示时可拖）。
 *
 * 交互要求：空点不跳；水平拖过阈值才进入预览；松手只提交一次；
 * 取消或竖滑一律不跳；提交后能回到拖动前的位置（复用回跳钮）。
 */
class ReaderProgressDragTest {

    @Test fun emptyTapNeverJumps() {
        // 手指按下抬起、没有位移：既不算水平拖动，也不提交任何页。
        assertEquals(DragVerdict.Idle, classifyProgressDrag(dxPx = 0f, dyPx = 0f, slopPx = 24f))
        assertEquals(DragVerdict.Idle, classifyProgressDrag(dxPx = 6f, dyPx = 9f, slopPx = 24f))
    }

    @Test fun horizontalDragPastSlopEntersPreview() {
        assertEquals(DragVerdict.Horizontal, classifyProgressDrag(dxPx = 40f, dyPx = 4f, slopPx = 24f))
        assertEquals(DragVerdict.Horizontal, classifyProgressDrag(dxPx = -40f, dyPx = 6f, slopPx = 24f))
    }

    @Test fun verticalSwipeCancelsInsteadOfJumping() {
        // 竖滑是正文滚动/选区手势，不能顺带把页跳走。
        assertEquals(DragVerdict.Vertical, classifyProgressDrag(dxPx = 8f, dyPx = 40f, slopPx = 24f))
        assertEquals(DragVerdict.Vertical, classifyProgressDrag(dxPx = 30f, dyPx = 60f, slopPx = 24f))
    }

    @Test fun xPositionMapsToPageAndClamps() {
        assertEquals(0, progressPageForX(xPx = 0f, widthPx = 1000, pageCount = 120))
        assertEquals(0, progressPageForX(xPx = -50f, widthPx = 1000, pageCount = 120))
        assertEquals(60, progressPageForX(xPx = 500f, widthPx = 1000, pageCount = 120))
        assertEquals(119, progressPageForX(xPx = 1000f, widthPx = 1000, pageCount = 120))
        assertEquals(119, progressPageForX(xPx = 1200f, widthPx = 1000, pageCount = 120))
        assertEquals(0, progressPageForX(xPx = 50f, widthPx = 1000, pageCount = 0))
    }

    @Test fun draggedPageIsClampedIntoTheBook() {
        // 拖动到末页之外仍然是最后一页，不会越界。
        assertEquals(119, progressPageForX(xPx = 999f, widthPx = 1000, pageCount = 120))
    }

    @Test fun commitHappensOnlyOnceAndOnlyForARealChange() {
        assertEquals(42, progressCommitTarget(previewPage = 42, currentPage = 7))
        assertNull("拖回原页不该提交", progressCommitTarget(previewPage = 7, currentPage = 7))

        // 一次手势只允许提交一次：提交后把预览清掉，第二次调用没有目标。
        var dragState: ProgressDragState = ProgressDragState.Dragging(fromPage = 7, previewPage = 42)
        val first = dragState.takeCommit()
        assertEquals(42, first)
        dragState = ProgressDragState.Idle
        assertNull("同一手势不能提交第二次", dragState.takeCommit())
    }

    @Test fun cancelledDragNeverCommits() {
        val cancelled = ProgressDragState.Dragging(fromPage = 7, previewPage = 42).cancel()
        assertEquals(ProgressDragState.Idle, cancelled)
        assertNull(cancelled.takeCommit())
    }
}
