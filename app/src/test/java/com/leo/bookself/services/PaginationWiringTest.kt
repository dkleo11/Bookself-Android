package com.leo.bookself.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `BookPaginator.paginate` 的缓存接线：写盘 → 命中 → 还原，以及「什么不该写」。
 *
 * `paginate` 的测量路径要 StaticLayout（JVM 跑不了），所以把「查缓存」与「写缓存」拆成
 * [BookPaginator.cachedPagination] / [BookPaginator.persistPagination] 两个 internal 函数，
 * 这里用纯 JVM 的合成页验证真实的接线（而不是只测 [PaginationCache] 本身）。
 */
class PaginationWiringTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("bookself-wiring").toFile()
        BookPaginator.configurePaginationCache(dir)
    }

    @After
    fun tearDown() {
        BookPaginator.resetPaginationCacheForTest()
        runCatching { dir.deleteRecursively() }
    }

    private fun identity(book: String = "wiring-book", stamp: Long = 11) =
        PaginationCache.FileIdentity(book, "/books/$book.epub", 4096, stamp)

    private fun style(
        textSize: Float = 20f,
        eInk: Boolean = false,
        fontId: String = "system",
    ) = BookPaginator.PageTextStyle(
        textSizePx = textSize,
        typeface = null,
        letterSpacingEm = 0f,
        lineSpacingMultiplier = 2f,
        justify = false,
        captionTextSizePx = 30f,
        eInk = eInk,
        fontId = fontId,
    )

    private fun chapters(source: PaginationCache.FileIdentity? = identity()): List<ParsedChapter> = listOf(
        ParsedChapter("第一章", "A".repeat(30), key = "ch/1", source = source),
        ParsedChapter("第二章", "B".repeat(20), key = "ch/2", source = source),
    )

    private fun result(): BookPaginator.Result = BookPaginator.Result(
        pages = listOf(
            ReaderPage(0, "第一章", 0, 2, "A".repeat(15), chapterKey = "ch/1", chapterStartOffset = 0),
            ReaderPage(0, "第一章", 1, 2, "A".repeat(15), chapterKey = "ch/1", chapterStartOffset = 15),
            ReaderPage(1, "第二章", 0, 1, "B".repeat(20), chapterKey = "ch/2", chapterStartOffset = 0),
        ),
        chapterStartPage = listOf(0, 2),
        lineHeightPx = 42f,
    )

    @Test
    fun persistThenHitRestoresTheSamePages() {
        val chapters = chapters()
        assertTrue(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))

        val cached = BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null)
        assertNotNull("同书同参数第二次必须命中", cached)
        assertEquals(result().pages.size, cached!!.pages.size)
        assertEquals(result().chapterStartPage, cached.chapterStartPage)
        assertEquals(result().pages.map { it.text }, cached.pages.map { it.text })
        assertEquals(result().pages.map { it.chapterKey }, cached.pages.map { it.chapterKey })
        assertEquals(result().pages.map { it.chapterStartOffset }, cached.pages.map { it.chapterStartOffset })
        assertEquals(42f, cached.lineHeightPx, 0.0001f)
    }

    @Test
    fun everyLayoutParameterChangeMissesTheWiringLevelCache() {
        val chapters = chapters()
        assertTrue(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))

        assertNull("字号变了", BookPaginator.cachedPagination(chapters, 1000, 1600, style(textSize = 21f), null))
        assertNull("页宽变了", BookPaginator.cachedPagination(chapters, 900, 1600, style(), null))
        assertNull("页高变了", BookPaginator.cachedPagination(chapters, 1000, 1500, style(), null))
        assertNull("E-Ink 变了", BookPaginator.cachedPagination(chapters, 1000, 1600, style(eInk = true), null))
        // 换字体：fontId 参与 key（生产路径总是传真实字体标识）。
        assertNull("字体标识变了", BookPaginator.cachedPagination(chapters, 1000, 1600, style(fontId = "songti"), null))
        // 原参数仍命中。
        assertNotNull(BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null))
    }

    @Test
    fun changedBookFileMissesEvenWithSameLayout() {
        val chapters = chapters(identity(stamp = 11))
        assertTrue(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))
        // 文件内容指纹变了（书被替换）：必须 miss。
        val replaced = chapters(identity(stamp = 12))
        assertNull(BookPaginator.cachedPagination(replaced, 1000, 1600, style(), null))
    }

    @Test
    fun degradedResultsAreNeverPersisted() {
        val chapters = chapters()
        val degraded = result().copy(degraded = true)
        assertFalse(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, degraded))
        assertNull(BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null))
    }

    @Test
    fun wholeChapterPageResultsAreNeverPersisted() {
        // 一章一页、页文本 = 整章、字数远超单页容量 → 视作退化的整章页，不落盘。
        val huge = listOf(
            ParsedChapter("巨章", "字".repeat(50_000), key = "ch/big", source = identity()),
        )
        val giantPage = BookPaginator.Result(
            pages = listOf(
                ReaderPage(0, "巨章", 0, 1, "字".repeat(50_000), chapterKey = "ch/big", chapterStartOffset = 0),
            ),
            chapterStartPage = listOf(0),
            lineHeightPx = 42f,
        )
        assertFalse(BookPaginator.persistPagination(huge, 1000, 1600, style(), null, giantPage))
        assertNull(BookPaginator.cachedPagination(huge, 1000, 1600, style(), null))
    }

    @Test
    fun chaptersWithoutBookIdentityAreNotCached() {
        val chapters = chapters(source = null)
        assertFalse(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))
        assertNull(BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null))
    }

    @Test
    fun cacheIsDisabledUntilConfigured() {
        BookPaginator.resetPaginationCacheForTest()
        val chapters = chapters()
        assertFalse("未配置目录时不写", BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))
        assertNull("未配置目录时不读", BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null))
        // 重新配置后恢复正常。
        BookPaginator.configurePaginationCache(dir)
        assertTrue(BookPaginator.persistPagination(chapters, 1000, 1600, style(), null, result()))
        assertNotNull(BookPaginator.cachedPagination(chapters, 1000, 1600, style(), null))
    }
}
