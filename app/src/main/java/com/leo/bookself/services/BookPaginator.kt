package com.leo.bookself.services

import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.widget.TextView
import com.leo.bookself.model.BookFormat
import java.io.File

data class ParsedLink(
    val start: Int,
    val length: Int,
    val targetChapter: Int,   // -1 = 目标不在本书内（点击时明确提示）
    val anchor: String? = null,
)

data class ParsedChapter(
    val title: String,
    val text: String,
    /** 章节稳定标识（spine 归一化路径 / pdf/<页>）；跨端续读与标注锚点都靠它。 */
    val key: String = "",
    val links: List<ParsedLink> = emptyList(),
    val anchors: Map<String, Int> = emptyMap(),
)

/** 页内链接：range 是本页文本的 UTF-16 偏移，targetPage 是全书 0 基页号。 */
data class PageLink(
    val start: Int,
    val length: Int,
    val targetPage: Int,
    val anchorOffsetInPage: Int? = null,
)

data class ReaderPage(
    val chapterIndex: Int,
    val chapterTitle: String,
    val pageInChapter: Int,
    val pagesInChapter: Int,
    val text: String,
    val links: List<PageLink> = emptyList(),
    /** 章节稳定标识 + 本页在章节文本里的起始 UTF-16 偏移（跨排版定位串用）。 */
    val chapterKey: String = "",
    val chapterStartOffset: Int = 0,
)

/**
 * Splits chapters into pages using Android StaticLayout line metrics — the
 * Android equivalent of iOS `BookPaginator`'s TextKit containers. The measuring
 * paint must match the TextView's typeface/size/spacing exactly.
 */
object BookPaginator {
    /**
     * 正文排版参数。分页的 StaticLayout 与显示的 TextView 必须逐项使用同一份：
     * textSize / typeface / letterSpacing / 行距 / includeFontPadding / breakStrategy /
     * hyphenationFrequency / justificationMode / 宽度（px）。
     * 任何一项单边改动都会让「刚好 N 行」变成 N+1 行，页底最后一行被裁掉。
     */
    data class PageTextStyle(
        val textSizePx: Float,
        val typeface: Typeface,
        val letterSpacingEm: Float,
        val lineSpacingMultiplier: Float,
        val justify: Boolean,
        val breakStrategy: Int = Layout.BREAK_STRATEGY_HIGH_QUALITY,
        val hyphenationFrequency: Int = Layout.HYPHENATION_FREQUENCY_NONE,
    ) {
        fun newPaint(): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            letterSpacing = letterSpacingEm
            // 注意：apply 里的 `typeface` 是 TextPaint 自己的属性（初始为 null），
            // 写成 `typeface = typeface` 会把 null 赋给 null —— 分页就会用系统默认字体，
            // 与正文 TextView 实际字体不一致，页底按错行高切页。必须显式指定外层属性。
            setTypeface(this@PageTextStyle.typeface)
        }

        /** 分页专用 layout：参数必须与 [applyTo] 写入 TextView 的完全一致。 */
        fun buildLayout(text: String, widthPx: Int): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, newPaint(), widthPx.coerceAtLeast(1))
                .setIncludePad(false)
                .setLineSpacing(0f, lineSpacingMultiplier)
                .setBreakStrategy(breakStrategy)
                .setHyphenationFrequency(hyphenationFrequency)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setJustificationMode(
                    if (justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
                )
                .build()

        /** 把同一组参数落到正文 TextView（调用方只负责 padding 与颜色）。 */
        fun applyTo(view: TextView) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            view.typeface = typeface
            view.letterSpacing = letterSpacingEm
            view.setLineSpacing(0f, lineSpacingMultiplier)
            view.includeFontPadding = false
            view.breakStrategy = breakStrategy
            view.hyphenationFrequency = hyphenationFrequency
            view.justificationMode =
                if (justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
        }

        /**
         * 用 StaticLayout 实测行高（不是 fontPx*mult，两者差约 15%）：
         * 两行探针的 getLineBottom(1) - getLineBottom(0) 就是真实行高。
         */
        fun lineHeightPx(widthPx: Int): Float {
            val probe = buildLayout("国\n国", widthPx.coerceAtLeast(1))
            if (probe.lineCount < 2) return textSizePx * lineSpacingMultiplier
            return (probe.getLineBottom(1) - probe.getLineBottom(0)).toFloat().coerceAtLeast(1f)
        }
    }

    data class Result(
        val pages: List<ReaderPage>,
        val chapterStartPage: List<Int>,
        val lineHeightPx: Float = 0f,
    )

    /**
     * [heightPx] 传正文可视高度；内部会先实测行高，再保留 2 行余量给页底，
     * 保证翻 30 页时每页最后一行墨迹底边距可视区底边仍有 ≥ 2 行（远大于 8px）。
     */
    fun paginate(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
    ): Result {
        val safeWidth = widthPx.coerceAtLeast(1)
        val safeHeight = heightPx.coerceAtLeast(1)
        val lineHeight = style.lineHeightPx(safeWidth)
        // 页底余量不再用「纯汉字探针」估：同一页里混排西文/emoji 时 fallback 字体行高更高，
        // 固定探针会低估，最后一行就被页脚裁掉。余量在 pageRanges 里按每页实际最高行算。
        val paginateHeight = safeHeight
        val pages = ArrayList<ReaderPage>()
        val chapterStartPage = ArrayList<Int>()

        // 先逐章测量。链接要把 anchor 偏移解析成全书页号，所以页范围必须先全部算好。
        val chapterRanges = ArrayList<List<Pair<Int, Int>>>(chapters.size)
        for (chapter in chapters) {
            val ranges = pageRanges(chapter.text, style, safeWidth, paginateHeight)
            chapterRanges.add(ranges.ifEmpty { listOf(0 to chapter.text.length) })
        }
        var running = 0
        for (ranges in chapterRanges) {
            chapterStartPage.add(running)
            running += ranges.size
        }

        fun pageIndexFor(chapter: Int, offset: Int): Pair<Int, Int>? {
            if (chapter !in chapterRanges.indices) return null
            return pageForChapterOffset(chapterRanges[chapter], chapterStartPage[chapter], offset)
        }

        for ((chapterIndex, chapter) in chapters.withIndex()) {
            val ranges = chapterRanges[chapterIndex]
            val count = ranges.size.coerceAtLeast(1)
            for ((pageInChapter, range) in ranges.withIndex()) {
                val pageLinks = ArrayList<PageLink>()
                for (link in chapter.links) {
                    val clippedStart = maxOf(link.start, range.first)
                    val clippedEnd = minOf(link.start + link.length, range.second)
                    if (clippedStart >= clippedEnd) continue
                    val targetChapter = link.targetChapter
                    var targetPage = if (targetChapter in chapters.indices) chapterStartPage[targetChapter] else -1
                    var anchorOffset: Int? = null
                    val anchor = link.anchor
                    if (targetChapter in chapters.indices && anchor != null) {
                        val offset = chapters[targetChapter].anchors[anchor]
                        if (offset != null) {
                            val resolved = pageIndexFor(targetChapter, offset)
                            if (resolved != null) {
                                targetPage = resolved.first
                                anchorOffset = resolved.second
                            }
                        }
                    }
                    pageLinks.add(
                        PageLink(
                            start = clippedStart - range.first,
                            length = clippedEnd - clippedStart,
                            targetPage = targetPage,
                            anchorOffsetInPage = anchorOffset,
                        )
                    )
                }
                pages.add(
                    ReaderPage(
                        chapterIndex = chapterIndex,
                        chapterTitle = chapter.title,
                        pageInChapter = pageInChapter,
                        pagesInChapter = count,
                        text = chapter.text.substring(range.first, range.second),
                        links = pageLinks,
                        chapterKey = chapter.key.ifBlank { "idx/$chapterIndex" },
                        chapterStartOffset = range.first,
                    )
                )
            }
        }
        return Result(pages, chapterStartPage, lineHeight).also {
            if (android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                android.util.Log.d(
                    "BookselfPager",
                    "paginate typeface=${style.typeface} px=${style.textSizePx} lineHeight=$lineHeight " +
                        "height=$safeHeight usable=$paginateHeight width=$safeWidth pages=${pages.size}",
                )
            }
        }
    }

    /** Half-open [start, end) ranges of chapter text that fit one page. */
    private fun pageRanges(text: String, style: PageTextStyle, width: Int, height: Int): List<Pair<Int, Int>> {
        if (text.isEmpty()) return emptyList()
        val ranges = ArrayList<Pair<Int, Int>>()
        var consumed = 0
        while (consumed < text.length) {
            // Adaptive window: normally one page needs a few hundred chars, so
            // don't lay out 20k chars per page (O(n²) for a whole novel).
            var window = minOf(text.length - consumed, 1200)
            var lastLine: Int
            var layout: StaticLayout
            while (true) {
                val chunk = text.substring(consumed, consumed + window)
                layout = style.buildLayout(chunk, width)
                lastLine = lastFittingLine(layout, height)
                val fitsWholeWindow = lastLine == layout.lineCount - 1
                if (fitsWholeWindow && consumed + window < text.length) {
                    window = minOf(text.length - consumed, window * 2)
                    continue
                }
                break
            }
            var end = layout.getLineEnd(lastLine)
            if (end <= 0) end = 1
            end = end.coerceAtMost(text.length - consumed)
            ranges.add(consumed to consumed + end)
            consumed += end
        }
        return ranges
    }

    private fun lastFittingLine(layout: StaticLayout, height: Int): Int {
        var last = -1
        for (line in 0 until layout.lineCount) {
            if (layout.getLineBottom(line) <= height) last = line else break
        }
        if (last < 0) return 0
        // 按这一页里「最高的那一行」留 2 行余量：纯汉字探针测不出西文/emoji 的更高行高，
        // 只按探针估会让页底最后一行整体落到可视区之外（关掉滚动后就是裁字）。
        var maxLineHeight = 1
        for (line in 0..last) {
            val h = layout.getLineBottom(line) - layout.getLineTop(line)
            if (h > maxLineHeight) maxLineHeight = h
        }
        val limit = height - maxLineHeight * 2
        var fitted = 0
        for (line in 0..last) {
            if (layout.getLineBottom(line) <= limit) fitted = line else break
        }
        return fitted
    }

    /** Chapters for the reader: EPUB spine items (titled), PDF pages as 第 N 页. */
    fun chaptersFor(file: File, format: BookFormat): List<ParsedChapter> = when (format) {
        BookFormat.epub -> EpubParser.chapters(file).map { chapter ->
            ParsedChapter(
                title = chapter.title,
                text = chapter.text,
                key = chapter.key,
                links = chapter.links.map { link ->
                    ParsedLink(link.start, link.length, link.targetChapter, link.anchor)
                },
                anchors = chapter.anchors,
            )
        }
        BookFormat.pdf -> PdfParser.pageTexts(file).mapIndexed { index, text ->
            ParsedChapter("第 ${index + 1} 页", text, key = "pdf/$index")
        }
    }

    fun typefaceFor(family: String): Typeface = when (family) {
        "songti", "serif" -> Typeface.SERIF
        else -> Typeface.SANS_SERIF
    }
}

/**
 * 章内字符偏移 → (全书页号, 页内偏移)。落在章末之后归最后一页（与 iOS 一致）。
 * 独立成纯函数，便于 JVM 单元测试锚点跳转的页号解析。
 */
internal fun pageForChapterOffset(
    ranges: List<Pair<Int, Int>>,
    chapterStartPage: Int,
    offset: Int,
): Pair<Int, Int>? {
    val first = ranges.firstOrNull() ?: return null
    if (offset <= first.first) return chapterStartPage to 0
    val index = ranges.indexOfFirst { offset >= it.first && offset < it.second }
    if (index >= 0) return (chapterStartPage + index) to (offset - ranges[index].first)
    val last = ranges.lastIndex
    return (chapterStartPage + last) to maxOf(0, offset - ranges[last].first)
}
