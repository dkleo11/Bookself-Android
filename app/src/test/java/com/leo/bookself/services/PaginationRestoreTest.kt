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
 * 缓存还原与现算必须逐项一致：
 *  - 正文按「章节 key + 起始偏移 + 长度」从**当前**解析文本切出来（不存第二份正文）；
 *  - 链接按同一套规则重新裁剪，targetPage / 页内锚点用 chapterStartPage 换算；
 *  - 页内插图与插图页用分页时算好的尺寸，inline 字节从当前章节回填；
 *  - 任何对不上的缓存（章节 key 变了、页范围不再首尾相接、整章页标记、插图偏移不是 U+FFFC）
 *    都必须按 miss 返回 null，绝不还原出错位页。
 */
class PaginationRestoreTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("bookself-restore").toFile()
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    private fun chapters(): List<ParsedChapter> = listOf(
        ParsedChapter(
            title = "第零章",
            text = "A".repeat(30),
            key = "ch/0",
            links = listOf(ParsedLink(start = 4, length = 6, targetChapter = 1, anchor = "a1")),
        ),
        ParsedChapter(
            title = "第一章",
            text = "B".repeat(10) + "\uFFFC" + "B".repeat(9),
            key = "ch/1",
            anchors = mapOf("a1" to 10),
            images = listOf(ParsedImage(offset = 10, entry = "images/inline.png")),
        ),
        ParsedChapter(
            title = "第二章",
            text = "",
            key = "ch/2",
            images = listOf(ParsedImage(offset = 0, entry = "images/plate.png")),
        ),
        ParsedChapter(
            title = "第三章",
            text = "D".repeat(40),
            key = "ch/3",
        ),
    )

    private fun imageRecord(
        entry: String,
        width: Int = 600,
        height: Int = 400,
    ) = PaginationCache.ImageRecord(
        index = 0,
        entry = entry,
        caption = null,
        widthPx = width,
        heightPx = height,
        imageWidthPx = width,
        imageHeightPx = height - 40,
    )

    private fun snapshot(): PaginationCache.Snapshot = PaginationCache.Snapshot(
        lineHeightPx = 42f,
        chapterCount = 4,
        pages = listOf(
            PaginationCache.PageRecord("ch/0", 0, 15),
            PaginationCache.PageRecord("ch/0", 15, 15),
            PaginationCache.PageRecord("ch/1", 0, 10),
            PaginationCache.PageRecord(
                "ch/1", 10, 10,
                images = listOf(imageRecord("images/inline.png", width = 300, height = 200)),
            ),
            PaginationCache.PageRecord(
                "ch/2", 0, 0,
                imagePage = true,
                imageOffset = 0,
                images = listOf(imageRecord("images/plate.png")),
            ),
            PaginationCache.PageRecord("ch/3", 0, 10),
            PaginationCache.PageRecord("ch/3", 10, 10),
            PaginationCache.PageRecord("ch/3", 20, 20),
        ),
    )

    @Test
    fun restoreRebuildsPagesLinksAndImagesExactly() {
        val chapters = chapters()
        val result = BookPaginator.restoreSnapshot(chapters, snapshot())
        assertNotNull("合法缓存必须还原", result)
        val pages = result!!.pages
        assertEquals(8, pages.size)
        assertEquals(listOf(0, 2, 4, 5), result.chapterStartPage)
        assertEquals(42f, result.lineHeightPx, 0.0001f)

        assertEquals("A".repeat(15), pages[0].text)
        assertEquals("A".repeat(15), pages[1].text)
        assertEquals("ch/0", pages[0].chapterKey)
        assertEquals(0, pages[0].chapterStartOffset)
        assertEquals(15, pages[1].chapterStartOffset)
        assertEquals(2, pages[0].pagesInChapter)
        assertEquals(0, pages[0].pageInChapter)
        assertEquals(1, pages[1].pageInChapter)

        // 链接：ch0 的 4..10 落在第一页；目标章首页 = chapterStartPage[1] = 2，
        // 锚点 a1 在 ch1 的字符 10 → 第二页 → 全书页 3，页内偏移 0。
        val link = pages[0].links.single()
        assertEquals(4, link.start)
        assertEquals(6, link.length)
        assertEquals(3, link.targetPage)
        assertEquals(0, link.anchorOffsetInPage)

        // 文本页里的占位符插图：index = 页内偏移，inline 从当前章节回填。
        val inlinePage = pages[3]
        assertEquals("\uFFFC" + "B".repeat(9), inlinePage.text)
        val inlineImage = inlinePage.images.single()
        assertEquals(0, inlineImage.index)
        assertEquals("images/inline.png", inlineImage.entry)
        assertEquals(300, inlineImage.widthPx)
        assertEquals(200, inlineImage.heightPx)

        // 插图页：正文为空、尺寸照用分页时算好的值。
        val imagePage = pages[4]
        assertTrue(imagePage.isImagePage)
        assertEquals("", imagePage.text)
        assertEquals(0, imagePage.chapterStartOffset)
        assertEquals(600, imagePage.images.single().widthPx)
        assertEquals(400, imagePage.images.single().heightPx)

        assertEquals(3, pages[5].pagesInChapter)
        assertEquals("ch/3", pages[5].chapterKey)
        assertEquals(40, pages[7].chapterStartOffset + pages[7].text.length)
    }

    @Test
    fun cacheWriteThenReadThenRestoreMatchesFreshPages() {
        val identity = PaginationCache.FileIdentity("restore-book", "/books/restore.epub", 1024, 55)
        val key = PaginationCache.Key(
            file = identity,
            textSizePx = 20f,
            widthPx = 1000,
            heightPx = 1600,
            fontIdentity = "default@0",
            fontVersion = 0,
            lineSpacingMultiplier = 2f,
            letterSpacingEm = 0f,
            justify = false,
            hyphenationFrequency = 0,
            breakStrategy = 1,
            captionTextSizePx = 30f,
            eInk = false,
            imagesMeasured = true,
        )
        val cache = PaginationCache(dir)
        val snapshot = snapshot()
        assertTrue(cache.save(key, snapshot.lineHeightPx, snapshot.chapterCount, snapshot.pages))
        val loaded = cache.load(key)
        assertNotNull(loaded)
        assertEquals(snapshot, loaded)

        val restored = BookPaginator.restoreSnapshot(chapters(), loaded!!)
        assertNotNull(restored)
        // 逐页文本与来源章节切片一致（缓存里没有第二份正文）。
        for (page in restored!!.pages) {
            val chapter = chapters().first { it.key == page.chapterKey }
            assertEquals(
                chapter.text.substring(page.chapterStartOffset, page.chapterStartOffset + page.text.length),
                page.text,
            )
        }
    }

    @Test
    fun inconsistentSnapshotsAreRejected() {
        val chapters = chapters()

        // 章节数不符。
        assertNull(
            "章节数与当前正文不符必须 miss",
            BookPaginator.restoreSnapshot(
                chapters,
                snapshot().copy(chapterCount = 3),
            ),
        )
        // 未知章节 key。
        val unknownKey = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 0) page.copy(chapterKey = "ch/gone") else page
            },
        )
        assertNull(restoredOrNull(unknownKey, chapters))
        // 整章页标记从不落盘，出现即损坏。
        val wholeChapter = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 0) page.copy(wholeChapter = true) else page
            },
        )
        assertNull(restoredOrNull(wholeChapter, chapters))
        // 页范围不再首尾相接（中间缺一段）。
        val gap = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 1) page.copy(start = 20, length = 10) else page
            },
        )
        assertNull(restoredOrNull(gap, chapters))
        // 页范围越界。
        val overflow = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 7) page.copy(start = 39, length = 10) else page
            },
        )
        assertNull(restoredOrNull(overflow, chapters))
        // 非空章节出现空文本页。
        val emptyPage = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 0) page.copy(length = 0) else page
            },
        )
        assertNull(restoredOrNull(emptyPage, chapters))
        // 插图页偏移处不是插图。
        val badImage = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 4) page.copy(imageOffset = 5) else page
            },
        )
        assertNull(restoredOrNull(badImage, chapters))
        // 文本页的页内插图必须落在 U+FFFC 上。
        val badInline = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                if (index == 3) {
                    page.copy(images = listOf(imageRecord("images/inline.png", 300, 200).copy(index = 5)))
                } else {
                    page
                }
            },
        )
        assertNull(restoredOrNull(badInline, chapters))
        // 章节顺序被打乱（后一章的页跑到前面）。
        val outOfOrder = snapshot().copy(
            pages = snapshot().pages.mapIndexed { index, page ->
                when (index) {
                    0 -> page.copy(chapterKey = "ch/1", start = 0, length = 10)
                    else -> page
                }
            },
        )
        assertNull(restoredOrNull(outOfOrder, chapters))
        // 重复章节 key 无法可靠映射。
        val duplicates = chapters.map { it.copy(key = "same") }
        assertNull(restoredOrNull(snapshot(), duplicates))
        assertNull(restoredOrNull(snapshot().copy(pages = emptyList()), chapters))
    }

    @Test
    fun restoreOf1230PagesIsUnderHalfASecond() {
        // 模拟基线规模：23 章 / 约 27 万字 / 恰好 1230 页，走「存档 → 读档 → 还原」全链路。
        val chapters = (0 until 23).map { index ->
            ParsedChapter(
                title = "第 $index 章",
                text = "字".repeat(if (index < 20) 12_000 else 10_000),
                key = "spine/ch$index.xhtml",
            )
        }
        val pages = ArrayList<PaginationCache.PageRecord>(1230)
        for ((index, chapter) in chapters.withIndex()) {
            // 12,000 / 225 → 54 页（20 章）；10,000 / 200 → 50 页（3 章）→ 20×54 + 3×50 = 1230。
            val pageSize = if (index < 20) 225 else 200
            var start = 0
            while (start < chapter.text.length) {
                val end = minOf(chapter.text.length, start + pageSize)
                pages.add(PaginationCache.PageRecord(chapter.key, start, end - start))
                start = end
            }
        }
        assertEquals(1230, pages.size)

        val key = PaginationCache.Key(
            file = PaginationCache.FileIdentity("big-book", "/books/big.epub", 2_000_000, 99),
            textSizePx = 20f,
            widthPx = 1000,
            heightPx = 1600,
            fontIdentity = "default@0",
            fontVersion = 0,
            lineSpacingMultiplier = 2f,
            letterSpacingEm = 0f,
            justify = false,
            hyphenationFrequency = 0,
            breakStrategy = 1,
            captionTextSizePx = 30f,
            eInk = true,
            imagesMeasured = true,
        )
        val cache = PaginationCache(dir)
        assertTrue(cache.save(key, 42f, chapters.size, pages))

        val startedAt = System.nanoTime()
        val loaded = cache.load(key)
        assertNotNull(loaded)
        val restored = BookPaginator.restoreSnapshot(chapters, loaded!!)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        assertNotNull(restored)
        assertEquals(1230, restored!!.pages.size)
        assertTrue("还原 1230 页必须远快于重排（实测 ${elapsedMs}ms）", elapsedMs < 500)
        // 还原出来的页覆盖整章、无缺口。
        val chapterPages = restored.pages.filter { it.chapterIndex == 0 }
        assertEquals(0, chapterPages.first().chapterStartOffset)
        assertEquals(12_000, chapterPages.last().chapterStartOffset + chapterPages.last().text.length)
        println("pagination cache restore: 1230 pages in ${elapsedMs}ms (JVM)")
    }

    /** 小工具：让每个断言都带一句可读的失败信息。 */
    private fun restoredOrNull(
        snapshot: PaginationCache.Snapshot,
        chapters: List<ParsedChapter>,
    ): BookPaginator.Result? = BookPaginator.restoreSnapshot(chapters, snapshot)

    @Test
    fun legitSinglePageChapterIsStillRestorable() {
        // 写入端构造的记录里 wholeChapter 恒为 false —— 这里验证「退化结果」判据本身：
        // 一章只有一页、且页文本等于整章、字数远超单页容量 → 不写缓存。
        val chapters = listOf(
            ParsedChapter(title = "巨章", text = "字".repeat(50_000), key = "ch/big"),
        )
        val records = listOf(PaginationCache.PageRecord("ch/big", 0, 50_000))
        val snapshot = PaginationCache.Snapshot(42f, 1, records)
        // 缓存层只保真存储；还原端也不拦（范围本身合法），真正拦截在 BookPaginator 写盘前。
        assertFalse(records[0].wholeChapter)
        assertNotNull(BookPaginator.restoreSnapshot(chapters, snapshot))
    }
}
