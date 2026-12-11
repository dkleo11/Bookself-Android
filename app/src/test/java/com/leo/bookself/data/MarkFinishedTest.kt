package com.leo.bookself.data

import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「标记已读完」状态迁移与 100% 自动完成判定的纯逻辑契约。
 *
 * `LibraryRepository.markFinished` 的幂等性来自两步：先查 [finishedBookState]
 * 前的 `isFinished` 早退，再由该纯函数对已读完的书原样返回；这里直接钉住纯函数
 * 语义，防止后续重构把手动勾选 / 自动完成两条路径改出分叉。
 */
class MarkFinishedTest {

    private val stamp = 745_000_000.0

    private fun book(
        progress: Double,
        finished: Boolean = false,
        progressBeforeFinish: Double? = null,
        finishedUpdatedAt: Double? = null,
    ) = Book(
        title = "测试书",
        progress = progress,
        isFinished = finished,
        progressBeforeFinish = progressBeforeFinish,
        finishedUpdatedAt = finishedUpdatedAt,
    )

    @Test
    fun unfinishedBookBecomesFinished() {
        val before = book(progress = 0.86)
        val after = finishedBookState(before, stamp)

        assertTrue(after.isFinished)
        assertEquals(1.0, after.progress, 0.0)
        assertEquals("旧进度要留给「标记为未读」恢复", 0.86, after.progressBeforeFinish!!, 0.0)
        assertEquals(stamp, after.finishedUpdatedAt!!, 0.0)
        // 完成后 UI 显示「已读完」，不再显示百分比。
        assertEquals("已读完", after.progressText)
        assertEquals("86%", before.progressText)
    }

    @Test
    fun hundredPercentUnfinishedShowsNumberUntilMarkedFinished() {
        // 未标记时 100% 仍显示数字；自动完成（或手动标记）后只显示「已读完」。
        val atEnd = book(progress = 1.0)
        assertEquals("100%", atEnd.progressText)
        assertEquals("已读完", finishedBookState(atEnd, stamp).progressText)
    }

    @Test
    fun markingFinishedTwiceIsIdempotent() {
        val first = finishedBookState(book(progress = 0.9), stamp)
        val second = finishedBookState(first, stamp + 123.0)

        // 已读完原样返回同一对象：不覆盖 progressBeforeFinish，也不刷新完成时间。
        assertSame(first, second)
        assertEquals(first.progressBeforeFinish, second.progressBeforeFinish)
        assertEquals(first.finishedUpdatedAt, second.finishedUpdatedAt)
        assertTrue(second.isFinished)
        assertEquals(1.0, second.progress, 0.0)
        assertEquals("已读完", second.progressText)
    }

    @Test
    fun alreadyFinishedBookKeepsItsOriginalFields() {
        val finished = book(
            progress = 1.0,
            finished = true,
            progressBeforeFinish = 0.72,
            finishedUpdatedAt = 42.0,
        )
        val again = finishedBookState(finished, 999.0)

        assertSame(finished, again)
        assertEquals(0.72, again.progressBeforeFinish!!, 0.0)
        assertEquals(42.0, again.finishedUpdatedAt!!, 0.0)
        assertEquals("已读完", again.progressText)
    }

    @Test
    fun autoFinishOnlyAtOneHundredPercentWhileUnfinished() {
        // 读到最后一页：进度 100% 且未读完 → 自动完成。
        assertTrue(shouldAutoFinish(1.0, isFinished = false))
        // 99.9% 仍差一页，不自动完成；已读完再翻到 100% 也不重复触发。
        assertFalse(shouldAutoFinish(0.999, isFinished = false))
        assertFalse(shouldAutoFinish(1.0, isFinished = true))
        // 非有限进度（异常数据）不触发。
        assertFalse(shouldAutoFinish(Double.NaN, isFinished = false))
    }
}
