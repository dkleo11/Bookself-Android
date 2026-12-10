package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「含图片的页面翻不了页」的事件归属规则（纯逻辑，JVM 可跑）。
 *
 * 真机症状：整页插图（正文为空）的页轻点/轻扫都不翻页，正文页正常。
 * 根因是 TextView 在纯图页被 `setTextIsSelectable(false)` 之后既不 clickable 也没有
 * MovementMethod，`onTouchEvent` 对 ACTION_DOWN 返回 false —— 控件不消费 DOWN，
 * 后续 MOVE/UP 就不会再发给 OnTouchListener，点击三分区与横滑判定全都收不到事件。
 *
 * 所以规则必须是「没有可选正文的页由阅读器自己消费 DOWN」，正文页仍然交给 TextView
 * （长按选词、系统标注菜单都依赖它自己处理 DOWN/MOVE）。
 */
class ReaderImagePageTouchTest {

    @Test
    fun imagePageWithoutTextIsOwnedByReader() {
        // 整页插图：正文为空（PageText 里用 U+FFFC 占位，但不是可选文本）。
        assertTrue(pageConsumesDown(hasText = false))
    }

    @Test
    fun textPageKeepsTextviewSelection() {
        // 正文页必须让 TextView 拿到 DOWN，否则长按选区/标注菜单直接失效。
        assertFalse(pageConsumesDown(hasText = true))
    }

    @Test
    fun blankPageStillTurnsEvenWithoutImages() {
        // 兜底空白页（章节解析失败）也不能变成「翻不动的死页」。
        assertTrue(pageConsumesDown(hasText = false))
    }

    @Test
    fun tapZonesOnImagePageMatchFullPageWidth() {
        // 图片页的命中区按整页宽度算：左右各 1/6 翻页，中间开关工具栏。
        val width = 1080
        assertEquals(ReaderTapZone.Previous, tapZoneFor(0f, width))
        assertEquals(ReaderTapZone.Next, tapZoneFor(width - 1f, width))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(width / 2f, width))
    }

    @Test
    fun tapOnImagePageWithinHoldWindowIsATap() {
        // 轻点（无位移、按住 < 300ms）必须判成 Tap，而不是被当成 None 丢掉。
        assertEquals(
            PageGesture.Tap,
            classifyPageGesture(dxPx = 2f, dyPx = 1f, holdMs = 80, touchSlopPx = 8f, swipeThresholdPx = 60f),
        )
    }

    @Test
    fun quickFlickOnImagePageTurnsPage() {
        // 极快轻扫（DOWN/UP 之间只有很少事件）也必须按方向翻页。
        assertEquals(
            PageGesture.Swipe(1),
            classifyPageGesture(dxPx = -120f, dyPx = 4f, holdMs = 120, touchSlopPx = 8f, swipeThresholdPx = 60f),
        )
        assertEquals(
            PageGesture.Swipe(-1),
            classifyPageGesture(dxPx = 140f, dyPx = 3f, holdMs = 120, touchSlopPx = 8f, swipeThresholdPx = 60f),
        )
    }

    @Test
    fun longPressIsNotATap() {
        // 按住超过 300ms 不属于点击：正文页要留给长按选区，图片页也不该误翻。
        assertEquals(
            PageGesture.None,
            classifyPageGesture(dxPx = 1f, dyPx = 1f, holdMs = 600, touchSlopPx = 8f, swipeThresholdPx = 60f),
        )
    }

    @Test
    fun verticalScrollOnImagePageIsNotATurn() {
        // 竖滑不翻页（分页页直接吃掉，整章页交给页内滚动）。
        assertEquals(
            PageGesture.None,
            classifyPageGesture(dxPx = 6f, dyPx = -220f, holdMs = 400, touchSlopPx = 8f, swipeThresholdPx = 60f),
        )
    }

    @Test
    fun rapidTurnsAcrossImagePageStepOnePageEach() {
        // 5 页的书，第 2 页是插图页（0 基下标 1）：连点右 1/6 要依次 1 → 2 → 3，
        // 不能在插图页原地打转，也不能越过边界翻到空白。
        var page = 0
        repeat(4) { page = turnTarget(page, pageCount = 5, direction = 1, spread = false) }
        assertEquals(4, page)
        assertEquals(4, turnTarget(4, pageCount = 5, direction = 1, spread = false))
        assertEquals(0, turnTarget(0, pageCount = 5, direction = -1, spread = false))
    }

    @Test
    fun spreadTurnsSkipTwoPagesOverImagePage() {
        // 横屏双页：插图页在右栏时照样按两页步进，且停在合法页。
        assertEquals(2, turnTarget(0, pageCount = 4, direction = 1, spread = true))
        assertEquals(0, turnTarget(2, pageCount = 4, direction = -1, spread = true))
        assertEquals(2, turnTarget(2, pageCount = 3, direction = 1, spread = true))
    }
}
