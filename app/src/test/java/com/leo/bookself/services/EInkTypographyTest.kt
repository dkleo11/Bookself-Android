package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E-Ink 下分页参数收紧（禁 justificationMode / 禁 hyphenation / 字距 0 / 行距固定）：
 * 分页测量与渲染都必须读 [BookPaginator.PageTextStyle] 的 effective* 属性，
 * 由 [BookPaginator.tightenTypography] 一处算出——单边改参数就是页底裁字的根源。
 */
class EInkTypographyTest {

    private fun style(
        eInk: Boolean,
        letterSpacing: Float = 1.5f,
        lineSpacing: Float = 2.5f,
        justify: Boolean = true,
        hyphenation: Int = 2,
        fontId: String = "",
        fontVersion: Int = 0,
        textSize: Float = 20f,
        captionSize: Float = 30f,
    ) = BookPaginator.PageTextStyle(
        textSizePx = textSize,
        typeface = null,
        letterSpacingEm = letterSpacing,
        lineSpacingMultiplier = lineSpacing,
        justify = justify,
        hyphenationFrequency = hyphenation,
        captionTextSizePx = captionSize,
        eInk = eInk,
        fontId = fontId,
        fontVersion = fontVersion,
    )

    @Test
    fun eInkTightensEveryTypographyParameter() {
        val tightened = BookPaginator.tightenTypography(
            eInk = true,
            letterSpacingEm = 1.5f,
            lineSpacingMultiplier = 2.5f,
            justify = true,
            hyphenationFrequency = 2,
        )
        assertEquals("字距必须归零", 0f, tightened.letterSpacingEm, 0f)
        assertEquals(
            "行距必须固定",
            BookPaginator.EINK_LINE_SPACING_MULTIPLIER,
            tightened.lineSpacingMultiplier,
            0f,
        )
        assertFalse("必须禁 justificationMode", tightened.justify)
        assertEquals("必须禁 hyphenation", BookPaginator.HYPHENATION_NONE, tightened.hyphenationFrequency)
    }

    @Test
    fun nonEInkKeepsTheUserSettingsUntouched() {
        val plain = BookPaginator.tightenTypography(false, 1.5f, 2.5f, true, 2)
        assertEquals(1.5f, plain.letterSpacingEm, 0f)
        assertEquals(2.5f, plain.lineSpacingMultiplier, 0f)
        assertTrue(plain.justify)
        assertEquals(2, plain.hyphenationFrequency)
    }

    @Test
    fun eInkStyleExposesTheSameValuesToMeasurementAndRendering() {
        val eInk = style(eInk = true)
        // buildLayout 与 applyTo 都读这四个 effective 属性（同一个实例）。
        assertEquals(0f, eInk.effectiveLetterSpacingEm, 0f)
        assertEquals(BookPaginator.EINK_LINE_SPACING_MULTIPLIER, eInk.effectiveLineSpacingMultiplier, 0f)
        assertFalse(eInk.effectiveJustify)
        assertEquals(BookPaginator.HYPHENATION_NONE, eInk.effectiveHyphenationFrequency)

        // 内存备忘用的 layoutKey 也必须是「收紧后」的值。
        val key = eInk.layoutKey()
        assertEquals(0f, key.letterSpacingEm, 0f)
        assertEquals(BookPaginator.EINK_LINE_SPACING_MULTIPLIER, key.lineSpacingMultiplier, 0f)
        assertFalse(key.justify)

        val plain = style(eInk = false)
        assertEquals(1.5f, plain.effectiveLetterSpacingEm, 0f)
        assertEquals(2.5f, plain.effectiveLineSpacingMultiplier, 0f)
        assertTrue(plain.effectiveJustify)
    }

    @Test
    fun layoutKeyChangesWithEInkAndWithEveryLayoutInput() {
        val base = style(eInk = false)
        assertEquals(base.layoutKey(), style(eInk = false).layoutKey())
        assertNotEquals("E-Ink 开关必须换 key", base.layoutKey(), style(eInk = true).layoutKey())
        assertNotEquals("字号变了", base.layoutKey(), style(false, textSize = 21f).layoutKey())
        assertNotEquals("字距变了", base.layoutKey(), style(false, letterSpacing = 0.5f).layoutKey())
        assertNotEquals("行距变了", base.layoutKey(), style(false, lineSpacing = 2.2f).layoutKey())
        assertNotEquals("对齐变了", base.layoutKey(), style(false, justify = false).layoutKey())
    }

    @Test
    fun cacheKeyIncludesEveryInvalidatingParameter() {
        val identity = PaginationCache.FileIdentity("book", "/books/book.epub", 10, 20)
        fun keyOf(
            style: BookPaginator.PageTextStyle,
            width: Int = 1000,
            height: Int = 1600,
            images: Boolean = true,
        ) = style.cacheKey(identity, width, height, images)

        val base = keyOf(style(eInk = false))
        assertEquals("参数没变必须同 key", base, keyOf(style(eInk = false)))
        assertNotEquals("字号变了", base, keyOf(style(false, textSize = 21f)))
        assertNotEquals("页宽变了", base, keyOf(style(false), width = 900))
        assertNotEquals("页高变了", base, keyOf(style(false), height = 1500))
        assertNotEquals("行距变了", base, keyOf(style(false, lineSpacing = 2.2f)))
        assertNotEquals("字距变了", base, keyOf(style(false, letterSpacing = 0.2f)))
        assertNotEquals("字体标识变了", base, keyOf(style(false, fontId = "songti")))
        assertNotEquals("字体版本变了", base, keyOf(style(false, fontId = "songti", fontVersion = 1)))
        assertNotEquals("有无插图读取器变了", base, keyOf(style(false), images = false))
        // E-Ink 下 effective 值不同，即使原参数一样也必须换 key。
        assertNotEquals("E-Ink 开关变了", base, keyOf(style(eInk = true)))
    }

    @Test
    fun eInkCacheKeyStoresTheEffectiveValues() {
        val identity = PaginationCache.FileIdentity("book", "/books/book.epub", 10, 20)
        val key = style(eInk = true).cacheKey(identity, 1000, 1600, true)
        assertEquals(0f, key.letterSpacingEm, 0f)
        assertEquals(BookPaginator.EINK_LINE_SPACING_MULTIPLIER, key.lineSpacingMultiplier, 0f)
        assertFalse(key.justify)
        assertEquals(BookPaginator.HYPHENATION_NONE, key.hyphenationFrequency)
        assertTrue(key.eInk)
    }

    @Test
    fun fontIdentityFallsBackToMetricsOnlyWhenNoIdIsGiven() {
        val explicit = style(eInk = false, fontId = "cangerJinkai04", fontVersion = 3)
        assertEquals("id:cangerJinkai04@3", explicit.fontIdentity())
        // 没给字体 id 且 JVM 里没有 Typeface → 退化标记；生产路径一定会给真实 typeface 或 fontId。
        assertEquals("default@0", style(eInk = false).fontIdentity())
    }
}
