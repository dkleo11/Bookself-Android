package com.leo.bookself.ui

import com.leo.bookself.data.FullSyncReport
import com.leo.bookself.data.SYNC_CANCELLED_SUMMARY
import com.leo.bookself.data.SyncStatus
import com.leo.bookself.data.fullSyncPrefsAfter
import com.leo.bookself.data.fullSyncStatusAfter
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookRecord
import com.leo.bookself.ui.components.syncProgressText
import com.leo.bookself.ui.components.toggleFinishedMenuLabel
import com.leo.bookself.ui.screens.ShelfFilter
import com.leo.bookself.ui.screens.detailActionTitle
import com.leo.bookself.ui.screens.shouldOfferMarkFinished
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Android UI 层同步修复回归契约（审计 P1-1 / P1-2 / P1-3 / P2-5 / P2-9）：
 *
 *  - P1-1：全量同步被取消时摘要写「同步已取消」、不更新 lastSyncAt，正常完成才记时间和摘要；
 *  - P1-2：书库筛选 / 详情按钮与提示 / 更多菜单统一读 Book.isFinishedResolved；
 *  - P1-3：书库「从服务器刷新书库」与设置页一致走仓库级全量同步；
 *  - P2-5：设置页配置切换后的刷新全部交给仓库 scope，不再挂在页面 rememberCoroutineScope；
 *  - P2-9：冲突弹窗进度文案与主 UI Book.progressText 同口径（非有限保护、100% 显示已读完）。
 */
class SyncUiFixTest {

    private fun source(relative: String): String {
        val roots = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = roots.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    private fun record(progress: Double, page: Int? = null) =
        BookRecord(progress = progress, page = page)

    // MARK: - P1-1 取消语义

    @Test
    fun cancelledFullSyncWritesCancelledSummaryAndKeepsLastSyncTime() {
        val previous = SyncStatus(
            running = true,
            lastSyncAt = 1_700_000_000_000L,
            lastSummary = "书库 547 本",
        )
        val partial = FullSyncReport(libraryCount = 3, recordsPushed = 0, recordsPulled = 0)

        val next = fullSyncStatusAfter(
            current = previous,
            report = partial,
            cancelled = true,
            finishedAt = 1_800_000_000_000L,
        )

        assertFalse("取消后 running 必须复位", next.running)
        assertEquals("取消不更新 lastSyncAt，保留上次成功时间", 1_700_000_000_000L, next.lastSyncAt!!)
        assertEquals("同步已取消", next.lastSummary)
        assertEquals("同步已取消", SYNC_CANCELLED_SUMMARY)
        assertNotEquals("半成品摘要不得当成功摘要写入", partial.summary, next.lastSummary)
        assertFalse("取消摘要不得含半成品计数", next.lastSummary.contains("书库 3 本"))
    }

    @Test
    fun cancelledFullSyncNeverFabricatesLastSyncTime() {
        val first = SyncStatus(running = true, lastSyncAt = null, lastSummary = "")
        val next = fullSyncStatusAfter(
            current = first,
            report = FullSyncReport(libraryCount = 0),
            cancelled = true,
            finishedAt = 42L,
        )

        assertFalse(next.running)
        assertNull("从未成功同步过，取消后也不能凭空出现上次同步时间", next.lastSyncAt)
        assertEquals("同步已取消", next.lastSummary)
    }

    @Test
    fun completedFullSyncUpdatesTimeAndSummary() {
        val current = SyncStatus(running = true, lastSyncAt = 100L, lastSummary = "旧摘要")
        val report = FullSyncReport(
            libraryCount = 12,
            recordsPushed = 2,
            recordsPulled = 1,
            planSynced = true,
            homeSynced = true,
        )

        val next = fullSyncStatusAfter(current, report, cancelled = false, finishedAt = 999L)

        assertFalse(next.running)
        assertEquals(999L, next.lastSyncAt!!)
        assertEquals(report.summary, next.lastSummary)
        assertTrue(next.lastSummary.contains("书库 12 本"))
    }

    @Test
    fun cancelledFullSyncPrefsDoNotOverwriteLastSyncAt() {
        val report = FullSyncReport(libraryCount = 4)

        val cancelled = fullSyncPrefsAfter(cancelled = true, report = report, finishedAt = 500L)
        assertNull("取消时不得持久化新的 lastSyncAt", cancelled.first)
        assertEquals("同步已取消", cancelled.second)

        val completed = fullSyncPrefsAfter(cancelled = false, report = report, finishedAt = 500L)
        assertEquals(500L, completed.first)
        assertEquals(report.summary, completed.second)
    }

    @Test
    fun repositoryRunsFullSyncAndRefreshOnItsOwnScope() {
        val repo = source("data/LibraryRepository.kt")
        assertTrue("缺少仓库级全量同步入口 startFullSync", repo.contains("fun startFullSync()"))
        assertTrue(
            "startFullSync 必须在仓库 scope 启动 fullSync",
            Regex("""fun startFullSync\(\)\s*\{\s*scope\.launch\s*\{\s*fullSync\(\)\s*\}\s*\}""")
                .containsMatchIn(repo),
        )
        assertTrue("缺少仓库级刷新入口 startRefreshRemoteLibrary", repo.contains("fun startRefreshRemoteLibrary("))
        assertTrue(
            "startRefreshRemoteLibrary 必须在仓库 scope 启动刷新",
            Regex("""fun startRefreshRemoteLibrary\([^)]*\)\s*\{[\s\S]*?scope\.launch\s*\{[\s\S]*?refreshRemoteLibrary\(\)""")
                .containsMatchIn(repo),
        )
        assertTrue(
            "fullSync 取消分支必须记录 cancelled 并走可测收尾函数",
            repo.contains("cancelled = true") &&
                repo.contains("fullSyncStatusAfter(current, report, cancelled, report.finishedAt)") &&
                repo.contains("fullSyncPrefsAfter(cancelled, report, report.finishedAt)"),
        )
    }

    @Test
    fun settingsScreenTriggersRepositoryScopedSync() {
        val settings = source("ui/screens/SettingsScreen.kt")
        assertEquals(
            "设置页「立即同步」+「从服务器刷新书库」都应调用 library.startFullSync()",
            2,
            Regex("""library\.startFullSync\(\)""").findAll(settings).count(),
        )
        assertFalse(
            "设置页不得再用页面 scope 启动 fullSync",
            Regex("""scope\.launch\s*\{\s*library\.fullSync\(\)""").containsMatchIn(settings),
        )
        assertFalse(
            "设置页不得再用页面 scope 启动 refreshRemoteLibrary",
            Regex("""scope\.launch\s*\{\s*library\.refreshRemoteLibrary\(\)""").containsMatchIn(settings),
        )
        assertEquals(
            "onActivate / onDelete / onSave / profile 点击四处刷新都应走 library.startRefreshRemoteLibrary",
            4,
            Regex("""library\.startRefreshRemoteLibrary\(""").findAll(settings).count(),
        )
    }

    // MARK: - P1-2 isFinishedResolved

    @Test
    fun shelfFilterUsesResolvedFinishedForHundredPercentBook() {
        val legacy = Book(
            title = "旧数据",
            progress = 1.0,
            isFinished = false,
            pageCount = 0,
            lastOpened = 123.0,
        )
        assertEquals("已读完", legacy.progressText)
        assertTrue("100% 有打开证据必须落进「已读完」筛选", ShelfFilter.FINISHED.matches(legacy))
        assertFalse("不能同时出现在「未读完」筛选", ShelfFilter.UNFINISHED.matches(legacy))
        assertEquals(1, listOf(legacy).count { ShelfFilter.FINISHED.matches(it) })
        assertEquals(0, listOf(legacy).count { ShelfFilter.UNFINISHED.matches(it) })

        val placeholder = Book(
            title = "占位",
            progress = 1.0,
            isFinished = false,
            pageCount = 0,
            lastOpened = null,
        )
        assertEquals("100%", placeholder.progressText)
        assertFalse(ShelfFilter.FINISHED.matches(placeholder))
        assertTrue(ShelfFilter.UNFINISHED.matches(placeholder))
    }

    @Test
    fun detailAndMenuReadResolvedFinished() {
        val legacyFinished = Book(
            title = "100%",
            progress = 1.0,
            isFinished = false,
            lastOpened = 123.0,
        )
        assertEquals("重新阅读", detailActionTitle(legacyFinished, downloading = false))
        assertFalse(
            "100% 已按已读完归类，不该再提示「标记为已读完」",
            shouldOfferMarkFinished(legacyFinished),
        )
        assertEquals("标记为未读", toggleFinishedMenuLabel(legacyFinished))
        assertEquals("正在下载…", detailActionTitle(legacyFinished, downloading = true))

        val nearDone = Book(title = "90%", progress = 0.9, isFinished = false, lastOpened = 1.0)
        assertEquals("继续阅读", detailActionTitle(nearDone, false))
        assertTrue(shouldOfferMarkFinished(nearDone))
        assertEquals("标记已读完", toggleFinishedMenuLabel(nearDone))

        val unread = Book(title = "未读", progress = 0.0)
        assertEquals("阅读", detailActionTitle(unread, false))
        assertFalse(shouldOfferMarkFinished(unread))

        val placeholder = Book(
            title = "占位",
            progress = 1.0,
            isFinished = false,
            pageCount = 0,
            lastOpened = null,
        )
        assertEquals("100%", placeholder.progressText)
        assertEquals("继续阅读", detailActionTitle(placeholder, false))
        assertTrue("未归一成已读完的 100% 仍可手动标记", shouldOfferMarkFinished(placeholder))
    }

    @Test
    fun uiReadsResolvedFinishedInsteadOfRawFlag() {
        val bareFinished = Regex("""\.isFinished\b""")
        val targets = listOf(
            "ui/screens/LibraryScreen.kt" to "ShelfFilter",
            "ui/screens/DetailScreen.kt" to "detailActionTitle",
            "ui/components/CommonComponents.kt" to "toggleFinishedMenuLabel",
        )
        for ((path, marker) in targets) {
            val text = source(path)
            val raw = bareFinished.findAll(text).map { it.value }.toList()
            assertTrue("$path 仍裸读 isFinished：$raw", raw.isEmpty())
            assertTrue("$path 缺少 isFinishedResolved 读点", text.contains("isFinishedResolved"))
            assertTrue("$path 缺少统一入口 $marker", text.contains(marker))
        }
    }

    // MARK: - P1-3 书库刷新入口对齐

    @Test
    fun libraryRefreshMenuUsesRepositoryFullSync() {
        val library = source("ui/screens/LibraryScreen.kt")
        val menu = Regex(
            """Text\("从服务器刷新书库"[\s\S]{0,600}?onClick\s*=\s*\{[\s\S]{0,400}?library\.startFullSync\(\)""",
        )
        assertTrue("书库「从服务器刷新书库」菜单必须调用 library.startFullSync()", menu.containsMatchIn(library))
        assertFalse(
            "书库页不得再用页面 scope 调 refreshRemoteLibrary（会与设置页行为分叉）",
            Regex("""scope\.launch\s*\{\s*library\.refreshRemoteLibrary\(\)""").containsMatchIn(library),
        )
        assertFalse(
            "书库页不得直接调用 suspend refreshRemoteLibrary",
            Regex("""library\.refreshRemoteLibrary\(\)""").containsMatchIn(library),
        )
    }

    // MARK: - P2-9 冲突弹窗进度文案

    @Test
    fun conflictProgressShowsFinishedInsteadOfReadHundred() {
        val done = syncProgressText(record(1.0, page = 100))
        assertEquals("已读完", done)
        assertFalse("不能再显示「已读 100%」", done.contains("已读 100%"))
        assertFalse(done.contains("100%"))
        assertEquals("超过 100% 同样按已读完", "已读完", syncProgressText(record(1.4, page = 120)))
    }

    @Test
    fun conflictProgressGuardsNonFiniteAndUnread() {
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertEquals("progress=$bad 必须安全降级为未读", "未读", syncProgressText(record(bad, page = 12)))
        }
        assertEquals("未读", syncProgressText(record(0.0, page = 12)))
        assertEquals("未读", syncProgressText(record(-0.2, page = 12)))
    }

    @Test
    fun conflictProgressMatchesMainUiRoundingAndPageSuffix() {
        assertEquals("已读 50% · 第 12 页", syncProgressText(record(0.5, 12)))
        assertEquals("已读 50%", syncProgressText(record(0.5, null)))
        // 与 Book.progressText 同一四舍五入口径（0.5 进位）。
        assertEquals("已读 5%", syncProgressText(record(0.045, null)))
        assertEquals("已读 <1% · 第 3 页", syncProgressText(record(0.004, 3)))
        assertEquals("已读 99%", syncProgressText(record(0.994, null)))
        val mainAlmostDone = Book(title = "主UI", progress = 0.999).progressText
        assertEquals("与主 UI 四舍五入结果一致", "已读 $mainAlmostDone", syncProgressText(record(0.999, null)))
    }
}
