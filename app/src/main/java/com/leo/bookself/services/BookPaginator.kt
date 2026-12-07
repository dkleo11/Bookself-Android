package com.leo.bookself.services

import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.leo.bookself.model.BookFormat
import java.io.File

data class ParsedChapter(val title: String, val text: String)

data class ReaderPage(
    val chapterIndex: Int,
    val chapterTitle: String,
    val pageInChapter: Int,
    val pagesInChapter: Int,
    val text: String,
)

/**
 * Splits chapters into pages using Android StaticLayout line metrics — the
 * Android equivalent of iOS `BookPaginator`'s TextKit containers. The measuring
 * paint must match the TextView's typeface/size/spacing exactly.
 */
object BookPaginator {
    data class Result(
        val pages: List<ReaderPage>,
        val chapterStartPage: List<Int>,
    )

    fun paginate(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        paint: TextPaint,
        lineSpacingMultiplier: Float = 1f,
    ): Result {
        val safeWidth = widthPx.coerceAtLeast(1)
        val safeHeight = heightPx.coerceAtLeast(1)
        val pages = ArrayList<ReaderPage>()
        val chapterStartPage = ArrayList<Int>()
        for ((chapterIndex, chapter) in chapters.withIndex()) {
            val ranges = pageRanges(chapter.text, paint, safeWidth, safeHeight, lineSpacingMultiplier)
            chapterStartPage.add(pages.size)
            val count = ranges.size.coerceAtLeast(1)
            if (ranges.isEmpty()) {
                pages.add(ReaderPage(chapterIndex, chapter.title, 0, 1, chapter.text))
            } else {
                for ((pageInChapter, range) in ranges.withIndex()) {
                    pages.add(
                        ReaderPage(
                            chapterIndex = chapterIndex,
                            chapterTitle = chapter.title,
                            pageInChapter = pageInChapter,
                            pagesInChapter = count,
                            text = chapter.text.substring(range.first, range.second),
                        )
                    )
                }
            }
        }
        return Result(pages, chapterStartPage)
    }

    /** Half-open [start, end) ranges of chapter text that fit one page. */
    private fun pageRanges(text: String, paint: TextPaint, width: Int, height: Int, lineMult: Float): List<Pair<Int, Int>> {
        if (text.isEmpty()) return emptyList()
        val ranges = ArrayList<Pair<Int, Int>>()
        var consumed = 0
        while (consumed < text.length) {
            // Keep the measuring window bounded; long chapters are cut page by page.
            val remainingTail = text.length - consumed
            val windowLength = minOf(remainingTail, 20000)
            val window = text.substring(consumed, consumed + windowLength)
            val layout = buildLayout(window, paint, width, lineMult)
            val lastLine = lastFittingLine(layout, height)
            var end = layout.getLineEnd(lastLine)
            if (end <= 0) end = minOf(windowLength, 1)
            ranges.add(consumed to consumed + end)
            consumed += end
        }
        return ranges
    }

    private fun buildLayout(text: String, paint: TextPaint, width: Int, lineMult: Float): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setIncludePad(false)
            .setLineSpacing(0f, lineMult)
            .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .build()

    private fun lastFittingLine(layout: StaticLayout, height: Int): Int {
        var last = 0
        for (line in 0 until layout.lineCount) {
            if (layout.getLineBottom(line) <= height) last = line else break
        }
        return last
    }

    /** Chapters for the reader: EPUB spine items (titled), PDF pages as 第 N 页. */
    fun chaptersFor(file: File, format: BookFormat): List<ParsedChapter> = when (format) {
        BookFormat.epub -> EpubParser.chapters(file).map { ParsedChapter(it.title, it.text) }
        BookFormat.pdf -> PdfParser.pageTexts(file).mapIndexed { index, text ->
            ParsedChapter("第 ${index + 1} 页", text)
        }
    }

    fun typefaceFor(family: String): Typeface = when (family) {
        "songti", "serif" -> Typeface.SERIF
        else -> Typeface.SANS_SERIF
    }
}
