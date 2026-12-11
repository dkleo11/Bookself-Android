package com.leo.bookself.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 被动同步提速契约（纯逻辑，不依赖 Android）：
 *  - 前台定时轮从 180 秒降到 30 秒，间隔必须小于旧口径；
 *  - 「保存后立即拉一次」按 15 秒窗口节流：同一窗口内连续翻页只放行一次唤醒；
 *  - 被动循环刚跑过一轮也算窗口起点，不会为一页再开一次 SMB。
 */
class PassiveSyncWakeTest {

    @Test
    fun passiveIntervalIsThirtySecondsAndShorterThanOldCadence() {
        assertEquals(30_000L, LibraryRepository.PASSIVE_INTERVAL_MS)
        assertTrue(
            "30 秒必须明显快于旧的 180 秒被动刷新",
            LibraryRepository.PASSIVE_INTERVAL_MS < 180_000L,
        )
    }

    @Test
    fun wakeThrottleWindowIsFifteenSeconds() {
        assertEquals(15_000L, LibraryRepository.PASSIVE_WAKE_THROTTLE_MS)
        // 节流窗口不能长过一轮定时轮：否则保存唤醒失去意义。
        assertTrue(LibraryRepository.PASSIVE_WAKE_THROTTLE_MS <= LibraryRepository.PASSIVE_INTERVAL_MS)
    }

    @Test
    fun repeatedSavesInsideWindowTriggerOnlyOnce() {
        val throttle = PassiveWakeThrottle(LibraryRepository.PASSIVE_WAKE_THROTTLE_MS)
        val base = 1_000L
        // 连续翻页：同一节流窗口内 5 次保存，只有第一次真正唤醒。
        assertTrue(throttle.tryTrigger(base))
        for (i in 1..4) assertFalse(throttle.tryTrigger(base + i * 1_000L))
        assertFalse(throttle.tryTrigger(base + LibraryRepository.PASSIVE_WAKE_THROTTLE_MS - 1))
    }

    @Test
    fun windowBoundaryAndNextWindowTriggerAgain() {
        val throttle = PassiveWakeThrottle(15_000L)
        assertTrue(throttle.tryTrigger(0L))
        assertFalse(throttle.tryTrigger(14_999L))
        // 到点（>= 窗口）即视为新窗口：保存可以再次提前拉取。
        assertTrue(throttle.tryTrigger(15_000L))
        assertFalse(throttle.tryTrigger(15_001L))
    }

    @Test
    fun passiveRunMarksWindowSoFreshSaveDoesNotReRun() {
        val throttle = PassiveWakeThrottle(15_000L)
        // 定时轮刚在 T 开跑，T+3 秒保存：不算新窗口，丢弃这次唤醒。
        throttle.markRan(10_000L)
        assertFalse(throttle.tryTrigger(13_000L))
        // 距那轮已超过 15 秒：保存重新拿到一次提前唤醒。
        assertTrue(throttle.tryTrigger(25_001L))
    }

    @Test
    fun clockRollbackDoesNotWedgingWakes() {
        val throttle = PassiveWakeThrottle(15_000L)
        throttle.markRan(1_000_000L)
        // 时间源异常回拨时允许重新起算，避免之后永远不再唤醒。
        assertTrue(throttle.tryTrigger(500L))
        assertFalse(throttle.tryTrigger(600L))
    }
}
