package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索收紧契约：输入防抖 ≥300ms、结果上限 50 条、超出时提示「仅显示前 50 条」。
 */
class SearchLimitsTest {

    @Test
    fun debounceIsAtLeast300Milliseconds() {
        assertTrue("防抖必须 ≥300ms，实际 ${SEARCH_DEBOUNCE_MS}ms", SEARCH_DEBOUNCE_MS >= 300L)
    }

    @Test
    fun resultLimitIs50() {
        assertEquals(50, SEARCH_RESULT_LIMIT)
    }

    @Test
    fun windowKeepsAllResultsUnderLimit() {
        val window = searchResultWindow(37)
        assertEquals(37, window.shownCount)
        assertFalse(window.truncated)
    }

    @Test
    fun windowAtExactlyLimitIsNotTruncated() {
        val window = searchResultWindow(50)
        assertEquals(50, window.shownCount)
        assertFalse("正好 50 条不算超出", window.truncated)
    }

    @Test
    fun windowCapsAt50AndFlagsTruncation() {
        val window = searchResultWindow(279)
        assertEquals(50, window.shownCount)
        assertTrue(window.truncated)
    }

    @Test
    fun emptyResultsStayEmpty() {
        val window = searchResultWindow(0)
        assertEquals(0, window.shownCount)
        assertFalse(window.truncated)
    }
}
