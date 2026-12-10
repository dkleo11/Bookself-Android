package com.leo.bookself.services

import com.leo.bookself.model.BookFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B：未下载的服务器 PDF 显示「PDF」占位（pdf + 无封面名）。
 * C：打开/下载 PDF 后写回 coverName；提取失败保持占位且不自动重试。
 */
class PDFCoverPlaceholderTest {
    // MARK: - B 占位判定

    @Test
    fun pdfWithoutCoverShowsPlaceholder() {
        assertTrue(CoverStore.showsPDFPlaceholder(BookFormat.pdf, coverName = null))
        // 空白封面名等同于没有封面。
        assertTrue(CoverStore.showsPDFPlaceholder(BookFormat.pdf, coverName = "   "))
    }

    @Test
    fun pdfWithRealCoverDoesNotShowPlaceholder() {
        assertFalse(CoverStore.showsPDFPlaceholder(BookFormat.pdf, coverName = "abc.jpg"))
    }

    @Test
    fun epubWithoutCoverNeverShowsPDFPlaceholder() {
        assertFalse(CoverStore.showsPDFPlaceholder(BookFormat.epub, coverName = null))
    }

    // MARK: - C 打开自动下载

    @Test
    fun openAutoDownloadsOnlyForUnfailedServerPdf() {
        assertTrue(
            CoverStore.shouldAutoDownloadOnOpen(
                format = BookFormat.pdf,
                cached = false,
                configured = true,
                previouslyFailed = false,
            )
        )
        // 失败过一次后不再自动重试，只能点按钮手动重试。
        assertFalse(
            CoverStore.shouldAutoDownloadOnOpen(
                format = BookFormat.pdf,
                cached = false,
                configured = true,
                previouslyFailed = true,
            )
        )
        // 已下载 / EPUB / 服务器未配置都不触发自动下载。
        assertFalse(
            CoverStore.shouldAutoDownloadOnOpen(BookFormat.pdf, cached = true, configured = true, previouslyFailed = false)
        )
        assertFalse(
            CoverStore.shouldAutoDownloadOnOpen(BookFormat.epub, cached = false, configured = true, previouslyFailed = false)
        )
        assertFalse(
            CoverStore.shouldAutoDownloadOnOpen(BookFormat.pdf, cached = false, configured = false, previouslyFailed = false)
        )
    }

    // MARK: - C 下载后封面写回

    @Test
    fun downloadedCoverNameIsWrittenBack() {
        assertEquals("book-id.jpg", CoverStore.coverNameAfterDownload("book-id.jpg", current = null))
        // 封面没变时不重复写，避免多余 save。
        assertNull(CoverStore.coverNameAfterDownload("book-id.jpg", current = "book-id.jpg"))
    }

    @Test
    fun failedCoverExtractionKeepsPlaceholderAndDoesNotRetry() {
        // 提取失败 → 不写 coverName，界面继续显示 PDF 占位。
        assertNull(CoverStore.coverNameAfterDownload(extracted = null, current = null))
        assertNull(CoverStore.coverNameAfterDownload(extracted = "  ", current = null))
        // 同一次运行里失败过的书不会再自动下载。
        assertFalse(
            CoverStore.shouldAutoDownloadOnOpen(BookFormat.pdf, cached = false, configured = true, previouslyFailed = true)
        )
    }
}
