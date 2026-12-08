package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 阅读页手势判定（纯 JVM）。
 *
 * 背景：`AnimatedContent` 转场时页面被横向平移，`MotionEvent.x` 是「view 内坐标」会跟着
 * 位移（右 1/6 的连点会落进中间区，变成开关工具栏），快速连点因此漏翻页。判定必须用
 * 屏幕坐标（`rawX`）换成「页面内坐标」再做三分区；滑动方向同理。
 */
class ReaderTapGestureTest {

    @Test fun tapZoneSplitsBetweenPreviousChromeAndNext() {
        // 页宽 1080：左 1/6 = 0..180，右 5/6 = 900..1080。
        assertEquals(ReaderTapZone.Previous, tapZoneFor(0f, 1080))
        assertEquals(ReaderTapZone.Previous, tapZoneFor(179f, 1080))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(180f, 1080))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(540f, 1080))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(900f, 1080))
        assertEquals(ReaderTapZone.Next, tapZoneFor(901f, 1080))
        assertEquals(ReaderTapZone.Next, tapZoneFor(1079f, 1080))
    }

    @Test fun tapZoneIsRelativeToThePageNotTheScreen() {
        // 转场实测：手指在屏幕 x=1000（右 1/6），页面右移 669px 时 view 内 x=331。
        // 用 view 内坐标会算成中间区（只开关工具栏）→ 就是「快速连点漏翻页」。
        assertEquals(ReaderTapZone.Next, tapZoneFor(1000f, 1080))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(331f, 1080))
        // 双页右栏（屏幕 600..1040，宽 440）：屏幕上 x=630 属该栏自己的「上一页」区，
        // 若误用整屏坐标就会变成中间区。
        assertEquals(ReaderTapZone.Previous, tapZoneFor(30f, 440))
        assertEquals(ReaderTapZone.Chrome, tapZoneFor(630f, 1080))
    }

    @Test fun shortStillTouchIsATap() {
        assertEquals(PageGesture.Tap, classifyPageGesture(dxPx = 3f, dyPx = 4f, holdMs = 90, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }

    @Test fun longHoldIsNotATap() {
        // 长按交给 TextView 做选区：不能当成翻页点击。
        assertEquals(PageGesture.None, classifyPageGesture(dxPx = 2f, dyPx = 2f, holdMs = 620, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }

    @Test fun leftwardSwipeTurnsForward() {
        assertEquals(PageGesture.Swipe(1), classifyPageGesture(dxPx = -300f, dyPx = 8f, holdMs = 120, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }

    @Test fun rightwardSwipeTurnsBackward() {
        assertEquals(PageGesture.Swipe(-1), classifyPageGesture(dxPx = 300f, dyPx = -6f, holdMs = 140, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }

    @Test fun swipeNeedsToBeatVerticalTravel() {
        // 竖直位移更大 = 页内滚动/选区，不算横滑翻页。
        assertEquals(PageGesture.None, classifyPageGesture(dxPx = -200f, dyPx = 260f, holdMs = 200, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }

    @Test fun mediumMoveIsNeitherTapNorSwipe() {
        assertEquals(PageGesture.None, classifyPageGesture(dxPx = 60f, dyPx = 10f, holdMs = 90, touchSlopPx = 21f, swipeThresholdPx = 157f))
    }
}
