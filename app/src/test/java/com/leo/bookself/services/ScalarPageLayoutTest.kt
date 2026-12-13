package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-8 回归：`page` 是本地排版的产物，不能单独把「换字号」判成进度冲突。
 *
 * 同一处正文在两台字号不同的设备上页号必然不同（250/500 对 333/667）。记录带 `ep:` locator
 * 时位置权威是 locator + progress：若还拿 `page` 参与标量裁决，两端各翻一页就会弹
 * 「两端都更新了阅读进度，请选择保留哪一份」，选中方还会把另一套排版的 page 写进对方记录
 * （对方 `restoreReadingPage` 又因为页码与进度不自洽而忽略它）。
 *
 * 反向约束：locator 缺失或只有旧 `page:` 形式（PDF、存量记录）时页码是唯一位置信息，
 * 必须继续参与比较；真正不同的位置也必须仍然判为冲突。
 */
class ScalarPageLayoutTest {

    private fun rec(
        progress: Double,
        page: Int?,
        locator: String?,
        updatedAt: String = "2026-12-13T00:00:00Z",
    ): BookRecord = BookRecord(
        bookKey = "k",
        relativePath = "/书.epub",
        title = "书",
        progress = progress,
        page = page,
        locator = locator,
        updatedAt = updatedAt,
    )

    /** 同一处正文（章节 + 章内偏移一致），只是排版不同导致页号不同。 */
    private val samePositionSmallFont = rec(0.5, 250, "ep:ch1:1200:0:hello")
    private val samePositionLargeFont = rec(0.5, 333, "ep:ch1:1200:0:hello")

    @Test
    fun sameTextPositionDifferentLayoutIsNotAScalarDifference() {
        assertFalse(BookRecordSyncPlanner.scalarDiffers(samePositionSmallFont, samePositionLargeFont))
        assertFalse("对称性", BookRecordSyncPlanner.scalarDiffers(samePositionLargeFont, samePositionSmallFont))
    }

    @Test
    fun layoutOnlyDifferenceDoesNotRaiseAConflictDialog() = runBlocking {
        val base = rec(0.42, 200, "ep:ch1:900:0:hello", "2026-12-13T00:00:00Z")
        val local = rec(0.5, 250, "ep:ch1:1200:0:hello", "2026-12-13T01:00:00Z")
        // 另一台设备读到同一处正文，但它的排版把这一页编成 333。
        val remote = rec(0.5, 333, "ep:ch1:1200:0:hello", "2026-12-13T00:30:00Z")

        val plan = BookRecordSyncPlanner.plan(local, remote, base)

        assertFalse("同一处正文不该弹冲突框", plan is SyncPlan.Conflict)
        assertTrue("应正常收敛（推送）", plan is SyncPlan.Push)
    }

    @Test
    fun differentTextPositionStillConflicts() = runBlocking {
        val base = rec(0.42, 200, "ep:ch1:900:0:hello", "2026-12-13T00:00:00Z")
        val local = rec(0.5, 250, "ep:ch1:1200:0:hello", "2026-12-13T01:00:00Z")
        val remote = rec(0.6, 333, "ep:ch1:1800:0:hello", "2026-12-13T00:30:00Z")

        val plan = BookRecordSyncPlanner.plan(local, remote, base)

        assertTrue("真不同的位置仍必须让用户裁决", plan is SyncPlan.Conflict)
    }

    @Test
    fun legacyPageLocatorsStillComparePage() {
        // 存量记录 / PDF：没有跨排版 locator，页码就是位置，不能忽略。
        val a = rec(0.5, 250, "page:250")
        val b = rec(0.5, 333, "page:333")
        assertTrue(BookRecordSyncPlanner.scalarDiffers(a, b))
        assertTrue(BookRecordSyncPlanner.scalarDiffers(a, rec(0.5, 250, null)))
    }

    @Test
    fun oneSideWithoutLocatorKeepsPageInPlay() {
        // 一端是旧客户端写出的 page-only 记录：不知道对方排版，页码仍需参与比较。
        assertTrue(BookRecordSyncPlanner.scalarDiffers(rec(0.5, 250, null), samePositionLargeFont))
        assertTrue(BookRecordSyncPlanner.scalarDiffers(samePositionSmallFont, rec(0.5, 333, null)))
    }

    @Test
    fun progressDifferenceIsStillDetectedAcrossLayouts() {
        // 页码不同但正文位置一致时，进度差异本身仍要被看见。
        assertTrue(
            BookRecordSyncPlanner.scalarDiffers(
                rec(0.5, 250, "ep:ch1:1200:0:hello"),
                rec(0.55, 333, "ep:ch1:1200:0:hello"),
            ),
        )
    }
}
