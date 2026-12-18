package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `AND-P1-06` 回归：`storeFile()` / `storeFromFile()` 落盘后必须跑 `evict()`，
 * 否则「离线缓存上限」对流式下载与本机上传（都是大文件主路径）完全无效。
 *
 * 同时覆盖 `AND-P1-10` 契约里 `BookCache.generation: StateFlow<Int>` 的递增点。
 */
class BookCacheEvictTest {

    private fun tempRoot(): File = Files.createTempDirectory("bookcache-evict").toFile().also { it.deleteOnExit() }

    /** 让文件「不新鲜」，否则 evict 的 60s 保护窗口不会删它。 */
    private fun age(file: File) = file.setLastModified(System.currentTimeMillis() - 3_600_000L)

    private fun sourceBytes(dir: File, name: String, size: Int): File =
        File(dir, name).apply { writeBytes(ByteArray(size) { 7 }) }

    @Test
    fun storeFileEvictsDownToLimit() {
        val root = tempRoot()
        val cache = BookCache.forTesting(root, limitBytes = 100)
        val srcDir = tempRoot()

        val first = cache.storeFile(sourceBytes(srcDir, "a.epub", 80), "book-a", "epub")
        age(first)
        assertEquals("第一本不该被删", 80L, cache.usage().totalBytes)

        val second = cache.storeFile(sourceBytes(srcDir, "b.epub", 80), "book-b", "epub")
        age(second)

        assertFalse("storeFile 未回收：超限后最旧那本必须被删除（AND-P1-06）", first.exists())
        assertTrue("刚写入的那本必须保留", second.exists())
        assertEquals("总占用应回到上限以内", 80L, cache.usage().totalBytes)
    }

    @Test
    fun storeFromFileEvictsDownToLimit() {
        val root = tempRoot()
        val cache = BookCache.forTesting(root, limitBytes = 100)
        val srcDir = tempRoot()

        val first = cache.storeFromFile(sourceBytes(srcDir, "a.epub", 80), "book-a", "epub")
        age(first)

        val temp = cache.newTempFile("book-b")
        temp.writeBytes(ByteArray(80) { 9 })
        val second = cache.storeFromFile(temp, "book-b", "epub")
        age(second)

        assertFalse("storeFromFile（流式下载主路径）未回收超限旧文件", first.exists())
        assertTrue(second.exists())
        assertEquals(80L, cache.usage().totalBytes)
    }

    /** `AND-P1-10` 契约：写入成功与真实删除都要 +1；没删东西不该 +1。 */
    @Test
    fun generationAdvancesOnWritesAndRealDeletions() {
        val root = tempRoot()
        val cache = BookCache.forTesting(root, limitBytes = 100)
        assertEquals("初始代数为 0", 0, cache.generation.value)

        val srcDir = tempRoot()
        val a = cache.storeFile(sourceBytes(srcDir, "a.epub", 80), "book-a", "epub")
        assertEquals("storeFile 成功 +1", 1, cache.generation.value)

        val written = cache.store(ByteArray(10) { 1 }, "cover-x", "png")
        assertEquals("store 成功 +1（即使随后 evict 删了东西也只算写入这次）", 2, cache.generation.value)
        assertNotNull(written)

        cache.evict() // 未超限、什么都没删
        assertEquals("没删文件不该 +1", 2, cache.generation.value)

        age(a)
        age(written)
        cache.setLimit(0) // 触发 evict，真实删除
        assertEquals("evict 实际删除后 +1", 3, cache.generation.value)

        val tmp = cache.newTempFile("book-b")
        tmp.writeBytes(ByteArray(20) { 3 })
        cache.storeFromFile(tmp, "book-b", "epub")
        assertEquals("storeFromFile 成功 +1", 4, cache.generation.value)

        cache.clear()
        assertEquals("clear 真实删除后 +1", 5, cache.generation.value)
        assertTrue("clear 后目录应重建", root.isDirectory)
        assertEquals(0L, cache.usage().totalBytes)
    }
}