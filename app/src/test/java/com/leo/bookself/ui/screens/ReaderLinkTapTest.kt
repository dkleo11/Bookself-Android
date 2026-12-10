package com.leo.bookself.ui.screens

import com.leo.bookself.services.PageLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「页内链接带脚注正文时弹注释面板、不翻页」的判定（纯逻辑，JVM 可跑）。
 *
 * 真机症状：脚注上标点了没反应——既不弹注释，也不翻页（事件被当成点中间区吞掉）。
 * 链路必须是：DOWN/tap → linkAt 命中 span → 这条链接有没有 footnote 正文 →
 * 有：弹面板（preventDefault，绝不跳页）；没有：走普通内链跳页。
 * 这里锁的是最后那一步的判定：只要带注释正文，就不允许落到「跳页/翻页」分支。
 */
class ReaderLinkTapTest {

    @Test
    fun footnoteLinkOpensPopupInsteadOfTurningPage() {
        val action = readerLinkAction(footnote = "James Boswell, The Life of Samuel Johnson, p. 244.", targetPage = 42, anchorOffset = 7)
        assertTrue("带注释正文必须走弹窗", action is ReaderLinkAction.ShowFootnote)
        assertFalse("带注释正文时绝不能走跳页", action is ReaderLinkAction.Navigate)
        val popup = action as ReaderLinkAction.ShowFootnote
        assertEquals("James Boswell, The Life of Samuel Johnson, p. 244.", popup.note)
        // 目标在正文页序里时仍要能「跳到注释」，但不改变「先弹窗」的语义。
        assertEquals(42, popup.targetPage)
        assertEquals(7, popup.anchorOffset)
    }

    @Test
    fun plainInternalLinkNavigates() {
        val action = readerLinkAction(footnote = null, targetPage = 12, anchorOffset = null)
        assertTrue("普通内链必须跳页", action is ReaderLinkAction.Navigate)
        assertEquals(12, (action as ReaderLinkAction.Navigate).targetPage)
    }

    @Test
    fun crossDocumentEndnoteIsAPlainJumpNotAPopup() {
        // K-Pop 的尾注引用（bm01.xhtml#pre_fn1）是另一篇文档：解析层不给 footnote，
        // 点击就是普通内链直接跳页——既不弹面板，也不问「是否跳到注释」。
        val link = PageLink(start = 5, length = 1, targetPage = 90, footnote = null)
        assertTrue(readerLinkAction(link.footnote, link.targetPage, link.anchorOffsetInPage) is ReaderLinkAction.Navigate)
    }

    @Test
    fun blankFootnoteFallsBackToNavigation() {
        // 空注释正文等同没有：宁可跳页，也不弹一个空面板。
        assertTrue(readerLinkAction("  ", 3, null) is ReaderLinkAction.Navigate)
    }

    @Test
    fun pageLinkWithoutNoteTextNeverBuildsFootnotePopup() {
        // 分页层已经把 footnote 带到了页内链接上；这条是「渲染层不许丢」的回归断言。
        val plain = PageLink(start = 10, length = 1, targetPage = 30)
        val note = PageLink(start = 10, length = 1, targetPage = 30, footnote = "注释正文")
        assertTrue(readerLinkAction(plain.footnote, plain.targetPage, plain.anchorOffsetInPage) is ReaderLinkAction.Navigate)
        assertTrue(readerLinkAction(note.footnote, note.targetPage, note.anchorOffsetInPage) is ReaderLinkAction.ShowFootnote)
    }
}
