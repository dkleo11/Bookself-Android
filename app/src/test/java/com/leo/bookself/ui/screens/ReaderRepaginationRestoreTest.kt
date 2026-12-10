package com.leo.bookself.ui.screens

import com.leo.bookself.services.ReaderPage
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 重排（改字号 / 旋转）后的落页：按旧页的「章节 key + 章内起点」找新排版里包含该字符的页；
 * 找不到再退回「同章同页码」，最后夹进新页范围。
 *
 * 页面内已经不允许上下滚动，所以这里不再有「页内滚动偏移」的换算；位置只由页首决定。
 */
class ReaderRepaginationRestoreTest {

    private fun page(
        start: Int,
        text: String,
        pageInChapter: Int = 0,
        chapterIndex: Int = 0,
    ) = ReaderPage(
        chapterIndex = chapterIndex,
        chapterTitle = "第${chapterIndex + 1}章",
        pageInChapter = pageInChapter,
        pagesInChapter = 1,
        text = text,
        chapterKey = "ch/$chapterIndex",
        chapterStartOffset = start,
    )

    @Test
    fun samePageKeepsItsIndex() {
        val page = page(start = 0, text = "x".repeat(100))
        assertEquals(0, restoreAfterRepagination(page, listOf(page), fallbackIndex = 0))
    }

    @Test
    fun fontChangeReselectsPageByChapterOffset() {
        val old = page(start = 40, text = "x".repeat(30), pageInChapter = 1)
        val newPages = listOf(
            page(start = 0, text = "x".repeat(30), pageInChapter = 0),
            page(start = 30, text = "x".repeat(30), pageInChapter = 1),
            page(start = 60, text = "x".repeat(40), pageInChapter = 2),
        )
        // 旧页页首 40 落在新排版第 2 页（章内 30..60）。
        assertEquals(1, restoreAfterRepagination(old, newPages, fallbackIndex = 0))
    }

    @Test
    fun fallsBackToSameChapterAndPageWhenKeyIsMissing() {
        val old = page(start = 0, text = "x".repeat(10), chapterIndex = 0)
        val other = page(start = 0, text = "y".repeat(10), pageInChapter = 0, chapterIndex = 1)
        val newPages = listOf(page(start = 0, text = "z".repeat(10), chapterIndex = 2), other)
        // 章节 key 对不上时退回同章同页码（chapterIndex 0 不存在 → fallback）。
        assertEquals(1, restoreAfterRepagination(old, newPages, fallbackIndex = 1))
    }

    @Test
    fun stalePageIndexFallsBackInsideNewPageList() {
        val old = page(start = 0, text = "short", chapterIndex = 7)
        val newPages = listOf(page(start = 0, text = "other", chapterIndex = 0))
        assertEquals(0, restoreAfterRepagination(old, newPages, fallbackIndex = 99))
    }
}
