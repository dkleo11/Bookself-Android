package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正文行内插图（U+FFFC 占位）的尺寸回归。
 *
 * 真机症状：行距调到 2.0 时，761px 的章节开头肖像被 StaticLayout 乘成 1522px 的行高，
 * 分页以为它放不下而另起一页；那一页除了图只剩 2 个字符，正文全部被推到下一页。
 * 这里锁住四件事：
 *  1. 与正文同页的小图保持原图自然尺寸、绝不放大到版心宽，且附件高度给正文留足空间；
 *  2. 与正文同页的大图按页高 58% 等比缩进，宽度同步缩窄、不超页；
 *  3. **纯插图页**（该页只有图 / 图注）的图放宽到 85%（不再被 58% 白白压小）；
 *  4. 图注并进同一个 attachment（高度 = 图 + 图注），从结构上不会被拆页。
 *
 * 纯函数（JVM 可跑），分页测量与渲染共用同一份结果。
 */
class InlineImageLayoutTest {

    private val pageHeight = 1879  // 真机 Pixel 6 420dpi 的正文版心高度
    private val columnWidth = 784  // 同一台设备、48dp 页边距下的版心宽度

    @Test
    fun smallChapterStartImageKeepsNaturalSizeAndLeavesRoomForText() {
        // 《伦敦蒙难记》第五章开头肖像：原图 570×761，声明尺寸 164×220。
        // 小图必须按原图像素显示（不放大到 784 版心宽），高度 761 只占页高 40.5%，
        // 图片行之后还能放下十余行正文 —— 这就是「图与正文同页」的尺寸前提。
        val box = fitInlineImageBox(570, 761, columnWidth, pageHeight)!!
        assertEquals(570, box.imageWidthPx)
        assertEquals(761, box.imageHeightPx)
        assertEquals(761, box.attachmentHeightPx)
        assertTrue("小图不能被放大到版心宽", box.imageWidthPx <= 570)
        assertTrue(
            "761px 只应占页高 40.5%，不能吞掉整页",
            box.attachmentHeightPx <= (pageHeight * 0.58f).toInt(),
        )
        assertTrue(
            "必须给同页正文留下至少 30% 页高",
            box.attachmentHeightPx <= (pageHeight * 0.70f).toInt(),
        )
    }

    @Test
    fun smallDeclaredImageIsNeverUpscaledToColumnWidth() {
        // CSS 声明 164×220 的小图：即使版心 1000px 宽，也只按原图 164×220 画，
        // 不能为了「铺满版心」把 164px 的图放大 6 倍。
        val box = fitInlineImageBox(164, 220, 1000, pageHeight)!!
        assertEquals(164, box.imageWidthPx)
        assertEquals(220, box.imageHeightPx)
    }

    @Test
    fun oversizedImageIsCappedAtPageHeightShareAndKeepsAspectRatio() {
        // 1000×3000 的超长图：高度封顶到 1879×58% = 1089，宽度按比例缩到 363，
        // 绝不能出现「宽度铺满版心、高度超页」的插图页。
        val box = fitInlineImageBox(1000, 3000, columnWidth, pageHeight)!!
        assertEquals(1089, box.imageHeightPx)
        assertEquals(363, box.imageWidthPx)
        assertTrue("宽度必须等比缩窄", box.imageWidthPx <= columnWidth)
        assertTrue(
            "高度不能超过页高 58%",
            box.imageHeightPx <= inlineImageHeightBudget(pageHeight),
        )
        // 比例误差只允许取整带来的 1px。
        val expectedRatio = 1000.0 / 3000.0
        assertTrue(
            "必须保持原图长宽比",
            kotlin.math.abs(box.imageWidthPx.toDouble() / box.imageHeightPx - expectedRatio) < 0.002,
        )
    }

    // ---------- 整页插图（该页只有图 / 图注）允许 85% ----------

    @Test
    fun wholePageImageMayUse85PercentButTextPageImageStays58() {
        // 同一张 1000×4000 的竖图：和正文同页时只能 58%；确认独占一页后可用 85%。
        val withText = fitInlineImageBox(1000, 4000, columnWidth, pageHeight)!!
        val fullPage = fitInlineImageBox(1000, 4000, columnWidth, pageHeight, allowFullPage = true)!!
        val reset = (pageHeight * 0.58f).toInt()      // 1089
        val full = (pageHeight * 0.85f).toInt()       // 1597
        assertEquals("正文同页必须压到 58%", reset, withText.imageHeightPx)
        assertEquals("整页图放宽到 85%", full, fullPage.imageHeightPx)
        assertTrue("整页图必须比正文同页的图大", fullPage.imageHeightPx > withText.imageHeightPx)
        // 宽度按原图比例缩窄，不能为了填满宽度而变形。
        assertEquals(399, fullPage.imageWidthPx)
        assertEquals(272, withText.imageWidthPx)
        // 85% 仍然给页眉/页脚留了呼吸位，不能等于整页。
        assertTrue("整页图不能占满整页", fullPage.attachmentHeightPx <= (pageHeight * 0.85f).toInt())
    }

    @Test
    fun wholePageImageWithCaptionKeepsImageAndCaptionOnOnePageUnder85Percent() {
        // 图注不能把「图 + 图注」顶出整页：attachment 仍 ≤ 85% 页高，图注与图同 glyph。
        val captionHeight = 300
        val box = fitInlineImageBox(
            intrinsicWidth = 1200,
            intrinsicHeight = 2400,
            maxWidthPx = columnWidth,
            contentHeightPx = pageHeight,
            captionHeightPx = captionHeight,
            allowFullPage = true,
        )!!
        assertEquals(
            "图 + 图注必须 ≤ 85% 页高",
            (pageHeight * 0.85f).toInt(),
            box.attachmentHeightPx,
        )
        assertEquals(
            "图注必须和图共享同一个附件高度",
            box.attachmentHeightPx,
            box.imageHeightPx + captionHeight,
        )
        assertTrue("有图注时附件取整栏，图注居中", box.widthPx >= columnWidth)
    }

    @Test
    fun pageWithOnlyImageAndCaptionCountsAsWholePageImage() {
        // 分页把正文切成「标题页」+「只有图的一页」+「正文页」：
        // 只有图的那一页（前后只剩换行）是纯图页；带正文的页都不是。
        val text = "第五章 伦敦蒙难\n\n\uFFFC\n\n正文第一行\n第二行\n"
        val imageOffset = text.indexOf('\uFFFC')
        val ranges = listOf(
            0 to imageOffset,
            imageOffset to imageOffset + 2,   // "\uFFFC\n"
            imageOffset + 2 to text.length,
        )
        val fullPage = fullPageImageOffsets(text, ranges, listOf(imageOffset))
        assertEquals("只有图的一页必须判定为整页图", setOf(imageOffset), fullPage)

        // 同一张图落在「图 + 正文同页」的范围里时不能算整页图。
        val withTextPage = fullPageImageOffsets(text, listOf(0 to text.length), listOf(imageOffset))
        assertTrue("有正文同页时不能放宽", withTextPage.isEmpty())
    }

    @Test
    fun pageWithTwoImagesIsNotTreatedAsWholePageImage() {
        // 一页里挂两张图时不能把两张都放大到 85%：它们会互相顶出页外。
        val text = "\uFFFC\n\uFFFC\n"
        val ranges = listOf(0 to text.length)
        val fullPage = fullPageImageOffsets(text, ranges, listOf(0, 2))
        assertTrue("一页多图不放大", fullPage.isEmpty())
    }

    @Test
    fun pageShowsOnlyImagesIgnoresWhitespaceAndPlaceholders() {
        assertTrue(pageShowsOnlyImages("\n\uFFFC\n"))
        assertTrue(pageShowsOnlyImages(" \u00A0\uFFFC\u3000\n"))
        assertTrue(pageShowsOnlyImages(""))
        assertFalse(pageShowsOnlyImages("\n\uFFFC\n图注不是正文，但这句话是正文"))
        assertFalse(pageShowsOnlyImages("1"))
    }

    @Test
    fun captionAndImageShareOneAttachmentAndNeverSplit() {
        // 图 + 图注是一个 glyph 的高度：attachmentHeightPx = imageHeight + captionHeight。
        // 图注再长也只把图缩小，不会把图注挤到下一页（结构上只有一个 ReplacementSpan）。
        val captionHeight = 500
        val box = fitInlineImageBox(
            intrinsicWidth = 1000,
            intrinsicHeight = 1500,
            maxWidthPx = 600,
            contentHeightPx = pageHeight,
            captionHeightPx = captionHeight,
        )!!
        assertEquals(600, box.widthPx)              // 有图注时附件取整栏
        assertEquals(543, box.imageWidthPx)         // 815×1000/1500，等比
        assertEquals(815, box.imageHeightPx)
        assertEquals(1315, box.attachmentHeightPx)  // 815 + 500
        assertEquals(
            "图注必须和图共享同一个附件高度",
            box.attachmentHeightPx,
            box.imageHeightPx + captionHeight,
        )
        assertEquals(
            "图 + 图注最多占页高 70%，必须给正文留空间",
            (pageHeight * 0.70f).toInt(),
            box.attachmentHeightPx,
        )
    }

    @Test
    fun imageLineAscentCancelsLineSpacingMultiplier() {
        // StaticLayout 会对图片行再乘一次行距倍数。761px 的图在 2.0 行距下如果直接
        // ascent=-761，会被量成 1522px；折算成 ascent=-381 后最终行高约 762px。
        val compensated = imageLineAscentPx(761, 2.0f)
        assertEquals(381, compensated)
        assertTrue("折算后行高不能超过原图 1px 以上", compensated * 2 <= 762)
        assertTrue("折算后行高也不能小于原图", compensated * 2 >= 761)

        assertEquals(761, imageLineAscentPx(761, 1.0f))
        // 非法行距（0 / NaN）按 1.0 处理，不能让行高变成 0 或无穷大。
        assertEquals(761, imageLineAscentPx(761, 0.0f))
        assertEquals(761, imageLineAscentPx(761, Float.NaN))
        assertEquals(1, imageLineAscentPx(0, 2.0f))
        // 整页图的 85% 盒子同样要折算，否则 2.0 行距下会被乘回 170% 页高。
        val fullPageBox = (pageHeight * 0.85f).toInt()
        assertEquals(kotlin.math.ceil(fullPageBox / 2.0).toInt(), imageLineAscentPx(fullPageBox, 2.0f))
    }

    @Test
    fun invalidIntrinsicSizeFallsBackToInvisiblePlaceholder() {
        assertNull(fitInlineImageBox(0, 220, columnWidth, pageHeight))
        assertNull(fitInlineImageBox(164, 0, columnWidth, pageHeight))
        assertNull(fitInlineImageBox(164, 220, 0, pageHeight))
    }
}
