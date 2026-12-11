package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Conflict policy contract (mirrors iOS `SidecarStore.merged`): remote is the
 * newer base so its scalars win; bookmarks/notes/highlights are unioned by id
 * and the entry with the later timestamp wins. `cleanRecord` must never let
 * NaN/inf progress or negative page numbers reach disk.
 */
class BookRecordMergeTest {

    private fun record(
        bookKey: String = "key",
        progress: Double = 0.0,
        page: Int? = null,
        locator: String? = null,
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        highlights: List<BookHighlight> = emptyList(),
        updatedAt: String = "2026-01-01T00:00:00Z",
    ) = BookRecord(
        bookKey = bookKey,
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

    private fun bookmark(id: String, createdAt: String, label: String = id) = BookBookmark(
        id = id,
        locator = "loc-$id",
        page = 1,
        label = label,
        createdAt = createdAt,
    )

    private fun note(
        id: String,
        createdAt: String,
        updatedAt: String,
        text: String = "text-$id",
    ) = BookNote(
        id = id,
        locator = "loc-$id",
        text = text,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun highlight(id: String, createdAt: String, text: String = "text-$id") = BookHighlight(
        id = id,
        locator = "loc-$id",
        text = text,
        createdAt = createdAt,
    )

    // ---- union by id ------------------------------------------------------

    @Test
    fun mergeUnionsBookmarksNotesAndHighlightsByID() {
        val local = record(
            bookmarks = listOf(bookmark("bm-local", "2026-01-01T00:00:00Z")),
            notes = listOf(note("n-local", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")),
            highlights = listOf(highlight("hl-local", "2026-01-01T00:00:00Z")),
        )
        val remote = record(
            bookmarks = listOf(bookmark("bm-remote", "2026-01-01T00:00:00Z")),
            notes = listOf(note("n-remote", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")),
            highlights = listOf(highlight("hl-remote", "2026-01-01T00:00:00Z")),
        )

        val merged = mergeRecords(local, remote)

        assertEquals(2, merged.bookmarks.size)
        assertEquals(setOf("bm-remote", "bm-local"), merged.bookmarks.map { it.id }.toSet())
        assertEquals(2, merged.notes.size)
        assertEquals(setOf("n-remote", "n-local"), merged.notes.map { it.id }.toSet())
        assertEquals(2, merged.highlights.size)
        assertEquals(setOf("hl-remote", "hl-local"), merged.highlights.map { it.id }.toSet())
    }

    @Test
    fun mergeOfEmptyCollectionsKeepsTheOtherSide() {
        val local = record(bookmarks = listOf(bookmark("bm-local", "2026-01-01T00:00:00Z")))
        val remote = record()

        val merged = mergeRecords(local, remote)

        assertEquals(listOf("bm-local"), merged.bookmarks.map { it.id })
        assertTrue(merged.notes.isEmpty())
        assertTrue(merged.highlights.isEmpty())
    }

    // ---- same id, later timestamp wins ------------------------------------

    @Test
    fun mergeSameBookmarkIDKeepsLaterCreatedAt() {
        val older = bookmark("same", "2026-01-01T00:00:00Z", label = "older")
        val newer = bookmark("same", "2026-01-02T00:00:00Z", label = "newer")

        // Remote newer → remote entry survives.
        val remoteWins = mergeRecords(record(bookmarks = listOf(older)), record(bookmarks = listOf(newer)))
        assertEquals(1, remoteWins.bookmarks.size)
        assertEquals("newer", remoteWins.bookmarks.single().label)

        // Local newer → local entry replaces the remote copy.
        val localWins = mergeRecords(record(bookmarks = listOf(newer)), record(bookmarks = listOf(older)))
        assertEquals(1, localWins.bookmarks.size)
        assertEquals("newer", localWins.bookmarks.single().label)
    }

    @Test
    fun mergeSameNoteIDUsesUpdatedAtNotCreatedAt() {
        // Local was created later but edited earlier; notes compare updatedAt,
        // so the remote version must win.
        val local = note(
            "same",
            createdAt = "2026-01-05T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            text = "local-newer-created",
        )
        val remote = note(
            "same",
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-03T00:00:00Z",
            text = "remote-newer-updated",
        )

        val merged = mergeRecords(record(notes = listOf(local)), record(notes = listOf(remote)))

        assertEquals(1, merged.notes.size)
        assertEquals("remote-newer-updated", merged.notes.single().text)
    }

    @Test
    fun mergeSameHighlightIDKeepsLaterCreatedAt() {
        val older = highlight("same", "2026-01-01T00:00:00Z", text = "old")
        val newer = highlight("same", "2026-01-02T00:00:00Z", text = "new")

        val merged = mergeRecords(record(highlights = listOf(newer)), record(highlights = listOf(older)))

        assertEquals(1, merged.highlights.size)
        assertEquals("new", merged.highlights.single().text)
    }

    // ---- scalars come from the remote (newer) base ------------------------

    @Test
    fun mergeTakesScalarsFromRemote() {
        val local = record(
            progress = 0.2,
            page = 5,
            locator = "local-locator",
            updatedAt = "2026-01-01T00:00:00Z",
        )
        val remote = record(
            progress = 0.75,
            page = 12,
            locator = "remote-locator",
            updatedAt = "2026-01-02T00:00:00Z",
        )

        val merged = mergeRecords(local, remote)

        assertEquals(0.75, merged.progress, 0.0)
        assertEquals(12, merged.page ?: -1)
        assertEquals("remote-locator", merged.locator)
        assertEquals("2026-01-02T00:00:00Z", merged.updatedAt)
    }

    @Test
    fun mergeFillsMissingMetadataFromLocal() {
        val local = record(bookKey = "local-key", updatedAt = "2026-01-01T00:00:00Z")
        val remote = record(bookKey = "", updatedAt = "2026-01-02T00:00:00Z")

        val merged = mergeRecords(local, remote)

        assertEquals("local-key", merged.bookKey)
        assertEquals("/书.epub", merged.relativePath)
    }

    // ---- 打开书：服务器标量为底（server-authoritative open） --------------

    /**
     * 「打开书默认采用服务器进度」的底层契约：`mergeRecords(local, remote)` 以 remote 为底，
     * 所以即使本机那份 `updatedAt` 更新、进度更靠后，标量仍取服务器；本机集合照常并集。
     * 这条契约一旦被改成「按 updatedAt 选标量」，开书就又会退回本机旧进度。
     */
    @Test
    fun mergeWithRemoteAsBaseKeepsServerScalarsEvenWhenLocalIsNewer() {
        val local = record(
            progress = 0.3,
            page = 3,
            locator = "page:3",
            updatedAt = "2026-02-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local", "2026-01-01T00:00:00Z")),
        )
        val remote = record(
            progress = 0.55,
            page = 5,
            locator = "page:5",
            updatedAt = "2026-01-15T00:00:00Z",
            bookmarks = listOf(bookmark("bm-remote", "2026-01-10T00:00:00Z")),
        )

        val merged = mergeRecords(local, remote)

        assertEquals("进度必须取服务器", 0.55, merged.progress, 0.0)
        assertEquals(5, merged.page)
        assertEquals("page:5", merged.locator)
        assertEquals("2026-01-15T00:00:00Z", merged.updatedAt)
        assertEquals(setOf("bm-local", "bm-remote"), merged.bookmarks.map { it.id }.toSet())
    }

    // ---- cleanRecord ------------------------------------------------------

    @Test
    fun cleanRecordZerosNonFiniteProgress() {
        assertEquals(0.0, cleanRecord(record(progress = Double.NaN)).progress, 0.0)
        assertEquals(0.0, cleanRecord(record(progress = Double.POSITIVE_INFINITY)).progress, 0.0)
        assertEquals(0.0, cleanRecord(record(progress = Double.NEGATIVE_INFINITY)).progress, 0.0)
    }

    @Test
    fun cleanRecordClampsProgressIntoUnitRange() {
        assertEquals(1.0, cleanRecord(record(progress = 1.5)).progress, 0.0)
        assertEquals(1.0, cleanRecord(record(progress = 42.0)).progress, 0.0)
        assertEquals(0.0, cleanRecord(record(progress = -0.25)).progress, 0.0)
        assertEquals(0.42, cleanRecord(record(progress = 0.42)).progress, 1e-12)
    }

    @Test
    fun cleanRecordClampsNegativePageToZero() {
        assertEquals(0, cleanRecord(record(page = -7)).page ?: -1)
        assertEquals(9, cleanRecord(record(page = 9)).page ?: -1)
        assertNull(cleanRecord(record(page = null)).page)
    }

    @Test
    fun cleanRecordDropsEntriesWithBlankIdentityFields() {
        val bookmarks = listOf(
            bookmark("bm-ok", "2026-01-01T00:00:00Z").copy(locator = "p1"),
            bookmark("bm-blank", "2026-01-01T00:00:00Z").copy(locator = "   "),
        )
        val notes = listOf(
            note("n-ok", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z").copy(locator = "p2", text = "hello"),
            note("n-blank-locator", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z").copy(locator = ""),
            note("n-blank-text", "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z").copy(locator = "p3", text = " \n\t"),
        )
        val highlights = listOf(
            highlight("hl-ok", "2026-01-01T00:00:00Z").copy(locator = "p4"),
            highlight("hl-blank", "2026-01-01T00:00:00Z").copy(locator = "  "),
        )

        val cleaned = cleanRecord(
            record(
                bookmarks = bookmarks,
                notes = notes,
                highlights = highlights,
            )
        )

        assertEquals(listOf("bm-ok"), cleaned.bookmarks.map { it.id })
        assertEquals(listOf("n-ok"), cleaned.notes.map { it.id })
        assertEquals(listOf("hl-ok"), cleaned.highlights.map { it.id })
    }

    @Test
    fun cleanRecordDoesNotMutateInput() {
        val dirty = record(
            progress = Double.NaN,
            page = -3,
            bookmarks = listOf(bookmark("bm", "2026-01-01T00:00:00Z").copy(locator = "")),
        )

        cleanRecord(dirty)

        assertTrue(dirty.progress.isNaN())
        assertEquals(-3, dirty.page ?: -1)
        assertEquals(1, dirty.bookmarks.size)
    }
}
