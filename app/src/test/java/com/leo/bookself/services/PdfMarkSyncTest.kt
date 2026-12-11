package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.PDFMark
import com.leo.bookself.model.PDFPoint
import com.leo.bookself.model.PdfMarkType
import com.leo.bookself.model.cleanRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同步链路必须把 pdfMarks 当成「记录内容」的一部分：
 *  - `collectionsEqual/bodyDiffers` 能发现只改了划线的情况（否则 planner 会判 UpToDate，划线永远不推）；
 *  - `mergeSidecarRecordForSave` 会把另一台设备新加的划线并进来，不整条覆盖；
 *  - `cleanRecord` 后的字段仍参与并集。
 */
class PdfMarkSyncTest {

    private fun mark(id: String, createdAt: String = "2026-01-01T00:00:00Z") = PDFMark(
        id = id,
        page = 0,
        type = PdfMarkType.ink,
        color = "#E53935",
        points = listOf(PDFPoint(0.1, 0.2), PDFPoint(0.2, 0.3)),
        createdAt = createdAt,
    )

    private fun record(vararg marks: PDFMark) = BookRecord(
        bookKey = "key",
        relativePath = "/Books/书.pdf",
        title = "书",
        progress = 0.4,
        page = 5,
        pdfMarks = marks.toList(),
        updatedAt = "2026-01-01T00:00:00Z",
    )

    @Test
    fun collectionsEqualSeesPdfMarkChanges() {
        val base = record(mark("a"))
        val changed = record(mark("a"), mark("b"))
        assertFalse(BookRecordSyncPlanner.collectionsEqual(base, changed))
        assertTrue(BookRecordSyncPlanner.bodyDiffers(base, changed))
        assertTrue(BookRecordSyncPlanner.bodyDiffers(base, record(mark("a"))) == false)
    }

    @Test
    fun plannerPushesWhenOnlyMarksChanged() {
        val base = record(mark("a"))
        val local = record(mark("a"), mark("b"))
        val plan = BookRecordSyncPlanner.plan(
            local = local,
            remote = base,
            base = base,
            localTrusted = true,
        )
        assertTrue("只新增划线也必须触发远端推送", plan is SyncPlan.Push)
        val pushed = plan as SyncPlan.Push
        assertTrue(pushed.record.pdfMarks.any { it.id == "b" })
    }

    @Test
    fun sidecarMergeKeepsBothSidesMarks() {
        val local = record(mark("mine", "2026-02-01T00:00:00Z"))
        val remote = record(mark("theirs", "2026-01-15T00:00:00Z"))
        val merged = mergeSidecarRecordForSave(local, remote)
        assertEquals(setOf("mine", "theirs"), merged.pdfMarks.map { it.id }.toSet())
        // 本地 updatedAt 较新 → 标量仍取本地。
        assertEquals(5, merged.page)
    }

    @Test
    fun marksDoNotLeakIntoBookHighlights() {
        val rec = record(mark("a"))
        assertTrue(rec.highlights.isEmpty())
        assertEquals(PdfMarkType.ink, rec.pdfMarks.single().type)
    }

    @Test
    fun deletionTombsUnionAndSuppressMarks() {
        val deleted = mark("gone", "2026-02-01T00:00:00Z")
        val local = record(mark("mine", "2026-02-02T00:00:00Z")).copy(
            pdfMarkDeletions = listOf("GONE"),
        )
        val remote = record(deleted, mark("theirs", "2026-01-15T00:00:00Z")).copy(
            pdfMarkDeletions = listOf("gone", " OTHER "),
        )
        val merged = mergeSidecarRecordForSave(local, remote)
        assertEquals(setOf("mine", "theirs"), merged.pdfMarks.map { it.id }.toSet())
        assertEquals(listOf("gone", "other"), merged.pdfMarkDeletions)
        // 墓碑清理后仍参与集合比较（否则 planner 会判「没变」而不再推送）。
        val cleaned = cleanRecord(merged)
        assertEquals(listOf("gone", "other"), cleaned.pdfMarkDeletions)
        assertFalse(BookRecordSyncPlanner.collectionsEqual(cleaned, cleanRecord(local)))
    }

    @Test
    fun cleanRecordKeepsDeletionTombsAndDropsDeadMarks() {
        val rec = record(mark("dead"), mark("alive")).copy(pdfMarkDeletions = listOf("DEAD"))
        val cleaned = cleanRecord(rec)
        assertEquals(listOf("alive"), cleaned.pdfMarks.map { it.id })
        assertEquals(listOf("dead"), cleaned.pdfMarkDeletions)
    }
}
