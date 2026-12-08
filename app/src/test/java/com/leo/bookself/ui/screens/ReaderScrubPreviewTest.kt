package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 进度条拖动预览的章节提示（纯逻辑，与 iOS ReaderPageLogic 同口径）：
 * EPUB 有章节元数据时显示「第 N 章」（有真实标题附标题），PDF / 无元数据只保留页码。
 */
class ReaderScrubPreviewTest {

    @Test
    fun epubChapterWithRealTitle_showsOrdinalAndTitle() {
        assertEquals(
            "第 3 章 · 春江花月夜",
            scrubChapterHint("春江花月夜", chapterIndex = 2, hasChapterMetadata = true),
        )
    }

    @Test
    fun chapterTitleAlreadyAHeading_isNotPrefixed() {
        assertEquals(
            "第三章 春江花月夜",
            scrubChapterHint("第三章 春江花月夜", chapterIndex = 2, hasChapterMetadata = true),
        )
    }

    @Test
    fun blankTitle_stillShowsOrdinal() {
        assertEquals(
            "第 1 章",
            scrubChapterHint("   ", chapterIndex = 0, hasChapterMetadata = true),
        )
    }

    @Test
    fun pdfWithoutChapterMetadata_hasNoHint() {
        assertNull(scrubChapterHint("第 5 页", chapterIndex = 4, hasChapterMetadata = false))
    }

    @Test
    fun previewLabel_withoutHint_keepsExistingPageNumber() {
        assertEquals(
            "12 / 40",
            scrubPreviewLabel(pageNumber = 12, pageCount = 40, chapterHint = null),
        )
    }

    @Test
    fun previewLabel_withHint_keepsPageNumberAfterIt() {
        assertEquals(
            "第 3 章 · 春江花月夜 · 12 / 40",
            scrubPreviewLabel(
                pageNumber = 12,
                pageCount = 40,
                chapterHint = "第 3 章 · 春江花月夜",
            ),
        )
    }
}
