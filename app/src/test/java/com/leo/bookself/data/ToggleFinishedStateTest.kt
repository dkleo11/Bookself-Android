package com.leo.bookself.data

import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「标记已读完 / 标记为未读」动作与 UI 口径一致的回归契约（审查 P1-1）：
 *
 * `progress = 1.0 && isFinished = false` 且 `isFinishedResolved = true` 的旧数据，
 * UI 显示「标记为未读 / 重新阅读」，点击一次必须直接走取消分支并恢复正确进度，
 * 不能先执行一次「标记已读完」清掉 `progressBeforeFinish`。
 */
class ToggleFinishedStateTest {

    private val stamp = 745_000_000.0

    private fun source(relative: String): String {
        val roots = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = roots.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    private fun legacyHundredPercent(progressBeforeFinish: Double? = 0.42) = Book(
        title = "旧100%",
        progress = 1.0,
        isFinished = false,
        pageCount = 0,
        lastOpened = 123.0,
        progressBeforeFinish = progressBeforeFinish,
    )

    @Test
    fun legacyHundredPercentUnfinishedTogglesToUnreadInOneClick() {
        val legacy = legacyHundredPercent()
        assertTrue("旧数据结构上 UI 已按已读完归类", legacy.isFinishedResolved)

        val once = toggledFinishedBookState(legacy, stamp)

        assertFalse("点一次就必须取消已读完，不能仍执行标记已读完", once.isFinished)
        assertFalse("取消后不再按已读完归类", once.isFinishedResolved)
        assertEquals("要恢复 progressBeforeFinish 快照里的进度", 0.42, once.progress, 0.0)
        assertNull("快照已用于恢复，必须清掉", once.progressBeforeFinish)
        assertEquals("取消时间戳要写入", stamp, once.finishedUpdatedAt!!, 0.0)
        assertEquals("42%", once.progressText)
    }

    @Test
    fun legacyHundredPercentWithoutSnapshotRestoresToStart() {
        val legacy = legacyHundredPercent(progressBeforeFinish = null)
        val once = toggledFinishedBookState(legacy, stamp)

        assertFalse("没有合法快照也必须取消已读完", once.isFinished)
        assertEquals("1.0 不能当恢复位置，按兜底回到 0", 0.0, once.progress, 0.0)
        assertNull(once.progressBeforeFinish)
    }

    @Test
    fun resolvedHundredPercentIsIdempotentInFinishedBookState() {
        val legacy = legacyHundredPercent()
        val again = finishedBookState(legacy, stamp + 10.0)

        assertSame("已按已读完归类的书不得再写 isFinished/清快照", legacy, again)
        assertEquals(0.42, again.progressBeforeFinish!!, 0.0)
        assertEquals(1.0, again.progress, 0.0)

        // 阅读器末页自动完成会显式传 previousProgress（此前 markOpened 已把进度写成 1.0），
        // 此时不能用 resolved 幂等短路，必须落完成状态与快照。
        val fromReader = legacy.copy(progressBeforeFinish = null)
        val autoFinished = finishedBookState(fromReader, stamp, previousProgress = 0.42)
        assertTrue(autoFinished.isFinished)
        assertEquals(0.42, autoFinished.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun placeholderHundredPercentStillMarksFinished() {
        val placeholder = Book(
            title = "占位",
            progress = 1.0,
            isFinished = false,
            pageCount = 0,
            lastOpened = null,
        )
        assertFalse("0 页且从未打开的 100% 不归一成已读完", placeholder.isFinishedResolved)

        val once = toggledFinishedBookState(placeholder, stamp)

        assertTrue("占位数据点「标记已读完」仍应生效", once.isFinished)
        assertEquals(1.0, once.progress, 0.0)
        assertEquals("已读完", once.progressText)
    }

    @Test
    fun toggleFinishedUsesResolvedStateMachine() {
        val repo = source("data/LibraryRepository.kt")
        assertTrue(
            "toggleFinished 必须委托 toggledFinishedBookState（与 UI 同口径）",
            Regex("""fun toggleFinished\(book: Book\)\s*\{[\s\S]{0,500}?toggledFinishedBookState\(existing, stamp\)""")
                .containsMatchIn(repo),
        )
        assertFalse(
            "toggleFinished 不得再按裸 existing.isFinished 分支",
            Regex("""if\s*\(\s*existing\.isFinished\s*\)""").containsMatchIn(repo),
        )
        assertTrue(
            "toggledFinishedBookState 必须读 isFinishedResolved",
            Regex("""internal fun toggledFinishedBookState\(book: Book, stamp: Double\): Book =\s*if \(book\.isFinishedResolved\) cancelFinishedBookState\(book, stamp\)\s*else finishedBookState\(book, stamp\)""")
                .containsMatchIn(repo),
        )
        assertTrue(
            "markFinished 幂等判断必须读 isFinishedResolved（显式 previousProgress 除外）",
            Regex("""if \(existing\.isFinished \|\|\s*\(previousProgress == null && existing\.isFinishedResolved\)\s*\)""")
                .containsMatchIn(repo),
        )
        assertTrue(
            "finishedBookState 幂等判断必须读 isFinishedResolved（显式 previousProgress 除外）",
            Regex("""internal fun finishedBookState\([\s\S]{0,500}?if \(book\.isFinished \|\| \(previousProgress == null && book\.isFinishedResolved\)\) return book""")
                .containsMatchIn(repo),
        )
    }
}
