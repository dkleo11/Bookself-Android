package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快速翻页后的「小回跳」。
 *
 * 规则：10 秒滚动窗口内，用户自己连续翻过的页数**严格大于 10** 才出现按钮；
 * 按钮回到「这一批操作之前的正文锚点」（章节 key + 章内偏移），不回到某个页号，
 * 这样换字号重排后仍然落在同一段文字。程序化落页、单次目录/进度跳转不计入。
 */
class ReaderRewindTest {

    private fun anchor(page: Int, offset: Int = page * 100) = ReaderAnchor(
        pageIndex = page,
        chapterKey = "ch1.xhtml",
        chapterStartOffset = offset,
        locator = "ep:ch1.xhtml:$offset:0:片段",
    )

    @Test fun tenTurnsInWindowDoNotOfferRewind() {
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..10) {
            val before = anchor(page)
            page += 1
            tracker.onUserTurn(nowMs = i * 500L, before = before, afterPageIndex = page)
        }
        assertFalse("10 页还不该出现回跳钮", tracker.offered)
    }

    @Test fun eleventhPageInWindowOffersRewindToTheAnchorBeforeTheBatch() {
        val tracker = RewindTracker()
        var page = 0
        var firstBefore: ReaderAnchor? = null
        for (i in 1..11) {
            val before = anchor(page)
            if (firstBefore == null) firstBefore = before
            page += 1
            tracker.onUserTurn(nowMs = i * 500L, before = before, afterPageIndex = page)
        }
        assertTrue("11 页必须出现回跳钮", tracker.offered)
        assertEquals(RewindCause.FastTurns, tracker.cause)
        // 回到「这批操作之前」：第 1 次翻页前那一页的锚点，不是第 10 页、也不是当前页。
        assertEquals(firstBefore, tracker.offeredTarget)
        assertEquals(0, tracker.offeredTarget!!.pageIndex)
    }

    @Test fun slowReadingNeverAccumulates() {
        // 每 3 秒翻一页：任意 10 秒窗口内最多 4 页，永远不该出现。
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..30) {
            val before = anchor(page)
            page += 1
            tracker.onUserTurn(nowMs = i * 3_000L, before = before, afterPageIndex = page)
            assertFalse("慢读不该出现回跳钮（第 $i 页）", tracker.offered)
        }
    }

    @Test fun windowIsSlidingNotCumulative() {
        // 先密集翻 10 页（不触发），隔很久再翻 5 页：老页已滑出窗口，仍不触发。
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..10) {
            tracker.onUserTurn(nowMs = i * 100L, before = anchor(page), afterPageIndex = page + 1)
            page += 1
        }
        assertFalse(tracker.offered)
        for (i in 1..5) {
            tracker.onUserTurn(nowMs = 30_000L + i * 100L, before = anchor(page), afterPageIndex = page + 1)
            page += 1
        }
        assertFalse("老窗口的翻页已滑出 10 秒，不该凑数触发", tracker.offered)
        assertEquals(5, tracker.turnsInWindowPages)
    }

    @Test fun spreadTurnsCountPagesNotGestures() {
        // 双页模式一次手势走 2 页：6 次手势 = 12 页 > 10，应触发。
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..6) {
            tracker.onUserTurn(nowMs = i * 200L, before = anchor(page), afterPageIndex = page + 2)
            page += 2
        }
        assertTrue(tracker.offered)
        assertEquals(0, tracker.offeredTarget!!.pageIndex)
    }

    @Test fun programmaticLandingAndSingleJumpsAreNotTurns() {
        // 程序化落页/目录跳转根本不该调 onUserTurn；这里验证「不调 = 不触发」。
        val tracker = RewindTracker()
        for (i in 1..20) {
            tracker.onProgrammaticLanding(anchor(i * 10))
        }
        assertFalse(tracker.offered)
    }

    @Test fun takingTheRewindClearsTheBatchSoItCannotRetrigger() {
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..11) {
            tracker.onUserTurn(nowMs = i * 500L, before = anchor(page), afterPageIndex = page + 1)
            page += 1
        }
        val target = tracker.take()
        assertNotNull(target)
        // 回跳之后按钮消失，同一批操作不会反复触发。
        assertFalse(tracker.offered)
        assertNull(tracker.offeredTarget)
        assertEquals(0, tracker.turnsInWindowPages)
        // 回跳后继续读：不重新凑数。
        tracker.onUserTurn(nowMs = 20_000L, before = anchor(0), afterPageIndex = 1)
        assertFalse(tracker.offered)
    }

    @Test fun progressBarCommitOffersRewriteToThePreDragAnchor() {
        val tracker = RewindTracker()
        val before = anchor(3, 300)
        tracker.onJumpCommitted(nowMs = 1_000L, before = before)
        assertTrue("拖动进度条提交后要有回退入口", tracker.offered)
        assertEquals(RewindCause.ProgressJump, tracker.cause)
        assertEquals(before, tracker.offeredTarget)
        // 一次提交只给一次回退机会。
        tracker.take()
        assertFalse(tracker.offered)
    }

    @Test fun progressJumpOverridesAnEarlierBurst() {
        val tracker = RewindTracker()
        var page = 0
        for (i in 1..11) {
            tracker.onUserTurn(nowMs = i * 400L, before = anchor(page), afterPageIndex = page + 1)
            page += 1
        }
        val burstTarget = tracker.offeredTarget
        tracker.onJumpCommitted(nowMs = 5_000L, before = anchor(40, 4_000))
        assertEquals("最近一次主动跳转才是用户想撤销的那一次", anchor(40, 4_000), tracker.offeredTarget)
        assertTrue(burstTarget != tracker.offeredTarget)
    }
}
