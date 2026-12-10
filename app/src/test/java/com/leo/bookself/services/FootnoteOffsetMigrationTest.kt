package com.leo.bookself.services

import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookHighlight
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.mergeRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧坐标重新锚定（reanchor-1）。夹具与 iOS `RecordSyncCoreTests` 逐字相同：
 * 两端必须算出同样的 locator 字符串。
 */
class FootnoteOffsetMigrationTest {

    private val chapterKey = "EPUB/xhtml/ch1.xhtml"

    /** 旧文本 + 当前文本（每个标记处多 1 个 U+FFFC）。12 句，第 3/6/9/12 句后各一个标记。 */
    private fun fixture(): Pair<String, FootnoteChapterIndex> {
        val sentence = "猫的多元宇宙是一本科普书。"
        val old = StringBuilder()
        val current = StringBuilder()
        val icons = mutableListOf<Int>()
        for (position in 0 until 12) {
            old.append(sentence)
            current.append(sentence)
            if (position % 3 == 2) {
                icons.add(current.length)
                current.append('\uFFFC')
            }
        }
        return old.toString() to FootnoteChapterIndex(current.toString(), icons)
    }

    private fun quote(text: String, offset: Int, limit: Int = 32): String {
        val start = offset.coerceIn(0, text.length)
        val end = minOf(start + limit, text.length)
        return text.substring(start, end)
    }

    private fun locator(text: String, offset: Int, length: Int): String =
        ReaderLocator.encode(chapterKey, offset, length, quote(text, offset))

    private fun record(
        locator: String? = null,
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        highlights: List<BookHighlight> = emptyList(),
        deletions: List<RecordDeletion>? = null,
        version: String? = null,
        updatedAt: String = "2023-11-14T22:13:20Z",
    ) = BookRecord(
        bookKey = "key",
        relativePath = "/猫的多元宇宙.epub",
        title = "猫的多元宇宙",
        progress = 0.5,
        locator = locator,
        page = 12,
        bookmarks = bookmarks,
        notes = notes,
        highlights = highlights,
        updatedAt = updatedAt,
        deviceName = "test",
        deletions = deletions,
        footnoteOffsetVersion = version,
    )

    @Test
    fun reanchorsStaleOffsetByQuote() {
        val (old, index) = fixture()
        val r = record(highlights = listOf(
            BookHighlight(id = "h1", locator = locator(old, 50, 8), text = "标注")
        ))
        val outcome = FootnoteOffsetMigration.migrate(r) { index }
        assertTrue(outcome.changed)
        assertTrue(outcome.complete)
        assertTrue(outcome.unresolved.isEmpty())
        val target = ReaderLocator.parse(outcome.record.highlights.first().locator) as ReaderLocator.Target.Chapter
        assertEquals("旧偏移 50 之前有 1 个标记 → 当前坐标 51", 51, target.offset)
        assertEquals("长度保留", 8, target.length)
        assertEquals(
            "重写后的片段必须能在当前文本里精确命中该偏移",
            target.offset,
            ReaderLocator.resolveOffset(index.text, target.offset, target.quote, maxDrift = 0),
        )
    }

    @Test
    fun clampsLengthToChapterEnd() {
        val (old, index) = fixture()
        val r = record(highlights = listOf(
            BookHighlight(id = "h1", locator = locator(old, 140, 40), text = "章末")
        ))
        val outcome = FootnoteOffsetMigration.migrate(r) { index }
        val target = ReaderLocator.parse(outcome.record.highlights.first().locator) as ReaderLocator.Target.Chapter
        assertEquals(143, target.offset)
        assertEquals("长度不能超出章末", index.length - target.offset, target.length)
    }

    @Test
    fun skipsAlreadyCurrentCoordinates() {
        val (_, index) = fixture()
        val current = ReaderLocator.encode(chapterKey, 123, 0, quote(index.text, 123))
        val r = record(bookmarks = listOf(BookBookmark(id = "b1", locator = current)))
        val outcome = FootnoteOffsetMigration.migrate(r) { index }
        assertFalse("当前的坐标不能被当成旧坐标再改一次", outcome.changed)
        assertEquals(current, outcome.record.bookmarks.first().locator)
        assertEquals("没改动就不该刷新 updatedAt", r.updatedAt, outcome.record.updatedAt)
    }

    @Test
    fun isIdempotentUnderRepeatedRuns() {
        val (old, index) = fixture()
        val r = record(
            locator = locator(old, 50, 0),
            bookmarks = listOf(BookBookmark(id = "b1", locator = locator(old, 20, 0))),
            notes = listOf(BookNote(id = "n1", locator = locator(old, 90, 8), text = "笔记")),
            highlights = listOf(BookHighlight(id = "h1", locator = locator(old, 130, 20), text = "标注")),
        )
        val first = FootnoteOffsetMigration.migrate(r) { index }
        assertTrue(first.changed)
        assertEquals("起点没跨过任何插入点的书签本来就不该动", 3, first.migrated.size)

        val second = FootnoteOffsetMigration.migrate(first.record) { index }
        assertFalse("同一份记录再跑一次不能再动", second.changed)
        assertEquals(first.record, second.record)
        assertEquals(first.record.updatedAt, second.record.updatedAt)
    }

    @Test
    fun skipsRecordWithVersionMarker() {
        val (old, _) = fixture()
        val stale = locator(old, 50, 0)
        val r = record(
            bookmarks = listOf(BookBookmark(id = "b1", locator = stale)),
            version = FootnoteOffsetMigration.version,
        )
        var asked = false
        val outcome = FootnoteOffsetMigration.migrate(r) { asked = true; null }
        assertFalse("已迁移的记录不该再去要章文本", asked)
        assertFalse(outcome.changed)
        assertEquals(stale, outcome.record.bookmarks.first().locator)
    }

    @Test
    fun leavesUnchangedTextAlone() {
        val (old, _) = fixture()
        val plain = FootnoteChapterIndex(old)
        val r = record(
            locator = locator(old, 50, 0),
            bookmarks = listOf(BookBookmark(id = "b1", locator = locator(old, 20, 0))),
        )
        val outcome = FootnoteOffsetMigration.migrate(r) { plain }
        assertFalse(outcome.changed)
        assertEquals(r.locator, outcome.record.locator)
        assertEquals(r.bookmarks, outcome.record.bookmarks)
        assertTrue(outcome.complete)
        assertEquals(FootnoteOffsetMigration.version, outcome.record.footnoteOffsetVersion)
        assertEquals("没改动就不该刷新 updatedAt", r.updatedAt, outcome.record.updatedAt)
    }

    @Test
    fun ignoresPageLocators() {
        val r = record(
            locator = "page:12",
            bookmarks = listOf(BookBookmark(id = "b1", locator = "page:3", page = 3)),
            notes = listOf(BookNote(id = "n1", locator = "page:3:10:8", text = "旧笔记")),
        )
        var asked = false
        val outcome = FootnoteOffsetMigration.migrate(r) { asked = true; null }
        assertFalse("只有 page: 坐标时不该解析章文本", asked)
        assertFalse(outcome.changed)
        assertEquals("page:12", outcome.record.locator)
        assertEquals("page:3", outcome.record.bookmarks.first().locator)
        assertEquals("page:3:10:8", outcome.record.notes.first().locator)
        assertTrue(outcome.complete)
    }

    @Test
    fun preservesCollectionsAndTombstones() {
        val (old, index) = fixture()
        val tombstone = RecordDeletion(id = "b2", kind = RecordDeletion.Kind.bookmark, deletedAt = "1970-01-01T00:00:42Z")
        val r = record(
            bookmarks = listOf(
                BookBookmark(id = "b1", locator = locator(old, 130, 0), label = "保留"),
                BookBookmark(id = "b2", locator = locator(old, 20, 0), label = "已删"),
            ),
            notes = listOf(BookNote(id = "n1", locator = locator(old, 90, 6), text = "笔记正文", quote = "原文")),
            highlights = listOf(
                BookHighlight(id = "h1", locator = locator(old, 50, 4), text = "标注正文", colorHex = "#123456")
            ),
            deletions = listOf(tombstone),
        )
        val outcome = FootnoteOffsetMigration.migrate(r) { index }
        assertEquals("迁移不能丢条目", 2, outcome.record.bookmarks.size)
        assertEquals(r.bookmarks.map { it.id }, outcome.record.bookmarks.map { it.id })
        assertEquals(r.bookmarks.map { it.label }, outcome.record.bookmarks.map { it.label })
        assertEquals("笔记正文", outcome.record.notes.first().text)
        assertEquals("原文", outcome.record.notes.first().quote)
        assertEquals("标注正文", outcome.record.highlights.first().text)
        assertEquals("#123456", outcome.record.highlights.first().colorHex)
        assertEquals("墓碑必须原样保留", r.allDeletions, outcome.record.allDeletions)
        assertEquals(r.page, outcome.record.page)
        assertEquals(r.progress, outcome.record.progress, 1e-9)
    }

    @Test
    fun defersWhenChapterTextIsUnavailable() {
        val (old, _) = fixture()
        val r = record(bookmarks = listOf(BookBookmark(id = "b1", locator = locator(old, 50, 0))))
        val outcome = FootnoteOffsetMigration.migrate(r) { null }
        assertFalse(outcome.changed)
        assertFalse("有章节没取到就不能算完成", outcome.complete)
        assertEquals(1, outcome.deferred.size)
        assertNull("推迟的情况下不能写已迁移标记", outcome.record.footnoteOffsetVersion)
        assertEquals(r.bookmarks, outcome.record.bookmarks)
    }

    @Test
    fun keepsUnresolvedItemUntouched() {
        val (_, index) = fixture()
        val bogus = ReaderLocator.encode(chapterKey, 50, 0, "这段文字在书里根本不存在")
        val r = record(highlights = listOf(BookHighlight(id = "h1", locator = bogus, text = "手动改过的标注")))
        val outcome = FootnoteOffsetMigration.migrate(r) { index }
        assertFalse(outcome.changed)
        assertEquals(1, outcome.unresolved.size)
        assertTrue(outcome.complete)
        assertEquals(bogus, outcome.record.highlights.first().locator)
        assertEquals(FootnoteOffsetMigration.version, outcome.record.footnoteOffsetVersion)
    }

    @Test
    fun doesNotGuessWithoutUsableQuote() {
        val (_, index) = fixture()
        for (locator in listOf(
            ReaderLocator.encode(chapterKey, 50, 0, ""),
            ReaderLocator.encode(chapterKey, 50, 0, "猫的"),
        )) {
            val r = record(bookmarks = listOf(BookBookmark(id = "b1", locator = locator)))
            val outcome = FootnoteOffsetMigration.migrate(r) { index }
            assertFalse(outcome.changed)
            assertEquals(1, outcome.unresolved.size)
            assertEquals(locator, outcome.record.bookmarks.first().locator)
        }
    }

    /** 合并：版本标记只在两端一致时保留，否则清空让重新锚定按坐标判据再跑一遍。 */
    @Test
    fun mergeKeepsVersionOnlyWhenBothSidesAgree() {
        val base = record(locator = "page:1")
        val migrated = base.copy(footnoteOffsetVersion = FootnoteOffsetMigration.version)
        assertEquals(
            FootnoteOffsetMigration.version,
            mergeRecords(migrated, migrated).footnoteOffsetVersion,
        )
        assertNull(
            "一端未迁移时不能保留版本标记",
            mergeRecords(migrated, base).footnoteOffsetVersion,
        )
        assertNull(mergeRecords(base, migrated).footnoteOffsetVersion)
    }
}
