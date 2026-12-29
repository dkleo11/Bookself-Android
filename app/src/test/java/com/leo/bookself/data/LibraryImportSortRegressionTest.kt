package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.services.BookCache
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * P0（批量导入 6 本以上后切换排序闪退）与 P1（并发状态写竞态、重复 Lazy key、
 * 临时文件命名冲突、BookCache generation 原子自增、R8 枚举 keep 规则）的回归测试。
 */
class LibraryImportSortRegressionTest {

    private fun localBook(
        id: String,
        title: String,
        author: String = "",
        lastOpened: Double? = null,
        dateAdded: Double = 100.0,
        progress: Double = 0.0,
        coverName: String? = null,
        isFinished: Boolean = false,
    ) = Book(
        id = id,
        title = title,
        author = author,
        format = BookFormat.epub,
        fileName = "$id.epub",
        lastOpened = lastOpened,
        dateAdded = dateAdded,
        progress = progress,
        coverName = coverName,
        isFinished = isFinished,
        origin = BookOrigin.local,
    )

    private fun projectFile(relative: String): File {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("找不到文件 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!
    }

    // ---- P0：批量导入 6+ 本书后切换全部排序方式 ----

    @Test
    fun batchImportSixPlusBooksWithDuplicatesAndEdgeFieldsSortsCleanlyAcrossAllOrders() {
        val existing = listOf(
            localBook(id = "book-1", title = "三体", author = "刘慈欣", lastOpened = 500.0, dateAdded = 10.0, progress = 0.4),
        )
        // 模拟一次导入 8 条（含重复 id、空作者、缺 lastOpened、NaN/Infinity、特殊 Unicode 书名）
        val imported = listOf(
            localBook(id = "book-1", title = "三体", author = "刘慈欣", lastOpened = null, dateAdded = 11.0, progress = 0.0),
            localBook(id = "book-2", title = "活着", author = "", lastOpened = null, dateAdded = 20.0),
            localBook(id = "book-3", title = "百年孤独", author = "加西亚·马尔克斯", lastOpened = Double.NaN, dateAdded = 30.0),
            localBook(id = "book-4", title = "Sapiens", author = "Yuval Noah Harari", lastOpened = Double.POSITIVE_INFINITY, dateAdded = Double.NaN),
            localBook(id = "book-5", title = "\uD83D\uDCD6 深入理解计算机系统", author = "Randal E. Bryant", lastOpened = 800.0, dateAdded = 50.0),
            localBook(id = "book-6", title = "白夜行", author = "东野圭吾", lastOpened = 300.0, dateAdded = 60.0),
            localBook(id = "book-7", title = "", author = "", lastOpened = null, dateAdded = Double.NEGATIVE_INFINITY),
            localBook(id = "book-6", title = "白夜行（重复选择）", author = "东野圭吾", lastOpened = null, dateAdded = 61.0),
        )

        val merged = mergeImportedBooks(existing, imported)

        // 7 个唯一 id，绝不出现重复 key；已有进度被保留
        assertEquals(7, merged.size)
        assertEquals(7, merged.map { it.id }.toSet().size)
        assertEquals(0.4, merged.first { it.id == "book-1" }.progress, 1e-9)

        // 依次切换全部 4 种排序，必须不抛异常、数量不变、id 唯一、结果稳定
        for (order in BookSortOrder.entries) {
            val firstPass = sortBooks(merged, order)
            val secondPass = sortBooks(merged.reversed(), order)
            assertEquals("排序 $order 不得丢书或增书", 7, firstPass.size)
            assertEquals("排序 $order 不得产生重复 id", 7, firstPass.map { it.id }.toSet().size)
            assertEquals("排序 $order 对不同输入顺序必须输出一致（严格弱序）", firstPass.map { it.id }, secondPass.map { it.id })
        }

        // RECENT：有限 lastOpened 按降序排在最前，NaN/Infinity/null 安全垫底
        val byRecent = sortBooks(merged, BookSortOrder.RECENT)
        assertEquals(listOf("book-5", "book-1", "book-6"), byRecent.take(3).map { it.id })

        // ADDED：有限 dateAdded 按降序排在最前，NaN/Infinity 安全垫底
        val byAdded = sortBooks(merged, BookSortOrder.ADDED)
        assertEquals(listOf("book-6", "book-5", "book-3", "book-2", "book-1"), byAdded.take(5).map { it.id })
    }

    @Test
    fun concurrentImportAndSortUpdatesNeverDropBooksOrDuplicateIds() {
        val state = MutableStateFlow(LibraryUiState())
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)

        // 2 个并发导入线程，各导入 6 本（含 2 本交叉重复 id）
        for (worker in 0 until 2) {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val batch = (1..6).map { i ->
                        val id = if (i <= 2) "shared-$i" else "w$worker-book-$i"
                        localBook(
                            id = id,
                            title = "书名-$worker-$i",
                            author = if (i % 2 == 0) "" else "作者$i",
                            lastOpened = if (i % 3 == 0) null else (worker * 100 + i).toDouble(),
                            dateAdded = (worker * 10 + i).toDouble(),
                        )
                    }
                    repeat(20) {
                        state.update { current ->
                            val merged = mergeImportedBooks(current.books, batch)
                            current.copy(books = sortBooks(merged, current.sortOrder))
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }

        // 2 个并发切换排序线程
        for (worker in 0 until 2) {
            pool.execute {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val orders = BookSortOrder.entries
                    repeat(40) { step ->
                        val nextOrder = orders[(step + worker) % orders.size]
                        state.update { current ->
                            current.copy(
                                sortOrder = nextOrder,
                                books = sortBooks(dedupeBooksById(current.books), nextOrder),
                            )
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }

        start.countDown()
        assertTrue("并发测试应在超时前完成", done.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("并发导入与排序不得抛出异常", null, failure.get())

        val snapshot = state.value
        // 2 本共享 + 4 本 worker0 + 4 本 worker1 = 10 本唯一书籍
        assertEquals(10, snapshot.books.size)
        assertEquals(10, snapshot.books.map { it.id }.toSet().size)
        assertEquals(
            "最终列表顺序必须与当前 sortOrder 一致",
            sortBooks(snapshot.books, snapshot.sortOrder).map { it.id },
            snapshot.books.map { it.id },
        )
    }

    // ---- P1：全局按 id 去重保留更丰富记录 ----

    @Test
    fun dedupeBooksByIdMergesCollisionsKeepingRicherProgressAndCover() {
        val sparse = localBook(id = "dup-1", title = "书A", lastOpened = 100.0, progress = 0.0, coverName = null)
        val rich = localBook(
            id = "dup-1",
            title = "书A",
            lastOpened = 200.0,
            progress = 0.75,
            coverName = "cover.jpg",
            isFinished = true,
        )
        val other = localBook(id = "uniq-2", title = "书B", lastOpened = 50.0)

        val result = dedupeBooksById(listOf(sparse, other, rich))

        assertEquals(2, result.size)
        val merged = result.first { it.id == "dup-1" }
        assertEquals(0.75, merged.progress, 1e-9)
        assertEquals("cover.jpg", merged.coverName)
        assertTrue(merged.isFinished)
    }

    // ---- P1：BookCache.generation 并发原子自增 ----

    @Test
    fun bookCacheGenerationIncrementsAtomicallyUnderConcurrentStores() {
        val root = Files.createTempDirectory("bookcache-gen-test").toFile()
        try {
            val cache = BookCache.forTesting(root = root, limitBytes = 10L * 1024 * 1024)
            val threads = 4
            val perThread = 25
            val pool = Executors.newFixedThreadPool(threads)
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val failure = AtomicReference<Throwable?>(null)

            for (t in 0 until threads) {
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        for (i in 0 until perThread) {
                            cache.store("payload-$t-$i".toByteArray(), "/dir/book-$t-$i.epub", "epub")
                        }
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                    } finally {
                        done.countDown()
                    }
                }
            }

            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            pool.shutdownNow()
            assertEquals(null, failure.get())
            assertEquals(
                "每次 store 都必须原子推进 generation，不得丢失自增",
                threads * perThread,
                cache.generation.value,
            )
        } finally {
            root.deleteRecursively()
        }
    }

    // ---- P0/P1：关键防御不变量源码回归 ----

    @Test
    fun repositoryUsesAtomicStateUpdatesAndScreensDeduplicateLazyKeys() {
        val repo = projectFile("src/main/java/com/leo/bookself/data/LibraryRepository.kt").readText()
        assertFalse(
            "LibraryRepository 不得再使用非原子 `_state.value = _state.value.copy(...)`",
            repo.contains("_state.value = _state.value.copy("),
        )

        val libraryScreen = projectFile("src/main/java/com/leo/bookself/ui/screens/LibraryScreen.kt").readText()
        assertTrue("LibraryScreen 渲染前必须按 id 去重", libraryScreen.contains(".distinctBy { it.id }"))

        val homeScreen = projectFile("src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt").readText()
        assertTrue("HomeScreen 渲染前必须按 id 去重", homeScreen.contains(".distinctBy { it.id }"))

        val searchScreen = projectFile("src/main/java/com/leo/bookself/ui/screens/SearchScreen.kt").readText()
        assertTrue("SearchScreen 渲染前必须按 id 去重", searchScreen.contains(".distinctBy { it.id }"))

        val importService = projectFile("src/main/java/com/leo/bookself/services/ImportService.kt").readText()
        assertTrue(
            "ImportService 必须使用 File.createTempFile 创建临时文件",
            importService.contains("File.createTempFile(\"import-\", \".tmp\", booksDir)"),
        )

        val proguard = projectFile("proguard-rules.pro").readText()
        assertTrue(
            "proguard-rules.pro 必须保留应用内枚举的 getEntries()",
            proguard.contains("kotlin.enums.EnumEntries getEntries();"),
        )
    }
}
