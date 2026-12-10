package com.leo.bookself.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * E-Ink Mode「重启生效」契约：
 *  - 启动时只从 prefs 读一次到 bootEnabled；
 *  - 设置页 setEnabled 只写 prefs，不改变当前进程快照；
 *  - 下一次 initAtBoot 才读到新值（=重启后生效）。
 */
class EInkModeTest {

    private lateinit var prefs: FakeSharedPreferences

    @Before
    fun reset() {
        prefs = FakeSharedPreferences()
        EInkMode.initAtBoot(prefs)
        assertFalse(EInkMode.isBootEnabled)
    }

    /**
     * 全局单例的启动快照必须在本类测试结束后归零：
     * 否则同 JVM 里后跑的 BookPaginator 测试会继承 eInk=true，排版结果全变。
     */
    @After
    fun tearDown() {
        EInkMode.initAtBoot(FakeSharedPreferences())
    }

    @Test
    fun bootReadsStoredPreference() {
        prefs.edit().putBoolean(EInkMode.PREF_KEY, true).apply()
        EInkMode.initAtBoot(prefs)
        assertTrue(EInkMode.isBootEnabled)
        assertTrue(EInkMode.bootEnabled)
    }

    @Test
    fun bootDefaultsOffWhenPreferenceMissing() {
        EInkMode.initAtBoot(prefs)
        assertFalse(EInkMode.isBootEnabled)
    }

    @Test
    fun changingPreferenceAfterBootDoesNotChangeSnapshot() {
        prefs.edit().putBoolean(EInkMode.PREF_KEY, true).apply()
        EInkMode.initAtBoot(prefs)
        assertTrue(EInkMode.isBootEnabled)

        // 模拟设置页写入相反值：当前会话必须保持启动时的快照。
        prefs.edit().putBoolean(EInkMode.PREF_KEY, false).apply()
        assertFalse(prefs.getBoolean(EInkMode.PREF_KEY, true))
        assertTrue(EInkMode.isBootEnabled)
    }

    @Test
    fun setEnabledWritesPreferenceWithoutChangingCurrentSession() {
        EInkMode.initAtBoot(prefs)

        EInkMode.setEnabled(prefs, true)

        assertTrue("setEnabled 必须落盘", prefs.getBoolean(EInkMode.PREF_KEY, false))
        assertFalse("当前会话行为不能随设置页切换立即改变", EInkMode.isBootEnabled)
    }

    @Test
    fun nextBootAppliesSavedPreference() {
        EInkMode.initAtBoot(prefs)
        EInkMode.setEnabled(prefs, true)
        assertFalse(EInkMode.isBootEnabled)

        // 模拟重启：Application 再次 initAtBoot，读到设置页保存的值。
        EInkMode.initAtBoot(prefs)
        assertTrue(EInkMode.isBootEnabled)
    }

    @Test
    fun disablingThenRestartTurnsSnapshotOff() {
        prefs.edit().putBoolean(EInkMode.PREF_KEY, true).apply()
        EInkMode.initAtBoot(prefs)
        assertTrue(EInkMode.isBootEnabled)

        EInkMode.setEnabled(prefs, false)
        assertTrue("关闭也要重启后生效", EInkMode.isBootEnabled)

        EInkMode.initAtBoot(prefs)
        assertFalse(EInkMode.isBootEnabled)
    }

    @Test
    fun preferenceKeyAndStoreStayCompatible() {
        assertEquals("bookself.einkMode", EInkMode.PREF_KEY)
        assertEquals("bookself", EInkMode.PREFS_NAME)
    }

    @Test
    fun setEnabledAfterBootKeepsSnapshot() {
        prefs.edit().putBoolean(EInkMode.PREF_KEY, true).apply()
        EInkMode.initAtBoot(prefs)
        assertTrue(EInkMode.isBootEnabled)

        // 设置页写入新值不会让当前会话的启动快照变成「立即生效」。
        EInkMode.setEnabled(prefs, false)
        assertTrue(EInkMode.isBootEnabled)
    }
}
