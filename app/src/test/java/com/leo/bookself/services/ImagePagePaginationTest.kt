package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插图页的「可用高度」与排版计划（纯函数，JVM 可跑）。
 *
 * 真机症状：小视口 / 大字号下，图片页的高度预算和版心高度是两套算法，
 * 图片一超出版心就被整章裁掉（或反过来只显示一条边）。这里把预算收敛到一个函数，
 * 分页与渲染共用；并覆盖「单图页」「图文混排（图注在正文页）」「多图章节」。
 */
class ImagePagePaginationTest {

    @Test
    fun imageBudgetLeavesBreathingRoomBelowPage() {
        // 版心 1000px → 图片最高 850px：底部留一行呼吸位，图不会被页边裁掉。
        assertEquals(850, imagePageHeightBudget(1000))
        // 小视口（分屏 / 大字号把版心压到 360px）同样按比例缩，不会超过版心。
        assertEquals(306, imagePageHeightBudget(360))
        assertTrue(imagePageHeightBudget(360) <= 360)
        // 极端退化：版心为 1px 时也必须 >0，不能返回 0 尺寸导致「整页空白」。
        assertEquals(1, imagePageHeightBudget(1))
    }

    @Test
    fun tallImageFitsRealUsableHeightOnSmallViewport() {
        // 800×2400 的长图放进「版心 420px、宽 600px」：高度封顶到预算 357，
        // 宽度等比缩到 119 —— 关键是不能返回超过 420 的高度（那就是整章裁切）。
        val budget = imagePageHeightBudget(420)
        val box = fitImageBox(800, 2400, 600, budget)!!
        assertEquals(119 to budget, box)
        assertTrue("图片高度必须落在真实可用高度内", box.second <= 420)
        assertTrue(box.first > 0)
    }

    @Test
    fun imageBoxNeverExceedsBoundsOnAnyExtreme() {
        // 属性回归：任意内在尺寸都不能超出 maxWidth / maxHeight（分页算的盒子和渲染同源）。
        val maxWidth = 1080
        val maxHeight = imagePageHeightBudget(720)
        for (w in listOf(1, 37, 500, 1920, 5000)) {
            for (h in listOf(1, 37, 500, 3000, 8000)) {
                val box = fitImageBox(w, h, maxWidth, maxHeight) ?: continue
                assertTrue("width ${box.first} > $maxWidth ($w×$h)", box.first <= maxWidth)
                assertTrue("height ${box.second} > $maxHeight ($w×$h)", box.second <= maxHeight)
            }
        }
    }

    @Test
    fun singleImagePageGetsItsOwnPageBeforeText() {
        // 图版章（spine 里只有一张图、没有正文）：必须排出一页图，尺寸来自预算。
        val plan = planImagePages(
            ranges = emptyList(),
            images = listOf(PlannedImageSource(offset = 0, intrinsic = 1000 to 1500)),
            maxWidth = 600,
            maxHeight = imagePageHeightBudget(800),
        )
        // 1000×1500 放进 600 宽 / 680 高预算：高度封顶到 680，宽度等比缩到 453。
        assertEquals(1, plan.size)
        val page = plan.first()
        assertEquals(0, page.insertIndex)
        assertEquals(453 to 680, page.widthPx to page.heightPx)
        assertTrue(page.heightPx <= 800)
    }

    @Test
    fun mixedTextAndImageKeepsTextPageAndInsertsImagePage() {
        // 图文混排：正文 3 页，图在第 2 页中间 → 插在第 2 页之后；
        // 文本页范围完全不变（章内偏移口径不能因为插图漂移）。
        val ranges = listOf(0 to 100, 100 to 250, 250 to 400)
        val plan = planImagePages(
            ranges = ranges,
            images = listOf(PlannedImageSource(offset = 150, intrinsic = 600 to 900)),
            maxWidth = 600,
            maxHeight = imagePageHeightBudget(900),
        )
        assertEquals(1, plan.size)
        assertEquals(2, plan.first().insertIndex)
        assertEquals(3, ranges.size)
    }

    @Test
    fun captionPageStaysTextPage() {
        // 图注已挂到图片上、不占正文页：这里输入不带 captionHeight 的图，仍按「图自己一页
        // 插在正文页之前」排，正文页范围完全不变。
        val ranges = listOf(0 to 120) // 只有一段图注
        val plan = planImagePages(
            ranges = ranges,
            images = listOf(PlannedImageSource(offset = 0, intrinsic = 800 to 1200)),
            maxWidth = 600,
            maxHeight = imagePageHeightBudget(700),
        )
        assertEquals(1, plan.size)
        assertEquals(0, plan.first().insertIndex)
        assertEquals(1, ranges.size)
    }

    @Test
    fun captionedImageReservesCaptionBlockAndUsesFullColumnWidth() {
        // 图注占位高度从图片高度预算里扣掉：附件合成高度 = 图片 + 图注，仍 ≤ maxHeight。
        // 合成宽度与 iOS `combinedSize = max(imageWidth, captionWidth)` 一致：取整栏，
        // 短图不会把图注挤成很多行；位图自己仍居中绘制（imageWidthPx < widthPx）。
        val plan = planImagePages(
            ranges = emptyList(),
            images = listOf(
                PlannedImageSource(
                    offset = 0,
                    intrinsic = 1000 to 1500,
                    caption = "图注",
                    captionHeightPx = 40,
                    captionWidthPx = 600,
                ),
            ),
            maxWidth = 600,
            maxHeight = 680,
        )
        assertEquals(1, plan.size)
        val page = plan.first()
        assertEquals(600, page.widthPx)
        assertEquals(426, page.imageWidthPx)
        assertEquals(640, page.imageHeightPx)
        assertEquals(680, page.heightPx)
    }

    @Test
    fun captionWithoutMeasuredHeightFallsBackToImageOnly() {
        // 旧数据 / 未测出图注高度：不能凭空加占位，图片仍按整块预算排页。
        val plan = planImagePages(
            ranges = emptyList(),
            images = listOf(PlannedImageSource(offset = 0, intrinsic = 1000 to 1500, caption = "图注")),
            maxWidth = 600,
            maxHeight = 680,
        )
        assertEquals(453 to 680, plan.first().widthPx to plan.first().heightPx)
        assertEquals(680, plan.first().imageHeightPx)
    }

    @Test
    fun severalImagesEachGetOwnPageWithinBudget() {
        // 一章多图（画册）：每张图各自成页且都在预算内；不会把两张叠成一页超出可视高度。
        val plan = planImagePages(
            ranges = emptyList(),
            images = listOf(
                PlannedImageSource(offset = 0, intrinsic = 1000 to 1000),
                PlannedImageSource(offset = 0, intrinsic = 500 to 4000),
                PlannedImageSource(offset = 0, intrinsic = 2000 to 600),
            ),
            maxWidth = 600,
            maxHeight = imagePageHeightBudget(900),
        )
        assertEquals(3, plan.size)
        assertTrue(plan.all { it.heightPx <= 900 && it.widthPx <= 600 && it.heightPx > 0 })
        // 三张图偏移相同（章首图版）：都排在正文之前，各自独立成页。
        assertEquals(setOf(0), plan.map { it.insertIndex }.toSet())
    }

    @Test
    fun unmeasurableImageIsDroppedInsteadOfBlankPage() {
        // 读不出尺寸（SVG / 坏条目）的图不排页：否则每张坏图都变成一张空白页。
        val plan = planImagePages(
            ranges = listOf(0 to 50),
            images = listOf(PlannedImageSource(offset = 0, intrinsic = null)),
            maxWidth = 600,
            maxHeight = imagePageHeightBudget(800),
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun fitImageBoxStillRejectsZeroBudget() {
        assertNull(fitImageBox(100, 100, 600, 0))
    }
}
