package com.leo.bookself.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AND-P2-07（LibraryScreen 每次重组重建 Collator 重排整库）与 AND-P1-10 UI 侧
 * （DetailScreen / LibraryScreen 的 needsDownload 以磁盘命中为准、跟随下载状态重算）的回归。
 *
 * 两处都在 Compose 组合体内，JVM 单测起不了 Activity；沿用 SyncGaps2FixTest 的源码文本断言。
 */
class LibrarySortMemoTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    /** 取 [start] 之后到 [end] 之前的片段，用于只看 needsDownload 计算块。 */
    private fun slice(src: String, start: String, end: String): String {
        val from = src.indexOf(start)
        assertTrue("源码里找不到片段起点：$start", from >= 0)
        val to = src.indexOf(end, from)
        assertTrue("源码里找不到片段终点：$end", to > from)
        return src.substring(from, to)
    }

    private val libraryScreen: String by lazy { source("ui/screens/LibraryScreen.kt") }
    private val detailScreen: String by lazy { source("ui/screens/DetailScreen.kt") }

    // ---- AND-P2-07 ----

    @Test
    fun libraryScreenMemoisesSortedVisibleBooks() {
        assertTrue(
            "visibleBooks 必须用 remember(...) 缓存排序结果，不能每次重组都重排整库",
            libraryScreen.contains("val visibleBooks = remember("),
        )
        val memo = slice(libraryScreen, "val visibleBooks = remember(", "val failure =")
        for (key in listOf("sourceBooks", "filter", "uiState.sortOrder", "selectedCollectionId", "collections")) {
            assertTrue("visibleBooks 的 remember key 必须包含 $key（否则顺序/筛选会陈旧）", memo.contains(key))
        }
        assertTrue(
            "排序必须显式传入 uiState.sortOrder（只依赖 library 内部状态时改排序不会触发重算）",
            memo.contains("uiState.sortOrder,"),
        )
        assertTrue("排序仍走 library.sorted(...)", memo.contains("library.sorted("))
    }

    // ---- AND-P1-10（UI 侧） ----

    @Test
    fun detailScreenNeedsDownloadNeverShortCircuitsOnStaleDone() {
        val block = slice(detailScreen, "val needsDownload by produceState(", "// 自动下载完成后")
        assertFalse(
            "needsDownload 不得再被 downloadState == DONE 短路（缓存被清后按钮要回来）",
            block.contains("DownloadState.DONE"),
        )
        assertTrue(
            "needsDownload 必须落在磁盘命中判断上：cachedFile(current, touch = false) == null",
            block.contains("library.parser.cachedFile(current, touch = false) == null"),
        )
        assertTrue(
            "需订阅 cacheGeneration：清缓存/淘汰后 needsDownload 必须重算（主代理已接线）",
            detailScreen.contains("val cacheGeneration by library.cache.generation.collectAsState()"),
        )
        assertTrue(
            "produceState 的 key 必须带上 cacheGeneration",
            block.contains("cacheGeneration,"),
        )
    }

    @Test
    fun libraryScreenCellRechecksDiskWhenDownloadStateChanges() {
        val start = libraryScreen.indexOf("var needsDownload by remember(book.id)")
        assertTrue("LibraryScreen 单元格应有 needsDownload 状态", start >= 0)
        val cell = libraryScreen.substring(start, (start + 1200).coerceAtMost(libraryScreen.length))
        assertTrue(
            "角标判断必须用磁盘命中：cachedFile(book, touch = false) == null",
            cell.contains("library.parser.cachedFile(book, touch = false) == null"),
        )
        assertTrue(
            "LaunchedEffect 的 key 必须带上仓库下载状态，WS-C 清陈旧 DONE 后角标才会重算",
            cell.contains("bookDownloadState,"),
        )
        assertTrue(
            "LaunchedEffect 的 key 必须带上 cacheGeneration（主代理已接线）",
            cell.contains("cacheGeneration,"),
        )
        assertTrue(
            "单元格需订阅 library.downloadStates",
            libraryScreen.contains("val downloadStates by library.downloadStates.collectAsState()"),
        )
        assertTrue(
            "单元格需订阅 cache.generation",
            libraryScreen.contains("val cacheGeneration by library.cache.generation.collectAsState()"),
        )
    }
}
