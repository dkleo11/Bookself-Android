package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分页结果备忘：同一组参数重排时不得再量一遍整本书。
 *
 * 真机症状（资源占用高）：竖屏↔横屏旋转、开书时窗口先给错尺寸再给对尺寸，都会把整本书
 * 重新分页。备忘录让「参数完全相同的重排」直接复用上一次结果，同时必须对任何
 * 会改变行布局的输入（宽度、高度、字号、字距、行距、两端对齐、一节一页、字体实例、
 * 另一本书）严格失效——命中错了页码，比多排一次更糟。
 */
class PaginationMemoTest {

    private fun chapters(): List<ParsedChapter> = listOf(
        ParsedChapter("第一章", "正文一。", key = "ch/1"),
        ParsedChapter("第二章", "正文二。", key = "ch/2"),
    )

    private fun result(pages: Int = 2): BookPaginator.Result = BookPaginator.Result(
        pages = (0 until pages).map { index ->
            ReaderPage(
                chapterIndex = 0,
                chapterTitle = "第一章",
                pageInChapter = index,
                pagesInChapter = pages,
                text = "正文 $index",
            )
        },
        chapterStartPage = listOf(0),
        lineHeightPx = 42f,
    )

    private fun key(
        textSize: Float = 20f,
        letterSpacing: Float = 0f,
        lineMultiplier: Float = 2f,
        justify: Boolean = false,
        typeface: Any? = null,
    ): BookPaginator.LayoutKey = BookPaginator.LayoutKey(
        textSizePx = textSize,
        letterSpacingEm = letterSpacing,
        lineSpacingMultiplier = lineMultiplier,
        justify = justify,
        breakStrategy = 1,
        hyphenationFrequency = 0,
        typeface = typeface,
    )

    @Test
    fun unchangedParametersReuseTheSameResult() {
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        val first = result()
        memo.put(source, 1000, 1600, key(), null, first)

        val hit = memo.get(source, 1000, 1600, key(), null)
        assertSame("同书同尺寸同参数必须复用同一份结果", first, hit)
    }

    @Test
    fun widthOrHeightChangeMustRepaginate() {
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        memo.put(source, 1000, 1600, key(), null, result())

        assertNull("改宽度必须重排", memo.get(source, 900, 1600, key(), null))
        assertNull("改高度必须重排", memo.get(source, 1000, 1500, key(), null))
    }

    @Test
    fun everyLayoutInputInvalidatesTheCache() {
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        memo.put(source, 1000, 1600, key(), null, result())

        assertNull("字号变了", memo.get(source, 1000, 1600, key(textSize = 21f), null))
        assertNull("字距变了", memo.get(source, 1000, 1600, key(letterSpacing = 1f), null))
        assertNull("行距变了", memo.get(source, 1000, 1600, key(lineMultiplier = 2.2f), null))
        assertNull("两端对齐变了", memo.get(source, 1000, 1600, key(justify = true), null))
    }

    @Test
    fun differentTypefaceInstanceInvalidatesEvenWithSameMetrics() {
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        val songti = Any()
        memo.put(source, 1000, 1600, key(typeface = songti), null, result())

        assertEquals(1, memo.sizeForTest())
        assertNull("换成另一个字体实例（同字号）必须重排", memo.get(source, 1000, 1600, key(typeface = Any()), null))
        assertTrue("同一个字体实例仍然命中", memo.get(source, 1000, 1600, key(typeface = songti), null) != null)
    }

    @Test
    fun anotherBookNeverHitsTheCache() {
        val memo = BookPaginator.PaginationMemo()
        memo.put(chapters(), 1000, 1600, key(), null, result())
        assertNull("换书必须重排", memo.get(chapters(), 1000, 1600, key(), null))
    }

    @Test
    fun keepsOnlyTwoLayoutsAndEvictsTheOldest() {
        // 竖屏 → 横屏 → 竖屏：两份常驻，第三份挤掉最久没用的那份。
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        val portrait = result(2)
        val landscape = result(3)
        val large = result(4)
        memo.put(source, 1000, 1600, key(), null, portrait)
        memo.put(source, 1600, 1000, key(), null, landscape)
        // 转回竖屏：命中并提到最前。
        assertSame(portrait, memo.get(source, 1000, 1600, key(), null))
        memo.put(source, 1000, 1600, key(textSize = 24f), null, large)

        assertEquals(2, memo.sizeForTest())
        assertNull("横屏那份应被挤掉", memo.get(source, 1600, 1000, key(), null))
        assertSame(large, memo.get(source, 1000, 1600, key(textSize = 24f), null))
    }

    @Test
    fun clearReleasesEverything() {
        val memo = BookPaginator.PaginationMemo()
        val source = chapters()
        memo.put(source, 1000, 1600, key(), null, result())
        memo.clear()
        assertEquals(0, memo.sizeForTest())
        assertNull(memo.get(source, 1000, 1600, key(), null))
    }
}
