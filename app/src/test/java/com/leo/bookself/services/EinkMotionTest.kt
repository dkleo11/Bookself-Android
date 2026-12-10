package com.leo.bookself.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * EinkMotion：E-Ink 快照开启时时长归零（直切），关闭时保持原时长。
 */
class EinkMotionTest {

    private lateinit var prefs: FakeSharedPreferences

    @Before
    fun reset() {
        prefs = FakeSharedPreferences()
        EInkMode.initAtBoot(prefs)
        assertFalse(EinkMotion.enabled)
    }

    /** 全局快照归零（bootEnabled 只由 initAtBoot 写入），避免污染同 JVM 的其它排版/分页测试（它们读 EInkMode.isBootEnabled）。 */
    @After
    fun tearDown() {
        EInkMode.initAtBoot(FakeSharedPreferences())
    }

    private fun bootWith(eInk: Boolean) {
        prefs.edit().putBoolean(EInkMode.PREF_KEY, eInk).apply()
        EInkMode.initAtBoot(prefs)
    }

    @Test
    fun durationKeepsBaseValueWhenEInkOff() {
        bootWith(false)
        assertFalse(EinkMotion.enabled)
        assertEquals(160, EinkMotion.duration(160))
        assertEquals(140, EinkMotion.duration(140))
        assertEquals(300, EinkMotion.duration(300))
    }

    @Test
    fun durationIsZeroWhenEInkOn() {
        bootWith(true)
        assertTrue(EinkMotion.enabled)
        assertEquals(0, EinkMotion.duration(160))
        assertEquals(0, EinkMotion.duration(140))
        assertEquals(0, EinkMotion.duration(90))
    }

    @Test
    fun zeroBaseStaysZeroEitherWay() {
        bootWith(false)
        assertEquals(0, EinkMotion.duration(0))
        bootWith(true)
        assertEquals(0, EinkMotion.duration(0))
    }

    @Test
    fun motionFollowsBootSnapshotNotSavedPreference() {
        bootWith(false)
        // 设置页改了偏好但没重启：动效仍按启动快照保持原时长。
        EInkMode.setEnabled(prefs, true)
        assertFalse(EinkMotion.enabled)
        assertEquals(160, EinkMotion.duration(160))

        // 重启后才归零。
        EInkMode.initAtBoot(prefs)
        assertTrue(EinkMotion.enabled)
        assertEquals(0, EinkMotion.duration(160))
    }
}
