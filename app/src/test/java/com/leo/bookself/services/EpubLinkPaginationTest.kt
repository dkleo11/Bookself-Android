package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P2-28 锚点跳转的页号解析：章内字符偏移必须落到正确的全书页与页内偏移。
 * 用纯函数测试（不依赖 Android StaticLayout，JVM 可直接跑）。
 */
class EpubLinkPaginationTest {

    private val ranges = listOf(0 to 100, 100 to 250, 250 to 400)

    @Test
    fun offsetBeforeFirstRangeLandsOnChapterStart() {
        val result = pageForChapterOffset(ranges, chapterStartPage = 5, offset = 0)
        assertEquals(5 to 0, result)
    }

    @Test
    fun offsetInsidePageKeepsInPageOffset() {
        val result = pageForChapterOffset(ranges, chapterStartPage = 5, offset = 150)
        assertEquals(6 to 50, result)
    }

    @Test
    fun offsetAtLastCharacterStaysOnLastPage() {
        val result = pageForChapterOffset(ranges, chapterStartPage = 5, offset = 399)
        assertEquals(7 to 149, result)
    }

    @Test
    fun offsetAfterChapterEndFallsToLastPage() {
        // anchor 落在章末之后时与 iOS 一样归到最后一页，不会越界到下一章。
        val result = pageForChapterOffset(ranges, chapterStartPage = 5, offset = 500)
        assertEquals(7 to 250, result)
    }

    @Test
    fun emptyChapterHasNoPageTarget() {
        assertNull(pageForChapterOffset(emptyList(), chapterStartPage = 5, offset = 0))
    }
}
