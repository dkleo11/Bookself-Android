package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `BookFileParser.pageCache` 的硬上限：原来只有「最多 3 本」一条判据，单本 5MB 的 EPUB
 * 解出来是 10MB+ 的 UTF-16 字符串，连开三本长篇就有 30MB+ 常驻 → 低端机被杀进程。
 * 现在同时限制「本数」与「总字节」，并按最久未用淘汰；单本超上限时干脆不缓存
 * （否则它会立刻把别的书全挤掉、还一直占着内存）。
 */
class ChapterTextCacheTest {

    private fun pages(chars: Int, count: Int = 1): List<String> =
        List(count) { "字".repeat(chars / count) }

    @Test
    fun keepsAtMostThreeBooksAndEvictsTheOldest() {
        val cache = ChapterTextCache(maxEntries = 3, maxBytes = 64L * 1024 * 1024)
        assertTrue(cache.put("a", pages(1000)))
        assertTrue(cache.put("b", pages(1000)))
        assertTrue(cache.put("c", pages(1000)))
        // 读一次 a → b 变成最久未用。
        assertEquals(1000, cache.get("a")!!.first().length)
        assertTrue(cache.put("d", pages(1000)))

        assertEquals(3, cache.sizeForTest())
        assertNull("最久未用的 b 必须被淘汰", cache.get("b"))
        assertTrue(cache.containsForTest("a"))
        assertTrue(cache.containsForTest("c"))
        assertTrue(cache.containsForTest("d"))
    }

    @Test
    fun totalBytesCapEvictsOldestEvenBelowBookCount() {
        // 每本 3,000,000 字符 = 6MB；上限 12MB → 只放得下两本。
        val cache = ChapterTextCache(maxEntries = 3, maxBytes = 12L * 1024 * 1024)
        assertTrue(cache.put("a", pages(3_000_000)))
        assertTrue(cache.put("b", pages(3_000_000)))
        assertEquals(12_000_000L, cache.bytesForTest())
        assertTrue(cache.put("c", pages(3_000_000)))
        assertNull("总字节超上限时最旧的 a 被淘汰", cache.get("a"))
        assertTrue(cache.containsForTest("b"))
        assertTrue(cache.containsForTest("c"))
        assertTrue("总量不得超过上限", cache.bytesForTest() <= 12L * 1024 * 1024)
    }

    @Test
    fun singleBookOverTheCapIsNotCachedAtAll() {
        val cache = ChapterTextCache(maxEntries = 3, maxBytes = 1L * 1024 * 1024)
        assertTrue(cache.put("small", pages(1000)))
        // 2,000,000 字符 = 4MB > 1MB 上限：不缓存，但也不能把已有的 small 挤掉。
        assertFalse(cache.put("huge", pages(2_000_000)))
        assertTrue(cache.containsForTest("small"))
        assertFalse(cache.containsForTest("huge"))
        assertEquals(2000L, cache.bytesForTest())
    }

    @Test
    fun rewritingSameBookReplacesItAndKeepsItMostRecent() {
        val cache = ChapterTextCache(maxEntries = 2, maxBytes = 64L * 1024 * 1024)
        assertTrue(cache.put("a", pages(1000)))
        assertTrue(cache.put("b", pages(1000)))
        // 重写 a（例如重新解析）：替换内容并成为最新。
        assertTrue(cache.put("a", pages(2000)))
        assertEquals(2000, cache.get("a")!!.first().length)
        assertTrue(cache.put("c", pages(1000)))
        assertNull("b 是最久未用", cache.get("b"))
        assertTrue(cache.containsForTest("a"))
        assertTrue(cache.containsForTest("c"))
    }

    @Test
    fun removeDropsTheEntry() {
        val cache = ChapterTextCache(maxEntries = 3, maxBytes = 64L * 1024 * 1024)
        cache.put("a", pages(100))
        cache.remove("a")
        assertFalse(cache.containsForTest("a"))
        assertEquals(0, cache.sizeForTest())
        assertEquals(0L, cache.bytesForTest())
    }

    @Test
    fun byteCostCountsUtf16Characters() {
        assertEquals(6L, ChapterTextCache.byteCost(listOf("abc")))
        assertEquals(10L, ChapterTextCache.byteCost(listOf("abc", "de")))
    }
}
