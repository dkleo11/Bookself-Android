package com.leo.bookself.ui.screens

import com.leo.bookself.services.BookPaginator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「自订主题」预览与正文排版的一致性（纯逻辑，JVM 可跑）。
 *
 * 真机症状：E-Ink Mode 下正文强制字距 0 / 行距 1.8，但设置面板预览仍按用户滑杆原值
 * （`letterSpacingEm = charSpacing / fontSize`、`lineSpacingMultiplier = lineMultiplier`）
 * 渲染——预览与正文看到的是两套排版，用户以为滑杆坏了。
 *
 * 规则：预览必须直接读取 [BookPaginator.PageTextStyle] 的 effective 属性，
 * 与正文分页/渲染共用同一个计算入口（[BookPaginator.tightenTypography]），不复制常量判断。
 */
class ReaderPreviewTypographyTest {

    private fun bodyStyle(
        charSpacing: Float,
        fontSize: Float,
        lineMultiplier: Float,
        eInk: Boolean,
    ) = BookPaginator.PageTextStyle(
        textSizePx = fontSize,
        letterSpacingEm = charSpacing / fontSize,
        lineSpacingMultiplier = lineMultiplier,
        justify = true,
        eInk = eInk,
    )

    @Test
    fun eInkPreviewUsesFixedLetterSpacingZeroAndLineSpacingOnePointEight() {
        val preview = readerPreviewTypography(
            charSpacing = 4f,
            fontSize = 20f,
            lineMultiplier = 2.6f,
            eInk = true,
        )
        val body = bodyStyle(charSpacing = 4f, fontSize = 20f, lineMultiplier = 2.6f, eInk = true)

        assertEquals("预览字距必须与正文 effective 一致", body.effectiveLetterSpacingEm, preview.letterSpacingEm, 0f)
        assertEquals(
            "预览行距必须与正文 effective 一致",
            body.effectiveLineSpacingMultiplier,
            preview.lineSpacingMultiplier,
            0f,
        )
        assertEquals("E-Ink 字距固定 0", 0f, preview.letterSpacingEm, 0f)
        assertEquals(
            "E-Ink 行距固定 1.8",
            BookPaginator.EINK_LINE_SPACING_MULTIPLIER,
            preview.lineSpacingMultiplier,
            0f,
        )
        assertTrue("E-Ink 下预览应标注固定排版", preview.fixedByEInk)
    }

    @Test
    fun plainPreviewKeepsTheUserSliderValues() {
        val preview = readerPreviewTypography(
            charSpacing = 4f,
            fontSize = 20f,
            lineMultiplier = 2.6f,
            eInk = false,
        )
        val body = bodyStyle(charSpacing = 4f, fontSize = 20f, lineMultiplier = 2.6f, eInk = false)

        assertEquals(body.effectiveLetterSpacingEm, preview.letterSpacingEm, 0f)
        assertEquals(body.effectiveLineSpacingMultiplier, preview.lineSpacingMultiplier, 0f)
        assertEquals(4f / 20f, preview.letterSpacingEm, 0f)
        assertEquals(2.6f, preview.lineSpacingMultiplier, 0f)
        assertFalse("非 E-Ink 不显示固定排版提示", preview.fixedByEInk)
    }

    @Test
    fun previewNeverDivergesFromBodyEffectiveAcrossTheWholeSliderRange() {
        // 覆盖两个滑杆的极值组合：预览与正文必须逐组一致（同源 effective）。
        for (charSpacing in listOf(0f, 2.5f, 6f, 10f)) {
            for (lineMultiplier in listOf(1f, 1.6f, 1.8f, 2.5f, 3f)) {
                for (fontSize in listOf(14f, 20f, 32f)) {
                    for (eInk in listOf(true, false)) {
                        val preview = readerPreviewTypography(charSpacing, fontSize, lineMultiplier, eInk)
                        val body = bodyStyle(charSpacing, fontSize, lineMultiplier, eInk)
                        assertEquals(
                            "字距不一致 char=$charSpacing size=$fontSize eInk=$eInk",
                            body.effectiveLetterSpacingEm,
                            preview.letterSpacingEm,
                            0f,
                        )
                        assertEquals(
                            "行距不一致 line=$lineMultiplier eInk=$eInk",
                            body.effectiveLineSpacingMultiplier,
                            preview.lineSpacingMultiplier,
                            0f,
                        )
                    }
                }
            }
        }
    }
}
