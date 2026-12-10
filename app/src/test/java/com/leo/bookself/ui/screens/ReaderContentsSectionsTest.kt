package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目录面板「章节 / 高亮 / 笔记 / 书签」四段切换的契约测试（纯逻辑，JVM 可跑）。
 *
 * 真机重点：顶部四个并列按钮默认选中「章节」；任何一段（包括 0 条的段）都可点，
 * 某一段为空不能把整个面板或其它分段一起吞掉；真正换段时列表必须回到顶部。
 */
class ReaderContentsSectionsTest {

    private val allSections = listOf(
        ContentsSection.Chapters,
        ContentsSection.Highlights,
        ContentsSection.Notes,
        ContentsSection.Bookmarks,
    )

    @Test
    fun defaultSectionIsChapters() {
        assertEquals("打开目录默认必须选中「章节」", ContentsSection.Chapters, ContentsSectionState().selected)
        assertEquals("章节", ContentsSection.Chapters.label)
    }

    @Test
    fun allFourSectionsCanBeSelectedInTurn() {
        var state = ContentsSectionState()
        // 依次点四个按钮（最后回到章节），每次都必须切换并请求列表回顶。
        val clicks = listOf(
            ContentsSection.Highlights,
            ContentsSection.Notes,
            ContentsSection.Bookmarks,
            ContentsSection.Chapters,
        )
        var expectedSwitches = 0
        for (section in clicks) {
            val next = state.switchTo(section)
            assertEquals("点「${section.label}」后该段必须选中", section, next.selected)
            expectedSwitches += 1
            assertEquals("每次真正换段都要请求列表回到顶部", expectedSwitches, next.switchCount)
            state = next
        }
    }

    @Test
    fun tabsAlwaysContainAllFourSections() {
        val tabs = contentsSectionTabs(chapterCount = 12, highlightCount = 3, noteCount = 1, bookmarkCount = 2)
        assertEquals("顶部必须四段并列且顺序固定", allSections, tabs.map { it.section })
        assertEquals(listOf("章节 12", "高亮 3", "笔记 1", "书签 2"), tabs.map { it.label })
    }

    @Test
    fun zeroCountSectionKeepsAllTabsAndStaysSelectable() {
        // 高亮为空、书签为空：其它段不受影响，四段仍然都在。
        val tabs = contentsSectionTabs(chapterCount = 8, highlightCount = 0, noteCount = 2, bookmarkCount = 0)
        assertEquals(allSections, tabs.map { it.section })
        val highlights = tabs.first { it.section == ContentsSection.Highlights }
        val bookmarks = tabs.first { it.section == ContentsSection.Bookmarks }
        assertEquals(0, highlights.count)
        assertEquals(0, bookmarks.count)
        assertEquals("高亮 0", highlights.label)
        assertEquals("书签 0", bookmarks.label)
        assertTrue("0 条的高亮仍然可点", highlights.selectable)
        assertTrue("0 条的书签仍然可点", bookmarks.selectable)
    }

    @Test
    fun emptyCategoryDoesNotBlockSwitchingToOtherCategories() {
        // 先停在空的高亮段，再切到有内容的笔记段：切换必须照常生效。
        var state = ContentsSectionState().switchTo(ContentsSection.Highlights)
        assertEquals(ContentsSection.Highlights, state.selected)
        state = state.switchTo(ContentsSection.Notes)
        assertEquals("「高亮」为空不能拖住其它分段的切换", ContentsSection.Notes, state.selected)
        assertEquals(2, state.switchCount)

        state = state.switchTo(ContentsSection.Bookmarks)
        assertEquals("笔记之外的分段同样可切", ContentsSection.Bookmarks, state.selected)
        assertEquals(3, state.switchCount)
    }

    @Test
    fun reselectingCurrentSectionDoesNotResetScroll() {
        val state = ContentsSectionState(selected = ContentsSection.Highlights, switchCount = 2)
        val same = state.switchTo(ContentsSection.Highlights)
        assertEquals("重复点当前段是 no-op，不能把列表拽回顶部", state, same)
        assertNotEquals(ContentsSection.Chapters, same.selected)
    }

    @Test
    fun unknownChapterCountOnlyShowsSectionName() {
        // 目录还在解析：不用「章节 0」冒充，按钮写「章节」且始终可点。
        val tabs = contentsSectionTabs(chapterCount = null, highlightCount = 0, noteCount = 0, bookmarkCount = 0)
        assertEquals("章节", tabs.first().label)
        assertTrue(tabs.first().selectable)
    }

    @Test
    fun eachSectionHasItsOwnEmptyText() {
        assertEquals("该 PDF 无章节", ContentsSection.Chapters.emptyText)
        assertEquals("暂无高亮", ContentsSection.Highlights.emptyText)
        assertEquals("暂无笔记", ContentsSection.Notes.emptyText)
        assertEquals("暂无书签", ContentsSection.Bookmarks.emptyText)
    }
}
