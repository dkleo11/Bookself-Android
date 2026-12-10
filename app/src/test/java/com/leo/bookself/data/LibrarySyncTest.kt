package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 全量同步 / 前台被动拉取的纯逻辑契约：
 *  - 被动候选只挑 home.json 里「另一台设备刚读过 / 进度变了」的服务器书；
 *  - 按 lastOpened 倒序、limit 截断；本机书与无 home 条目的书不参与；
 *  - 「立即同步」摘要与 iOS 同口径，失败/冲突/待重试都要出现。
 */
class LibrarySyncTest {

    private fun refSeconds(iso: String): Double =
        Instant.parse(iso).toEpochMilli() / 1000.0 - 978_307_200.0

    private fun serverBook(
        id: String,
        path: String,
        progress: Double = 0.0,
        lastOpened: String? = null,
    ) = Book(
        id = id,
        title = id,
        remotePath = path,
        progress = progress,
        lastOpened = lastOpened?.let(::refSeconds),
        origin = BookOrigin.server,
        remoteShelfIdentity = "smb://nas:445/Books/books",
    )

    private fun home(vararg entries: HomeIndexEntry) = HomeIndex(1, entries.toList(), "2026-12-10T00:00:00Z")

    @Test
    fun passiveCandidatesPreferNewerLastOpenedAndRespectLimit() {
        val books = listOf(
            serverBook("a", "/a.epub", progress = 0.1, lastOpened = "2026-12-09T10:00:00Z"),
            serverBook("b", "/b.epub", progress = 0.2, lastOpened = "2026-12-09T11:00:00Z"),
            serverBook("c", "/c.epub", progress = 0.9, lastOpened = "2026-12-09T12:00:00Z"),
            Book(id = "local", title = "local", origin = BookOrigin.local),
        )
        val index = home(
            HomeIndexEntry(bookKey = "ka", relativePath = "/a.epub", lastOpened = "2026-12-10T10:00:00Z", progress = 0.3),
            HomeIndexEntry(bookKey = "kb", relativePath = "/b.epub", lastOpened = "2026-12-10T11:00:00Z", progress = 0.2),
            HomeIndexEntry(bookKey = "kc", relativePath = "/c.epub", lastOpened = "2026-12-10T09:00:00Z", progress = 0.95),
        )
        val picked = passivePullCandidates(books, index, limit = 2)
        assertEquals(listOf("b", "a"), picked.map { it.id })
    }

    @Test
    fun passiveCandidatesTreatChangedProgressAsCandidateEvenIfOpenLooksOlder() {
        val book = serverBook("a", "/a.epub", progress = 0.1, lastOpened = "2026-12-10T10:00:00Z")
        val index = home(
            HomeIndexEntry(bookKey = "ka", relativePath = "/a.epub", lastOpened = "2026-12-09T10:00:00Z", progress = 0.8),
        )
        assertEquals(listOf("a"), passivePullCandidates(listOf(book), index, 10).map { it.id })
    }

    @Test
    fun passiveCandidatesSkipUnchangedAndMissingHome() {
        val book = serverBook("a", "/a.epub", progress = 0.5, lastOpened = "2026-12-10T10:00:00Z")
        val unchanged = home(
            HomeIndexEntry(bookKey = "ka", relativePath = "/a.epub", lastOpened = "2026-12-10T09:00:00Z", progress = 0.5),
        )
        assertTrue(passivePullCandidates(listOf(book), unchanged, 10).isEmpty())
        assertTrue(passivePullCandidates(listOf(book), null, 10).isEmpty())
        assertTrue(passivePullCandidates(listOf(book), home(), 10).isEmpty())
        // 路径归一化：`/a.epub` 与 `a.epub` 是同一本。
        val normalized = home(
            HomeIndexEntry(bookKey = "ka", relativePath = "a.epub", lastOpened = "2026-12-11T10:00:00Z", progress = 0.5),
        )
        assertEquals(listOf("a"), passivePullCandidates(listOf(book), normalized, 10).map { it.id })
    }

    @Test
    fun reportSummaryMatchesIosFields() {
        val report = FullSyncReport(
            libraryCount = 547,
            recordsPushed = 2,
            recordsPulled = 3,
            recordFailures = 1,
            recordConflicts = 1,
            recordsRemainingPending = 2,
            planSynced = false,
            planMessage = "阅读计划同步失败：timeout",
            homeSynced = true,
            collectionsCount = 4,
        )
        assertEquals(
            "书库 547 本 · 记录推送 2 · 拉取 3 · 阅读计划未同步 · 收藏夹 4 个 · " +
                "记录失败 1 · 冲突 1（点书库卡片处理） · 待重试 2 · 阅读计划同步失败：timeout",
            report.summary,
        )
        assertEquals(false, report.succeeded)
    }

    @Test
    fun reportSummaryForOfflineLibraryDoesNotClaimSuccess() {
        val report = FullSyncReport(libraryError = "连不上服务器：timeout")
        assertEquals(
            "书库刷新失败：连不上服务器：timeout · 记录推送 0 · 拉取 0 · 阅读计划未同步",
            report.summary,
        )
    }
}
