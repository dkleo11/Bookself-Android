package com.leo.bookself.services

import com.leo.bookself.model.BookFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 导入格式判定边界：显示名 / MIME / 文件头三者不一致时的优先级，以及落盘文件名补扩展名。
 */
class ImportBoundaryTest {

    private val pdfHead = "%PDF-1.7\n".toByteArray()
    private val zipHead = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)

    /** PDF 的 `%PDF` 头是唯一能一票否决的：名字写 .epub 但内容是 PDF 时按 PDF 走。 */
    @Test
    fun pdfMagicWinsOverMisleadingExtension() {
        assertEquals(
            BookFormat.pdf,
            resolveImportFormat("伪装.epub", "application/epub+zip", pdfHead)
        )
    }

    /** 只看到 ZIP 头不能当 EPUB（docx/mobi 也是 zip 家族），必须靠扩展名或 MIME。 */
    @Test
    fun zipHeadAloneIsNotEnoughForEpub() {
        assertNull(resolveImportFormat("book.zip", "application/zip", zipHead))
        assertNull(resolveImportFormat("data.bin", null, zipHead))
    }

    /** 有些 DocumentProvider 不返回 DISPLAY_NAME，只剩没有扩展名的 lastPathSegment。 */
    @Test
    fun mimeIsUsedWhenNameHasNoExtension() {
        assertEquals(
            BookFormat.epub,
            resolveImportFormat("12345", "application/epub+zip", null)
        )
        assertEquals(
            BookFormat.pdf,
            resolveImportFormat("未命名书", "application/pdf", null)
        )
    }

    /** 姓名里的扩展名（大小写、空白）也要认。 */
    @Test
    fun extensionIsCaseInsensitiveAndTrimmed() {
        assertEquals(BookFormat.epub, resolveImportFormat(" 书.EPUB ", null, null))
        assertEquals(BookFormat.pdf, resolveImportFormat("书.Pdf", null, null))
    }

    /** 完全不认识的来源（坏 MIME、无扩展名、非 PDF/ZIP 文件头）不能硬塞成 EPUB。 */
    @Test
    fun unknownSourceIsRejected() {
        assertNull(resolveImportFormat("笔记.txt", "text/plain", "hello".toByteArray()))
        assertNull(resolveImportFormat(null, null, null))
        assertNull(resolveImportFormat("book.zip", "application/zip", zipHead))
    }

    /** 名字没扩展名时落盘要补一个，详情页/阅读器按扩展名判断格式的地方才不会失手。 */
    @Test
    fun storedNameGainsResolvedExtension() {
        assertEquals("书.epub", storedNameForImport("书", BookFormat.epub))
        assertEquals("书.pdf", storedNameForImport("书", BookFormat.pdf))
        assertEquals("书.epub", storedNameForImport("书.epub", BookFormat.epub))
        assertEquals("书.PDF", storedNameForImport("书.PDF", BookFormat.pdf))
    }
}
