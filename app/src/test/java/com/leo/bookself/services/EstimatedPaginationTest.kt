package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分页失败时的保守估算切页：页面内不再允许上下滚动，估算出的每一页都必须装得下。
 *
 * 真机症状：分页器给不出可用页时旧实现退化成「一整章一页」，关掉页内滚动后章末直接丢字。
 * 估算按「页高 → 最大行数」「版心宽 → 每行字数」切页，行数永不超过页容量。
 */
class EstimatedPaginationTest {

    @Test
    fun longChapterNeverExceedsPageLineCapacity() {
        val lineHeightPx = 40f
        val heightPx = 880          // 22 行
        val charWidthPx = 23f
        val widthPx = 460           // 20 字 / 行
        val text = buildString { repeat(600) { append("桃花源记的正文内容。") } } // 5400 单元

        val estimate = estimatePageRanges(text, widthPx, heightPx, lineHeightPx, charWidthPx)
        assertEquals(22, estimate.linesPerPage)
        assertEquals(20, estimate.charactersPerLine)
        assertTrue("超长章节必须切成多页，不能退化成一整章一页", estimate.ranges.size > 1)

        var covered = 0
        for ((start, end) in estimate.ranges) {
            assertEquals("估算切页必须首尾相接，不能漏字", covered, start)
            assertTrue("空页不是合法分页", end > start)
            val pageText = text.substring(start, end)
            assertTrue(
                "每一页的行数都不能超过页容量（页内不允许滚动）",
                estimatedLineCount(pageText, estimate.charactersPerLine) <= estimate.linesPerPage,
            )
            covered = end
        }
        assertEquals("所有字符都要被某一页覆盖", text.length, covered)
    }

    @Test
    fun newlinesConsumeCapacityAndStillSplitWithinBounds() {
        val text = buildString { repeat(50) { append("甲\n乙\n丙\n") } }
        val estimate = estimatePageRanges(text, widthPx = 2000, heightPx = 120, lineHeightPx = 40f, characterWidthPx = 20f)
        assertEquals(3, estimate.linesPerPage)
        assertTrue(estimate.ranges.size > 1)
        for ((start, end) in estimate.ranges) {
            val pageText = text.substring(start, end)
            assertTrue(
                "含换行的估算页也不能超过页容量",
                estimatedLineCount(pageText, estimate.charactersPerLine) <= estimate.linesPerPage,
            )
        }
    }

    @Test
    fun degenerateHeightStillProducesAtLeastOneLinePerPage() {
        val estimate = estimatePageRanges("正文", widthPx = 10, heightPx = 1, lineHeightPx = 40f, characterWidthPx = 20f)
        assertEquals(1, estimate.linesPerPage)
        assertEquals(1, estimate.charactersPerLine)
        assertEquals(2, estimate.ranges.size)
        assertEquals(0 to 1, estimate.ranges[0])
        assertEquals(1 to 2, estimate.ranges[1])
    }
}
