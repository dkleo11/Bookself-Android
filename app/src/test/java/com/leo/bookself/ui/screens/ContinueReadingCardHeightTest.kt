package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1 回归锁：继续阅读卡高度必须随系统 fontScale 增长，不能再用固定 dp 与 sp 对撞。
 *
 * 实测文字块（2 行标题 38.9 + 作者 19.0 + 进度 17.1 + 2dp 行距）在 1.0 为 77dp，
 * 逐行行盒随 fontScale 线性放大；卡片内容区必须 ≥ 该文字块，否则标题第二行
 * 会被 weight 压掉（1.3），2.0 时作者/进度行也保不住。
 */
class ContinueReadingCardHeightTest {

    private val textBlockBaseDp = 77f
    private val verticalPaddingDp = 12f

    @Test
    fun defaultScaleKeepsProductHeights() {
        assertEquals(92f, continueReadingCardHeightDp(isWide = false, fontScale = 1f), 0.001f)
        assertEquals(96f, continueReadingCardHeightDp(isWide = true, fontScale = 1f), 0.001f)
    }

    @Test
    fun contentAreaFitsTwoLineTitleAtEverySupportedScale() {
        for (scale in listOf(1f, 1.3f, 2f)) {
            val height = continueReadingCardHeightDp(isWide = false, fontScale = scale)
            val content = height - verticalPaddingDp
            assertTrue(
                "fontScale $scale: content ${content}dp must fit ${textBlockBaseDp * scale}dp text block",
                content >= textBlockBaseDp * scale,
            )
        }
    }

    @Test
    fun heightGrowsWithFontScale() {
        val heights = listOf(1f, 1.3f, 2f).map { continueReadingCardHeightDp(false, it) }
        assertEquals(92f, heights[0], 0.001f)
        assertEquals(115.1f, heights[1], 0.01f)
        assertEquals(169f, heights[2], 0.001f)
        assertTrue("1.3 must be taller than 1.0", heights[1] > heights[0])
        assertTrue("2.0 must be taller than 1.3", heights[2] > heights[1])
    }

    @Test
    fun everyCardInARowGetsTheSameHeight() {
        for (isWide in listOf(false, true)) {
            val first = continueReadingCardHeightDp(isWide, 1.3f)
            repeat(5) { index ->
                assertEquals(
                    "card $index must match the first card at the same font scale",
                    first,
                    continueReadingCardHeightDp(isWide, 1.3f),
                    0f,
                )
            }
        }
    }

    @Test
    fun smallerAndInvalidFontScalesDoNotShrinkTheCard() {
        assertEquals(92f, continueReadingCardHeightDp(false, 0.85f), 0.001f)
        assertEquals(92f, continueReadingCardHeightDp(false, Float.NaN), 0.001f)
        assertEquals(92f, continueReadingCardHeightDp(false, Float.POSITIVE_INFINITY), 0.001f)
    }
}
