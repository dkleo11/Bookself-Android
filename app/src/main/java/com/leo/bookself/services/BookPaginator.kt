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
import kotlin.math.abs

data class ParsedLink(
    val start: Int,
    val length: Int,
    val targetChapter: Int,   // -1 = 目标不在本书内（点击时明确提示）
    val anchor: String? = null,
    /**
     * 脚注/尾注正文（普通内链为 null）。非 null 时点击要弹注释面板而不是跳页；
     * 目标章节存在时再给「跳到注释」入口。
     */
    val footnote: String? = null,
    /** 图标型脚注标记的图片条目（`<a><img/></a>`）：渲染成可点的小图标。 */
    val icon: String? = null,
)

data class ParsedChapter(
    val title: String,
    val text: String,
    /** 章节稳定标识（spine 归一化路径 / pdf/<页>）；跨端续读与标注锚点都靠它。 */
    val key: String = "",
    val links: List<ParsedLink> = emptyList(),
    val anchors: Map<String, Int> = emptyMap(),
    /**
     * 章内插图（不占正文字符）。`offset` 是「图片出现在第几个字符之前」，
     * 正文文本与 iOS 保持一致，跨端 locator 的章内偏移不会因为插图漂移。
     */
    val images: List<ParsedImage> = emptyList(),
    /**
     * 这本书的落盘身份（由 [BookPaginator.chaptersFor] 写入）：分页结果缓存靠它判断
     * 「是不是同一本书的同一个文件」。手写的 ParsedChapter（示例正文 / 单测）为 null，
     * 不参与磁盘缓存。
     */
    val source: PaginationCache.FileIdentity? = null,
)

/** 章内插图：zip 条目名或 data URI 内联字节 + 章内字符偏移 + 图注（已从正文摘掉）。 */
data class ParsedImage(
    val offset: Int,
    val entry: String? = null,
    val inline: ByteArray? = null,
    /** `figcaption` 文字：分页把它并进图片 attachment，图片与图注永远同页/同 glyph。 */
    val caption: String? = null,
)

/** 页内链接：range 是本页文本的 UTF-16 偏移，targetPage 是全书 0 基页号。 */
data class PageLink(
    val start: Int,
    val length: Int,
    val targetPage: Int,
    val anchorOffsetInPage: Int? = null,
    /** 脚注/尾注正文：有值时阅读器弹注释面板（preventDefault），不直接跳页。 */
    val footnote: String? = null,
    /** 图标型脚注标记的图片条目：渲染层把它画成可点的小图标（不单独成页）。 */
    val icon: String? = null,
)

/**
 * 一页里的插图：下标 = 页内占位符序号（单图恒为 0），宽高由分页算好、渲染照用。
 *
 * [heightPx] 是图片 + 图注的**合成高度**（分页测量用的就是它）；[imageHeightPx] 是位图
 * 本身的绘制高度。图注绘制在两者之间的剩余区域，因此图片与图注不会分到两页。
 */
data class PageImage(
    val index: Int = 0,
    val entry: String? = null,
    val inline: ByteArray? = null,
    /** 附件宽度（有图注时 = 整栏宽；无图注时 = 位图宽度）。 */
    val widthPx: Int = 0,
    /** 附件合成高度 = [imageHeightPx] + 图注占位高度。 */
    val heightPx: Int = 0,
    val imageHeightPx: Int = heightPx,
    /** 位图本身的绘制宽度（有图注时短图会在整栏内居中）。 */
    val imageWidthPx: Int = widthPx,
    val caption: String? = null,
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
    /** 纯插图页：`text` 为空，渲染层按占位符 + ImageSpan 画图。 */
    val images: List<PageImage> = emptyList(),
) {
    val isImagePage: Boolean get() = text.isEmpty() && images.isNotEmpty()
}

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
        /**
         * 正文字体。可空只是为了 JVM 单测能构造（生产路径始终传 ReaderTypefaces 的实例）；
         * null 时退化系统默认字体。**分页与渲染必须用同一个实例**，否则行高度量不同。
         */
        val typeface: Typeface? = null,
        val letterSpacingEm: Float,
        val lineSpacingMultiplier: Float,
        val justify: Boolean,
        val breakStrategy: Int = Layout.BREAK_STRATEGY_HIGH_QUALITY,
        val hyphenationFrequency: Int = Layout.HYPHENATION_FREQUENCY_NONE,
        /**
         * 图注字号（px）。0 = 跟随正文字号（旧口径）。与 iOS `imageAttachment` 的
         * 12pt system 字体对齐；分页测量与渲染必须用**同一份**，否则图注占位高度
         * 与实际绘制差一行，图片页会把图注裁掉或留白。
         */
        val captionTextSizePx: Float = 0f,
        /**
         * E-Ink Mode 下的排版收紧：禁两端对齐（justificationMode NONE）、禁 hyphenation、
         * 字距 0、行距固定 [EINK_LINE_SPACING_MULTIPLIER]。
         *
         * 默认值取 E-Ink 的**启动快照**（[EInkMode.isBootEnabled]，整个进程内不变），
         * 因此不存在「本会话切开关 → 分页与渲染参数分叉」的窗口：两端口径天然一致。
         * **分页测量与渲染共用这一份实例**；ReaderScreen 仍需把 eInk 放进重排
         * `LaunchedEffect` 的 key（重启后首次打开时按新快照重排），见 docs/pagination-cache.md。
         */
        val eInk: Boolean = EInkMode.isBootEnabled,
        /** 字体标识（ReaderFonts 的 option id）；空 = 按字体度量自动算指纹。 */
        val fontId: String = "",
        /** 字体版本（导入新字体 / 换字体文件时 +1）；参与磁盘缓存 key。 */
        val fontVersion: Int = 0,
    ) {
        /** E-Ink 收紧后的实际字距（渲染与分页都读它）。 */
        val effectiveLetterSpacingEm: Float = if (eInk) 0f else letterSpacingEm
        /** E-Ink 下固定行距：不跟用户滑杆走，测量/渲染同一值。 */
        val effectiveLineSpacingMultiplier: Float =
            if (eInk) EINK_LINE_SPACING_MULTIPLIER else lineSpacingMultiplier
        /** E-Ink 下强制 `JUSTIFICATION_MODE_NONE`（两端对齐是 API 26 页底裁字的头号原因）。 */
        val effectiveJustify: Boolean = justify && !eInk
        /** E-Ink 下强制不做 hyphenation。 */
        val effectiveHyphenationFrequency: Int =
            if (eInk) HYPHENATION_NONE else hyphenationFrequency

        fun newPaint(): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = textSizePx
            letterSpacing = effectiveLetterSpacingEm
            // 注意：apply 里的 `typeface` 是 TextPaint 自己的属性（初始为 null），
            // 写成 `typeface = typeface` 会把 null 赋给 null —— 分页就会用系统默认字体，
            // 与正文 TextView 实际字体不一致，页底按错行高切页。必须显式指定外层属性。
            setTypeface(this@PageTextStyle.typeface)
        }

        /**
         * 图注布局：字号取 [captionTextSizePx]（缺省回退正文），同一字体、居中、不两端对齐。
         * 分页用它算附件高度，渲染层用同一个函数绘制，图注高度因此逐字一致。
         */
        fun captionLayout(text: CharSequence, widthPx: Int, color: Int? = null): StaticLayout =
            StaticLayout.Builder.obtain(
                text, 0, text.length,
                captionPaint(color), widthPx.coerceAtLeast(1),
            )
                .setIncludePad(false)
                .setLineSpacing(0f, 1f)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .setJustificationMode(Layout.JUSTIFICATION_MODE_NONE)
                .build()

        private fun captionPaint(color: Int? = null): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = if (captionTextSizePx > 0f) captionTextSizePx else textSizePx
            setTypeface(this@PageTextStyle.typeface)
            color?.let { this.color = it }
        }

        /** 图注与图片之间的间距：约半行图注（iOS 为 6pt），随图注字号缩放。 */
        fun captionGapPx(layout: StaticLayout): Int {
            val line = if (layout.lineCount > 0) layout.getLineBottom(0) - layout.getLineTop(0) else 0
            return (line / 2).coerceAtLeast(2)
        }

        /**
         * 图注占位高度（含间距）。与 iOS 一样最多占页高 45%：极端长图注不能把
         * 「图片 + 图注」顶出整页高度（超出部分由渲染层裁剪）。
         */
        fun captionBlockHeight(caption: String, widthPx: Int, maxHeightPx: Int = 0): Int {
            val text = caption.trim()
            if (text.isEmpty() || widthPx <= 0) return 0
            val layout = captionLayout(text, widthPx)
            val cap = if (maxHeightPx > 0) (maxHeightPx * 0.45f).toInt().coerceAtLeast(1) else Int.MAX_VALUE
            return minOf(layout.height, cap) + captionGapPx(layout)
        }

        /** 分页专用 layout：参数必须与 [applyTo] 写入 TextView 的完全一致。 */
        fun buildLayout(text: CharSequence, widthPx: Int): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, newPaint(), widthPx.coerceAtLeast(1))
                .setIncludePad(false)
                .setLineSpacing(0f, effectiveLineSpacingMultiplier)
                .setBreakStrategy(breakStrategy)
                .setHyphenationFrequency(effectiveHyphenationFrequency)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setJustificationMode(
                    if (effectiveJustify) Layout.JUSTIFICATION_MODE_INTER_WORD
                    else Layout.JUSTIFICATION_MODE_NONE
                )
                .build()

        /** 把同一组参数落到正文 TextView（调用方只负责 padding 与颜色）。 */
        fun applyTo(view: TextView) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            view.typeface = typeface
            view.letterSpacing = effectiveLetterSpacingEm
            view.setLineSpacing(0f, effectiveLineSpacingMultiplier)
            view.includeFontPadding = false
            view.breakStrategy = breakStrategy
            view.hyphenationFrequency = effectiveHyphenationFrequency
            view.justificationMode =
                if (effectiveJustify) Layout.JUSTIFICATION_MODE_INTER_WORD
                else Layout.JUSTIFICATION_MODE_NONE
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

        /**
         * 排版参数的「可比较快照」：分页结果备忘靠它判断「能不能直接复用上一次结果」。
         * Typeface 必须是**实例**（`===` 的语义）：ReaderTypefaces 缓存同一 id+bold 的实例，
         * 换字体后即使字号字距都一样，行高/字宽也会变。
         *
         * [typeface] 退化成 `Any?`（只看身份），这样纯逻辑单测不必构造 android.graphics.Typeface。
         * 这里存的是 **E-Ink 收紧后**的实际参数：内存备忘与磁盘缓存都必须按真正参与排版的
         * 数值判等，否则「E-Ink 只改了显示不改测量」这类单边差异会命中错误结果。
         */
        internal fun layoutKey(): LayoutKey = LayoutKey(
            textSizePx = textSizePx,
            letterSpacingEm = effectiveLetterSpacingEm,
            lineSpacingMultiplier = effectiveLineSpacingMultiplier,
            justify = effectiveJustify,
            breakStrategy = breakStrategy,
            hyphenationFrequency = effectiveHyphenationFrequency,
            typeface = typeface,
            captionTextSizePx = captionTextSizePx,
            eInk = eInk,
        )

        /**
         * 字体标识（磁盘缓存 key 的一部分）：优先用调用方给的 [fontId] + [fontVersion]；
         * 没给时用字体度量算指纹——分页只关心「这个字体排出来多宽多高」，同度量换名字
         * 也不影响页划分，异度量同名（字体文件被换掉）则必须 miss。
         */
        internal fun fontIdentity(): String {
            if (fontId.isNotBlank()) return "id:$fontId@$fontVersion"
            val face = typeface ?: return "default@$fontVersion"
            val paint = newPaint()
            val metrics = paint.fontMetricsInt
            val builder = StringBuilder("metrics:")
            for (probe in FONT_IDENTITY_PROBES) {
                builder.append(paint.measureText(probe).toRawBits()).append('/')
            }
            builder.append(metrics.ascent).append('/')
                .append(metrics.descent).append('/')
                .append(metrics.top).append('/')
                .append(metrics.bottom)
            builder.append('@').append(fontVersion)
            return builder.toString()
        }

        /** 磁盘缓存 key：书文件身份 + 全部排版参数（见 [PaginationCache.Key]）。 */
        internal fun cacheKey(
            file: PaginationCache.FileIdentity,
            widthPx: Int,
            heightPx: Int,
            imagesMeasured: Boolean,
        ): PaginationCache.Key = PaginationCache.Key(
            file = file,
            textSizePx = textSizePx,
            widthPx = widthPx,
            heightPx = heightPx,
            fontIdentity = fontIdentity(),
            fontVersion = fontVersion,
            lineSpacingMultiplier = effectiveLineSpacingMultiplier,
            letterSpacingEm = effectiveLetterSpacingEm,
            justify = effectiveJustify,
            hyphenationFrequency = effectiveHyphenationFrequency,
            breakStrategy = breakStrategy,
            captionTextSizePx = captionTextSizePx,
            eInk = eInk,
            imagesMeasured = imagesMeasured,
            algorithmVersion = PAGINATION_ALGORITHM_VERSION,
        )
    }

    /** [PageTextStyle.layoutKey] 的结果：只做相等比较，不参与排版。 */
    internal data class LayoutKey(
        val textSizePx: Float,
        val letterSpacingEm: Float,
        val lineSpacingMultiplier: Float,
        val justify: Boolean,
        val breakStrategy: Int,
        val hyphenationFrequency: Int,
        /** Typeface 实例（按身份比较）；单测传 null。 */
        val typeface: Any? = null,
        /** 图注字号也参与分页结果复用：换字号后图注占位高度会变。 */
        val captionTextSizePx: Float = 0f,
        /** E-Ink 开关（参数已被收紧时数值相同，但渲染模式不同仍需分开记）。 */
        val eInk: Boolean = false,
    )

    data class Result(
        val pages: List<ReaderPage>,
        val chapterStartPage: List<Int>,
        val lineHeightPx: Float = 0f,
        /**
         * 这份结果用过「保守估算切页」兜底（真实测量失败）。整章页不许落盘，
         * 所以降级结果也不写缓存，避免把一次坏测量固化下来。
         */
        val degraded: Boolean = false,
        /**
         * 分页被调用方的取消信号中断：没有可用页，**既不能落到 UI，也不能写缓存**。
         *
         * `paginate` 是阻塞函数（整本 StaticLayout 要几百毫秒到几秒），改字号滑杆
         * 每动一格都会取消上一个协程；旧协程不检查取消就会一路排到底，CPU 打满
         * 还会把过期的排版结果写进备忘/落盘。带 cancelled 的空结果让调用方
         * 明确区分「排版失败」与「这次不要了」。
         */
        val cancelled: Boolean = false,
    )

    /** E-Ink 固定行距：E-Ink 下忽略用户行距滑杆，分页与渲染都读同一个值。 */
    internal const val EINK_LINE_SPACING_MULTIPLIER: Float = 1.8f

    /** 与 `Layout.HYPHENATION_FREQUENCY_NONE` 同值；纯逻辑（单测不加载 android.text.Layout）。 */
    internal const val HYPHENATION_NONE: Int = 0

    /**
     * 分页算法版本：改动页划分 / 链接换算 / 图片排页 / 正文解析口径时手工 +1，
     * 旧落盘结果整体失效（否则升级后会用上一版算法算出的页）。
     *
     * v2：行内图高度改为 ≤ 58% 页高，并修正行距倍数把图片行高乘成 2 倍的问题。
     * v3：纯插图页（该页只有图 / 图注）的行内图放宽到 85%，与正文同页仍是 58%。
     * v4：页底正文余量从 2 行收紧到 0.5 行（配合页脚紧凑化，避免页底过度留白）。
     */
    internal const val PAGINATION_ALGORITHM_VERSION: Int = 4

    /** 字体度量指纹的探针（中文 + 西文 + 标点，覆盖不同字形的字宽与行高差异）。 */
    private val FONT_IDENTITY_PROBES = listOf("国国国国", "WWWW", "iiii", "MMM", "abc 123", "。（，）")

    /** [PageTextStyle] 真正参与排版的四个参数（E-Ink 收紧前后各一份）。 */
    internal data class PaginationTypography(
        val letterSpacingEm: Float,
        val lineSpacingMultiplier: Float,
        val justify: Boolean,
        val hyphenationFrequency: Int,
    )

    /**
     * E-Ink 收紧的**唯一入口**：分页测量与渲染都从 [PageTextStyle] 的 effective* 属性取值，
     * 而它们由这个纯函数算出来。这样「禁 justificationMode / 禁 hyphenation / 字距 0 /
     * 行距固定」不可能只改到其中一端（单边改参数是页底裁字的头号原因）。
     */
    internal fun tightenTypography(
        eInk: Boolean,
        letterSpacingEm: Float,
        lineSpacingMultiplier: Float,
        justify: Boolean,
        hyphenationFrequency: Int,
    ): PaginationTypography = if (!eInk) {
        PaginationTypography(letterSpacingEm, lineSpacingMultiplier, justify, hyphenationFrequency)
    } else {
        PaginationTypography(
            letterSpacingEm = 0f,
            lineSpacingMultiplier = EINK_LINE_SPACING_MULTIPLIER,
            justify = false,
            hyphenationFrequency = HYPHENATION_NONE,
        )
    }

    /** pagination/ 目录（app 私有）+ 20MB 上限；由 [configurePaginationCache] 设置。 */
    @Volatile
    private var diskCache: PaginationCache? = null

    @Volatile
    private var diskCacheDirectory: File? = null

    /**
     * 指定分页缓存目录（app 私有 `pagination/`）。由 [BookFileParser] 在构造时调用：
     * Repository 在 App 启动时就建它，早于第一次打开阅读器。重复调用无副作用。
     */
    fun configurePaginationCache(directory: File) {
        if (diskCacheDirectory == directory) return
        synchronized(this) {
            if (diskCacheDirectory != directory) {
                diskCache = PaginationCache(directory)
                diskCacheDirectory = directory
            }
        }
    }

    internal fun paginationCacheForTest(): PaginationCache? = diskCache

    /** 单测隔离：清掉进程级缓存实例（不影响磁盘文件）。 */
    internal fun resetPaginationCacheForTest() {
        synchronized(this) {
            diskCache = null
            diskCacheDirectory = null
        }
    }

    /**
     * 分页结果备忘：同一本书 + 同一组（宽度, 高度, 排版参数, 插图读取器）直接复用上一次
     * 结果，省掉一次**全量** StaticLayout。
     *
     * 为什么需要：Activity 声明了 `configChanges=orientation|screenSize`，旋转不会重建界面，
     * 但尺寸一变 `LaunchedEffect` 就会把整本书重新量一遍；转回来又量一遍。开书时窗口/inset
     * 还没稳定也会先量一次错的尺寸再量一次对的。这些重复分页在墨水屏上都是几秒级的纯 CPU。
     *
     * 只保留 [capacity] 份（默认 2：竖屏 / 横屏各一份），并对 `chapters` 与 `imageSource`
     * 做**身份**比较（换书、换文件、重新解析后引用不同，自然失效）。纯逻辑，JVM 可单测。
     */
    internal class PaginationMemo(private val capacity: Int = 2) {
        private class Entry(
            val chapters: List<ParsedChapter>,
            val imageSource: BookImageSource?,
            val widthPx: Int,
            val heightPx: Int,
            val key: LayoutKey,
            val result: Result,
        )

        private val entries = ArrayList<Entry>(capacity.coerceAtLeast(1))

        private fun matches(
            entry: Entry,
            chapters: List<ParsedChapter>,
            widthPx: Int,
            heightPx: Int,
            key: LayoutKey,
            imageSource: BookImageSource?,
        ): Boolean =
            entry.chapters === chapters &&
                entry.imageSource === imageSource &&
                entry.widthPx == widthPx &&
                entry.heightPx == heightPx &&
                entry.key == key

        fun get(
            chapters: List<ParsedChapter>,
            widthPx: Int,
            heightPx: Int,
            key: LayoutKey,
            imageSource: BookImageSource?,
        ): Result? {
            val hit = entries.firstOrNull {
                matches(it, chapters, widthPx, heightPx, key, imageSource)
            } ?: return null
            // 命中后提到最前：竖屏↔横屏来回转时总能留下最近用过的两份。
            entries.remove(hit)
            entries.add(0, hit)
            return hit.result
        }

        fun put(
            chapters: List<ParsedChapter>,
            widthPx: Int,
            heightPx: Int,
            key: LayoutKey,
            imageSource: BookImageSource?,
            result: Result,
        ) {
            entries.removeAll {
                matches(it, chapters, widthPx, heightPx, key, imageSource)
            }
            entries.add(
                0,
                Entry(chapters, imageSource, widthPx, heightPx, key, result),
            )
            while (entries.size > capacity.coerceAtLeast(1)) {
                entries.removeAt(entries.size - 1)
            }
        }

        /** 换书 / 关闭阅读器时主动释放，别把整本书的分页结果留在内存里。 */
        fun clear() = entries.clear()

        /** 当前保留几份结果（单测用）。 */
        internal fun sizeForTest(): Int = entries.size
    }

    /**
     * [heightPx] 传正文可视高度；内部会按每页实测最高行保留 0.5 行余量给页底，
     * 兼顾不裁切/不压页脚与紧凑的页底视觉留白。
     *
     * [imageSource] 不为空时，章内插图会按「单独成页」插进分页结果（书内插图以前
     * 被解析层直接丢掉，所以一页都看不到）。图片**不占正文字符**：文本页范围与
     * 章内偏移口径完全不变，跨端 locator 不受影响。
     *
     * 页面内不再允许上下滚动：真实分页算不出可用页时按 `PageTextStyle` 的行高 /
     * 页高保守估算切页，每一页都保证装得下，绝不退化成一整章一页。
     *
     * [isCancelled]：阻塞分页期间的取消信号（调用方传 `{ !coroutineContext.isActive }`）。
     * 每章测量前、每页切页前都会检查，取消后立刻返回 [Result.cancelled] 的空结果，
     * 不写缓存也不把半份排版交回 UI（P2-17）。
     */
    fun paginate(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
        imageSource: BookImageSource? = null,
        isCancelled: () -> Boolean = { false },
    ): Result {
        val safeWidth = widthPx.coerceAtLeast(1)
        val safeHeight = heightPx.coerceAtLeast(1)
        val startedAtNanos = System.nanoTime()
        // ① 落盘缓存命中：二次打开直接还原页蓝图，不重跑 StaticLayout（基线 5449ms）。
        if (isCancelled()) return cancelledResult()
        val cached = cachedPagination(chapters, safeWidth, safeHeight, style, imageSource)
        if (cached != null) {
            logPagination(
                "cache-hit", cached, style, safeWidth, safeHeight,
                elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000,
                chapterCount = chapters.size,
            )
            return cached
        }
        val result = try {
            paginateFresh(chapters, safeWidth, safeHeight, style, imageSource, isCancelled)
        } catch (e: PaginationCancelled) {
            logPagination(
                "cancelled", null, style, safeWidth, safeHeight,
                elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000,
                chapterCount = chapters.size,
            )
            return cancelledResult()
        }
        // 分页耗时只算测量本身：写盘时间不属于「开书要等的排版」。
        val freshElapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000
        // ② 首次分页成功后写缓存；降级结果（估算切页）与「整章一页」不落盘。
        persistPagination(chapters, safeWidth, safeHeight, style, imageSource, result)
        logPagination(
            "paginate", result, style, safeWidth, safeHeight,
            elapsedMs = freshElapsedMs,
            chapterCount = chapters.size,
        )
        return result
    }

    /**
     * 取消后的空结果：pages 为空，调用方必须整份丢弃（不 memo、不落盘、不换页）。
     * 行高留 0：这份结果不进排版、不进缓存，不去碰 StaticLayout（也让 JVM 单测能直接验证）。
     */
    private fun cancelledResult(): Result = Result(
        pages = emptyList(),
        chapterStartPage = emptyList(),
        lineHeightPx = 0f,
        cancelled = true,
    )

    /**
     * 缓存查询（分页入口的第一步）：命中返回还原好的页，任何不可用都返回 null = 去现算。
     * 单独拆出来是为了 JVM 单测能绕过 StaticLayout，直接验证「写盘 → 命中 → 还原」接线。
     */
    internal fun cachedPagination(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
        imageSource: BookImageSource?,
    ): Result? {
        val cache = diskCache ?: return null
        val key = cacheKeyFor(chapters, widthPx, heightPx, style, imageSource) ?: return null
        val snapshot = runCatching { cache.load(key) }.getOrNull() ?: return null
        return runCatching { restoreSnapshot(chapters, snapshot) }.getOrNull()
    }

    /**
     * 分页成功后写盘。降级结果（估算切页）、退化整章页、无书身份的 chapters 一律不写；
     * 返回是否真的写成功（分页本身不依赖结果，写失败只影响下次打开的速度）。
     */
    internal fun persistPagination(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
        imageSource: BookImageSource?,
        result: Result,
    ): Boolean {
        if (result.degraded || result.pages.isEmpty()) return false
        if (hasWholeChapterPages(result.pages, chapters, widthPx, heightPx, style)) return false
        val cache = diskCache ?: return false
        val key = cacheKeyFor(chapters, widthPx, heightPx, style, imageSource) ?: return false
        return runCatching {
            cache.save(key, result.lineHeightPx, chapters.size, snapshotRecords(result.pages))
        }.getOrDefault(false)
    }

    /**
     * 真实分页（逐章测量 + 排页）。只在缓存 miss 时跑；结果装配与「缓存还原」共用
     * [assemblePages]，因此落盘再还原与现算产出的 ReaderPage 逐项一致。
     */
    private fun paginateFresh(
        chapters: List<ParsedChapter>,
        safeWidth: Int,
        safeHeight: Int,
        style: PageTextStyle,
        imageSource: BookImageSource?,
        isCancelled: () -> Boolean = { false },
    ): Result {
        // 进入现算前再检查一次：缓存未命中时这里离入口最近，取消后一行都不排。
        if (isCancelled()) throw PaginationCancelled()
        val lineHeight = style.lineHeightPx(safeWidth)
        // 页底余量不再用「纯汉字探针」估：同一页里混排西文/emoji 时 fallback 字体行高更高，
        // 固定探针会低估，最后一行就被页脚裁掉。余量在 pageRanges 里按每页实际最高行算。
        val paginateHeight = safeHeight
        // 插图最高占版心 85%，留一行页眉/页码的呼吸位；再高就只能按高度等比缩窄。
        // 预算收敛到 imagePageHeightBudget：小视口 / 大字号下也不会算出一条高过版心的图。
        val maxImageHeight = imagePageHeightBudget(safeHeight)

        // 先逐章测量。链接要把 anchor 偏移解析成全书页号，所以页范围必须先全部算好。
        //
        // 章节之间互不依赖：每章的 StaticLayout/TextPaint 都是 `buildLayout` 里新建的
        // （`PageTextStyle.newPaint()` 每次调用一个新实例），Typeface 只读共享，
        // 插图尺寸由 BookImageSource 内部的锁串行化 → 按章分片并行测量是安全的。
        // 线程数受控（[paginationThreadCount]：4 核机只开 2 个测量线程，实测 4 线程
        // 会与 UI/ART 抢核反而更慢，见 docs/AGENT-ANDROID-EINK-REPORT.md）。
        val parallelism = paginationThreadCount(
            Runtime.getRuntime().availableProcessors(),
            chapters.size,
        )
        val layoutStartedAtNanos = System.nanoTime()
        val chapterWork = mapChapters(chapters.size, parallelism, isCancelled) { chapterIndex ->
            safeLayoutChapterWork(
                chapter = chapters[chapterIndex],
                imageSource = imageSource,
                width = safeWidth,
                height = paginateHeight,
                maxImageHeight = maxImageHeight,
                style = style,
                lineHeightPx = lineHeight,
                isCancelled = isCancelled,
            )
        }
        val layoutElapsedMs = (System.nanoTime() - layoutStartedAtNanos) / 1_000_000
        // 并行结果按下标回填：装配顺序、页号、链接与 anchor 换算与串行路径逐项一致。
        val chapterRanges = ArrayList<List<Pair<Int, Int>>>(chapterWork.size)
        val chapterSpecs = ArrayList<List<PageSpec>>(chapterWork.size)
        // 占位符插图（正文里已有 1 个 U+FFFC 的条目型插图）原地渲染：尺寸由这里算好，
        // 测量与渲染共用同一份；没有占位符的图（data URI）仍走插图页。
        val chapterInline = ArrayList<Map<Int, InlineImage>>(chapterWork.size)
        // 有任何一章退到「保守估算切页」就算降级：降级结果不写缓存。
        var degraded = false
        for (work in chapterWork) {
            if (work.degraded) degraded = true
            chapterInline.add(work.inline)
            chapterRanges.add(work.ranges)
            // 兜底：插图读不出来（文件缺失 / 非 EPUB）时也要留一页，否则这一章会从目录里消失。
            chapterSpecs.add(work.specs.ifEmpty { listOf(PageSpec(0 to 0)) })
        }
        val assembleStartedAtNanos = System.nanoTime()
        val assembled = assemblePages(chapters, chapterSpecs, chapterInline, lineHeight, degraded, isCancelled)
        logPaginationPhase(
            layoutElapsedMs = layoutElapsedMs,
            assembleElapsedMs = (System.nanoTime() - assembleStartedAtNanos) / 1_000_000,
            chapters = chapters.size,
            pages = assembled.pages.size,
            threads = parallelism,
        )
        return assembled
    }

    /**
     * 现算两段耗时的调试日志（`adb shell setprop log.tag.BookselfPager DEBUG` 才输出）：
     * 逐章测量（含 StaticLayout）与页装配分开记，调参时才知道该动哪一段。
     */
    private fun logPaginationPhase(
        layoutElapsedMs: Long,
        assembleElapsedMs: Long,
        chapters: Int,
        pages: Int,
        threads: Int,
    ) {
        if (!pagerDebugEnabled()) return
        android.util.Log.d(
            "BookselfPager",
            "paginate-phases layoutMs=$layoutElapsedMs assembleMs=$assembleElapsedMs " +
                "chapters=$chapters pages=$pages threads=$threads",
        )
    }

    /** `adb shell setprop log.tag.BookselfPager DEBUG` 打开的分页调试开关（JVM 单测安全）。 */
    private fun pagerDebugEnabled(): Boolean = runCatching {
        android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)
    }.getOrDefault(false)

    /**
     * 新旧页划分对比开关（独立 tag）：对比要把每章多排一遍，不能和耗时常开日志绑在一起。
     * `adb shell setprop log.tag.BookselfPagerDiff DEBUG` 才执行。
     */
    private fun pagerDiffDebugEnabled(): Boolean = runCatching {
        android.util.Log.isLoggable("BookselfPagerDiff", android.util.Log.DEBUG)
    }.getOrDefault(false)

    /**
     * 分页降级警告：非取消异常被降级为「保守估算切页」时必须留痕（否则线上只看到
     * 页数异常 + 永不落盘，却查不到原因）。`Log.w` 常开；DEBUG 开关打开时带堆栈，
     * 正式包只留一行摘要。`android.util.Log` 在 JVM 单测不可用，整条日志包在
     * runCatching 里——日志不能把分页打挂。
     */
    private fun logPaginationDegraded(stage: String, chapterTitle: String, error: Exception) {
        runCatching {
            val title = chapterTitle.take(16)
            if (android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                android.util.Log.w("BookselfPager", "paginate-degraded stage=$stage ch=$title", error)
            } else {
                android.util.Log.w(
                    "BookselfPager",
                    "paginate-degraded stage=$stage ch=$title " +
                        "error=${error.javaClass.simpleName}: ${error.message}",
                )
            }
        }
    }

    /**
     * 调试用：同一章文本分别按「新自适应窗口」与「旧固定 1200 窗口（无上限翻倍）」
     * 排一遍，对比页数与每页范围，写一条 `pagination-diff` 日志。
     *
     * 仅在 `BookselfPagerDiff` DEBUG 开关打开时执行（分页会多排一遍，只在设备对比时用）。
     * 纯 JVM 单测跑不了真实 StaticLayout，所以「新旧页划分是否逐字符一致」只能靠
     * 设备日志回答；窗口循环本身的页划分一致性由 `paginateRanges(legacyFixedWindow=true)`
     * 的纯逻辑用例覆盖。
     */
    private fun logPageRangeDiff(
        chapter: ParsedChapter,
        inline: Map<Int, InlineImage>,
        current: List<Pair<Int, Int>>,
        width: Int,
        height: Int,
        style: PageTextStyle,
        lineHeightPx: Float,
        isCancelled: () -> Boolean,
    ) {
        val legacy = try {
            pageRanges(
                text = chapter.text,
                style = style,
                width = width,
                height = height,
                imageBoxes = inlineImageBoxes(inline),
                lineHeightPx = lineHeightPx,
                isCancelled = isCancelled,
                legacyFixedWindow = true,
            )
        } catch (e: PaginationCancelled) {
            throw e
        } catch (e: Exception) {
            // 对比只是调试读数：旧窗口排失败不影响本次真实结果。
            return
        }
        var diffPages = 0
        var firstDiff = -1
        val shared = minOf(current.size, legacy.size)
        for (index in 0 until shared) {
            if (current[index] != legacy[index]) {
                diffPages += 1
                if (firstDiff < 0) firstDiff = index
            }
        }
        diffPages += abs(current.size - legacy.size)
        // 无损检查：页范围必须首尾相接、覆盖整章。任何一步丢字都会在这里暴露。
        var lossless = true
        var cursor = 0
        for ((start, end) in current) {
            if (start != cursor || end <= start || end > chapter.text.length) {
                lossless = false
                break
            }
            cursor = end
        }
        if (cursor != chapter.text.length) lossless = false
        val detail = if (firstDiff >= 0) {
            val newRange = current[firstDiff]
            val oldRange = legacy[firstDiff]
            val newText = chapter.text.substring(newRange.first, newRange.second)
                .replace('\n', '⏎')
                .take(20)
            " firstDiffPage=${firstDiff + 1} new=[${newRange.first},${newRange.second}) " +
                "old=[${oldRange.first},${oldRange.second}) newText=$newText"
        } else {
            ""
        }
        android.util.Log.d(
            "BookselfPagerDiff",
            "pagination-diff ch=${chapter.title.take(16)} chars=${chapter.text.length} " +
                "newPages=${current.size} oldPages=${legacy.size} " +
                "samePages=${current == legacy} diffPages=$diffPages lossless=$lossless$detail",
        )
    }

    /**
     * 一章的「测量 + 排页规格」：并行分片的最小工作单元。
     *
     * 任何没预料到的测量异常都退回这一章的保守估算（与串行路径的降级同一口径），
     * 既不让整本书排版失败，也不把结果写进缓存（`degraded = true`）。
     */
    private fun safeLayoutChapterWork(
        chapter: ParsedChapter,
        imageSource: BookImageSource?,
        width: Int,
        height: Int,
        maxImageHeight: Int,
        style: PageTextStyle,
        lineHeightPx: Float,
        isCancelled: () -> Boolean,
    ): ChapterWork = try {
        layoutChapterWork(chapter, imageSource, width, height, maxImageHeight, style, lineHeightPx, isCancelled)
    } catch (e: PaginationCancelled) {
        throw e
    } catch (e: Exception) {
        // 不能静默降级：非取消异常会让这一章退回估算切页（页数与正常路径不同，
        // 且 degraded 结果永不落盘）——线上必须能查到是哪一章、什么异常。
        logPaginationDegraded("layout-chapter", chapter.title, e)
        val ranges = estimateFallbackRanges(chapter, width, height, style)
        // 降级也要保留占位符插图尺寸：否则正文里的 U+FFFC 不再挂 ImageSpan，
        // 这一章的插图会整章消失（正常路径不会）。尺寸探不出来时才退回空表。
        val inline = runCatching {
            inlinePlaceholderImages(chapter, imageSource, width, height, style, emptySet())
        }.getOrDefault(emptyMap())
        val specs = runCatching {
            buildPageSpecs(
                ranges,
                chapter.images.filterNot { image -> inline.containsKey(image.offset) },
                imageSource,
                width,
                maxImageHeight,
                style,
            )
        }.getOrNull().orEmpty().ifEmpty { listOf(PageSpec(0 to 0)) }
        ChapterWork(ranges, inline, specs, degraded = true)
    }

    /** 一章的测量产物：正文页范围、行内图尺寸、页规格（插图页已插好）。 */
    private data class ChapterWork(
        val ranges: List<Pair<Int, Int>>,
        val inline: Map<Int, InlineImage>,
        val specs: List<PageSpec>,
        val degraded: Boolean,
    )

    private fun layoutChapterWork(
        chapter: ParsedChapter,
        imageSource: BookImageSource?,
        width: Int,
        height: Int,
        maxImageHeight: Int,
        style: PageTextStyle,
        lineHeightPx: Float,
        isCancelled: () -> Boolean,
    ): ChapterWork {
        val text = layoutChapterText(
            chapter = chapter,
            imageSource = imageSource,
            width = width,
            height = height,
            style = style,
            lineHeightPx = lineHeightPx,
            isCancelled = isCancelled,
        )
        val inline = text.inline
        val specs = buildPageSpecs(
            text.ranges,
            chapter.images.filterNot { image -> inline.containsKey(image.offset) },
            imageSource,
            width,
            maxImageHeight,
            style,
        ).ifEmpty { listOf(PageSpec(0 to 0)) }
        return ChapterWork(text.ranges, inline, specs, text.degraded)
    }

    /** 一章的正文页划分 + 行内图尺寸（现算路径的唯一入口）。 */
    private data class ChapterTextLayout(
        val ranges: List<Pair<Int, Int>>,
        val inline: Map<Int, InlineImage>,
        val degraded: Boolean,
    )

    /**
     * 一章的正文页划分。行内图分两次定尺寸：
     *  ① 先全部按「与正文同页 58%」排一遍，拿到**真实页范围**；
     *  ② 从页范围反推真正独占一页的插图（[fullPageImageOffsets]），只把这些放宽到 85%
     *     再排一遍；
     *  ③ 复核：放大后若又有正文挤进同一页（这页不再是纯图页），立刻回落到 58% 再排。
     *
     * 「与正文同页 ≤ 58%」因此是最终状态的硬不变量：第五章那种「章首肖像 + 正文同页」
     * 的图永远不会被放大，纯插图页也不会被压成 58%。轮数上限 [FULL_PAGE_IMAGE_LAYOUT_PASSES]，
     * 收敛不了就停在最后一次结果上（此时上面的复核只收不放，只会更保守）。
     *
     * 只有带占位符插图的章节才会多排一轮；纯文字章仍是一次 StaticLayout 到底。
     */
    private fun layoutChapterText(
        chapter: ParsedChapter,
        imageSource: BookImageSource?,
        width: Int,
        height: Int,
        style: PageTextStyle,
        lineHeightPx: Float,
        isCancelled: () -> Boolean,
    ): ChapterTextLayout {
        var fullPage: Set<Int> = emptySet()
        var inline = inlinePlaceholderImages(chapter, imageSource, width, height, style, fullPage)
        // 纯图版章：没有正文页，只有插图页（走 planImagePages 的 85% 预算）。
        if (chapter.text.isEmpty()) return ChapterTextLayout(emptyList(), inline, degraded = false)
        // 取消信号必须穿透出去：runCatching 会把 CancellationException 当成测量失败吞掉。
        var ranges = measureChapterRanges(chapter, inline, width, height, style, lineHeightPx, isCancelled)
            ?: return ChapterTextLayout(estimateFallbackRanges(chapter, width, height, style), inline, true)
        if (inline.isNotEmpty()) {
            var passes = 0
            while (passes < FULL_PAGE_IMAGE_LAYOUT_PASSES) {
                val next = fullPageImageOffsets(chapter.text, ranges, inline.keys)
                if (next == fullPage) break
                fullPage = next
                inline = inlinePlaceholderImages(chapter, imageSource, width, height, style, fullPage)
                ranges = measureChapterRanges(chapter, inline, width, height, style, lineHeightPx, isCancelled)
                    ?: return ChapterTextLayout(
                        estimateFallbackRanges(chapter, width, height, style), inline, true,
                    )
                passes += 1
            }
            // 复核：85% 的图必须真的在纯图页上。重排后页边界可能整体平移，只收不放。
            val confirmed = fullPageImageOffsets(chapter.text, ranges, inline.keys)
            if (confirmed != fullPage) {
                fullPage = fullPage.intersect(confirmed)
                inline = inlinePlaceholderImages(chapter, imageSource, width, height, style, fullPage)
                ranges = measureChapterRanges(chapter, inline, width, height, style, lineHeightPx, isCancelled)
                    ?: return ChapterTextLayout(
                        estimateFallbackRanges(chapter, width, height, style), inline, true,
                    )
            }
        }
        // debug：同一章按旧固定窗口再排一遍，对比页划分（只有开 BookselfPagerDiff DEBUG 才跑）。
        if (pagerDiffDebugEnabled()) {
            logPageRangeDiff(chapter, inline, ranges, width, height, style, lineHeightPx, isCancelled)
        }
        return ChapterTextLayout(ranges, inline, degraded = false)
    }

    /** 真实页范围；整章连一行都量不出来（异常）时返回 null，交给保守估算。 */
    private fun measureChapterRanges(
        chapter: ParsedChapter,
        inline: Map<Int, InlineImage>,
        width: Int,
        height: Int,
        style: PageTextStyle,
        lineHeightPx: Float,
        isCancelled: () -> Boolean,
    ): List<Pair<Int, Int>>? {
        if (chapter.text.isEmpty()) return emptyList()
        return try {
            pageRanges(
                chapter.text,
                style,
                width,
                height,
                inlineImageBoxes(inline),
                lineHeightPx = lineHeightPx,
                isCancelled = isCancelled,
            ).takeIf { it.isNotEmpty() }
        } catch (e: PaginationCancelled) {
            throw e
        } catch (e: Exception) {
            // 不能静默降级：真实测量失败会让这一章退回「保守估算切页」，页数与正常路径
            // 不同且 degraded 永不落盘。留一条 warning（runCatching 保证 JVM 单测安全）。
            logPaginationDegraded("measure-chapter", chapter.title, e)
            null
        }
    }

    /**
     * 保守估算切页（真实测量失败时的降级路径）：页面内已经不允许滚动，整章一页必然丢字，
     * 估算切页至少保证每页装得下。
     */
    private fun estimateFallbackRanges(
        chapter: ParsedChapter,
        width: Int,
        height: Int,
        style: PageTextStyle,
    ): List<Pair<Int, Int>> {
        val lineHeight = style.lineHeightPx(width)
        return estimateRanges(
            text = chapter.text,
            widthPx = width,
            // 与 lastFittingLine 的 0.5 行余量同口径：估算也按扣掉 0.5 行后的高度算行容量。
            heightPx = (height - bottomReservePx(lineHeight)).toInt().coerceAtLeast(1),
            lineHeightPx = lineHeight,
            style = style,
        )
    }

    /**
     * 页装配：章节页规格 → ReaderPage（含链接页号换算）。现算与「缓存还原」共用这一个
     * 函数，保证两条路径逐项一致（正文、链接、页内插图、chapterStartPage 都不会分叉）。
     */
    private fun assemblePages(
        chapters: List<ParsedChapter>,
        chapterSpecs: List<List<PageSpec>>,
        chapterInline: List<Map<Int, InlineImage>>,
        lineHeight: Float,
        degraded: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): Result {
        val chapterStartPage = ArrayList<Int>(chapters.size)
        // 每章的「文本页下标 → 全书页号」；插图页插在中间，链接/锚点必须按它换算。
        val chapterTextPages = ArrayList<List<Int>>(chapters.size)
        // 章内文本页范围（= 测量结果），anchor 偏移落页就靠它。
        val chapterRanges = ArrayList<List<Pair<Int, Int>>>(chapters.size)
        var running = 0
        for (specs in chapterSpecs) {
            chapterStartPage.add(running)
            val textPages = ArrayList<Int>()
            specs.forEachIndexed { index, spec -> if (spec.range != null) textPages.add(running + index) }
            chapterTextPages.add(textPages)
            chapterRanges.add(specs.mapNotNull { it.range })
            running += specs.size
        }

        fun pageIndexFor(chapter: Int, offset: Int): Pair<Int, Int>? {
            if (chapter !in chapterRanges.indices) return null
            val ranges = chapterRanges[chapter]
            if (ranges.isEmpty()) return null
            val hit = ranges.indexOfFirst { offset >= it.first && offset < it.second }
            val index = if (hit >= 0) hit else ranges.lastIndex
            val global = chapterTextPages[chapter].getOrNull(index) ?: return null
            return global to (offset - ranges[index].first).coerceAtLeast(0)
        }

        val pages = ArrayList<ReaderPage>()
        for ((chapterIndex, chapter) in chapters.withIndex()) {
            // 装配阶段也按章检查：长章节的页循环在 pageRanges 里已细到每页一次。
            if (isCancelled()) throw PaginationCancelled()
            val specs = chapterSpecs[chapterIndex]
            val count = specs.size.coerceAtLeast(1)
            val inline = chapterInline.getOrNull(chapterIndex).orEmpty()
            for ((pageInChapter, spec) in specs.withIndex()) {
                val range = spec.range
                val pageLinks = ArrayList<PageLink>()
                if (range != null) {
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
                                footnote = link.footnote,
                                icon = link.icon,
                            )
                        )
                    }
                }
                pages.add(
                    ReaderPage(
                        chapterIndex = chapterIndex,
                        chapterTitle = chapter.title,
                        pageInChapter = pageInChapter,
                        pagesInChapter = count,
                        text = if (range != null) chapter.text.substring(range.first, range.second) else "",
                        links = pageLinks,
                        chapterKey = chapter.key.ifBlank { "idx/$chapterIndex" },
                        chapterStartOffset = range?.first ?: spec.imageOffset,
                        images = spec.images.ifEmpty {
                            // 文本页：把落在本页范围里的占位符插图挂上（index = 页内偏移）。
                            if (range == null) {
                                emptyList()
                            } else {
                                inline.entries
                                    .filter { it.key >= range.first && it.key < range.second }
                                    .map { (offset, inlineImage) ->
                                        PageImage(
                                            index = offset - range.first,
                                            entry = inlineImage.image.entry,
                                            inline = inlineImage.image.inline,
                                            widthPx = inlineImage.widthPx,
                                            heightPx = inlineImage.attachmentHeightPx,
                                            imageHeightPx = inlineImage.imageHeightPx,
                                            imageWidthPx = inlineImage.imageWidthPx,
                                            caption = inlineImage.caption,
                                        )
                                    }
                            }
                        },
                    )
                )
            }
        }
        return Result(pages, chapterStartPage, lineHeight, degraded)
    }

    /**
     * 落盘缓存 key：书文件身份（同一本书 + 同一个文件）+ 全部排版参数。
     * 手写章节（无 [ParsedChapter.source]）或一份 chapters 混了多个来源时返回 null（不缓存）。
     */
    private fun cacheKeyFor(
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
        imageSource: BookImageSource?,
    ): PaginationCache.Key? {
        val identity = chapters.firstOrNull()?.source ?: return null
        if (chapters.any { it.source != identity }) return null
        return style.cacheKey(identity, widthPx, heightPx, imageSource != null)
    }

    /** 页蓝图写盘用：只存偏移和尺寸，不存正文（正文按偏移从当前解析结果切出来）。 */
    private fun snapshotRecords(pages: List<ReaderPage>): List<PaginationCache.PageRecord> =
        pages.map { page ->
            PaginationCache.PageRecord(
                chapterKey = page.chapterKey,
                start = page.chapterStartOffset,
                length = page.text.length,
                // 整章页只允许是「分页进行中」的临时状态：永远不落盘。
                wholeChapter = false,
                imagePage = page.isImagePage,
                imageOffset = if (page.isImagePage) page.chapterStartOffset else 0,
                images = page.images.map { image ->
                    PaginationCache.ImageRecord(
                        index = image.index,
                        entry = image.entry,
                        caption = image.caption,
                        widthPx = image.widthPx,
                        heightPx = image.heightPx,
                        imageWidthPx = image.imageWidthPx,
                        imageHeightPx = image.imageHeightPx,
                    )
                },
            )
        }

    /**
     * 缓存还原：把页蓝图重新装配成 [Result]。任何一项与当前正文对不上（章节 key 变了、
     * 页范围不再首尾相接覆盖整章、插图偏移不是 U+FFFC、整章页标记）都返回 null = miss。
     *
     * 这里**不创建 StaticLayout**：正文按偏移 substring，链接按同一套规则重新裁剪，
     * 插图尺寸直接用分页时算好的值。二次打开因此是 O(页数) 的字符串切片。
     */
    internal fun restoreSnapshot(
        chapters: List<ParsedChapter>,
        snapshot: PaginationCache.Snapshot,
    ): Result? {
        if (chapters.isEmpty() || snapshot.pages.isEmpty()) return null
        if (snapshot.chapterCount != chapters.size) return null
        val keys = chapters.mapIndexed { index, chapter ->
            chapter.key.ifBlank { "idx/$index" }
        }
        // 章节 key 必须唯一，否则无法把页可靠映射回章。
        if (keys.distinct().size != keys.size) return null
        val indexByKey = keys.indices.associateBy { keys[it] }
        val specs = List(chapters.size) { ArrayList<PageSpec>() }
        var lastChapter = -1
        for (record in snapshot.pages) {
            val chapterIndex = indexByKey[record.chapterKey] ?: return null
            if (chapterIndex < lastChapter || chapterIndex > lastChapter + 1) return null
            lastChapter = chapterIndex
            // 整章页不许落盘：出现即视为损坏（宁可按 miss 重排）。
            if (record.wholeChapter) return null
            val chapter = chapters[chapterIndex]
            if (record.imagePage) {
                if (record.images.size != 1) return null
                if (record.length != 0) return null
                // 居中插图页：章内偏移处不能是占位符（那是文本页内嵌图），且必须真有这张图。
                if (chapter.text.getOrNull(record.imageOffset) == '\uFFFC') return null
                val parsed = chapter.images.firstOrNull { it.offset == record.imageOffset } ?: return null
                val image = record.images.first()
                if (image.entry != parsed.entry) return null
                specs[chapterIndex].add(
                    PageSpec(
                        range = null,
                        images = listOf(
                            PageImage(
                                index = 0,
                                entry = image.entry,
                                inline = parsed.inline,
                                widthPx = image.widthPx,
                                heightPx = image.heightPx,
                                imageHeightPx = image.imageHeightPx,
                                imageWidthPx = image.imageWidthPx,
                                caption = image.caption,
                            )
                        ),
                        imageOffset = record.imageOffset,
                    )
                )
            } else {
                val start = record.start
                val length = record.length
                if (start < 0 || length < 0) return null
                if (start > chapter.text.length || start + length > chapter.text.length) return null
                // 空章节的兜底页（0..0）之外，文本页不允许是空页。
                if (length == 0 && chapter.text.isNotEmpty()) return null
                val previousEnd = specs[chapterIndex].asReversed()
                    .firstOrNull { it.range != null }?.range?.second ?: 0
                // 文本页必须首尾相接覆盖整章（分页器保证；不满足说明缓存与当前正文不一致）。
                if (start != previousEnd) return null
                val pageImages = ArrayList<PageImage>(record.images.size)
                for (image in record.images) {
                    if (image.index < 0 || image.index >= length) return null
                    val offset = start + image.index
                    val parsed = chapter.images.firstOrNull { it.offset == offset } ?: return null
                    if (chapter.text.getOrNull(offset) != '\uFFFC') return null
                    if (image.entry != parsed.entry) return null
                    pageImages.add(
                        PageImage(
                            index = image.index,
                            entry = parsed.entry,
                            inline = parsed.inline,
                            widthPx = image.widthPx,
                            heightPx = image.heightPx,
                            imageHeightPx = image.imageHeightPx,
                            imageWidthPx = image.imageWidthPx,
                            caption = image.caption,
                        )
                    )
                }
                specs[chapterIndex].add(PageSpec(start to start + length, images = pageImages))
            }
        }
        // 每个字都必须在某一页上：最后一个章节的下标必须是最后一章，且每章都有页。
        if (lastChapter != chapters.lastIndex) return null
        for ((index, chapter) in chapters.withIndex()) {
            val chapterSpecs = specs[index]
            if (chapterSpecs.isEmpty()) return null
            val ranges = chapterSpecs.mapNotNull { it.range }
            if (chapter.text.isEmpty()) {
                // 空章节只允许 0..0 的兜底文本页（或纯插图页）。
                if (ranges.any { it.first != 0 || it.second != 0 }) return null
                continue
            }
            if (ranges.isEmpty()) return null
            if (ranges.first().first != 0) return null
            if (ranges.last().second != chapter.text.length) return null
            if (ranges.zipWithNext().any { (left, right) -> left.second != right.first }) return null
        }
        return assemblePages(
            chapters = chapters,
            chapterSpecs = specs,
            chapterInline = List(chapters.size) { emptyMap<Int, InlineImage>() },
            lineHeight = snapshot.lineHeightPx,
        )
    }

    /**
     * 防「整章一页」落盘：一章只有一页、页文本却是整章正文、且字数明显超过单页容量
     * （估算容量 ×2）时，视为退化的整章页，不写缓存。
     */
    private fun hasWholeChapterPages(
        pages: List<ReaderPage>,
        chapters: List<ParsedChapter>,
        widthPx: Int,
        heightPx: Int,
        style: PageTextStyle,
    ): Boolean {
        val charactersPerLine = (widthPx.toFloat() / style.textSizePx.coerceAtLeast(1f)).toInt().coerceAtLeast(1)
        val lineHeight = style.textSizePx * style.effectiveLineSpacingMultiplier
        val linesPerPage = (heightPx.toFloat() / lineHeight.coerceAtLeast(1f)).toInt().coerceAtLeast(1)
        val capacity = charactersPerLine.toLong() * linesPerPage
        val byChapter = pages.groupBy { it.chapterIndex }
        for ((index, chapter) in chapters.withIndex()) {
            val chapterPages = byChapter[index] ?: continue
            if (chapterPages.size != 1) continue
            if (chapter.text.isEmpty()) continue
            val page = chapterPages[0]
            if (page.text.length == chapter.text.length && chapter.text.length.toLong() > capacity * 2) {
                return true
            }
        }
        return false
    }

    private fun logPagination(
        tag: String,
        result: Result?,
        style: PageTextStyle,
        width: Int,
        height: Int,
        elapsedMs: Long = -1,
        chapterCount: Int = 0,
    ) {
        // 日志只用于调试读数：`android.util.Log` 在 JVM 单测里不可用，
        // 日志开关本身不能把分页打挂（分页结果与它无关）。
        if (!pagerDebugEnabled()) return
        val pages = result?.pages.orEmpty()
        android.util.Log.d(
            "BookselfPager",
            "$tag elapsedMs=$elapsedMs chapters=$chapterCount typeface=${style.typeface} px=${style.textSizePx} " +
                "lineHeight=${result?.lineHeightPx ?: 0f} " +
                "height=$height width=$width eInk=${style.eInk} just=${style.effectiveJustify} " +
                "ls=${style.effectiveLetterSpacingEm} mult=${style.effectiveLineSpacingMultiplier} " +
                "pages=${pages.size} imagePages=${pages.count { page -> page.isImagePage }} " +
                "tinyPages=${pages.count { page -> page.text.length in 1..40 }} " +
                "sampleTiny=" + pages.filter { page -> page.text.length in 1..40 }
                    .take(8)
                    .joinToString("|") { page ->
                        "ch${page.chapterIndex}/p${page.pageInChapter}:${page.text.length}:" +
                            page.text.replace('\n', '⏎').take(24) +
                            ":imgs${page.images.size}"
                    },
        )
    }

    /** 一页的构成：文本范围（插图页为 null）或一张插图。 */
    private data class PageSpec(
        val range: Pair<Int, Int>?,
        val images: List<PageImage> = emptyList(),
        val imageOffset: Int = 0,
    )

    /**
     * 文本页 + 插图页的排列：插图挂在「包含它字符偏移的那一页」之后；
     * 偏移正好落在页首（章首、段落开头）时挂在那一页之前，图在正文之上更自然。
     *
     * 尺寸测量（IO/解码头部）与排页（纯函数 planImagePages）分开：排页规则可以
     * 在 JVM 单测里回归，小视口 / 大字号下的高度预算也不会和渲染各算一套。
     */
    private fun buildPageSpecs(
        ranges: List<Pair<Int, Int>>,
        rawImages: List<ParsedImage>,
        imageSource: BookImageSource?,
        maxWidth: Int,
        maxHeight: Int,
        style: PageTextStyle,
    ): List<PageSpec> {
        if (ranges.isEmpty() && rawImages.isEmpty()) return listOf(PageSpec(0 to 0))
        val inserts = MutableList(ranges.size + 1) { ArrayList<PageSpec>() }
        if (imageSource != null) {
            // 量不到尺寸（SVG / 坏条目 / 缺文件）的图不排页：否则每张坏图都变成空白页。
            val measured = rawImages.mapNotNull { image ->
                imageSource.intrinsicSize(image.entry, image.inline)?.let { size ->
                    MeasuredImage(image, size)
                }
            }
            val sources = measured.map { image ->
                val caption = image.image.caption?.trim()?.takeIf { it.isNotEmpty() }
                val captionHeight = caption?.let { style.captionBlockHeight(it, maxWidth, maxHeight) } ?: 0
                // 有图注时附件宽度取整栏（与 iOS `combinedSize = max(imageWidth, captionWidth)` 一致），
                // 图注按整栏居中，短图也不会把图注挤成很多行。
                PlannedImageSource(
                    offset = image.image.offset,
                    intrinsic = image.size,
                    caption = caption,
                    captionHeightPx = captionHeight,
                    captionWidthPx = if (caption != null) maxWidth else 0,
                )
            }
            val plan = planImagePages(
                ranges = ranges,
                images = sources,
                maxWidth = maxWidth,
                maxHeight = maxHeight,
            )
            for (page in plan) {
                val image = measured.getOrNull(page.sourceIndex)?.image ?: continue
                inserts[page.insertIndex].add(
                    PageSpec(
                        range = null,
                        images = listOf(
                            PageImage(
                                entry = image.entry,
                                inline = image.inline,
                                widthPx = page.widthPx,
                                heightPx = page.heightPx,
                                imageHeightPx = page.imageHeightPx,
                                imageWidthPx = page.imageWidthPx,
                                caption = sources.getOrNull(page.sourceIndex)?.caption,
                            )
                        ),
                        imageOffset = page.offset,
                    )
                )
            }
        }
        val specs = ArrayList<PageSpec>(ranges.size + inserts.sumOf { it.size })
        for (index in 0..ranges.size) {
            specs.addAll(inserts[index])
            if (index < ranges.size) specs.add(PageSpec(ranges[index]))
        }
        return specs
    }

    /**
     * 占位符插图：正文对应位置已经是 1 个 U+FFFC 的图。返回 章内偏移 → 已测尺寸。
     * 量不到尺寸时给 0×0：渲染层会用隐形占位把 U+FFFC 藏起来，不会画出豆腐块。
     *
     * 图注并进同一个 attachment：测量用的 ImageSpan 高度 = 位图高度 + 图注高度，
     * 所以图片和图注永远落在同一页、同一行，跨页拆分从结构上不可能发生。
     *
     * [maxHeight] 是**正文版心高度**（不是插图页 85% 预算）：行内图必须给同页正文
     * 留位置，高度上限见 [inlineImageHeightBudget]。
     *
     * [fullPageOffsets]：分页反推出的「这一页只有图 / 图注」的插图偏移（见
     * [fullPageImageOffsets]）。只有这些图会拿到 85% 的整页预算，其余仍是 58%。
     */
    private fun inlinePlaceholderImages(
        chapter: ParsedChapter,
        imageSource: BookImageSource?,
        maxWidth: Int,
        maxHeight: Int,
        style: PageTextStyle,
        fullPageOffsets: Set<Int> = emptySet(),
    ): Map<Int, InlineImage> {
        if (chapter.images.isEmpty()) return emptyMap()
        val result = HashMap<Int, InlineImage>()
        for (image in chapter.images) {
            if (image.offset !in chapter.text.indices) continue
            if (chapter.text[image.offset] != '\uFFFC') continue
            val caption = image.caption?.trim()?.takeIf { it.isNotEmpty() }
            // 图注占位高度与渲染层共用同一份 captionLayout 规则（含间距、45% 页高上限）。
            val captionHeight = caption?.let { style.captionBlockHeight(it, maxWidth, maxHeight) } ?: 0
            val size = imageSource?.intrinsicSize(image.entry, image.inline)
            // 行内图尺寸：与正文同页时高度 ≤ 58% 页高（图 + 图注 ≤ 70%）；分页确认
            // 这一页只剩这张图时放宽到 85%。宽度按原图自然尺寸等比、绝不超过原图宽；
            // 小图不放大，大图按高度封顶缩窄。分页测量与渲染共用这一份。
            val box = size?.let {
                fitInlineImageBox(
                    intrinsicWidth = it.first,
                    intrinsicHeight = it.second,
                    maxWidthPx = maxWidth,
                    contentHeightPx = maxHeight,
                    captionHeightPx = captionHeight,
                    allowFullPage = image.offset in fullPageOffsets,
                )
            }
            result[image.offset] = InlineImage(
                image = image,
                // 有图注时附件宽度取整栏（iOS `combinedSize = max(imageWidth, captionWidth)`），
                // 图注居中；短图与图注共享同一个 glyph，绝不会被拆到两页。
                widthPx = box?.widthPx ?: if (caption != null) maxWidth else 0,
                imageWidthPx = box?.imageWidthPx ?: 0,
                imageHeightPx = box?.imageHeightPx ?: 0,
                // 位图 + 图注无法测量时仍保留图注占位（旧行为：图 0 高、图注照画）。
                attachmentHeightPx = box?.attachmentHeightPx ?: captionHeight,
                caption = caption,
            )
        }
        return result
    }

    /** 占位符插图的已测尺寸：attachment 宽/高 + 位图自身高度 + 图注。 */
    private data class InlineImage(
        val image: ParsedImage,
        val widthPx: Int,
        val imageWidthPx: Int,
        val imageHeightPx: Int,
        val attachmentHeightPx: Int,
        val caption: String?,
    )

    /** 一张插图的原始条目 + 已测尺寸（排页纯函数的输入）。 */
    private data class MeasuredImage(val image: ParsedImage, val size: Pair<Int, Int>)

    /**
     * 保守估算切页：字符宽度按「字号 + 字距」再放大 15%（只多不少），行高用实测值。
     * 估算出的每页都能被正文框完整装下，这是分页失败时唯一允许的降级路径。
     */
    private fun estimateRanges(
        text: String,
        widthPx: Int,
        heightPx: Int,
        lineHeightPx: Float,
        style: PageTextStyle,
    ): List<Pair<Int, Int>> {
        val characterWidthPx = style.textSizePx * (1.15f + abs(style.letterSpacingEm))
        return estimatePageRanges(
            text = text,
            widthPx = widthPx,
            heightPx = heightPx,
            lineHeightPx = lineHeightPx,
            characterWidthPx = characterWidthPx,
        ).ranges
    }

    /**
     * Half-open [start, end) ranges of chapter text that fit one page.
     *
     * [imageBoxes]：章内偏移 → 该处占位符图片的显示尺寸。有值时测量用的 StaticLayout
     * 会给占位符挂一个同尺寸的 ImageSpan，图片真实高度才会算进行高——否则分页按
     * 「1 个字符」排，渲染时图把整页顶出去。
     */
    private fun pageRanges(
        text: String,
        style: PageTextStyle,
        width: Int,
        height: Int,
        imageBoxes: Map<Int, Pair<Int, Int>> = emptyMap(),
        lineHeightPx: Float = 0f,
        isCancelled: () -> Boolean = { false },
        legacyFixedWindow: Boolean = false,
    ): List<Pair<Int, Int>> {
        if (text.isEmpty()) return emptyList()
        // 测量窗口按这一页大致能装下的字数自适应（旧实现固定 1200 字符，一页只有两三百字
        // 时每页要白排 3~5 倍的行）。窗口只影响「一次 layout 排多少字」，切页仍由
        // lastFittingLine 的**真实行底**决定；窗口/翻倍/切页的全部循环在 [paginateRanges]。
        val baseWindow = initialPaginationWindow(width, height, style.textSizePx, lineHeightPx)
        fun measureWindow(start: Int, end: Int): MeasuredPageWindow {
            val chunk = text.substring(start, end)
            // 本窗口里真正挂了图片 span 的局部下标：算余量时必须跳过这些行，
            // 否则「本页最高行」= 图片高度，余量 2 行就把页高吃穿，整页只剩一行。
            val spanLocals = imageBoxes.keys.mapNotNull { offset ->
                val local = offset - start
                if (local in chunk.indices && chunk[local] == '\uFFFC') local else null
            }
            val layout = style.buildLayout(
                spannedChunk(chunk, start, imageBoxes, style.effectiveLineSpacingMultiplier),
                width,
            )
            val lastLine = lastFittingLine(layout, height, spanLocals)
            return MeasuredPageWindow(
                lastFittingLine = lastLine,
                lineCount = layout.lineCount,
                fittingLineEnd = layout.getLineEnd(lastLine),
                firstLineEnd = layout.getLineEnd(0),
            )
        }
        return paginateRanges(
            textLength = text.length,
            initialWindow = baseWindow,
            legacyFixedWindow = legacyFixedWindow,
            isCancelled = isCancelled,
            measure = ::measureWindow,
        )
    }

    /** 章内插图 → 测量用的占位符尺寸（无效尺寸不挂 span）。 */
    private fun inlineImageBoxes(inline: Map<Int, InlineImage>): Map<Int, Pair<Int, Int>> =
        inline.mapValues { it.value.widthPx to it.value.attachmentHeightPx }
            .filterValues { it.first > 0 && it.second > 0 }

    /**
     * 给这一段文本里的图片占位符挂上同尺寸的 ImageSpan（用零成本 ColorDrawable，
     * 测量阶段不解码位图）。渲染层用的是同一份尺寸（PageImage.widthPx/heightPx）。
     *
     * [lineSpacingMultiplier] 必须传正文实际行距：静态布局会把图片行也乘上这个倍数，
     * span 内部按 [imageLineAscentPx] 预先折算，图片真实行高才等于分页算的盒子高度。
     */
    private fun spannedChunk(
        chunk: String,
        base: Int,
        imageBoxes: Map<Int, Pair<Int, Int>>,
        lineSpacingMultiplier: Float = 1f,
    ): CharSequence {
        if (imageBoxes.isEmpty()) return chunk
        val spannable = android.text.SpannableString(chunk)
        for ((offset, box) in imageBoxes) {
            val local = offset - base
            if (local !in chunk.indices || chunk[local] != '\uFFFC') continue
            spannable.setSpan(
                MeasuredImageSpan(
                    box.first.coerceAtLeast(1),
                    box.second.coerceAtLeast(1),
                    lineSpacingMultiplier,
                ),
                local,
                local + 1,
                android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return spannable
    }

    private fun lastFittingLine(
        layout: StaticLayout,
        height: Int,
        imageLocals: List<Int> = emptyList(),
    ): Int {
        var last = -1
        for (line in 0 until layout.lineCount) {
            if (layout.getLineBottom(line) <= height) last = line else break
        }
        if (last < 0) return 0
        // 按这一页里「最高的那一行正文」留 0.5 行余量：纯汉字探针测不出西文/emoji 的更高
        // 行高，保留半行可避免末行墨迹贴边或被裁切，同时避免旧版 2 行余量在 1.8~2.0 行距下
        // 造成过大页底留白。
        // 含插图占位符的行不参与：那些行的行高就是图片高度，拿它当文字行高会把
        // 余量算成半张图高。
        var maxLineHeight = 1
        var hasTextLine = false
        for (line in 0..last) {
            val lineStart = layout.getLineStart(line)
            val lineEnd = layout.getLineEnd(line)
            if (imageLocals.any { it >= lineStart && it < lineEnd }) continue
            // 空白行（段落间的空行）也不是「正文」，同样不参与余量：否则纯图页会为了
            // 保护一条并不存在的正文行，把自己预留的空白也算成行高。
            if (!lineHasVisibleText(layout.text, lineStart, lineEnd)) continue
            hasTextLine = true
            val h = layout.getLineBottom(line) - layout.getLineTop(line)
            if (h > maxLineHeight) maxLineHeight = h
        }
        // 这一页没有任何可见正文（纯插图页 / 只剩空白）时没有「最后一行」要保护：
        // 余量取 0，整页高度都留给图。
        val limit = if (hasTextLine) height - bottomReservePx(maxLineHeight) else height
        var fitted = 0
        for (line in 0..last) {
            if (layout.getLineBottom(line) <= limit) fitted = line else break
        }
        return fitted
    }

    /** 这一行（[start, end)）里是否有可见正文（空白 / 占位符 / 零宽字符都不算）。 */
    private fun lineHasVisibleText(text: CharSequence, start: Int, end: Int): Boolean {
        val from = start.coerceIn(0, text.length)
        val to = end.coerceIn(from, text.length)
        for (index in from until to) {
            val character = text[index]
            when {
                character == INLINE_IMAGE_PLACEHOLDER -> Unit
                character == '\u200B' || character == '\uFEFF' || character == '\u00AD' -> Unit
                Character.isWhitespace(character) || Character.isSpaceChar(character) -> Unit
                else -> return true
            }
        }
        return false
    }

    /**
     * Chapters for the reader: EPUB spine items (titled), PDF pages as 第 N 页.
     *
     * [bookId] 可选：调用方拿得到真实 book id 时传进来，分页缓存 key 就用它；
     * 不传则退化成「文件绝对路径」的稳定摘要（同一本书稳定、不同书不串）。
     * 书文件身份（大小 + 首尾 64KB 内容指纹）也会写进每章的 [ParsedChapter.source]，
     * 分页结果落盘缓存的失效判据就靠它。
     */
    fun chaptersFor(file: File, format: BookFormat, bookId: String? = null): List<ParsedChapter> {
        val source = PaginationCache.identityFor(file, bookId)
        return when (format) {
            BookFormat.epub -> EpubParser.chapters(file).map { chapter ->
                ParsedChapter(
                    title = chapter.title,
                    text = chapter.text,
                    key = chapter.key,
                    links = chapter.links.map { link ->
                        ParsedLink(link.start, link.length, link.targetChapter, link.anchor, link.footnote, link.icon)
                    },
                    anchors = chapter.anchors,
                    images = chapter.images.map { image ->
                        ParsedImage(offset = image.offset, entry = image.entry, inline = image.inline, caption = image.caption)
                    },
                    source = source,
                )
            }
            BookFormat.pdf -> PdfParser.pageTexts(file).mapIndexed { index, text ->
                ParsedChapter("第 ${index + 1} 页", text, key = "pdf/$index", source = source)
            }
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

/**
 * 保守估算的分页结果：`heightPx` 是正文框可用高度（调用方应已扣掉页底两行余量），
 * 每页最多 [linesPerPage] 行、每行最多 [charactersPerLine] 个 UTF-16 单元。
 */
internal data class EstimatedPageRanges(
    val ranges: List<Pair<Int, Int>>,
    val linesPerPage: Int,
    val charactersPerLine: Int,
)

/**
 * 分页器真正失败时的兜底：按行高与字符宽度估算切页。
 *
 * 页面内禁止上下滚动，所以每一页都必须能被正文框完整装下：先把页高换算成最大行数，
 * 再把版心宽换算成每行最多几个字符，超出的部分切到下一页。字符宽度由调用方按
 * 「字号 + 字距」给一个偏大的保守值；换行符留在当前页末尾，下一页不会因为切页
 * 多出一个空行。返回的 ranges 首尾相接，覆盖整段正文，一个字符都不会丢。
 *
 * 纯函数（不依赖 Android framework），JVM 单测直接跑。
 */
internal fun estimatePageRanges(
    text: String,
    widthPx: Int,
    heightPx: Int,
    lineHeightPx: Float,
    characterWidthPx: Float,
): EstimatedPageRanges {
    if (text.isEmpty()) return EstimatedPageRanges(emptyList(), 0, 0)
    val safeLineHeight = if (lineHeightPx.isFinite()) maxOf(lineHeightPx, 1f) else 1f
    val safeCharacterWidth = if (characterWidthPx.isFinite()) maxOf(characterWidthPx, 1f) else 1f
    val linesPerPage = maxOf((heightPx.coerceAtLeast(1) / safeLineHeight).toInt(), 1)
    val charactersPerLine = maxOf((widthPx.coerceAtLeast(1) / safeCharacterWidth).toInt(), 1)

    val ranges = ArrayList<Pair<Int, Int>>()
    var pageStart = 0
    var line = 1
    var column = 0
    var index = 0
    while (index < text.length) {
        val character = text[index]
        if (character == '\uFFFC') {
            // 插图占位符：单独占一页。图片/图注高度只受「整页」约束，
            // 与文字同页时无法保证一定装得下（估算阶段拿不到位图尺寸）。
            if (pageStart < index) ranges.add(pageStart to index)
            ranges.add(index to index + 1)
            index += 1
            pageStart = index
            line = 1
            column = 0
            continue
        }
        if (character == '\n' || character == '\r') {
            // 换行终止一行；换行留在本页末尾，下一页从新行开始。
            index += 1
            column = 0
            line += 1
            if (line > linesPerPage) {
                ranges.add(pageStart to index)
                pageStart = index
                line = 1
            }
            continue
        }
        if (column + 1 > charactersPerLine) {
            // 这一行放不下：折到下一行；超出行容量就在本字符前切页。
            column = 0
            line += 1
            if (line > linesPerPage) {
                ranges.add(pageStart to index)
                pageStart = index
                line = 1
            }
        }
        column += 1
        index += 1
    }
    if (pageStart < text.length) ranges.add(pageStart to text.length)
    return EstimatedPageRanges(ranges, linesPerPage, charactersPerLine)
}

/**
 * 估算一段文本占几行（与 [estimatePageRanges] 同一口径）：段内按 [charactersPerLine]
 * 折行，段间的 `\n` / `\r` 换行；末尾换行不再多算一行。
 * 测试用它断言「每一页都不超过页容量」。
 */
internal fun estimatedLineCount(text: String, charactersPerLine: Int): Int {
    val columns = charactersPerLine.coerceAtLeast(1)
    var lines = 0
    var segment = 0
    for (character in text) {
        if (character == '\n' || character == '\r') {
            lines += maxOf((segment + columns - 1) / columns, 1)
            segment = 0
        } else {
            segment += 1
        }
    }
    if (segment > 0 || lines == 0) {
        lines += maxOf((segment + columns - 1) / columns, 1)
    }
    return lines
}

/**
 * 行内插图的高度上限（不含图注）：与正文同页时 = 版心高度的 58%；整页插图（该页
 * 只有图 / 图注，[allowFullPage] = true）= 85%。
 *
 * 行内图（正文里的 U+FFFC）不是整页图版：它要和同页正文分享版心。以前按插图页的
 * 85% 预算算，大图几乎占满整页，正文只能另起一页；再叠加行距倍数后，占位甚至达到
 * 页高的 1.7 倍，图片就被迫单独成页。58% 给标题/正文留下足够行数（真机 2.0 行距下
 * 仍能同页放下十余行）。
 *
 * 另一面：分页排完以后**确实独占一页**的插图（纯插图章、整页图版）没有正文要挤，
 * 再压到 58% 就是白白把插图缩水。这种页允许回到插图页的 85% 预算。判据不在这里
 * 猜，而是由分页结果反推（[fullPageImageOffsets]），所以「正文同页」永远是 58%。
 * 纯函数，JVM 可单测。
 */
internal fun inlineImageHeightBudget(
    contentHeightPx: Int,
    captionHeightPx: Int = 0,
    allowFullPage: Boolean = false,
): Int {
    val height = contentHeightPx.coerceAtLeast(1)
    val imageFraction = if (allowFullPage) {
        FULL_PAGE_INLINE_IMAGE_MAX_HEIGHT_FRACTION
    } else {
        INLINE_IMAGE_MAX_HEIGHT_FRACTION
    }
    val attachmentFraction = if (allowFullPage) {
        FULL_PAGE_INLINE_IMAGE_ATTACHMENT_FRACTION
    } else {
        INLINE_IMAGE_ATTACHMENT_FRACTION
    }
    val imageCap = (height * imageFraction).toInt().coerceAtLeast(1)
    // 图 + 图注合起来也最多 70%（整页图 85%）：图注再长也不能把附件撑成整页。
    val attachmentCap = (height * attachmentFraction).toInt().coerceAtLeast(1)
    val caption = captionHeightPx.coerceAtLeast(0)
    return minOf(imageCap, (attachmentCap - caption).coerceAtLeast(1))
}

/** 正文里的行内插图占位符（与 iOS 同一口径：1 个可点字符）。 */
internal const val INLINE_IMAGE_PLACEHOLDER: Char = '\uFFFC'

/** 行内图最多占版心高度的比例（不含图注）。 */
internal const val INLINE_IMAGE_MAX_HEIGHT_FRACTION = 0.58f

/** 行内图 + 图注附件最多占版心高度的比例。 */
internal const val INLINE_IMAGE_ATTACHMENT_FRACTION = 0.70f

/**
 * 整页插图（该页只有图 / 图注）的位图高度上限：版心高度的 85%，与插图页
 * [imagePageHeightBudget] 同一口径。
 */
internal const val FULL_PAGE_INLINE_IMAGE_MAX_HEIGHT_FRACTION = 0.85f

/**
 * 整页插图 + 图注的附件上限：仍是 85%。图注再长只会让位图变小，不会让
 * 「图 + 图注」超过一页，也不会留下正文行挤进来的空间（否则这页就不再是纯插图页）。
 */
internal const val FULL_PAGE_INLINE_IMAGE_ATTACHMENT_FRACTION = 0.85f

/** 「整页图」重排的最多轮数：58% 排一次 → 放大 → 复核；收敛不了就停在这里。 */
private const val FULL_PAGE_IMAGE_LAYOUT_PASSES = 3

/** 行内图排版结果：附件宽/高 = 分页测量与渲染共用的尺寸。 */
internal data class InlineImageBox(
    /** 附件宽度（有图注时 = 整栏，图片在栏内居中）。 */
    val widthPx: Int,
    /** 位图自身绘制宽度（≤ 原图宽度，绝不放大）。 */
    val imageWidthPx: Int,
    /** 位图自身绘制高度（≤ 页高 58%）。 */
    val imageHeightPx: Int,
    /** 位图 + 图注的合成高度（同一个 ReplacementSpan 的行高）。 */
    val attachmentHeightPx: Int,
)

/**
 * 行内插图尺寸（纯函数）：宽度按原图自然尺寸等比且不超过版心宽/原图宽，高度同时受
 * [inlineImageHeightBudget] 与「图 + 图注 ≤ 70%（整页图 ≤ 85%）页高」约束。
 * 分页测量与渲染共用。
 *
 * [allowFullPage]：这张图所在页是不是「只有图 / 图注」的整页插图。为 true 时高度上限
 * 放宽到 85%（[FULL_PAGE_INLINE_IMAGE_MAX_HEIGHT_FRACTION]）；与正文同页时始终 58%。
 *
 * 图注高度已经包含间距；返回的 attachmentHeightPx 就是图片 + 图注同一个 glyph 的
 * 高度，因此图注与图片在结构上不可能被拆到两页。
 */
internal fun fitInlineImageBox(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    maxWidthPx: Int,
    contentHeightPx: Int,
    captionHeightPx: Int = 0,
    allowFullPage: Boolean = false,
): InlineImageBox? {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0) return null
    if (maxWidthPx <= 0 || contentHeightPx <= 0) return null
    val imageBudget = inlineImageHeightBudget(contentHeightPx, captionHeightPx, allowFullPage)
    val box = fitImageBox(intrinsicWidth, intrinsicHeight, maxWidthPx, imageBudget) ?: return null
    val caption = captionHeightPx.coerceAtLeast(0)
    return InlineImageBox(
        widthPx = if (caption > 0) maxOf(box.first, maxWidthPx) else box.first,
        imageWidthPx = box.first,
        imageHeightPx = box.second,
        attachmentHeightPx = box.second + caption,
    )
}

/**
 * 这一段页文本是不是「只有图 / 图注」：除了空白、图片占位符（U+FFFC）与零宽字符外
 * 没有任何正文。图注不进正文（它并进图片 attachment），所以带图注的插图页仍然算纯图页。
 *
 * 纯函数，JVM 可单测；分页用它判断该页的插图能不能走 85% 的整页预算。
 */
internal fun pageShowsOnlyImages(pageText: CharSequence): Boolean {
    for (character in pageText) {
        when {
            character == INLINE_IMAGE_PLACEHOLDER -> Unit
            // 零宽 / 软连字符 / BOM：都不是可见正文。
            character == '\u200B' || character == '\uFEFF' || character == '\u00AD' -> Unit
            Character.isWhitespace(character) || Character.isSpaceChar(character) -> Unit
            else -> return false
        }
    }
    return true
}

/**
 * 从分页结果反推「整页插图」的偏移集合：某页正文里只剩一个 U+FFFC（没有其它可见文字）
 * 时，这一页就是纯图页，那张图允许 85% 页高。
 *
 * 为什么按页反推、而不是按图片尺寸猜：图片是不是「整页图」由排版结果决定，不由图本身
 * 决定。同一张 784×1300 的图，夹在正文段落之间时和正文同页（必须 58%），单独成章时
 * 独占一页（可以 85%）。两页以上的图（一页里挂多张占位符）不放大：一页只能有一个
 * 85% 的主角。纯函数，JVM 可单测。
 */
internal fun fullPageImageOffsets(
    text: String,
    ranges: List<Pair<Int, Int>>,
    imageOffsets: Collection<Int>,
): Set<Int> {
    if (ranges.isEmpty() || imageOffsets.isEmpty()) return emptySet()
    val offsets = imageOffsets.toSet()
    val result = HashSet<Int>()
    for (range in ranges) {
        val inPage = offsets.filter { it >= range.first && it < range.second }
        if (inPage.size != 1) continue
        val slice = text.subSequence(
            range.first.coerceIn(0, text.length),
            range.second.coerceIn(range.first.coerceIn(0, text.length), text.length),
        )
        if (pageShowsOnlyImages(slice)) result.add(inPage.single())
    }
    return result
}

/**
 * ReplacementSpan 应该设置的 ascent（正整数），让 StaticLayout 乘完
 * [lineSpacingMultiplier] 后的行高恰好等于 [boxHeightPx]。
 *
 * 根因：`StaticLayout` 会对**每一行**（包括只有图片占位符的行）再乘一次行距倍数。
 * 用户把行距调到 2.0 时，761px 的图会被量成 1522px 的行高，分页以为它放不下而另起
 * 一页；页面上就出现「图在页顶、下方整片空白」。分页测量与渲染的 span 都调用本函数，
 * 两边行高一致。纯函数，JVM 可单测。
 */
internal fun imageLineAscentPx(boxHeightPx: Int, lineSpacingMultiplier: Float): Int {
    val height = boxHeightPx.coerceAtLeast(1)
    val multiplier = lineSpacingMultiplier.takeIf { it.isFinite() && it > 0f } ?: 1f
    // 向上取整：宁可多 1px，也不让图片底部压到下一行。
    return kotlin.math.ceil(height / multiplier).toInt().coerceAtLeast(1)
}

/**
 * 插图页的高度预算：版心高度的 85%，底部留一行呼吸位。
 *
 * 分页与渲染必须共用这一个函数 —— 以前 `paginate` 用它算好 PageImage 高度，渲染层
 * 再按 `contentHeightPx` 居中；两套口径一旦分叉，小视口/大字号下图片会超出可视区
 * （整章被裁）或缩成一条。纯函数，JVM 可单测。
 */
internal fun imagePageHeightBudget(contentHeightPx: Int): Int {
    val height = contentHeightPx.coerceAtLeast(1)
    return (height * 0.85f).toInt().coerceAtLeast(1)
}

/** 插图页排版输入：章内字符偏移 + 已测出的原始像素尺寸（null = 量不到，不排页）+ 图注。 */
internal data class PlannedImageSource(
    val offset: Int,
    val intrinsic: Pair<Int, Int>?,
    val caption: String? = null,
    /** 图注占位高度（含与图片的间距，已按页高 45% 封顶）；0 = 没有图注 / 未测量。 */
    val captionHeightPx: Int = 0,
    /** 有图注时附件宽度（通常 = 整栏宽，与 iOS 合成宽度 max(imageWidth, captionWidth) 一致）。 */
    val captionWidthPx: Int = 0,
)

/** 插图页排版结果：插在「第几页之前」（0..ranges.size）+ 显示尺寸；sourceIndex 指回输入下标。 */
internal data class PlannedImagePage(
    val insertIndex: Int,
    val offset: Int,
    /** 图片 + 图注的合成宽度/高度（渲染与测量共用）。 */
    val widthPx: Int,
    val heightPx: Int,
    /** 位图本身的绘制高度；图注画在 heightPx - imageHeightPx 的剩余区域。 */
    val imageHeightPx: Int = heightPx,
    /** 位图本身的绘制宽度；有图注时短图在整栏内居中。 */
    val imageWidthPx: Int = widthPx,
    val sourceIndex: Int = 0,
)

/**
 * 插图 → 插图页的纯排版：每张图独立成页，尺寸等比缩进版心（宽 ≤ maxWidth、高 ≤ maxHeight），
 * 量不到尺寸的图直接跳过（不能变成空白页）。文本页范围完全不动。
 */
internal fun planImagePages(
    ranges: List<Pair<Int, Int>>,
    images: List<PlannedImageSource>,
    maxWidth: Int,
    maxHeight: Int,
): List<PlannedImagePage> {
    val result = ArrayList<PlannedImagePage>(images.size)
    for ((index, image) in images.withIndex()) {
        val intrinsic = image.intrinsic ?: continue
        // 图注与图片合成一个附件：先扣掉图注占位（已含间距），剩余高度才给位图，
        // 合成后的页高仍 ≤ maxHeight，图片和图注不可能被拆到两页。
        val captionHeight = if (!image.caption.isNullOrBlank()) image.captionHeightPx.coerceAtLeast(0) else 0
        val box = fitImageBox(intrinsic.first, intrinsic.second, maxWidth, (maxHeight - captionHeight).coerceAtLeast(1))
            ?: continue
        result.add(
            PlannedImagePage(
                insertIndex = imageInsertIndex(ranges, image.offset),
                offset = image.offset,
                // 有图注时附件宽度取整栏：图注按整栏居中，短图不会被挤成多行；
                // 没有图注时宽度 = 图片宽度（图片页按图片本身居中不受影响）。
                widthPx = if (captionHeight > 0) maxOf(box.first, image.captionWidthPx) else box.first,
                heightPx = box.second + captionHeight,
                imageHeightPx = box.second,
                imageWidthPx = box.first,
                sourceIndex = index,
            )
        )
    }
    return result
}

/**
 * 图片在页内的显示尺寸：够宽就缩到版心宽，超高的再按高度封顶，保持长宽比。
 * 分页与渲染共用这一个纯函数（JVM 可直接单测）。
 */
internal fun fitImageBox(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    maxWidth: Int,
    maxHeight: Int,
): Pair<Int, Int>? {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0) return null
    if (maxWidth <= 0 || maxHeight <= 0) return null
    var width = minOf(intrinsicWidth, maxWidth)
    var height = (width.toDouble() * intrinsicHeight / intrinsicWidth).toInt().coerceAtLeast(1)
    if (height > maxHeight) {
        height = maxHeight
        width = (height.toDouble() * intrinsicWidth / intrinsicHeight).toInt().coerceAtLeast(1)
    }
    if (width <= 0 || height <= 0) return null
    return width to height
}

/**
 * 插图插在「第几页之前」（0..ranges.size）。偏移落在页首 → 插在该页之前；
 * 落在页内 → 插在该页之后；落在章末之后 → 排在最后。纯函数，便于单测。
 */
internal fun imageInsertIndex(ranges: List<Pair<Int, Int>>, offset: Int): Int {
    if (ranges.isEmpty()) return 0
    val index = ranges.indexOfFirst { offset >= it.first && offset < it.second }
    if (index < 0) return if (offset < ranges.first().first) 0 else ranges.size
    return if (offset <= ranges[index].first) index else index + 1
}

/**
 * 测量用的图片占位 span：宽度返回分页算好的 box 宽，行高由 [Paint.FontMetricsInt] 的
 * ascent 撑到 box 高。
 *
 * 不能用 `ImageSpan + ColorDrawable`：`ColorDrawable.getIntrinsicWidth()` 是 **-1**，
 * `ImageSpan.getSize()` 取的就是 drawable 的 intrinsic 宽度，负宽会让 TextLine 的测量
 * 直接崩掉——表现就是每页只剩一行。渲染层同理，位图的 intrinsic 宽度也不是 box 宽。
 *
 * [lineSpacingMultiplier]：StaticLayout 会把行高再乘一次行距倍数；这里按
 * [imageLineAscentPx] 先折算 ascent，使「图片行」的最终行高 = box 高，而不是 box × 行距。
 */
internal class MeasuredImageSpan(
    private val widthPx: Int,
    private val heightPx: Int,
    lineSpacingMultiplier: Float = 1f,
) : android.text.style.ReplacementSpan() {

    private val ascentPx = imageLineAscentPx(heightPx, lineSpacingMultiplier)

    override fun getSize(
        paint: android.graphics.Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: android.graphics.Paint.FontMetricsInt?,
    ): Int {
        fm?.apply {
            ascent = -ascentPx
            top = -ascentPx
            descent = 0
            bottom = 0
        }
        return widthPx
    }

    override fun draw(
        canvas: android.graphics.Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: android.graphics.Paint,
    ) {
        // 测量阶段不画任何东西。
    }
}

/**
 * 分页取消信号（P2-17）：`paginate` 是阻塞函数，协程取消不会自动打断它。
 * 用协程同一套 [java.util.concurrent.CancellationException] 类型抛出，
 * 由 `paginate` 转成 `Result.cancelled` 的空结果，不会被误当成测量失败降级。
 *
 * 放在文件顶层（而不是 `BookPaginator` 内部）：按章并行的 [mapChapters] 在工作线程里
 * 抛的就是它，`paginate` 的 `catch` 必须认得出「取消」而不是「降级」。
 */
internal class PaginationCancelled : java.util.concurrent.CancellationException("pagination cancelled")

/** 单次测量窗口的字符上限：窗口再大也只是白排更多行（一页最多几百字）。 */
internal const val MAX_PAGE_WINDOW: Int = 4096

/** 单页测量窗口的字符下限（版心极小 / 字号极大时也不至于一字符一窗）。 */
internal const val MIN_PAGE_WINDOW: Int = 256

/** 分页并行测量的线程上限：再多也吃不满，还会和 UI/系统抢核。 */
internal const val PAGINATION_MAX_THREADS: Int = 3

/**
 * 一页的初始测量窗口（字符数）。
 *
 * **只影响「一次 StaticLayout 排多少字」**，不参与页划分：`pageRanges` 仍然按
 * `lastFittingLine` 的真实行底切页，窗口大小改变不了任何一页的范围。
 *
 * 旧实现每页固定 1200 字符起步、装得下就翻倍。E-Ink 行距 1.8、字号 22sp 时一页只有
 * 300 字左右，于是每页要白排 3600 字（1200 装得下 → 2400）——整本书的测量量是多出来的
 * 十倍量级的行。这里按「每行字数 × 每页行数 × 1.2」给窗口，让一页基本只排一次。
 *
 * 汉字按 1 个字号宽估每行字数：西文更窄 → 估小，只会多一次翻倍重排，不会切错页。
 */
/**
 * 页底正文余量（从旧版 2 行收紧到 0.5 行）：避免末行墨迹/西文下沿贴边或被裁切，
 * 同时避免在 1.8~2.0 行距下叠加页脚高度后造成过大留白。
 */
internal fun bottomReservePx(maxLineHeight: Int): Int =
    maxOf(1, (maxLineHeight.coerceAtLeast(1) * 0.5f).toInt())

internal fun bottomReservePx(lineHeight: Float): Float =
    maxOf(1f, lineHeight.takeIf { it.isFinite() && it > 0f }?.times(0.5f) ?: 1f)

internal fun initialPaginationWindow(
    widthPx: Int,
    heightPx: Int,
    textSizePx: Float,
    lineHeightPx: Float,
): Int {
    val width = widthPx.coerceAtLeast(1)
    val height = heightPx.coerceAtLeast(1)
    val textSize = textSizePx.takeIf { it.isFinite() && it > 0f } ?: 1f
    val lineHeight = lineHeightPx.takeIf { it.isFinite() && it > 1f } ?: textSize
    val charactersPerLine = maxOf(1, (width / textSize).toInt())
    // 与 lastFittingLine 同口径：页底留 0.5 行正文余量。
    val linesPerPage = maxOf(1, ((height - bottomReservePx(lineHeight)) / lineHeight).toInt())
    val pageChars = charactersPerLine.toLong() * linesPerPage.toLong()
    return (pageChars * 12L / 10L)
        .coerceIn(MIN_PAGE_WINDOW.toLong(), MAX_PAGE_WINDOW.toLong())
        .toInt()
}

/** 旧实现（`c7eec5e`）每页固定的起始测量窗口；只用于 debug 对比新旧页划分。 */
internal const val LEGACY_PAGE_WINDOW: Int = 1200

/** 一次测量窗口的产物：切页只需要「装得下的最后一行」和两处行尾（相对窗口起点）。 */
internal class MeasuredPageWindow(
    val lastFittingLine: Int,
    val lineCount: Int,
    /** `layout.getLineEnd(lastFittingLine)`：这一页正文的结尾。 */
    val fittingLineEnd: Int,
    /** `layout.getLineEnd(0)`：版心连第一行都放不下时的兜底。 */
    val firstLineEnd: Int,
)

/**
 * 内层测量窗口翻倍：装得下整窗就翻倍重排，直到这一页装不下或吃掉剩余文本。
 *
 * **这里不封顶**：4096 只是每页**初始窗口**的上限（[initialPaginationWindow] /
 * `pageRanges` 的页间窗口），不是翻倍路径的上限。旧实现 `window * 2` 无上限，正是
 * 它保证「一页容量 ≥ 4096 字符」时窗口还能继续变大、`fitsWholeWindow` 最终为假。
 * 若在这里封顶，`window` 不变 → 同一窗口重排 → [paginateRanges] 内层 `while(true)`
 * 原地死循环（e5a814d 的 P0 回归）。终止条件：翻倍必须严格增大窗口，最大到
 * 「本章剩余字符数」。
 */
internal fun nextPageWindow(currentWindow: Int, remaining: Int): Int {
    if (remaining <= 0) return 0
    val current = currentWindow.coerceIn(1, remaining)
    return minOf(remaining.toLong(), current.toLong() * 2).toInt()
}

/**
 * 一页的窗口→翻倍→切页循环（纯逻辑，布局测量通过 [measure] 注入）。
 *
 * 切页只由 [MeasuredPageWindow.lastFittingLine] 的真实行底决定；窗口只决定
 * 「一次 StaticLayout 喂多少字」。窗口偏小会翻倍重排，偏大只是多排不参与切页的行。
 *
 * [legacyFixedWindow] = true 时复刻旧实现（`c7eec5e`）：每页从 1200 字起步、
 * 无上限翻倍、页间不继承窗口；只用于 debug 对比「窗口改造前后页划分」。
 *
 * 抽成纯函数是为了能在 JVM 单测里用假 layout 跑完整个循环：终止性（窗口容量 ≥
 * MAX_PAGE_WINDOW 时仍能退出）与「范围首尾相接、覆盖全文」都能在这里锁住，
 * 不必构造 StaticLayout。
 */
internal fun paginateRanges(
    textLength: Int,
    initialWindow: Int,
    legacyFixedWindow: Boolean = false,
    isCancelled: () -> Boolean = { false },
    measure: (start: Int, end: Int) -> MeasuredPageWindow,
): List<Pair<Int, Int>> {
    if (textLength <= 0) return emptyList()
    val ranges = ArrayList<Pair<Int, Int>>()
    var consumed = 0
    val baseWindow = if (legacyFixedWindow) {
        LEGACY_PAGE_WINDOW
    } else {
        initialWindow.coerceIn(MIN_PAGE_WINDOW, MAX_PAGE_WINDOW)
    }
    var pageWindow = baseWindow
    while (consumed < textLength) {
        // 每切一页检查一次取消：一页一次 StaticLayout，600 页的书最多再排一页就退出。
        if (isCancelled()) throw PaginationCancelled()
        var window = minOf(textLength - consumed, pageWindow)
        var measured: MeasuredPageWindow
        while (true) {
            if (isCancelled()) throw PaginationCancelled()
            measured = measure(consumed, consumed + window)
            val fitsWholeWindow = measured.lastFittingLine == measured.lineCount - 1
            if (fitsWholeWindow && consumed + window < textLength) {
                // 窗口不够一页（或比预估值小）：翻倍重排。**不封顶**，见 [nextPageWindow]。
                window = nextPageWindow(window, textLength - consumed)
                continue
            }
            break
        }
        var end = measured.fittingLineEnd
        // 版心高度连一行都放不下（窗口过渡/键盘弹出的中间帧）时，绝不能退化成
        // 「一字符一页」：那会排出与字数同量级的页，既卡死又吃内存。至少吃掉第一行。
        if (end <= 0) end = measured.firstLineEnd
        if (end <= 0) end = 1
        end = end.coerceAtMost(textLength - consumed)
        ranges.add(consumed to consumed + end)
        consumed += end
        // 下一页的窗口：至少 baseWindow，且不小于「这一页字数的 1.5 倍」（下一页通常
        // 比这一页长一点，1.5 倍留够余量；再长的页偶发一次翻倍重排也比每页多排一倍便宜）。
        // 页间窗口仍以 MAX_PAGE_WINDOW 封顶：只是性能取舍，不参与终止性——翻倍路径无上限。
        if (consumed < textLength) {
            pageWindow = if (legacyFixedWindow) {
                LEGACY_PAGE_WINDOW
            } else {
                val target = maxOf(baseWindow.toLong(), end.toLong() * 3 / 2)
                target.coerceIn(MIN_PAGE_WINDOW.toLong(), MAX_PAGE_WINDOW.toLong()).toInt()
            }
        }
    }
    return ranges
}

/**
 * 分页并行线程数：`min(3, 核数 / 2, 章节数)`。
 *
 * 为什么不是「核数 - 1」：分页时不是只有测量在跑——阅读器还在画「正在排版…」提示，
 * ART 的 JIT/GC 线程也要核。AVD（4 核，软件渲染）实测：
 *   1 线程 392–450 ms / 2 线程 334–350 ms / 4 线程 368–474 ms，
 * 4 线程与 UI/JIT 抢核，反而比 2 线程慢。留一半核给 UI/系统在墨水屏真机（4 核 / 2GB）
 * 上同样成立：分页是后台活，界面不能卡。单章书 / 单核机器直接串行，与旧路径一致。
 * 纯函数，JVM 可单测。
 */
internal fun paginationThreadCount(availableProcessors: Int, chapters: Int): Int {
    if (chapters <= 1) return 1
    val cores = availableProcessors.coerceAtLeast(1)
    return minOf(PAGINATION_MAX_THREADS, maxOf(1, cores / 2), chapters)
}

/**
 * 把 [count] 个互不依赖的章节任务分给 [parallelism] 个工作线程，结果**按下标回填**。
 *
 * - 顺序：返回的顺序与串行逐章完全一致（页号、链接换算、anchor 偏移都不受并行影响）。
 * - 取消：[isCancelled] 在每个任务开始前、以及调用方等待期间检查；一旦取消就抛
 *   [PaginationCancelled]，剩余任务不再启动（`paginate` 会把它转成「本次不要了」）。
 * - 异常：任一任务抛出的第一个异常原样抛给调用方（分页失败的降级由任务内部决定）。
 * - 线程：任务里只能碰「每次调用新建」的对象（TextPaint / StaticLayout）或线程安全
 *   的共享对象（Typeface、BookImageSource 的锁保护缓存）；不得写任何共享可变状态。
 *
 * 抽成顶层泛型函数是为了能在 JVM 单测里用假任务验证顺序 / 取消 / 异常语义，
 * 不必构造 StaticLayout。
 */
internal fun <T> mapChapters(
    count: Int,
    parallelism: Int,
    isCancelled: () -> Boolean,
    task: (Int) -> T,
): List<T> {
    if (count <= 0) return emptyList()
    val workers = parallelism.coerceIn(1, count)
    // 单线程 / 单章：与旧路径逐字节相同（连异常类型和检查节奏都不变）。
    if (workers <= 1) {
        val results = ArrayList<T>(count)
        for (index in 0 until count) {
            if (isCancelled()) throw PaginationCancelled()
            results.add(task(index))
        }
        return results
    }
    val results = arrayOfNulls<Any?>(count)
    // 动态领取下一个章节下标：章节长短不一（图版章可能只有几页、正文章几十页），
    // 固定切片会让某个线程背着最长的章一个人跑。
    val cursor = java.util.concurrent.atomic.AtomicInteger(0)
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    val finished = java.util.concurrent.CountDownLatch(workers)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(workers) { runnable ->
        Thread(runnable, "bookself-paginator").apply { isDaemon = true }
    }
    try {
        repeat(workers) {
            pool.execute {
                try {
                    while (failure.get() == null) {
                        val index = cursor.getAndIncrement()
                        if (index >= count) break
                        if (isCancelled()) throw PaginationCancelled()
                        results[index] = task(index)
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                } finally {
                    finished.countDown()
                }
            }
        }
        // 等待收尾；等待期间也响应取消（StaticLayout 一页只有几十毫秒，取消响应仍在
        // 一页之内）。不用 future.get() 是因为它会把取消信号拖到最后。
        while (!finished.await(25, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            if (isCancelled()) throw PaginationCancelled()
        }
        failure.get()?.let { throw it }
        return List(count) { index ->
            @Suppress("UNCHECKED_CAST")
            (results[index] as T)
        }
    } finally {
        pool.shutdownNow()
    }
}
