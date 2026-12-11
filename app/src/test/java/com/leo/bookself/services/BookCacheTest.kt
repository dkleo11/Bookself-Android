package com.leo.bookself.services

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * 缓存布局 / 命中 / 淘汰契约。用真实临时目录跑，不依赖 Android Context。
 */
class BookCacheTest {

    private val roots = ArrayList<File>()

    private fun newRoot(): File {
        val dir = File.createTempFile("bookself-cache-", "")
        check(dir.delete())
        check(dir.mkdirs())
        roots.add(dir)
        return dir
    }

    private fun cache(root: File, limit: Long = 300L * 1024 * 1024, identity: () -> String = { "" }) =
        BookCache.forTesting(root, limit, identity)

    @After
    fun cleanup() {
        roots.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun filesUnder(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile }.toList()

    /**
     * 扩展名清洗必须和 iOS 一致：去空白、去前导点、小写；空扩展名不留尾点。
     * 之前 `store(ext = ".epub")` 落成 `hash..epub`，`cachedFile(ext = "epub")` 永远命中不了。
     */
    @Test
    fun extensionIsNormalizedLikeIos() {
        val root = newRoot()
        val cache = cache(root)
        val stored = cache.store(byteArrayOf(1, 2, 3), "remote/书.epub", " EPUB ")

        assertEquals(".. 文件名不该有双点：${stored.name}", 1, stored.name.count { it == '.' })
        assertTrue(stored.name.endsWith(".epub"))
        assertTrue(stored.parentFile!!.name == "Books")

        assertNotNull("同名不同写法应当命中", cache.cachedFile("remote/书.epub", ".epub"))
        assertNotNull(cache.cachedFile("remote/书.epub", "EPUB"))
        assertNotNull(cache.cachedFile("remote/书.epub", "epub "))
    }

    /**
     * 0 字节文件（旧版本写一半崩溃留下的）不能算命中：阅读器拿到空文件只会报解析失败。
     */
    @Test
    fun zeroByteEntryIsTreatedAsMissAndRemoved() {
        val root = newRoot()
        val cache = cache(root)
        val books = File(root, "Books").apply { mkdirs() }
        val file = cache.fileFor("remote/empty.epub", "epub")
        file.writeBytes(ByteArray(0))

        assertNull(cache.cachedFile("remote/empty.epub", "epub"))
        assertFalse("坏缓存文件应当被清掉", file.exists())
        assertEquals(0, filesUnder(books).size)
    }

    /**
     * 单个文件比上限还大时，刚写进去的那个必须留着，否则返回的 File 当场失效。
     */
    @Test
    fun storeKeepsJustWrittenFileEvenWhenOverLimit() {
        val root = newRoot()
        val cache = cache(root, limit = 1024)
        val stored = cache.store(ByteArray(4096) { 7 }, "remote/big.epub", "epub")

        assertTrue(stored.isFile)
        assertEquals(4096, stored.length())
    }

    /**
     * 写一半留下的 `.tmp` 不能被算进缓存占用，也不能永远滞留。
     */
    @Test
    fun tempFilesAreNotCountedAndGetPurged() {
        val root = newRoot()
        val cache = cache(root, limit = 0)
        val books = File(root, "Books").apply { mkdirs() }
        val stale = File(books, "abcd.tmp").apply { writeBytes(ByteArray(100)) }
        stale.setLastModified(System.currentTimeMillis() - 3600_000)

        assertEquals(0, cache.usage().fileCount)
        cache.evict()
        assertFalse("陈旧临时文件应当被清理", stale.exists())
    }

    /**
     * 缓存 key 必须带服务端身份：两台服务器同一个相对路径不能共用一份缓存文件
     * （否则换服务器后会命中另一台服务器的同名书）。
     */
    @Test
    fun cacheKeysAreScopedPerServer() {
        val root = newRoot()
        val cacheA = cache(root, identity = { "smb://nas-a:445/books/" })
        val cacheB = cache(root, identity = { "smb://nas-b:445/books/" })

        val a = cacheA.store(byteArrayOf(1), "novel.epub", "epub")
        val b = cacheB.store(byteArrayOf(2, 2), "novel.epub", "epub")

        assertFalse("两台服务器落到同一个缓存文件", a.absolutePath == b.absolutePath)
        assertEquals(1, cacheA.cachedFile("novel.epub", "epub")!!.length())
        assertEquals(2, cacheB.cachedFile("novel.epub", "epub")!!.length())
        // A 的文件必须仍然能被 A 命中，即使 B 也写过同名书。
        assertEquals(1, cacheA.cachedFile("novel.epub", "epub")!!.length())
    }

    /** 改小上限要立刻按新上限淘汰（且只淘汰 60 秒前动过的文件）。 */
    @Test
    fun loweringLimitEvictsOldFilesImmediately() {
        val root = newRoot()
        val cache = cache(root, limit = 10_000)
        cache.store(ByteArray(5000) { 1 }, "a.epub", "epub")
        cache.store(ByteArray(5000) { 2 }, "b.epub", "epub")
        val books = File(root, "Books")
        filesUnder(books).forEach { it.setLastModified(System.currentTimeMillis() - 600_000) }

        assertEquals(2, cache.usage().fileCount)
        cache.setLimit(6000)
        assertEquals("应当淘汰到只剩一本", 1, cache.usage().fileCount)
        assertTrue(cache.usage().totalBytes <= 6000)

        // 再降到放不下一本时，两本都要清掉（总量必须真的回到上限以内）。
        cache.setLimit(4000)
        assertEquals(0, cache.usage().fileCount)
    }

    /** 刚写入 / 刚打开过的文件在 60 秒内不得被淘汰，否则读者手里拿的 URL 会失效。 */
    @Test
    fun recentlyTouchedFileSurvivesEviction() {
        val root = newRoot()
        val cache = cache(root, limit = 0)
        val stored = cache.store(ByteArray(100), "fresh.epub", "epub")

        cache.evict()
        assertTrue("刚写入的文件被删掉了", stored.isFile)

        stored.setLastModified(System.currentTimeMillis() - 600_000)
        cache.evict()
        assertFalse(stored.isFile)
    }

    /** 同一 key 重复写入 = 覆盖，读到的必须是最新内容，且不产生第二个文件。 */
    @Test
    fun storeOverwritesSameKeyInPlace() {
        val root = newRoot()
        val cache = cache(root, limit = 300L * 1024 * 1024)
        cache.store("v1".toByteArray(), "a.epub", "epub")
        val second = cache.store("version-2".toByteArray(), "a.epub", "epub")

        assertEquals("version-2", second.readText())
        assertEquals(1, cache.usage().fileCount)
    }

    /** 服务端身份由持久化设置推导，且只取 host/port/share/folder —— 改密码不该让缓存整库失效。 */
    @Test
    fun serverIdentityIgnoresCredentials() {
        val base = """{"host":"nas.local","port":445,"share":"books","folderPath":"/novels","username":"leo","cacheLimitBytes":1}"""
        val otherUser = """{"host":"nas.local","port":445,"share":"books","folderPath":"/novels","username":"someone","cacheLimitBytes":1}"""
        val otherShare = """{"host":"nas.local","port":445,"share":"comics","folderPath":"/novels","cacheLimitBytes":1}"""

        assertEquals("smb://nas.local:445/books/novels", serverCacheIdentity("nas.local", 445, "books", "/novels"))
        assertEquals(serverCacheIdentity("nas.local", 445, "books", "novels"), serverCacheIdentity("nas.local", 445, "books", "/novels"))
        assertEquals(serverCacheIdentityFromRaw(base), serverCacheIdentityFromRaw(otherUser))
        assertTrue(serverCacheIdentityFromRaw(base) != serverCacheIdentityFromRaw(otherShare))
        assertEquals("", serverCacheIdentityFromRaw(null))
        assertEquals("", serverCacheIdentityFromRaw("""{"host":"","share":"books"}"""))
    }

    /**
     * 导入上传成功后从本机文件流式写缓存：内容、命中与 LRU 口径必须与 [BookCache.store] 一致。
     */
    @Test
    fun storeFileStreamsContentIntoSameCacheLayout() {
        val root = newRoot()
        val cache = cache(root, identity = { "smb://nas:445/books/Books" })
        val source = File(root, "source.epub")
        source.writeText("epub-bytes")

        val stored = cache.storeFile(source, "/Books/a.epub", "EPUB")

        assertEquals("epub-bytes", stored.readText())
        assertTrue(stored.parentFile!!.name == "Books")
        assertNotNull(cache.cachedFile("/Books/a.epub", "epub"))
        assertEquals(1, cache.usage().fileCount)
        // 源文件由调用方决定是否删除，缓存层本身不动它。
        assertTrue(source.isFile)
    }

    @Test(expected = IOException::class)
    fun storeFileRejectsEmptySource() {
        val root = newRoot()
        val cache = cache(root)
        val empty = File(root, "empty.epub")
        empty.createNewFile()
        cache.storeFile(empty, "/Books/empty.epub", "epub")
    }
}
