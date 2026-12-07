package com.leo.bookself.services

import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookHighlight
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.BookRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Record-write contract:
 *  - 服务器 sidecar 保存前**无条件**合并两份记录（标量取较新一方，集合按 id 并集），
 *    本地更新时也不能丢掉另一台设备新加的书签/笔记/标注；
 *  - 本机记录只在磁盘副本更新时合并（对齐 iOS LocalRecordStore.save）；
 *  - 落库前统一清洗 NaN/越界进度、负页码（含书签里的 page）。
 */
class MergeRecordWriteTest {

    private fun record(
        key: String = "key",
        progress: Double = 0.0,
        page: Int? = null,
        locator: String? = null,
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        highlights: List<BookHighlight> = emptyList(),
        updatedAt: String = "2026-01-01T00:00:00Z",
    ) = BookRecord(
        bookKey = key,
        relativePath = "/书.epub",
        title = "书",
        progress = progress,
        locator = locator,
        page = page,
        bookmarks = bookmarks,
        notes = notes,
        highlights = highlights,
        updatedAt = updatedAt,
        deviceName = "test-device",
    )

    private fun bookmark(id: String, page: Int = 1, createdAt: String = "2026-01-01T00:00:00Z") =
        BookBookmark(id = id, locator = "loc-$id", page = page, label = id, createdAt = createdAt)

    // ---- P2-21 / 任务 7：sidecar 无条件合并 --------------------------------

    @Test
    fun sidecarMerge_remoteNewer_keepsLocalOnlyBookmark() {
        val local = record(
            progress = 0.10,
            updatedAt = "2026-01-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        val remote = record(
            progress = 0.55,
            updatedAt = "2026-01-02T00:00:00Z",
            bookmarks = listOf(bookmark("bm-remote")),
        )

        val merged = mergeSidecarRecordForSave(local, remote)

        assertEquals(0.55, merged.progress, 1e-12)
        assertEquals(setOf("bm-local", "bm-remote"), merged.bookmarks.map { it.id }.toSet())
        assertEquals(2, merged.bookmarks.size)
    }

    @Test
    fun sidecarMerge_localNewer_stillKeepsRemoteOnlyBookmark() {
        // 旧实现：local.updatedAt >= remote.updatedAt 时整条落盘本地记录，
        // 服务器上另一台设备新加的书签被覆盖。现在必须无条件合并。
        val local = record(
            progress = 0.80,
            updatedAt = "2026-01-02T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        val remote = record(
            progress = 0.20,
            updatedAt = "2026-01-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-remote")),
        )

        val merged = mergeSidecarRecordForSave(local, remote)

        assertEquals(0.80, merged.progress, 1e-12)
        assertEquals(setOf("bm-local", "bm-remote"), merged.bookmarks.map { it.id }.toSet())
    }

    @Test
    fun sidecarMerge_localNewer_unionsNotesAndHighlights() {
        val local = record(
            updatedAt = "2026-01-02T00:00:00Z",
            notes = listOf(BookNote(id = "n-local", locator = "loc-n-local", text = "本地笔记")),
            highlights = listOf(BookHighlight(id = "hl-local", locator = "loc-hl-local", text = "本地标注")),
        )
        val remote = record(
            updatedAt = "2026-01-01T00:00:00Z",
            notes = listOf(BookNote(id = "n-remote", locator = "loc-n-remote", text = "远端笔记")),
            highlights = listOf(BookHighlight(id = "hl-remote", locator = "loc-hl-remote", text = "远端标注")),
        )

        val merged = mergeSidecarRecordForSave(local, remote)

        assertEquals(setOf("n-local", "n-remote"), merged.notes.map { it.id }.toSet())
        assertEquals(setOf("hl-local", "hl-remote"), merged.highlights.map { it.id }.toSet())
    }

    @Test
    fun sidecarMerge_sameIdLikesLaterTimestamp() {
        val older = bookmark("same", createdAt = "2026-01-01T00:00:00Z")
        val newer = bookmark("same", createdAt = "2026-01-03T00:00:00Z")

        val localNewer = mergeSidecarRecordForSave(
            record(updatedAt = "2026-01-02T00:00:00Z", bookmarks = listOf(newer)),
            record(updatedAt = "2026-01-01T00:00:00Z", bookmarks = listOf(older)),
        )
        val remoteNewer = mergeSidecarRecordForSave(
            record(updatedAt = "2026-01-01T00:00:00Z", bookmarks = listOf(older)),
            record(updatedAt = "2026-01-02T00:00:00Z", bookmarks = listOf(newer)),
        )

        assertEquals("2026-01-03T00:00:00Z", localNewer.bookmarks.single().createdAt)
        assertEquals("2026-01-03T00:00:00Z", remoteNewer.bookmarks.single().createdAt)
    }

    // ---- P2-21：本机记录只在磁盘副本更新时合并 ---------------------------

    @Test
    fun localMerge_existingNewer_unionsBookmarksAndTakesNewerScalars() {
        val local = record(
            progress = 0.10,
            updatedAt = "2026-01-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        val existing = record(
            progress = 0.55,
            updatedAt = "2026-01-02T00:00:00Z",
            bookmarks = listOf(bookmark("bm-existing")),
        )

        val merged = mergeLocalRecordForSave(local, existing)

        assertEquals(0.55, merged.progress, 1e-12)
        assertEquals(setOf("bm-local", "bm-existing"), merged.bookmarks.map { it.id }.toSet())
    }

    @Test
    fun localMerge_localNewer_isAuthoritative() {
        // iOS LocalRecordStore.save 只在 existing.updatedAt 更新时合并；本地更新时
        // 保留本次写入（这样删除书签才能在本机传播，sidecar 的已知取舍）。
        val local = record(
            progress = 0.80,
            updatedAt = "2026-01-02T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        val existing = record(
            progress = 0.20,
            updatedAt = "2026-01-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-existing")),
        )

        val merged = mergeLocalRecordForSave(local, existing)

        assertEquals(0.80, merged.progress, 1e-12)
        assertEquals(listOf("bm-local"), merged.bookmarks.map { it.id })
    }

    @Test
    fun localMerge_missingExisting_keepsLocal() {
        val local = record(bookmarks = listOf(bookmark("bm-local")))

        val merged = mergeLocalRecordForSave(local, null)

        assertEquals(local, merged)
    }

    // ---- 任务 8：落库前的数值清洗 ----------------------------------------

    @Test
    fun cleanForWrite_zeroesNonFiniteProgress() {
        assertEquals(0.0, cleanRecordForWrite(record(progress = Double.NaN)).progress, 0.0)
        assertEquals(0.0, cleanRecordForWrite(record(progress = Double.POSITIVE_INFINITY)).progress, 0.0)
        assertEquals(0.0, cleanRecordForWrite(record(progress = Double.NEGATIVE_INFINITY)).progress, 0.0)
    }

    @Test
    fun cleanForWrite_clampsProgressAndPages() {
        val dirty = record(
            progress = 1.7,
            page = -5,
            bookmarks = listOf(bookmark("bm-1", page = -3), bookmark("bm-2", page = 7)),
        )

        val cleaned = cleanRecordForWrite(dirty)

        assertEquals(1.0, cleaned.progress, 0.0)
        assertEquals(0, cleaned.page ?: -1)
        assertEquals(listOf(0, 7), cleaned.bookmarks.map { it.page })
    }

    @Test
    fun cleanForWrite_doesNotMutateInput() {
        val dirty = record(progress = Double.NaN, page = -2, bookmarks = listOf(bookmark("bm", page = -9)))

        cleanRecordForWrite(dirty)

        assertTrue(dirty.progress.isNaN())
        assertEquals(-2, dirty.page ?: -1)
        assertEquals(-9, dirty.bookmarks.single().page ?: -1)
    }

    @Test
    fun cleanForWrite_afterMergeCleansTheNewerSide() {
        // 较新的一方可能来自另一台设备/旧备份，自带 NaN 进度与负页码；
        // 两个 store 都在合并后再次清洗，保证最终落库的记录是干净的。
        val local = record(progress = 0.20, updatedAt = "2026-01-01T00:00:00Z")
        val existing = record(progress = Double.NaN, page = -4, updatedAt = "2026-01-02T00:00:00Z")

        val finalRecord = cleanRecordForWrite(mergeLocalRecordForSave(local, existing))

        assertEquals(0.0, finalRecord.progress, 0.0)
        assertEquals(0, finalRecord.page ?: -1)
    }
}
