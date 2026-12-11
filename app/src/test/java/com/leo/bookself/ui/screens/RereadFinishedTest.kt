package com.leo.bookself.ui.screens

import com.leo.bookself.data.finishedBookState
import com.leo.bookself.data.openedBookState
import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「已读完的书重新阅读」契约：
 *
 * 1. 标记已读完 → 重开书，落页优先 [Book.progressBeforeFinish]（不是末页）；
 * 2. 重开后一旦翻页写进度（< 100%），自动取消已读完、清掉完成前快照，
 *    书库 / 详情按新百分比显示；
 * 3. 只是打开 / 程序化落页 / 仍在 100% 时不取消。
 *
 * 纯函数与阅读器接线共用同一套实现（[openedBookState]、[readingStartForOpen]），
 * 这里直接钉住 JVM 可回归的行为，不需要模拟器。
 */
class RereadFinishedTest {

    private val stamp = 745_000_000.0

    private fun book(
        progress: Double,
        finished: Boolean = false,
        progressBeforeFinish: Double? = null,
        finishedUpdatedAt: Double? = null,
    ) = Book(
        title = "重读书",
        progress = progress,
        isFinished = finished,
        progressBeforeFinish = progressBeforeFinish,
        finishedUpdatedAt = finishedUpdatedAt,
    )

    @Test
    fun markingFinishedThenTurningPageClearsFinishedAndWritesProgress() {
        // 读到 42% 手动标记已读完：进度置 100%，旧进度留在 progressBeforeFinish。
        val finished = finishedBookState(book(progress = 0.42), stamp)
        assertTrue(finished.isFinished)
        assertEquals(1.0, finished.progress, 0.0)
        assertEquals(0.42, finished.progressBeforeFinish!!, 0.0)

        // 重开后翻到 50%：自动取消已读完，写进新进度，刷新状态时间。
        val turned = openedBookState(finished, progress = 0.50, stamp = stamp + 30.0)

        assertTrue(turned.clearedFinished)
        assertFalse(turned.book.isFinished)
        assertNull("完成前快照已用于接续阅读，必须清掉", turned.book.progressBeforeFinish)
        assertEquals(0.50, turned.book.progress, 0.0)
        assertEquals(stamp + 30.0, turned.book.finishedUpdatedAt!!, 0.0)
        // 书库 / 详情立即显示新百分比，不再是「已读完」。
        assertEquals("50%", turned.book.progressText)
    }

    @Test
    fun reopeningWithoutPageTurnKeepsFinished() {
        val finished = finishedBookState(book(progress = 0.42), stamp)

        // 只是打开书（progress = null）：不算重新阅读，已读完状态不动。
        val opened = openedBookState(finished, progress = null, stamp = stamp + 10.0)

        assertFalse(opened.clearedFinished)
        assertTrue(opened.book.isFinished)
        assertEquals(1.0, opened.book.progress, 0.0)
        assertEquals(0.42, opened.book.progressBeforeFinish!!, 0.0)
        assertEquals("已读完", opened.book.progressText)
    }

    @Test
    fun writingOneHundredPercentKeepsFinished() {
        val finished = finishedBookState(book(progress = 0.42), stamp)

        val stillFinished = openedBookState(finished, progress = 1.0, stamp = stamp + 10.0)

        assertFalse(stillFinished.clearedFinished)
        assertTrue(stillFinished.book.isFinished)
        assertEquals(1.0, stillFinished.book.progress, 0.0)
        assertEquals(0.42, stillFinished.book.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun programmaticProgressWriteDoesNotClearFinished() {
        val finished = finishedBookState(book(progress = 0.42), stamp)

        // 恢复位置 / 重排等程序化落页即使传了进度，也不能把已读完取消掉。
        val restored = openedBookState(
            finished,
            progress = 0.30,
            stamp = stamp + 10.0,
            resumeIfFinished = false,
        )

        assertFalse(restored.clearedFinished)
        assertTrue(restored.book.isFinished)
        assertEquals(0.30, restored.book.progress, 0.0)
        assertEquals(0.42, restored.book.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun reopeningFinishedBookLandsAtProgressBeforeFinish() {
        val finished = finishedBookState(book(progress = 0.42), stamp)

        // 记录本身是「读完」的末页（page=100 / progress=1.0 / locator 指向末尾），
        // 重开时必须优先用完成前快照落页。
        val start = readingStartForOpen(
            isFinished = finished.isFinished,
            progressBeforeFinish = finished.progressBeforeFinish,
            recordPage = 100,
            recordProgress = 1.0,
            recordLocator = "ep:ch1:1200:0:片段",
        )

        assertEquals(0.42, start.progress, 0.0)
        assertNull("末页页码会压过旧进度，必须弃用", start.page)
        assertNull("末页 locator 会压过旧进度，必须弃用", start.locator)
        // 100 页的书按 42% 落页 = 下标 41（第 42 页）。
        assertEquals(41, resolveReadingPage(locatorPage = null, start.page, start.progress, 100))
    }

    @Test
    fun unfinishedBookKeepsRecordStart() {
        val start = readingStartForOpen(
            isFinished = false,
            progressBeforeFinish = 0.20,
            recordPage = 70,
            recordProgress = 0.65,
            recordLocator = "ep:ch3:10:0:片段",
        )

        assertEquals(70, start.page)
        assertEquals(0.65, start.progress, 0.0)
        assertEquals("ep:ch3:10:0:片段", start.locator)
    }

    @Test
    fun finishedBookWithoutSnapshotFallsBackToRecordStart() {
        // 旧数据没有 progressBeforeFinish：只能退回记录本身，不崩也不跳到第 1 页。
        val start = readingStartForOpen(
            isFinished = true,
            progressBeforeFinish = null,
            recordPage = 100,
            recordProgress = 1.0,
            recordLocator = "ep:ch9:0:0:尾声",
        )

        assertEquals(100, start.page)
        assertEquals(1.0, start.progress, 0.0)
        assertEquals("ep:ch9:0:0:尾声", start.locator)
    }
}
