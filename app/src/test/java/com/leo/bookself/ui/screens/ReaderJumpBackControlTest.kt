package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 阅读页页脚左槽位的回退按钮。
 *
 * 规则：链接/目录跳转留下 [jumpBackStack] 时，优先显示左下角「返回」；
 * 其次才是快速翻页 / 进度拖动后的「撤销」（[footerLeadingAction] 的 showRewind）。
 * 两种状态互斥——同一槽位不能同时出现两个按钮，槽位尺寸也不随按钮有无变化。
 */
class ReaderJumpBackControlTest {

    @Test fun jumpBackTakesTheSlotAndSuppressesRewind() {
        // 跳转返回与快速翻页撤销同时成立时，只显示跳转返回，避免两个回退钮并存。
        assertEquals(
            FooterLeadingAction.JumpBack,
            footerLeadingAction(hasJumpBack = true, showRewind = true),
        )
    }

    @Test fun rewindShowsWhenThereIsNoJumpBack() {
        assertEquals(
            FooterLeadingAction.Rewind,
            footerLeadingAction(hasJumpBack = false, showRewind = true),
        )
    }

    @Test fun jumpBackAloneShowsTheBackButton() {
        assertEquals(
            FooterLeadingAction.JumpBack,
            footerLeadingAction(hasJumpBack = true, showRewind = false),
        )
    }

    @Test fun emptySlotWhenNeitherStateIsActive() {
        assertEquals(
            FooterLeadingAction.None,
            footerLeadingAction(hasJumpBack = false, showRewind = false),
        )
    }

    @Test fun everyCombinationHasExactlyOneWinner() {
        // 穷举两态：结果要么是唯一一种按钮，要么为空，不存在「两者都显示」。
        for (hasJumpBack in listOf(false, true)) {
            for (showRewind in listOf(false, true)) {
                val action = footerLeadingAction(hasJumpBack, showRewind)
                assertFalse(
                    "hasJumpBack=$hasJumpBack, showRewind=$showRewind 时出现非法状态",
                    action == FooterLeadingAction.JumpBack && showRewind && !hasJumpBack,
                )
                if (hasJumpBack) assertEquals(FooterLeadingAction.JumpBack, action)
                else if (showRewind) assertEquals(FooterLeadingAction.Rewind, action)
                else assertEquals(FooterLeadingAction.None, action)
            }
        }
    }
}
