package com.leo.bookself.ui.screens

import com.leo.bookself.services.ImageDecodeCache
import com.leo.bookself.services.PageImage
import com.leo.bookself.services.ReaderPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 邻页插图预取的接线规则（纯逻辑，JVM 可跑）：
 *
 *  - 触发页范围：普通模式 ±1 页（下一页排在上一页前面），E-Ink 只预取 1 页（下一页）；
 *  - 越界（第一页的上一页 / 最后一页的下一页）不预取；
 *  - 缓存满（ImageDecodeCache.isFull）时跳过，不再解码、也不挤掉当前页；
 *  - 预取只按计划点名真实插图，无图页 / 无效尺寸不触发。
 *
 * 这里不碰 android.graphics：用 [ImageDecodeCache] 的假条目模拟
 * `BookImageSource.prefetch` 的「命中 / 满缓存跳过」语义（生产实现就是这条路径）。
 */
class ReaderPrefetchTest {

    private fun pagesWithOneImage(count: Int): List<ReaderPage> = List(count) { index ->
        ReaderPage(
            chapterIndex = 0,
            chapterTitle = "第一章",
            pageInChapter = index,
            pagesInChapter = count,
            text = "",
            images = listOf(
                PageImage(
                    index = 0,
                    entry = "OEBPS/page-$index.png",
                    widthPx = 600,
                    heightPx = 400,
                ),
            ),
        )
    }

    // ---- 触发页范围 ----

    @Test
    fun normalModePrefetchesBothNeighboursNextFirst() {
        // 下一页排前面：2 张上限里「当前页 + 下一页」先占满，往前读永远命中。
        assertEquals(listOf(6, 4), prefetchNeighborPages(pageIndex = 5, pageCount = 10, eInk = false))
    }

    @Test
    fun eInkModePrefetchesExactlyOnePage() {
        // E-Ink 只预取下一页 1 页：内存与电量优先，但仍保留预取（用户明确要求）。
        val targets = prefetchNeighborPages(pageIndex = 5, pageCount = 10, eInk = true)
        assertEquals(1, targets.size)
        assertEquals(listOf(6), targets)
        assertTrue("E-Ink 不预取上一页", 4 !in targets)
    }

    @Test
    fun prefetchNeverTouchesTheCurrentPage() {
        // 第 0 页只有下一页；不能把当前页自己当成邻页。
        assertEquals(listOf(1), prefetchNeighborPages(0, 2, eInk = false))
        assertEquals(listOf(1), prefetchNeighborPages(0, 2, eInk = true))
    }

    // ---- 越界 ----

    @Test
    fun firstPageDoesNotPrefetchOutOfRangePrevious() {
        assertEquals(listOf(1), prefetchNeighborPages(pageIndex = 0, pageCount = 10, eInk = false))
        assertEquals(listOf(1), prefetchNeighborPages(pageIndex = 0, pageCount = 10, eInk = true))
    }

    @Test
    fun lastPageDoesNotPrefetchOutOfRangeNext() {
        // 普通模式只剩上一页；E-Ink 只取下一页 → 最后一页没有可预取页，直接为空。
        assertEquals(listOf(8), prefetchNeighborPages(pageIndex = 9, pageCount = 10, eInk = false))
        assertTrue(prefetchNeighborPages(pageIndex = 9, pageCount = 10, eInk = true).isEmpty())
    }

    @Test
    fun singlePageBookPrefetchesNothing() {
        assertTrue(prefetchNeighborPages(pageIndex = 0, pageCount = 1, eInk = false).isEmpty())
        assertTrue(prefetchNeighborPages(pageIndex = 0, pageCount = 1, eInk = true).isEmpty())
    }

    @Test
    fun outOfRangePageIndexPrefetchesNothing() {
        assertTrue(prefetchNeighborPages(pageIndex = -1, pageCount = 10, eInk = false).isEmpty())
        assertTrue(prefetchNeighborPages(pageIndex = 10, pageCount = 10, eInk = false).isEmpty())
        assertTrue(prefetchNeighborPages(pageIndex = 0, pageCount = 0, eInk = false).isEmpty())
    }

    // ---- 按计划执行 ----

    @Test
    fun prefetchOnlyTouchesPlannedPagesAndTheirImages() {
        val pages = pagesWithOneImage(5)
        var seen = mutableListOf<String>()
        val attempted = prefetchPageImages(pages, prefetchNeighborPages(2, 5, eInk = false)) { image ->
            seen.add(image.entry.orEmpty())
        }
        // 计划 = [3, 1]；当前页 2 不预取。
        assertEquals(listOf("OEBPS/page-3.png", "OEBPS/page-1.png"), seen)
        assertEquals(2, attempted)
    }

    @Test
    fun pagesWithoutImagesAreSkippedSilently() {
        // 计划里的页都没有插图：一次也不应发起预取。
        val pages = pagesWithOneImage(2).map { it.copy(images = emptyList()) }
        var calls = 0
        val attempted = prefetchPageImages(pages, listOf(0, 1)) { calls += 1 }
        assertEquals("无图页不应发起预取", 0, calls)
        assertEquals(0, attempted)
    }

    @Test
    fun invalidImageSizeIsNotPrefetched() {
        val pages = listOf(
            ReaderPage(
                chapterIndex = 0,
                chapterTitle = "第一章",
                pageInChapter = 0,
                pagesInChapter = 2,
                text = "",
                images = listOf(PageImage(index = 0, entry = "bad.png", widthPx = 0, heightPx = 0)),
            ),
            ReaderPage(0, "第一章", 1, 2, "正文"),
        )
        var calls = 0
        assertEquals(0, prefetchPageImages(pages, listOf(0, 1)) { calls += 1 })
        assertEquals(0, calls)
    }

    // ---- 缓存满跳过 ----

    @Test
    fun secondNeighbourIsSkippedOnceCacheIsFull() {
        // 2 张上限：当前页渲染占 1 张；先预取下一页 → 满；再预取上一页必须跳过、不解码。
        val cache = ImageDecodeCache<ByteArray>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.size }
        var renderDecodes = 0
        var prefetchDecodes = 0
        cache.getOrDecode("current@600x400") {
            renderDecodes += 1
            ByteArray(100)
        }

        val pages = pagesWithOneImage(3)
        val targets = prefetchNeighborPages(pageIndex = 1, pageCount = 3, eInk = false) // [2, 0]
        var calls = 0
        val attempted = prefetchPageImages(pages, targets) { image ->
            calls += 1
            cache.prefetch(
                "zip:${image.entry}@${image.widthPx}x${image.heightPx}",
            ) {
                prefetchDecodes += 1
                ByteArray(100)
            }
        }

        assertEquals("两页都应点名", 2, attempted)
        assertEquals("两页都应调用 preload", 2, calls)
        assertEquals("缓存满后第二次预取不得解码", 1, prefetchDecodes)
        assertEquals("当前页渲染只解码一次", 1, renderDecodes)
        assertEquals(2, cache.entryCount)
        assertTrue(cache.isFull())
    }

    @Test
    fun fullCacheSkipsEveryPrefetchWithoutDecoding() {
        val cache = ImageDecodeCache<ByteArray>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.size }
        cache.getOrDecode("a") { ByteArray(100) }
        cache.getOrDecode("b") { ByteArray(100) }
        assertTrue(cache.isFull())

        var decodes = 0
        val pages = pagesWithOneImage(3)
        prefetchPageImages(pages, prefetchNeighborPages(1, 3, eInk = false)) { image ->
            cache.prefetch("zip:${image.entry}@${image.widthPx}x${image.heightPx}") {
                decodes += 1
                ByteArray(100)
            }
        }
        assertEquals("满缓存时任何预取都不应解码", 0, decodes)
        assertEquals("也不能把已有条目挤掉", 2, cache.entryCount)
    }

    @Test
    fun prefetchedImageIsReusedByRenderWithoutSecondDecode() {
        // 预取与渲染共用同一 key（renderKey 语义）：命中返回同一实例、只解码一次。
        val cache = ImageDecodeCache<ByteArray>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.size }
        var decodes = 0
        val pages = pagesWithOneImage(2)
        val next = pages[1].images.single()
        val key = "zip:${next.entry}@${next.widthPx}x${next.heightPx}"

        prefetchPageImages(pages, listOf(1)) { image ->
            cache.prefetch("zip:${image.entry}@${image.widthPx}x${image.heightPx}") {
                decodes += 1
                ByteArray(100)
            }
        }
        val rendered = cache.getOrDecode(key) {
            decodes += 1
            ByteArray(100)
        }
        assertEquals("预取 + 渲染只允许解码一次", 1, decodes)
        assertEquals(1, cache.entryCount)
        assertTrue(rendered !== null)
    }
}
