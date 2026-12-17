package com.leo.bookself.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 同步健壮性修复契约（审查 P2-2 / P2-1 / P2-3 / P2-5）：
 *
 *  - P2-2：fullSync 的 syncRunMutex.unlock 放在最外层 finally，状态/prefs 异常不泄漏锁；
 *  - P2-1：runPassiveSync 与 fullSync 共用同一把 syncRunMutex；
 *  - P2-3：startRefreshRemoteLibrary 重抛 CancellationException 且去重不重入；
 *  - P2-5：HomeScreen / App 的页面级刷新改走仓库 scope（startRefreshRemoteLibrary）。
 */
class SyncGaps2FixTest {

    private fun source(relative: String): String {
        val roots = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = roots.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    private fun slice(text: String, startMarker: String, endMarker: String): String {
        val start = text.indexOf(startMarker)
        assertTrue("找不到起点 $startMarker", start >= 0)
        val end = text.indexOf(endMarker, start)
        assertTrue("找不到终点 $endMarker", end > start)
        return text.substring(start, end)
    }

    @Test
    fun fullSyncReleasesMutexInOutermostFinally() {
        val repo = source("data/LibraryRepository.kt")
        val fullSync = slice(
            repo,
            "suspend fun fullSync(): FullSyncReport",
            "private suspend fun runFullSyncLocked",
        )
        assertTrue(
            "unlock 必须包在最外层 finally 里（runFullSyncLocked 之后）",
            Regex("""try\s*\{\s*runFullSyncLocked\(report\)\s*\}\s*finally\s*\{\s*syncRunMutex\.unlock\(\)\s*\}""")
                .containsMatchIn(fullSync),
        )
        assertFalse(
            "unlock 不得再放在 prefs.apply() 之后的内层 finally 末尾",
            Regex("""editor\.apply\(\)\s*\n\s*syncRunMutex\.unlock\(\)""").containsMatchIn(repo),
        )
        val locked = slice(
            repo,
            "private suspend fun runFullSyncLocked",
            "private suspend fun performFullSync",
        )
        assertTrue(
            "running = true 必须纳入 try，异常时也会复位并解锁",
            Regex("""try\s*\{\s*_syncStatus\.update \{ it\.copy\(running = true\) \}\s*performFullSync\(report\)""")
                .containsMatchIn(locked),
        )
    }

    @Test
    fun runPassiveSyncSharesSyncRunMutexWithFullSync() {
        val repo = source("data/LibraryRepository.kt")
        val passive = slice(
            repo,
            "private suspend fun runPassiveSync()",
            "fun requestReadingPlanSync",
        )
        assertTrue(
            "runPassiveSync 必须以 tryLock 获取同一把 syncRunMutex，拿不到则让出",
            Regex("""if \(!syncRunMutex\.tryLock\(\)\) \{\s*passiveRunning\.set\(false\)\s*return\s*\}""")
                .containsMatchIn(passive),
        )
        assertTrue(
            "runPassiveSync 必须在 finally 中释放 syncRunMutex",
            Regex("""finally \{[\s\S]{0,200}?syncRunMutex\.unlock\(\)""").containsMatchIn(passive),
        )
        assertTrue(
            "fullSync 仍以 tryLock 与被动同步互斥",
            repo.contains("if (!syncRunMutex.tryLock())"),
        )
    }

    @Test
    fun startRefreshRemoteLibraryRethrowsCancellationAndDeduplicates() {
        val repo = source("data/LibraryRepository.kt")
        val startRefresh = slice(
            repo,
            "fun startRefreshRemoteLibrary(",
            "suspend fun refreshRemoteLibrary()",
        )
        assertFalse(
            "startRefreshRemoteLibrary 不得再用 runCatching 吞掉 CancellationException",
            startRefresh.contains("runCatching"),
        )
        assertTrue(
            "ensureContainer 失败时只吞 Exception，CancellationException 必须重抛",
            Regex("""catch \(e: CancellationException\)\s*\{\s*throw e\s*\}\s*catch \(_\s*:\s*Exception\)""")
                .containsMatchIn(startRefresh),
        )
        assertTrue(
            "必须有 in-flight 去重：已在刷新时不重入",
            startRefresh.contains("if (!remoteRefreshInFlight.compareAndSet(false, true)) return"),
        )
        assertTrue(
            "刷新结束（含异常/取消）必须在 finally 复位去重标记",
            Regex("""finally\s*\{\s*remoteRefreshInFlight\.set\(false\)\s*\}""")
                .containsMatchIn(startRefresh),
        )
    }

    @Test
    fun pageLevelRefreshRunsOnRepositoryScope() {
        for (path in listOf("ui/screens/HomeScreen.kt", "App.kt")) {
            val text = source(path)
            assertFalse(
                "$path 不得再在页面 scope / LaunchedEffect 直接调用 suspend refreshRemoteLibrary()",
                Regex("""\.refreshRemoteLibrary\(\)""").containsMatchIn(text),
            )
            assertTrue(
                "$path 必须改走仓库 scope 的 startRefreshRemoteLibrary()",
                text.contains("startRefreshRemoteLibrary()"),
            )
        }
    }
}
