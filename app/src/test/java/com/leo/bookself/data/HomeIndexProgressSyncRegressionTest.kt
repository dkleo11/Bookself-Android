package com.leo.bookself.data

import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.SidecarStore
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 《酒徒》13% ↔ 99% 同步回归测试：
 * - 验证根因：当 `lastOpened` 相同时，`HomeIndex.merged` 会在 `isNewerPosition`
 *   的并列分支里按 `progress >` 把 13% 回退成 99%；
 * - 验证修复：`overlayAuthoritativeHomeProgress` 在侧车权威回写后覆盖 home 条目的
 *   进度与完成状态，且不破坏原有 `lastOpened` 与 `homeIndexBookAfter` 权威守卫。
 */
class HomeIndexProgressSyncRegressionTest {

    private val identity = "smb://nas.local:445/books"
    private val path = "/小说/酒徒.epub"
    private val bookKey = SidecarStore.bookKeyForRelativePath(path)

    private fun refSeconds(iso: String): Double =
        Instant.parse(iso).epochSecond - RefDate.toMillis(0.0) / 1000.0

    private fun serverBook(
        progress: Double,
        lastOpenedIso: String?,
        isFinished: Boolean = false,
        bookIdentity: String = identity,
        origin: BookOrigin = BookOrigin.server,
    ): Book = Book(
        id = "jiutu-test",
        title = "酒徒",
        format = BookFormat.epub,
        remotePath = path,
        remoteShelfIdentity = bookIdentity,
        origin = origin,
        progress = progress,
        lastOpened = lastOpenedIso?.let(::refSeconds),
        isFinished = isFinished,
    )

    private fun homeEntry(
        progress: Double,
        lastOpenedIso: String,
        updatedAtIso: String = "",
        isFinished: Boolean = false,
    ): HomeIndexEntry = HomeIndexEntry(
        bookKey = bookKey,
        relativePath = path,
        title = "酒徒",
        lastOpened = lastOpenedIso,
        progress = progress,
        updatedAt = updatedAtIso,
        isFinished = isFinished,
    )

    @Test
    fun sidecarThirteenPercentOverridesStaleNinetyNineAtSameLastOpened() {
        val ts = "2026-12-28T10:00:00Z"
        val staleRemoteHome = HomeIndex(
            version = 1,
            books = listOf(homeEntry(progress = 0.99, lastOpenedIso = ts)),
            updatedAt = ts,
        )
        val localSnapshotAt13 = HomeIndex(
            version = 1,
            books = listOf(homeEntry(progress = 0.13, lastOpenedIso = ts)),
            updatedAt = ts,
        )

        // 先确认根因：同刻 lastOpened 直接走 HomeIndex.merged 会回退到 99%。
        val naiveMerged = HomeIndex.merged(staleRemoteHome, localSnapshotAt13)
        assertEquals(0.99, naiveMerged.books.first().progress, 0.0)

        // 修复路径：侧车权威回写后通过 overlayAuthoritativeHomeProgress 覆盖回 13%。
        val authoritativeBook = serverBook(progress = 0.13, lastOpenedIso = ts)
        val overlaid = overlayAuthoritativeHomeProgress(staleRemoteHome, authoritativeBook, identity)
        val entry = overlaid!!.books.first()
        assertEquals(0.13, entry.progress, 0.0)
        assertFalse(entry.isFinished)
        assertEquals(ts, entry.lastOpened)
        assertEquals("", entry.updatedAt)
    }

    @Test
    fun sidecarThirteenPercentOverridesStaleNinetyNineWithOlderBookLastOpened() {
        val olderTs = "2026-12-28T09:00:00Z"
        val newerHomeTs = "2026-12-28T10:00:00Z"
        val base = HomeIndex(
            version = 1,
            books = listOf(homeEntry(progress = 0.99, lastOpenedIso = newerHomeTs)),
            updatedAt = newerHomeTs,
        )
        val authoritativeBook = serverBook(progress = 0.13, lastOpenedIso = olderTs)

        val overlaid = overlayAuthoritativeHomeProgress(base, authoritativeBook, identity)!!
        val entry = overlaid.books.first()
        assertEquals(0.13, entry.progress, 0.0)
        assertEquals("书架 lastOpened 更旧时保留 home 较新的 lastOpened", newerHomeTs, entry.lastOpened)
    }

    @Test
    fun overlayAdvancesLastOpenedWhenBookIsNewer() {
        val olderHomeTs = "2026-12-28T09:00:00Z"
        val newerBookTs = "2026-12-28T11:00:00Z"
        val base = HomeIndex(
            version = 1,
            books = listOf(homeEntry(progress = 0.99, lastOpenedIso = olderHomeTs)),
            updatedAt = olderHomeTs,
        )
        val authoritativeBook = serverBook(progress = 0.13, lastOpenedIso = newerBookTs)

        val overlaid = overlayAuthoritativeHomeProgress(base, authoritativeBook, identity)!!
        val entry = overlaid.books.first()
        assertEquals(0.13, entry.progress, 0.0)
        assertEquals(newerBookTs, entry.lastOpened)
    }

    @Test
    fun overlayIgnoresWrongIdentityLocalBookAndNullBase() {
        val ts = "2026-12-28T10:00:00Z"
        val base = HomeIndex(
            version = 1,
            books = listOf(homeEntry(progress = 0.99, lastOpenedIso = ts)),
            updatedAt = ts,
        )

        assertNull(
            overlayAuthoritativeHomeProgress(null, serverBook(0.13, ts), identity),
        )
        assertSame(
            base,
            overlayAuthoritativeHomeProgress(
                base,
                serverBook(progress = 0.13, lastOpenedIso = ts, bookIdentity = "smb://other/books"),
                identity,
            ),
        )
        assertSame(
            base,
            overlayAuthoritativeHomeProgress(
                base,
                serverBook(progress = 0.13, lastOpenedIso = ts, origin = BookOrigin.local),
                identity,
            ),
        )
    }

    @Test
    fun homeIndexBookAfterKeepsExistingAuthorityGuard() {
        val local = serverBook(progress = 0.66, lastOpenedIso = "2026-12-12T10:00:00Z")
        val staleHome = homeEntry(
            progress = 0.02,
            lastOpenedIso = "2026-12-12T10:05:00Z",
            updatedAtIso = "",
            isFinished = false,
        )

        val after = homeIndexBookAfter(local, staleHome)
        assertEquals("保留既有守卫：旧 home 低进度不得把本机权威 66% 倒退为 2%", 0.66, after.progress, 0.0)
    }
}
