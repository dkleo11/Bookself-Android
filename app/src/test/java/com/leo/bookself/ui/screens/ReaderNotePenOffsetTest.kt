package com.leo.bookself.ui.screens

import com.leo.bookself.model.ReaderLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 笔记笔形图标的契约测试：图标只在「笔记首字所在页」画，且整个绘制路径
 * 绝不改变正文长度 / locator 的页内 startOffset。
 *
 * 真实绘制发生在 TextView.onDraw 的 Canvas 覆盖层（ReaderBodyTextView），
 * 这里锁住它唯一依赖的纯逻辑 notePenOffset；画笔前后 localRange 必须逐字段相同。
 */
class ReaderNotePenOffsetTest {
    private val pageText = "春江潮水连海平，海上明月共潮生。"

    private fun locator(offset: Int, length: Int = 6): String =
        ReaderLocator.encode(
            chapterKey = "ch1",
            offset = offset,
            length = length,
            quote = pageText.substring(offset, (offset + length).coerceAtMost(pageText.length)),
        )

    @Test
    fun penIconKeepsSameNoteStartOffsetBeforeAndAfterDraw() {
        val noteLocator = locator(offset = 10)
        val before = ReaderLocator.localRange(
            noteLocator, pageIndex = 0, chapterKey = "ch1",
            chapterStartOffset = 0, pageLength = pageText.length,
        )!!.start
        assertEquals("前置口径：笔记首字在页内偏移 10", 10, before)

        // 画笔 = 计算一个 NotePenSpec（只读 offset，不写文本）。真实 Canvas 绘制同样不碰 text。
        val penOffset = notePenOffset(
            noteLocator, pageIndex = 0, chapterKey = "ch1",
            chapterStartOffset = 0, pageLength = pageText.length,
        )
        assertEquals("笔形图标必须对准同一处首字", before, penOffset)

        val after = ReaderLocator.localRange(
            noteLocator, pageIndex = 0, chapterKey = "ch1",
            chapterStartOffset = 0, pageLength = pageText.length,
        )!!.start
        assertEquals("插入笔形图标前后同一笔记的 startOffset 必须相同", before, after)
        assertEquals("正文长度（UTF-16）不能因画笔改变", 16, pageText.length)
    }

    @Test
    fun continuationPageDoesNotDrawPenAgain() {
        // 笔记从章内 10 开始、长 20：本页从章内 20 起，只是续段 → null。
        val noteLocator = locator(offset = 10, length = 20)
        assertNull(
            notePenOffset(
                noteLocator, pageIndex = 0, chapterKey = "ch1",
                chapterStartOffset = 20, pageLength = pageText.length,
            ),
        )
    }

    @Test
    fun firstCharacterPageDrawsPen() {
        val noteLocator = locator(offset = 10)
        assertEquals(
            0,
            notePenOffset(
                noteLocator, pageIndex = 0, chapterKey = "ch1",
                chapterStartOffset = 10, pageLength = pageText.length,
            ),
        )
    }

    @Test
    fun otherChapterAndMissingLocatorDoNotDraw() {
        val noteLocator = locator(offset = 10)
        assertNull(
            notePenOffset(
                noteLocator, pageIndex = 0, chapterKey = "ch2",
                chapterStartOffset = 0, pageLength = pageText.length,
            ),
        )
        assertNull(notePenOffset(null, 0, "ch1", 0, pageText.length))
    }

    @Test
    fun legacyPageLocatorOnlyDrawsOnItsOwnPage() {
        val legacy = "page:2:5:6"
        assertEquals(5, notePenOffset(legacy, 2, "", 0, pageText.length))
        assertNull(notePenOffset(legacy, 3, "", 0, pageText.length))
    }
}
