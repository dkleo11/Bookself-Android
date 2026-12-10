package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 删除书签 / 笔记 / 标注必须写删除墓碑（跨端「删了又出现」的根因）。
 *
 * 阅读器以前只把条目从列表里 `filterNot` 掉，墓碑字段（`deletions`）永远为空；
 * 另一台设备或服务器副本还留着同 id 的条目，下一次 [mergeRecords] 按 id 取并集
 * 就把它并回来。这里验证 [deleting] 的写入语义，并证明「删除后的记录」再与
 * 旧副本合并时删除确实压得住。
 */
class RecordDeleteTombstoneTest {

    private fun bookmark(id: String) = BookBookmark(
        id = id, locator = "ep:ch1:10:3:abc", page = 2, label = "第 2 页",
        createdAt = "2026-01-01T08:00:00Z",
    )

    private fun note(id: String) = BookNote(
        id = id, locator = "ep:ch1:20:3:def", text = "笔记", quote = "原文",
        createdAt = "2026-01-01T08:00:00Z", updatedAt = "2026-01-01T08:00:00Z",
    )

    private fun highlight(id: String) = BookHighlight(
        id = id, locator = "ep:ch1:30:4:ghi", text = "原文", colorHex = "#FFD54A",
        createdAt = "2026-01-01T08:00:00Z",
    )

    private fun record(
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        highlights: List<BookHighlight> = emptyList(),
        deletions: List<RecordDeletion>? = null,
        updatedAt: String = "2026-01-01T09:00:00Z",
    ) = BookRecord(
        bookKey = "key",
        relativePath = "/书.epub",
        title = "书",
        bookmarks = bookmarks,
        notes = notes,
        highlights = highlights,
        deletions = deletions,
        updatedAt = updatedAt,
    )

    @Test
    fun deletingABookmarkWritesATombstoneAndNoLongerResurrects() {
        val stale = record(bookmarks = listOf(bookmark("bm-1"), bookmark("bm-2")))
        val deleted = stale.copy(bookmarks = listOf(bookmark("bm-2")))
            .deleting(RecordDeletion.Kind.bookmark, listOf("bm-1"), at = "2026-01-01T10:00:00Z")

        assertEquals(1, deleted.allDeletions.size)
        assertEquals("bm-1", deleted.allDeletions.single().id)
        assertEquals(RecordDeletion.Kind.bookmark, deleted.allDeletions.single().kind)

        // 另一台设备（stale，仍带 bm-1）与本次删除合并：旧副本不能再把 bm-1 加回来。
        val merged = mergeRecords(stale, deleted)
        assertEquals(listOf("bm-2"), merged.bookmarks.map { it.id })
        assertEquals(1, merged.allDeletions.size)
    }

    @Test
    fun deletingANoteAndAHighlightWriteTheirOwnKinds() {
        val stale = record(
            notes = listOf(note("note-1"), note("note-2")),
            highlights = listOf(highlight("hl-1"), highlight("hl-2")),
        )
        val deleted = stale.copy(
            notes = listOf(note("note-2")),
            highlights = listOf(highlight("hl-2")),
        ).deleting(RecordDeletion.Kind.note, listOf("note-1"), at = "2026-01-01T10:00:00Z")
            .deleting(RecordDeletion.Kind.highlight, listOf("hl-1"), at = "2026-01-01T10:00:00Z")

        assertEquals(2, deleted.allDeletions.size)
        assertEquals(
            setOf("note-1" to RecordDeletion.Kind.note, "hl-1" to RecordDeletion.Kind.highlight),
            deleted.allDeletions.map { it.id to it.kind }.toSet(),
        )

        val merged = mergeRecords(stale, deleted)
        assertEquals(listOf("note-2"), merged.notes.map { it.id })
        assertEquals(listOf("hl-2"), merged.highlights.map { it.id })
    }

    @Test
    fun deletingNothingLeavesTombstonesNull() {
        val untouched = record(bookmarks = listOf(bookmark("bm-1")))
        val result = untouched.deleting(RecordDeletion.Kind.bookmark, emptyList())
        assertNull("没删任何条目时不应凭空生成墓碑字段", result.deletions)
    }

    @Test
    fun repeatedDeleteOfTheSameIDKeepsASingleLatestTombstone() {
        val first = record().deleting(RecordDeletion.Kind.note, listOf("note-1"), at = "2026-01-01T10:00:00Z")
        val second = first.deleting(RecordDeletion.Kind.note, listOf("note-1"), at = "2026-01-02T10:00:00Z")

        assertEquals(1, second.allDeletions.size)
        assertEquals("2026-01-02T10:00:00Z", second.allDeletions.single().deletedAt)
    }

    @Test
    fun deletionDoesNotSuppressOtherKindsOrOtherIDs() {
        val stale = record(bookmarks = listOf(bookmark("bm-1")), notes = listOf(note("note-1")))
        val deleted = stale.copy(bookmarks = emptyList())
            .deleting(RecordDeletion.Kind.bookmark, listOf("bm-1"), at = "2026-01-01T10:00:00Z")

        val merged = mergeRecords(stale, deleted)
        assertTrue(merged.bookmarks.isEmpty())
        assertEquals("删除书签不能连笔记一起删", listOf("note-1"), merged.notes.map { it.id })
    }

    @Test
    fun recreatedEntryWithNewIDAfterDeleteIsNotSuppressedByOldTombstone() {
        // 删除发生在 10:00；之后（11:00）用户又在新 id 上创建了同内容的条目。
        val deleted = record().deleting(
            RecordDeletion.Kind.highlight, listOf("hl-old"), at = "2026-01-01T10:00:00Z",
        )
        val recreated = deleted.copy(
            highlights = listOf(highlight("hl-new").copy(createdAt = "2026-01-01T11:00:00Z")),
            updatedAt = "2026-01-01T11:00:00Z",
        )
        val merged = mergeRecords(deleted, recreated)
        assertEquals(listOf("hl-new"), merged.highlights.map { it.id })
    }
}
