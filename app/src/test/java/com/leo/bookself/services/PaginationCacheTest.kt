package com.leo.bookself.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 分页结果落盘缓存（E1）的失效判据与淘汰：
 *  - 命中：同一本书 + 同一组排版参数 → 还原；
 *  - miss：字号 / 页宽 / 页高 / 字体标识 / 字体版本 / 行距 / 字距 / 两端对齐 / E-Ink /
 *    有无插图读取器 / 算法版本 任一变化；
 *  - 文件变化：大小或内容指纹变了 → miss；只有 mtime 被 LRU 推新（BookCache touch）→ 仍命中；
 *  - 淘汰：超过 20MB 上限按最久未使用删除；
 *  - 损坏 / 截断：当 miss 并覆盖写回，绝不崩溃。
 */
class PaginationCacheTest {

    private lateinit var dir: File
    private var now: Long = 1_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("bookself-pagination").toFile()
        now = 1_000_000L
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    private fun cache(maxBytes: Long = PaginationCache.DEFAULT_MAX_BYTES) =
        PaginationCache(dir, maxBytes) { now }

    private fun identity(
        book: String = "book-1",
        size: Long = 4096,
        stamp: Long = 7,
        mtime: Long = 42,
    ) = PaginationCache.FileIdentity(book, "/books/$book.epub", size, stamp, mtime)

    private fun key(
        file: PaginationCache.FileIdentity = identity(),
        textSize: Float = 20f,
        width: Int = 1000,
        height: Int = 1600,
        fontIdentity: String = "default@0",
        fontVersion: Int = 0,
        lineSpacing: Float = 2f,
        letterSpacing: Float = 0f,
        justify: Boolean = false,
        hyphenation: Int = 0,
        breakStrategy: Int = 1,
        captionSize: Float = 30f,
        eInk: Boolean = false,
        imagesMeasured: Boolean = true,
        algorithmVersion: Int = 1,
    ) = PaginationCache.Key(
        file = file,
        textSizePx = textSize,
        widthPx = width,
        heightPx = height,
        fontIdentity = fontIdentity,
        fontVersion = fontVersion,
        lineSpacingMultiplier = lineSpacing,
        letterSpacingEm = letterSpacing,
        justify = justify,
        hyphenationFrequency = hyphenation,
        breakStrategy = breakStrategy,
        captionTextSizePx = captionSize,
        eInk = eInk,
        imagesMeasured = imagesMeasured,
        algorithmVersion = algorithmVersion,
    )

    private fun records(count: Int = 4): List<PaginationCache.PageRecord> =
        (0 until count).map { index ->
            PaginationCache.PageRecord(
                chapterKey = "ch/${index % 3}",
                start = index * 100,
                length = 100,
                imagePage = index == 2,
                imageOffset = if (index == 2) 400 else 0,
                images = if (index == 2) {
                    listOf(
                        PaginationCache.ImageRecord(
                            index = 0,
                            entry = "images/plate.png",
                            caption = "图注",
                            widthPx = 600,
                            heightPx = 400,
                            imageWidthPx = 600,
                            imageHeightPx = 340,
                        )
                    )
                } else {
                    emptyList()
                },
            )
        }

    @Test
    fun roundTripRestoresTheSameBlueprint() {
        val cache = cache()
        val key = key()
        val pages = records(6)
        assertTrue(cache.save(key, lineHeightPx = 42.5f, chapterCount = 3, pages = pages))

        val snapshot = cache.load(key)
        assertNotNull(snapshot)
        assertEquals(42.5f, snapshot!!.lineHeightPx, 0.0001f)
        assertEquals(3, snapshot.chapterCount)
        assertEquals("页数必须一致", pages.size, snapshot.pages.size)
        assertEquals(pages, snapshot.pages)
        assertEquals("同一 key 重写只保留一个文件", 1, cache.fileCountForTest())
    }

    @Test
    fun everyKeyFieldChangeIsAMiss() {
        val cache = cache()
        val base = key()
        assertTrue(cache.save(base, 42f, 3, records()))

        val variants = listOf(
            "字号" to key(textSize = 21f),
            "页宽" to key(width = 900),
            "页高" to key(height = 1500),
            "字体标识" to key(fontIdentity = "songti@0"),
            "字体版本" to key(fontVersion = 1),
            "行距" to key(lineSpacing = 2.2f),
            "字距" to key(letterSpacing = 1f),
            "两端对齐" to key(justify = true),
            "hyphenation" to key(hyphenation = 1),
            "breakStrategy" to key(breakStrategy = 0),
            "图注字号" to key(captionSize = 40f),
            "E-Ink" to key(eInk = true),
            "插图读取器" to key(imagesMeasured = false),
            "算法版本" to key(algorithmVersion = 2),
        )
        for ((name, variant) in variants) {
            assertNull("$name 变了必须 miss", cache.load(variant))
        }
        // 原 key 仍然命中（变体不会污染原条目）。
        assertNotNull(cache.load(base))
    }

    @Test
    fun fileSizeOrContentChangeInvalidatesButMtimeTouchDoesNot() {
        val cache = cache()
        val original = identity(size = 4096, stamp = 7)
        assertTrue(cache.save(key(original), 42f, 3, records()))

        // BookCache.cachedFile 每次命中都会 setLastModified 做 LRU：mtime 变化不能算 miss。
        val touched = identity(size = 4096, stamp = 7, mtime = 999)
        assertNotNull("mtime 被 LRU 推新，内容没变必须命中", cache.load(key(touched)))

        assertNull("文件大小变了必须 miss", cache.load(key(identity(size = 5000, stamp = 7))))
        assertNull("内容指纹变了必须 miss", cache.load(key(identity(size = 4096, stamp = 8))))
        // 书被换掉后重算并覆盖：新 key 写回成功，旧 key 不再命中。
        assertTrue(cache.save(key(identity(size = 5000, stamp = 9)), 42f, 3, records()))
        assertNull(cache.load(key(original)))
    }

    @Test
    fun wholeChapterFlagSurvivesSerialization() {
        // 读取端（BookPaginator.restoreSnapshot）会把 true 当损坏；这里只验证格式保真，
        // 写入端从不产生 true（整章页不落盘）。
        val cache = cache()
        val pages = listOf(
            PaginationCache.PageRecord(chapterKey = "ch/1", start = 0, length = 900, wholeChapter = true),
        )
        assertTrue(cache.save(key(), 42f, 1, pages))
        assertEquals(pages, cache.load(key())?.pages)
    }

    @Test
    fun corruptOrTruncatedFileIsAMissAndGetsOverwritten() {
        val cache = cache()
        val key = key()
        assertTrue(cache.save(key, 42f, 3, records()))

        val file = cache.fileFor(key)
        file.writeText("not a pagination file")
        assertNull(cache.load(key))

        // 再写一次会覆盖坏文件，恢复命中。
        assertTrue(cache.save(key, 42f, 3, records()))
        assertNotNull(cache.load(key))

        // 截断（少一行）也是 miss。
        val lines = file.readLines()
        file.writeText(lines.dropLast(1).joinToString("\n"))
        assertNull(cache.load(key))
    }

    @Test
    fun chapterKeysWithSeparatorsRoundTrip() {
        val cache = cache()
        val trickyKey = "spine/a,b%7C\nc\t~.xhtml"
        val caption = "图注,含逗号|竖线\n换行"
        val pages = listOf(
            PaginationCache.PageRecord(
                chapterKey = trickyKey,
                start = 0,
                length = 10,
                images = listOf(
                    PaginationCache.ImageRecord(
                        index = 3,
                        entry = "images/a,b|c.png",
                        caption = caption,
                        widthPx = 10,
                        heightPx = 20,
                        imageWidthPx = 10,
                        imageHeightPx = 20,
                    )
                ),
            )
        )
        assertTrue(cache.save(key(), 42f, 1, pages))
        val loaded = cache.load(key())
        assertNotNull(loaded)
        assertEquals(trickyKey, loaded!!.pages[0].chapterKey)
        assertEquals(caption, loaded.pages[0].images[0].caption)
        assertEquals("images/a,b|c.png", loaded.pages[0].images[0].entry)
    }

    @Test
    fun evictsLeastRecentlyUsedBeyondByteLimit() {
        // 先量一份条目多大，再把上限压到「刚好放 2 份」，验证淘汰顺序。
        val k1 = key()
        val k2 = key(textSize = 22f)
        val k3 = key(textSize = 24f)
        val pages = records(4)
        val probe = PaginationCache(dir, Long.MAX_VALUE) { now }
        assertTrue(probe.save(k1, 42f, 3, pages))
        val perEntry = probe.totalBytesForTest()
        assertTrue("样例条目必须写成功", perEntry > 0)
        probe.clear()
        val cache = PaginationCache(dir, perEntry * 2 + perEntry / 4) { now }

        assertTrue(cache.save(k1, 42f, 3, pages))
        now = 1_100_000L
        assertTrue(cache.save(k2, 42f, 3, pages))
        // 读一次 k1 → k1 变成最新，k2 变成最久未用。
        now = 1_200_000L
        assertNotNull(cache.load(k1))
        now = 1_300_000L
        assertTrue(cache.save(k3, 42f, 3, pages))
        assertNull("最久未用的那份必须先被淘汰", cache.load(k2))
        assertNotNull(cache.load(k1))
        assertNotNull(cache.load(k3))
        assertTrue("总量必须回到上限内", cache.totalBytesForTest() <= 900)
    }

    @Test
    fun clearRemovesEverything() {
        val cache = cache()
        assertTrue(cache.save(key(), 42f, 3, records()))
        assertEquals(1, cache.fileCountForTest())
        cache.clear()
        assertEquals(0, cache.fileCountForTest())
        assertNull(cache.load(key()))
    }

    @Test
    fun identityForUsesPathHashOrExplicitBookIdAndIgnoresMtime() {
        val file = File(dir, "book.epub").apply { writeText("hello") }
        val first = PaginationCache.identityFor(file)
        assertEquals(file.length(), first.sizeBytes)
        assertTrue("未指定 book id 时用路径摘要", first.bookId.startsWith("path:"))

        val explicit = PaginationCache.identityFor(file, "book-123")
        assertEquals("book-123", explicit.bookId)
        assertNotEquals(first, explicit)

        // 只有 mtime 变（LRU touch）→ 身份不变。
        file.setLastModified(file.lastModified() + 10_000)
        assertEquals("mtime 不参与身份判等", first, PaginationCache.identityFor(file))

        // 内容变 → 大小 / 指纹变。
        file.appendText(" world")
        val changed = PaginationCache.identityFor(file)
        assertNotEquals(first, changed)
        assertNotEquals(first.sizeBytes, changed.sizeBytes)
    }

    @Test
    fun emptyPagesAreNeverWritten() {
        val cache = cache()
        assertFalse(cache.save(key(), 42f, 3, emptyList()))
        assertEquals(0, cache.fileCountForTest())
    }
}
