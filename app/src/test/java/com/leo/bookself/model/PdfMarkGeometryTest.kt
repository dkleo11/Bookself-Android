package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PDF 阅读器的纯几何契约：文本层坐标归一化、选词/扩选、命中删除、进度换算。
 * 这些函数不依赖 Android，坐标口径一旦错了划线就会整体偏移，必须有单测兜底。
 */
class PdfMarkGeometryTest {

    private fun char(
        text: String,
        x: Double,
        y: Double = 0.2,
        w: Double = 0.04,
        h: Double = 0.03,
        line: Int = 0,
    ) = PdfChar(text = text, rect = PDFRect(x, y, w, h), line = line)

    @Test
    fun normalizesHorizontalTextByPageWidthHeight() {
        val rect = normalizePdfCharRect(
            xDirAdj = 100f,
            yDirAdj = 200f,
            widthDirAdj = 40f,
            heightDir = 30f,
            pageWidth = 400f,
            pageHeight = 800f,
            dirDegrees = 0f,
        )!!
        assertEquals(0.25, rect.x, 1e-6)
        // yDirAdj 是基线，正排字框上沿 = 基线 - 字高：200-30 = 170 / 800。
        assertEquals(0.2125, rect.y, 1e-6)
        assertEquals(0.1, rect.w, 1e-6)
        assertEquals(0.0375, rect.h, 1e-6)
    }

    @Test
    fun upsideDownTextKeepsBaselineAsTop() {
        // dir=180 的倒排文字字框在基线下方：top 不应再减字高。
        val rect = normalizePdfCharRect(
            xDirAdj = 100f,
            yDirAdj = 200f,
            widthDirAdj = 40f,
            heightDir = 30f,
            pageWidth = 400f,
            pageHeight = 800f,
            dirDegrees = 180f,
        )!!
        assertEquals(0.25, rect.y, 1e-6)
        assertEquals(0.0375, rect.h, 1e-6)
    }

    @Test
    fun normalizesRotatedTextBySwappedAxes() {
        // 页面旋转 90° 后，PdfBox 的显示坐标 x 轴对应页高、y 轴对应页宽。
        val rect = normalizePdfCharRect(
            xDirAdj = 200f,
            yDirAdj = 100f,
            widthDirAdj = 30f,
            heightDir = 20f,
            pageWidth = 400f,
            pageHeight = 800f,
            dirDegrees = 90f,
        )!!
        assertEquals(0.25, rect.x, 1e-6) // 200 / pageHeight(800)
        assertEquals(0.25, rect.y, 1e-6) // 100 / pageWidth(400)
        assertEquals(0.0375, rect.w, 1e-6)
        assertEquals(0.05, rect.h, 1e-6)
    }

    @Test
    fun clippedTextRectFullyOutsideIsDropped() {
        // 归一化后完全在页外：矩形被裁成 0 高度，按「无有效几何」丢弃。
        assertNull(
            normalizePdfCharRect(
                xDirAdj = -50f,
                yDirAdj = 900f,
                widthDirAdj = 100f,
                heightDir = 100f,
                pageWidth = 400f,
                pageHeight = 800f,
                dirDegrees = 0f,
            ),
        )
    }

    @Test
    fun rejectsDegenerateOrInvalidInput() {
        assertNull(normalizePdfCharRect(0f, 0f, 0f, 10f, 0f, 800f, 0f))
        assertNull(normalizePdfCharRect(Float.NaN, 0f, 10f, 10f, 400f, 800f, 0f))
        assertNull(normalizePdfCharRect(0f, 0f, 10f, 0f, 400f, 800f, 0f))
    }

    @Test
    fun wordSelectionStopsAtPunctuationAndLineBreaks() {
        val chars = listOf(
            char("前", x = 0.10),
            char("文", x = 0.14),
            char("。", x = 0.18),
            char("后", x = 0.22),
            char("文", x = 0.26, line = 1, y = 0.3),
        )
        assertEquals(0..1, pdfWordRangeAt(chars, 1))
        assertEquals(2..2, pdfWordRangeAt(chars, 2))
        assertEquals(3..3, pdfWordRangeAt(chars, 3))
        assertEquals(4..4, pdfWordRangeAt(chars, 4))
    }

    @Test
    fun selectionRangeAndRectsMergeByLine() {
        val chars = listOf(
            char("一", x = 0.10, y = 0.20),
            char("二", x = 0.145, y = 0.20),
            char("三", x = 0.10, y = 0.26, line = 1),
            char("四", x = 0.145, y = 0.26, line = 1),
        )
        val range = pdfSelectionRange(1, 3)
        assertEquals(1..3, range)
        val rects = pdfSelectionRects(chars, range)
        assertEquals(2, rects.size)
        assertEquals(0.145, rects[0].x, 1e-9)
        assertEquals(0.04, rects[0].w, 1e-9)
        assertEquals(0.10, rects[1].x, 1e-9)
        assertEquals(0.085, rects[1].w, 1e-9)
        assertEquals("二\n三四", pdfSelectionText(chars, range))
    }

    @Test
    fun nearestCharPrefersInsideAndRejectsFarAway() {
        val chars = listOf(
            char("甲", x = 0.1, y = 0.1),
            char("乙", x = 0.5, y = 0.5),
        )
        // 点在「乙」框内：距离 0，直接命中。
        assertEquals(1, nearestPdfCharIndex(chars, 0.51, 0.51, 1000f, 1000f, 50f))
        // 点在两个字符之间偏「甲」：按像素距离取近者。
        assertEquals(0, nearestPdfCharIndex(chars, 0.20, 0.15, 1000f, 1000f, 200f))
        // 远离任何字符：超阈值返回 null。
        assertNull(nearestPdfCharIndex(chars, 0.99, 0.01, 1000f, 1000f, 50f))
    }

    @Test
    fun hitTestHighlightRectAndInkStroke() {
        val highlight = PDFMark(
            id = "h",
            page = 0,
            type = PdfMarkType.highlight,
            rects = listOf(PDFRect(0.10, 0.20, 0.30, 0.05)),
        )
        assertTrue(hitTestPdfMark(highlight, 0.20, 0.22, 1000f, 1000f, 20f))
        assertFalse(hitTestPdfMark(highlight, 0.80, 0.80, 1000f, 1000f, 20f))

        val ink = PDFMark(
            id = "i",
            page = 0,
            type = PdfMarkType.ink,
            lineWidth = 0.004,
            points = listOf(PDFPoint(0.1, 0.5), PDFPoint(0.9, 0.5)),
        )
        assertTrue(hitTestPdfMark(ink, 0.5, 0.505, 1000f, 1000f, 10f))
        assertFalse(hitTestPdfMark(ink, 0.5, 0.70, 1000f, 1000f, 10f))
    }

    @Test
    fun progressAndTrackMappingAreOneBased() {
        assertEquals(1, pdfRecordPage(0))
        assertEquals(0.5, pdfProgressForPage(4, 10), 1e-9)
        assertEquals(1.0, pdfProgressForPage(9, 10), 1e-9)
        assertEquals(0, pdfPageForProgress(0.0, 10))
        assertEquals(4, pdfPageForProgress(0.5, 10))
        assertEquals(9, pdfPageForProgress(1.0, 10))
        assertEquals(9, pdfPageForProgress(1.5, 10))
        assertEquals(0, pdfPageForTrackX(-50f, 1000f, 10))
        assertEquals(4, pdfPageForTrackX(450f, 1000f, 10))
        assertEquals(9, pdfPageForTrackX(1200f, 1000f, 10))
        assertEquals(0, pdfPageForTrackX(500f, 0f, 10))
    }

    @Test
    fun progressRoundTripsEveryPage() {
        val count = 281
        for (page in 0 until count) {
            val progress = pdfProgressForPage(page, count)
            assertEquals("page=$page", page, pdfPageForProgress(progress, count))
        }
    }

    @Test
    fun recordPageRestorePrefersConsistentPageThenProgress() {
        // page 与 progress 自洽 → 信 1 基 page（实测毛主席语录：46 / 281）。
        assertEquals(45, pdfPageIndexForRecord(46, 46.0 / 281.0, 281))
        // page 与 progress 不自洽（旧排版 / 另一端写入）→ 按 progress 兜底。
        assertEquals(8, pdfPageIndexForRecord(4, 0.9, 10))
        // page 越界 → 按 progress，绝不夹到末页。
        assertEquals(8, pdfPageIndexForRecord(99, 0.9, 10))
        // 越界且 progress == 0 → 第 1 页（不能落末页，否则退出会推 100%）。
        assertEquals(0, pdfPageIndexForRecord(99, 0.0, 10))
        // 旧 Android 文本排版污染：page=356 / count=356 / progress 0 → 第 1 页。
        assertEquals(0, pdfPageIndexForRecord(356, 0.0, 356))
        // 没有 page 时按 progress。
        assertEquals(3, pdfPageIndexForRecord(null, 0.4, 10))
        assertEquals(9, pdfPageIndexForRecord(null, 1.0, 10))
        // 已读完重读记录的 progressFromBeforeFinish 0.99 + 旧末页 page 也按 progress 走。
        assertEquals(9, pdfPageIndexForRecord(10, 0.99, 10))
    }
}
