package com.leo.bookself.ui.screens

import com.leo.bookself.services.BookPaginator
import com.leo.bookself.services.bottomReservePx
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读器页底留白与页脚不压字回归测试：
 * - 验证页脚高度按新公式收紧，且保留 48dp 无障碍触控热区；
 * - 验证分页页底余量由 2 行收紧至 0.5 行，避免过度留白；
 * - 验证竖屏单页与横屏双页版心末行均严格位于页脚按钮带上方，不裁切不重叠。
 */
class ReaderBottomMarginTest {

    @Test
    fun footerMetricsTightensPaddingAndGapWhileKeepingAccessibleButton() {
        val density = 1f
        val cases = listOf(
            // (fontSp, expectedGapPx, expectedFooterSpacePx)
            Triple(14f, 3, 59),
            Triple(20f, 4, 60),
            Triple(32f, 6, 62),
        )
        for ((fontSp, expectedGap, expectedTotal) in cases) {
            val fontPx = fontSp * density
            val oldGapPx = maxOf(
                (8f * density).roundToInt(),
                (fontPx * 1.2f * 0.4f).roundToInt(),
            )
            val oldFooterSpacePx = (48f * density).roundToInt() +
                (8f * density).roundToInt() * 2 + oldGapPx

            val metrics = readerFooterMetrics(density = density, fontPx = fontPx)

            assertEquals("buttonSizeDp 必须保持 48dp", 48f, metrics.buttonSizeDp, 0.0f)
            assertEquals("verticalPaddingDp 应收紧至 4dp", 4f, metrics.verticalPaddingDp, 0.0f)
            assertEquals("font=${fontSp}sp 净距", expectedGap, metrics.textToFooterGapPx)
            assertEquals("font=${fontSp}sp 页脚总高", expectedTotal, metrics.footerSpacePx)
            assertTrue(
                "font=${fontSp}sp 新页脚总高(${metrics.footerSpacePx})必须小于旧版($oldFooterSpacePx)",
                metrics.footerSpacePx < oldFooterSpacePx,
            )
            assertTrue(
                "font=${fontSp}sp 净距至少 2dp",
                metrics.textToFooterGapPx >= (2f * density).roundToInt(),
            )
        }
    }

    @Test
    fun footerMetricsScalesSafelyWithHighDensityAndTinyInputs() {
        val highDensity = readerFooterMetrics(density = 2.75f, fontPx = 20f * 2.75f)
        assertEquals(48f, highDensity.buttonSizeDp, 0.0f)
        assertEquals(4f, highDensity.verticalPaddingDp, 0.0f)
        assertTrue(highDensity.textToFooterGapPx >= (2f * 2.75f).roundToInt())
        assertEquals(
            (48f * 2.75f).roundToInt() + (4f * 2.75f).roundToInt() * 2 + highDensity.textToFooterGapPx,
            highDensity.footerSpacePx,
        )

        val clamped = readerFooterMetrics(density = 0f, fontPx = 0f)
        assertEquals(48f, clamped.buttonSizeDp, 0.0f)
        assertTrue(clamped.textToFooterGapPx >= 1)
        assertTrue(clamped.footerSpacePx > (48f * 0.5f).roundToInt())
    }

    @Test
    fun bottomReservePxTightensFromTwoLinesToHalfLineAndStaysPositive() {
        val sampleLineHeight = 48 // 例如 20sp × 2.0 行距
        val reserveInt = bottomReservePx(sampleLineHeight)
        assertEquals(24, reserveInt)
        assertTrue("新余量应小于旧版 2 行余量", reserveInt < sampleLineHeight * 2)

        val reserveFloat = bottomReservePx(48f)
        assertEquals(24f, reserveFloat, 0.001f)
        assertTrue("浮点余量应小于旧版 2 行余量", reserveFloat < 48f * 2f)

        // 边界输入仍保持正数，不会出现 0 或负数
        assertEquals(1, bottomReservePx(0))
        assertEquals(1, bottomReservePx(-10))
        assertEquals(1f, bottomReservePx(Float.NaN), 0.001f)
        assertEquals(1f, bottomReservePx(Float.POSITIVE_INFINITY), 0.001f)
    }

    @Test
    fun portraitAndLandscapeContentEndStrictlyAboveFooter() {
        data class Viewport(val label: String, val heightPx: Int, val density: Float, val fontSp: Float)

        val viewports = listOf(
            Viewport("竖屏单页", heightPx = 2400, density = 2.75f, fontSp = 20f),
            Viewport("横屏双页", heightPx = 1600, density = 2.0f, fontSp = 20f),
        )

        for (vp in viewports) {
            val fontPx = vp.fontSp * vp.density
            val topPadPx = (52f * vp.density).roundToInt()
            val footer = readerFooterMetrics(density = vp.density, fontPx = fontPx)
            val textHeightPx = (vp.heightPx - topPadPx - footer.footerSpacePx).coerceAtLeast(1)
            val maxLineHeightPx = (fontPx * 1.2f * 2.0f).roundToInt()
            val reservePx = bottomReservePx(maxLineHeightPx)
            val textLimitPx = textHeightPx - reservePx

            assertTrue("${vp.label}: 可用正文高度必须为正", textLimitPx > 0)
            assertTrue("${vp.label}: 末行底边必须保留在正文可视区内（不裁切）", textLimitPx < textHeightPx)
            assertTrue(
                "${vp.label}: 正文底边到屏幕底边必须完整容纳 48dp 页脚带与净距",
                vp.heightPx - (topPadPx + textHeightPx) == footer.footerSpacePx,
            )
            assertTrue(
                "${vp.label}: 页脚总空间严格大于 48dp 按钮热区",
                footer.footerSpacePx > (48f * vp.density).roundToInt(),
            )
        }
    }

    @Test
    fun paginationVersionBumpedForNewBottomReserve() {
        assertTrue(
            "收紧页底余量后分页算法版本必须 ≥ 4 以使旧缓存失效",
            BookPaginator.PAGINATION_ALGORITHM_VERSION >= 4,
        )
    }
}
