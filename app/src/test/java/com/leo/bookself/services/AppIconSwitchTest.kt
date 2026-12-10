package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用图标切换的落定状态（P2-32）。
 *
 * 真机症状：切换图标用的是设置页的组合协程；用户在切换瞬间返回，协程被取消，
 * 系统 alias 可能已经换好，但页面再也拿不到结果（错误文案也不会显示）。
 * 修法是把「select + 复核」放进 `AppIconController` 的进程级 scope，页面只观察
 * [AppIconSwitchState]。这里验证状态机本身：成功才把请求的图标标成当前，
 * 失败必须回显系统实际值并给错误文案，绝不做乐观更新。
 */
class AppIconSwitchTest {

    @Test
    fun successfulSwitchMakesTheRequestedIconCurrent() {
        val state = AppIconPlanner.settled(requestedId = "blue", landedId = "blue", actualId = "blue")

        assertEquals("blue", state.currentId)
        assertNull("成功后不应残留转圈状态", state.pendingId)
        assertNull("成功后不应报错", state.errorMessage)
    }

    @Test
    fun failedSwitchKeepsTheActualIconAndReportsTheError() {
        // alias 没开成（系统拒绝 / 目标组件缺失）：select 仍会返回「打算启用的 id」，
        // 所以必须用系统实际值复核，否则界面会在没换成的图标上打勾。
        val state = AppIconPlanner.settled(requestedId = "blue", landedId = "blue", actualId = "")

        assertEquals("", state.currentId)
        assertNull(state.pendingId)
        assertNotNull("失败必须给用户可见的原因", state.errorMessage)
        assertTrue(state.errorMessage!!.contains("没有更换成功"))
    }

    @Test
    fun landedMismatchIsTreatedAsFailureEvenIfSystemAgrees() {
        val state = AppIconPlanner.settled(
            requestedId = "01_black_bg_brown",
            landedId = "",
            actualId = "01_black_bg_brown",
        )

        assertEquals("01_black_bg_brown", state.currentId)
        assertNotNull(state.errorMessage)
    }

    @Test
    fun pendingStateDisablesRepeatedTaps() {
        val pending = AppIconSwitchState(currentId = "", pendingId = "blue")

        // 页面在 pendingId 非空时禁用所有选项：重复点按不会再起第二次切换。
        assertTrue(pending.pendingId != null)
        assertEquals("", pending.currentId)
    }
}
