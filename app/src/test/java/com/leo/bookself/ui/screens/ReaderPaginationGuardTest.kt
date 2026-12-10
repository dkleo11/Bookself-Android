package com.leo.bookself.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「版心量准了才分页」的守卫（纯逻辑，JVM 可跑）。
 *
 * 真机症状（资源占用高 / 打开大书卡顿）：窗口过渡、键盘收起、旋转的中间帧里
 * `BoxWithConstraints` 会先给出一个只有几十 px 的版心；拿它把整本书排一遍，
 * 页数会膨胀到「一行一页」，随后真实尺寸到了又白排一次。守卫必须挡住这种帧，
 * 但真实的小屏 / 分屏尺寸不能被误挡。
 */
class ReaderPaginationGuardTest {

    @Test
    fun transitionalTinyBoxIsSkipped() {
        assertFalse(pageBoxIsUsable(widthPx = 900, heightPx = 40, minWidthPx = 300, minHeightPx = 300))
        assertFalse(pageBoxIsUsable(widthPx = 120, heightPx = 1200, minWidthPx = 300, minHeightPx = 300))
        assertFalse(pageBoxIsUsable(widthPx = 0, heightPx = 0, minWidthPx = 300, minHeightPx = 300))
    }

    @Test
    fun realViewportIsPaginated() {
        // 常见手机竖屏可用正文区（约 1080×1700px）。
        assertTrue(pageBoxIsUsable(1080, 1700, 300, 300))
        // 分屏 / 小屏也远高于阈值：不能被误判成「中间帧」。
        assertTrue(pageBoxIsUsable(400, 420, 300, 300))
    }

    @Test
    fun thresholdIsInclusiveAndNeverZero() {
        assertTrue(pageBoxIsUsable(300, 300, 300, 300))
        // 阈值传 0 / 负数时按 1px 处理：任何真实尺寸都算可用。
        assertTrue(pageBoxIsUsable(1, 1, 0, 0))
        assertFalse(pageBoxIsUsable(0, 1, 0, 0))
    }
}
