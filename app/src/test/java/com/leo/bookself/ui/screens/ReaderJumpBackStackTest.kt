package com.leo.bookself.ui.screens

import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.services.ParsedChapter
import com.leo.bookself.services.ReaderPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跳转返回栈：来路按「章节 key + 章内偏移」的 locator 存，页号只做兜底。
 *
 * 关键回归是「跳转 → 改字号重排 → 返回」：旧页号属于旧排版，按新排版解释会落到别的正文，
 * 并把该页当作 UserJump 写进阅读进度（P2-1）。
 */
class ReaderJumpBackStackTest {

    /** 章节文本：1000 个字符，第 i 个字符是 'a' + (i % 26)，偏移与片段可校验。 */
    private fun chapterText(length: Int = 1000): String =
        (0 until length).map { ('a' + it % 26) }.joinToString("")

    private fun chapter(key: String = "ch/0", text: String = chapterText()) =
        ParsedChapter(title = "第一章", text = text, key = key)

    private fun page(
        start: Int,
        length: Int,
        chapterIndex: Int = 0,
        pageInChapter: Int = 0,
        key: String = "ch/0",
        text: String = chapterText().substring(start, start + length),
    ) = ReaderPage(
        chapterIndex = chapterIndex,
        chapterTitle = "第一章",
        pageInChapter = pageInChapter,
        pagesInChapter = 1,
        text = text,
        chapterKey = key,
        chapterStartOffset = start,
    )

    /** 小字号：3 页；大字号：6 页。同一段文字在两套排版里页号不同。 */
    private fun smallLayout(): List<ReaderPage> = listOf(
        page(start = 0, length = 400, pageInChapter = 0),
        page(start = 400, length = 400, pageInChapter = 1),
        page(start = 800, length = 200, pageInChapter = 2),
    )

    private fun largeLayout(): List<ReaderPage> = listOf(
        page(start = 0, length = 200, pageInChapter = 0),
        page(start = 200, length = 200, pageInChapter = 1),
        page(start = 400, length = 200, pageInChapter = 2),
        page(start = 600, length = 200, pageInChapter = 3),
        page(start = 800, length = 200, pageInChapter = 4),
    )

    @Test
    fun markCarriesPageStartLocator() {
        val pages = smallLayout()
        val mark = jumpBackMarkFor(1, pages[1], pageStartLocator(pages[1]))
        assertEquals(1, mark.pageIndex)
        val target = ReaderLocator.parse(mark.locator)
        assertTrue(target is ReaderLocator.Target.Chapter)
        target as ReaderLocator.Target.Chapter
        assertEquals("ch/0", target.key)
        assertEquals(400, target.offset)
    }

    @Test
    fun markWithoutChapterKeyFallsBackToPageNumber() {
        val noKeyPage = page(start = 0, length = 100, key = "")
        val mark = jumpBackMarkFor(3, noKeyPage, pageStartLocator(noKeyPage))
        assertEquals(3, mark.pageIndex)
        assertNull(mark.locator)
    }

    @Test
    fun pushDedupesSamePositionByLocator() {
        val pages = smallLayout()
        var stack = emptyList<JumpBackMark>()
        stack = pushJumpBackMark(stack, jumpBackMarkFor(1, pages[1], pageStartLocator(pages[1])))
        // 重排后同一段文字换了页号，但 locator 相同：不该叠第二条。
        val reordered = jumpBackMarkFor(2, pages[1], pageStartLocator(pages[1]))
        stack = pushJumpBackMark(stack, reordered)
        assertEquals(1, stack.size)
        assertEquals(1, stack.first().pageIndex)
    }

    @Test
    fun pushKeepsDistinctOrigins() {
        val pages = smallLayout()
        var stack = emptyList<JumpBackMark>()
        stack = pushJumpBackMark(stack, jumpBackMarkFor(0, pages[0], pageStartLocator(pages[0])))
        stack = pushJumpBackMark(stack, jumpBackMarkFor(1, pages[1], pageStartLocator(pages[1])))
        assertEquals(2, stack.size)
        assertEquals(listOf(0, 1), stack.map { it.pageIndex })
    }

    @Test
    fun resolveOnSameLayoutReturnsRecordedPage() {
        val pages = smallLayout()
        val mark = jumpBackMarkFor(1, pages[1], pageStartLocator(pages[1]))
        val resolved = resolveJumpBackPage(mark, listOf(chapter()), pageAnchorsOf(pages), pages.size)
        assertEquals(1, resolved)
    }

    @Test
    fun resolveAfterFontChangeFollowsTextNotStalePageNumber() {
        // 在小字号第 1 页（章内 400）跳到别处，改成大字号后同一段文字在第 2 页。
        val small = smallLayout()
        val mark = jumpBackMarkFor(1, small[1], pageStartLocator(small[1]))
        val large = largeLayout()
        val resolved = resolveJumpBackPage(mark, listOf(chapter()), pageAnchorsOf(large), large.size)
        assertEquals(2, resolved)
    }

    @Test
    fun resolveFallsBackToClampedPageNumberWhenLocatorUnusable() {
        val large = largeLayout()
        val mark = JumpBackMark(pageIndex = 3, locator = "ep:ch/missing:0:0:zzz")
        val resolved = resolveJumpBackPage(mark, listOf(chapter()), pageAnchorsOf(large), large.size)
        assertEquals(3, resolved)
    }

    @Test
    fun resolveClampsStalePageNumberInsideNewBounds() {
        val large = largeLayout()
        val mark = JumpBackMark(pageIndex = 99, locator = null)
        val resolved = resolveJumpBackPage(mark, listOf(chapter()), pageAnchorsOf(large), large.size)
        assertEquals(large.size - 1, resolved)
    }

    @Test
    fun resolveReturnsNullWhenThereAreNoPages() {
        val mark = JumpBackMark(pageIndex = 0, locator = null)
        assertNull(resolveJumpBackPage(mark, emptyList(), emptyList(), 0))
    }

    @Test
    fun remapKeepsLocatorAndRepointsPageNumbers() {
        val small = smallLayout()
        val large = largeLayout()
        val stack = listOf(
            // 有 locator：按章节偏移重解析。
            jumpBackMarkFor(1, small[1], pageStartLocator(small[1])),
            // 无 locator（示例文本）：按旧页的章节/页内起点重映射到新排版。
            JumpBackMark(pageIndex = 2, locator = null),
        )
        val remapped = remapJumpBackStack(stack, small, large, listOf(chapter()))
        assertEquals(2, remapped.size)
        // 章内 400 → 大排版第 2 页；locator 原样保留，返回时还能再按最新排版解析。
        assertEquals(2, remapped[0].pageIndex)
        assertEquals(stack[0].locator, remapped[0].locator)
        // 旧第 2 页（章内 800）→ 大排版第 4 页（800..1000）。
        assertEquals(4, remapped[1].pageIndex)
    }

    @Test
    fun remapClearsStackWhenNewLayoutHasNoPages() {
        val small = smallLayout()
        val stack = listOf(jumpBackMarkFor(1, small[1], pageStartLocator(small[1])))
        assertTrue(remapJumpBackStack(stack, small, emptyList(), listOf(chapter())).isEmpty())
    }
}
