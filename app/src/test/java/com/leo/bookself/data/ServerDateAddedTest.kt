package com.leo.bookself.data

import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-20：服务器新书 dateAdded 必须用 SMB mtime（RefDate 编码）；mtime 为 null
 * 时回退当前时间且不崩；已有书刷新时保留旧 dateAdded。只测纯函数，不依赖
 * Android framework，可跑 JVM 单测。
 */
class ServerDateAddedTest {

    /** 2024-05-01T08:30:00Z：epoch = 1714552200 秒，RefDate 秒 = 736245000.0。 */
    private val modifiedEpochMillis = 1_714_552_200_000L
    private val expectedRefSeconds = 736_245_000.0

    @Test
    fun mtimeConvertsToExactRefDateSeconds() {
        val dateAdded = refDateFromServerModified(modifiedEpochMillis)
        assertEquals(expectedRefSeconds, dateAdded, 0.0)
        // round-trip：RefDate 编码转回 epoch 毫秒应精确回到原值（秒级无精度损失）。
        assertEquals(modifiedEpochMillis, RefDate.toMillis(dateAdded))
    }

    @Test
    fun nullMtimeFallsBackToCurrentTimeWithoutCrashing() {
        val before = RefDate.now()
        val dateAdded = refDateFromServerModified(null)
        val after = RefDate.now()
        assertTrue(dateAdded >= before)
        assertTrue(dateAdded <= after)
        // 显式传入 now 时原样返回，便于确定性校验。
        assertEquals(321.0, refDateFromServerModified(null, nowRefSeconds = 321.0), 0.0)
    }

    @Test
    fun existingBookKeepsItsOwnDateAdded() {
        val old = Book(title = "旧服务器书", dateAdded = 111.5)
        assertEquals(111.5, serverDateAdded(old, modifiedEpochMillis), 0.0)
        // 新书（无旧记录）才用 mtime。
        assertEquals(expectedRefSeconds, serverDateAdded(null, modifiedEpochMillis), 0.0)
    }
}
