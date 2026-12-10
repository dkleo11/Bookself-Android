package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自订主题预览的纸色/字色（P2-26）。
 *
 * 真机症状：预览框以前固定用 `MaterialTheme.colorScheme.onSurfaceVariant` 当字色、
 * 字体用 `BookPaginator.typefaceFor`（只认 songti/serif，导入字体/仓耳一律显示成系统
 * sans）。用户在预览里调完字号/行距/字体回到正文，看到的对比度和字形都不一样。
 *
 * 修法是把「主题 × 深浅 → 纸色/字色」收成 [previewPaper]，正文的 `background` /
 * `textColor` 与预览框都只读这一份，测试据此核对两侧不会各算一套。
 */
class ReaderPreviewPaperTest {

    @Test
    fun previewPaperIsTheSamePaperAndInkTheReaderUses() {
        for (spec in ReaderThemes) {
            val light = previewPaper(spec, dark = false)
            assertEquals("${spec.key} 浅色纸", spec.lightBackground, light.background)
            assertEquals("${spec.key} 浅色字", spec.lightText, light.text)

            val dark = previewPaper(spec, dark = true)
            assertEquals("${spec.key} 深色纸", spec.darkBackground, dark.background)
            assertEquals("${spec.key} 深色字", spec.darkText, dark.text)
        }
    }

    @Test
    fun everyThemeKeepsReadableContrastInBothAppearances() {
        for (spec in ReaderThemes) {
            for (isDark in listOf(false, true)) {
                val paper = previewPaper(spec, isDark)
                // 纸色与字色必须不同：预览不能把正文色叠成「同色同底」的空白框。
                assertNotEquals("${spec.key} dark=$isDark", paper.background, paper.text)
            }
        }
    }

    @Test
    fun paperThemeIsNotTheSystemSurfaceInDarkMode() {
        // 深色纸张主题的纸色是暖色深底，不是系统 surfaceVariant；预览必须跟着主题走。
        val paper = ReaderThemes.first { it.key == "paper" }
        val dark = previewPaper(paper, dark = true)
        assertEquals(paper.darkBackground, dark.background)
        assertTrue(dark.background != 0xFF1C1C1FL)
    }
}
