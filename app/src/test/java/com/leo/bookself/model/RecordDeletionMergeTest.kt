package com.leo.bookself.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 删除墓碑（与 iOS `SidecarStore.merged` 同一语义）：
 *
 * - 墓碑按 kind + id 取最晚一次并压掉被删条目，跨端同步不会把删除复活；
 * - 更晚创建的同 id 新条目不会被旧墓碑误删；
 * - 同秒同 id 的两份内容必须对称裁决，避免两端每次同步互相覆盖。
 */
class RecordDeletionMergeTest {

    private fun record(
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        highlights: List<BookHighlight> = emptyList(),
        deletions: List<RecordDeletion>? = null,
        updatedAt: String = "2026-01-02T00:00:00Z",
    ) = BookRecord(
        bookKey = "key",
        relativePath = "/书.epub",
        title = "书",
        bookmarks = bookmarks,
        notes = notes,
        highlights = highlights,
        updatedAt = updatedAt,
        deletions = deletions,
    )

    private fun highlight(id: String, createdAt: String) = BookHighlight(
        id = id, locator = "loc-$id", text = "text-$id", createdAt = createdAt,
    )

    private fun tombstone(id: String, kind: RecordDeletion.Kind, at: String) =
        RecordDeletion(id = id, kind = kind, deletedAt = at)

    @Test
    fun tombstoneSuppressesDeletedHighlightFromTheOtherDevice() {
        // iOS 删除了 hl-1（墓碑 10:00），Android 手里还有删除前的旧副本。
        val remote = record(
            highlights = listOf(highlight("hl-1", "2026-01-01T08:00:00Z")),
            deletions = listOf(tombstone("hl-1", RecordDeletion.Kind.highlight, "2026-01-01T10:00:00Z")),
        )
        val local = record(highlights = listOf(highlight("hl-1", "2026-01-01T08:00:00Z")))

        val merged = mergeRecords(local, remote)

        assertTrue("被墓碑压掉的标注不能再复活", merged.highlights.isEmpty())
        assertEquals(1, merged.allDeletions.size)
    }

    @Test
    fun newerEntryWithSameIDSurvivesAnOlderTombstone() {
        // 12:00 重新创建了同 id 的标注（比 10:00 的墓碑新）→ 必须保留。
        val remote = record(
            highlights = listOf(highlight("hl-1", "2026-01-01T12:00:00Z")),
            deletions = listOf(tombstone("hl-1", RecordDeletion.Kind.highlight, "2026-01-01T10:00:00Z")),
        )
        val merged = mergeRecords(record(), remote)
        assertEquals(listOf("hl-1"), merged.highlights.map { it.id })
    }

    @Test
    fun tombstoneUnionKeepsTheLatestDelete() {
        val older = record(deletions = listOf(tombstone("b1", RecordDeletion.Kind.bookmark, "2026-01-01T09:00:00Z")))
        val newer = record(deletions = listOf(tombstone("b1", RecordDeletion.Kind.bookmark, "2026-01-01T11:00:00Z")))

        val merged = mergeRecords(older, newer)

        assertEquals(1, merged.allDeletions.size)
        assertEquals("2026-01-01T11:00:00Z", merged.allDeletions.single().deletedAt)
    }

    @Test
    fun tombstonesOfDifferentKindsDoNotCollide() {
        // 同一个 id 在 bookmark / highlight 两个域各有一条墓碑，不能互相覆盖。
        val a = record(deletions = listOf(tombstone("x", RecordDeletion.Kind.bookmark, "2026-01-01T09:00:00Z")))
        val b = record(deletions = listOf(tombstone("x", RecordDeletion.Kind.highlight, "2026-01-01T10:00:00Z")))

        val merged = mergeRecords(a, b)

        assertEquals(2, merged.allDeletions.size)
    }

    @Test
    fun mergeIsSymmetricForSameTimestampConflicts() {
        // 同秒内两端各改一次：内容不同但时间戳相同。合并结果必须与参数顺序无关，
        // 否则两台设备会各自保留自己的版本、每次同步互相推回。
        val a = record(
            highlights = listOf(highlight("same", "2026-01-01T00:00:00Z"), )
                .map { it.copy(text = "aaa") },
        )
        val b = record(
            highlights = listOf(highlight("same", "2026-01-01T00:00:00Z"))
                .map { it.copy(text = "zzz") },
        )

        val ab = mergeRecords(a, b).highlights.single().text
        val ba = mergeRecords(b, a).highlights.single().text

        assertEquals("同秒冲突必须收敛到同一内容", ab, ba)
    }

    @Test
    fun mergeOfOldRecordsWithoutDeletionsKeepsUnionBehaviour() {
        val local = record(bookmarks = listOf(BookBookmark(id = "bm", locator = "p1", label = "本机")))
        val remote = record(bookmarks = listOf(BookBookmark(id = "bm2", locator = "p2", label = "服务器")))

        val merged = mergeRecords(local, remote)

        assertEquals(setOf("bm", "bm2"), merged.bookmarks.map { it.id }.toSet())
        assertNull("没有墓碑时不应凭空生成", merged.deletions)
    }

    @Test
    fun jsonWrittenByIOSWithDeletionsDecodes() {
        // iOS 写出的侧车形状（删掉一个标注）：kind 是 rawValue 字符串，日期无小数秒。
        val json = """
            {
              "bookKey": "abc",
              "relativePath": "/书.epub",
              "title": "书",
              "progress": 0.4,
              "highlights": [],
              "deletions": [
                {"id": "123e4567-e89b-12d3-a456-426614174000", "kind": "highlight", "deletedAt": "2026-01-01T10:00:00Z"}
              ],
              "updatedAt": "2026-01-01T10:05:00Z"
            }
        """.trimIndent()

        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(BookRecord.serializer(), json)

        assertEquals(1, decoded.allDeletions.size)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", decoded.allDeletions.single().id)
        assertEquals(RecordDeletion.Kind.highlight, decoded.allDeletions.single().kind)
    }

    @Test
    fun jsonWithoutDeletionsStillDecodes() {
        val json = """{"bookKey":"abc","relativePath":"/书.epub","title":"书"}"""
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString(BookRecord.serializer(), json)
        assertNull(decoded.deletions)
    }

    @Test
    fun cleanRecordKeepsTombstones() {
        val dirty = record(
            deletions = listOf(
                tombstone("keep", RecordDeletion.Kind.note, "2026-01-01T10:00:00Z"),
                tombstone("  ", RecordDeletion.Kind.note, "2026-01-01T10:00:00Z"),
            )
        )

        val cleaned = cleanRecord(dirty)

        assertEquals(listOf("keep"), cleaned.allDeletions.map { it.id })
    }
}
