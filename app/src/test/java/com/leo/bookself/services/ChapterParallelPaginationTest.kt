package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 按章并行分页（E-Ink 提速）的纯逻辑回归。
 *
 * `paginateFresh` 里真正的测量要 StaticLayout（JVM 跑不了），所以把并行脚手架抽成
 * [mapChapters]、把窗口估算抽成 [initialPaginationWindow]、把线程数抽成
 * [paginationThreadCount] 三个纯函数，这里用假任务验证：
 *  - 并行结果与串行**顺序逐项一致**（页号/链接/anchor 都按下标回填，不能错位）；
 *  - 取消信号穿透到工作线程（抛 [CancellationException]，不是「降级」）；
 *  - 任务异常原样上抛（分页失败的降级只在任务内部决定）；
 *  - 线程数受控（≤3，留一半核给 UI；单章/单核串行）。
 */
class ChapterParallelPaginationTest {

    @Test
    fun parallelResultsStayInChapterOrder() {
        val count = 48
        // 每个任务睡不同的时长：如果实现按「谁先完成谁先返回」，顺序必然被打乱。
        val results = mapChapters(count, parallelism = 4, isCancelled = { false }) { index ->
            Thread.sleep((count - index) % 7L)
            "ch-$index"
        }

        assertEquals((0 until count).map { "ch-$it" }, results)
    }

    @Test
    fun singleThreadPathMatchesParallelOrder() {
        val count = 12
        val parallel = mapChapters(count, parallelism = 4, isCancelled = { false }) { it * 2 }
        val sequential = mapChapters(count, parallelism = 1, isCancelled = { false }) { it * 2 }
        assertEquals(sequential, parallel)
        assertEquals((0 until count).map { it * 2 }, sequential)
    }

    @Test
    fun emptyChapterListProducesNoWork() {
        assertEquals(emptyList<String>(), mapChapters(0, parallelism = 4, isCancelled = { false }) { "x" })
    }

    @Test
    fun cancellationStopsRemainingChapters() {
        val executed = AtomicInteger(0)
        val count = 64
        val thrown = runCatching {
            mapChapters(count, parallelism = 3, isCancelled = { executed.get() >= 1 }) { index ->
                executed.incrementAndGet()
                "ch-$index"
            }
        }.exceptionOrNull()

        assertTrue("取消必须以 CancellationException 传出（paginate 才能转成 cancelled）", thrown is CancellationException)
        // 取消前可能已经领出去几个任务（并发线程各自在途），但绝不该把整本书排完。
        assertTrue("取消后不应继续排完整本（实际执行 ${executed.get()}/$count）", executed.get() < count)
    }

    @Test
    fun taskFailurePropagatesToCaller() {
        val thrown = runCatching {
            mapChapters(16, parallelism = 4, isCancelled = { false }) { index ->
                if (index == 9) throw IllegalStateException("boom-$index")
                index
            }
        }.exceptionOrNull()

        assertTrue("任务异常必须原样上抛", thrown is IllegalStateException)
        assertEquals("boom-9", thrown?.message)
    }

    @Test
    fun threadCountLeavesHalfTheCoresForUiAndCapsAtThree() {
        // 目标机（墨水屏 4 核 / 2GB）→ 2 个测量线程：分页时 UI 提示与 ART 的 JIT/GC 还要核。
        assertEquals(2, paginationThreadCount(availableProcessors = 4, chapters = 637))
        // 8 核 / 6 核机器也不超过 3 个线程。
        assertEquals(3, paginationThreadCount(availableProcessors = 8, chapters = 637))
        assertEquals(3, paginationThreadCount(availableProcessors = 6, chapters = 637))
        // 双核 / 单核 → 串行（没有多余核可借）。
        assertEquals(1, paginationThreadCount(availableProcessors = 2, chapters = 637))
        assertEquals(1, paginationThreadCount(availableProcessors = 1, chapters = 637))
        // 单章书没有可并行的章节。
        assertEquals(1, paginationThreadCount(availableProcessors = 4, chapters = 1))
        // 两章也不排无意义的多余线程。
        assertEquals(2, paginationThreadCount(availableProcessors = 4, chapters = 2))
        // 脏输入兜底：核数 0/负数按 1 核算。
        assertEquals(1, paginationThreadCount(availableProcessors = 0, chapters = 5))
    }

    @Test
    fun initialWindowMatchesEInkPageCapacityInsteadOfFixed1200() {
        // 实测参数：1080×2400、E-Ink 字号 22sp@2.625density=57.75px、行高 68px、版心 784×1876。
        // 一页约 13 字/行 × 25 行 ≈ 325 字 → 窗口应落在几百字，而不是旧的 1200（还要翻倍）。
        val window = initialPaginationWindow(
            widthPx = 784,
            heightPx = 1876,
            textSizePx = 57.75f,
            lineHeightPx = 68f,
        )
        assertTrue("窗口应接近一页容量（实际 $window）", window in 320..560)
        assertTrue("旧实现每页要排 1200+2400 字，新窗口必须远小于它", window * 2 < 1200)

        // 版心变大 → 窗口单调不减（更大的一页要更大的窗口，否则每次都要翻倍重排）。
        val bigger = initialPaginationWindow(1200, 2200, 57.75f, 68f)
        assertTrue(bigger >= window)
        // 字号变大（一页装得下更少字）→ 窗口应变小或持平。
        val hugeFont = initialPaginationWindow(784, 1876, 120f, 140f)
        assertTrue(hugeFont <= window)
    }

    @Test
    fun initialWindowIsClampedForExtremeViewports() {
        // 极小版心 / 极小字号：不能让窗口塌到 1 字符，也不能无限大。
        assertTrue(initialPaginationWindow(10, 10, 1f, 1f) >= MIN_PAGE_WINDOW)
        assertTrue(initialPaginationWindow(100_000, 100_000, 1f, 1f) <= MAX_PAGE_WINDOW)
        // 非法数值（0 / NaN）也不抛、不返回 0（否则 pageRanges 会原地打转）。
        for (window in listOf(
            initialPaginationWindow(0, 0, 0f, 0f),
            initialPaginationWindow(800, 1600, Float.NaN, Float.NaN),
            initialPaginationWindow(800, 1600, 20f, Float.POSITIVE_INFINITY),
        )) {
            assertTrue("脏输入窗口必须落在 [MIN, MAX]（实际 $window）", window in MIN_PAGE_WINDOW..MAX_PAGE_WINDOW)
        }
    }

    /**
     * P0 回归锁：一页容量 ≥ MAX_PAGE_WINDOW 字符时，翻倍路径必须能越过 4096。
     *
     * 假 layout：1 字符 = 1 行、每页最多 [capacityLines] 行。e5a814d 把翻倍封在 4096，
     * `window` 到 4096 后原地打转 → 这里会死循环；JUnit timeout + 测量次数上限双重兜底，
     * 回归时测试失败而不是把 CI 挂死。
     */
    @Test(timeout = 10_000)
    fun paginationTerminatesWhenPageCapacityReachesOrExceedsMaxWindow() {
        val textLength = 60_000
        val text = buildString(textLength) { repeat(textLength) { append('字') } }
        val capacities = listOf(MAX_PAGE_WINDOW, MAX_PAGE_WINDOW + 1, 5_000, 12_000)
        for (capacityLines in capacities) {
            val measureCalls = AtomicInteger(0)
            val ranges = paginateRanges(
                textLength = textLength,
                initialWindow = MAX_PAGE_WINDOW,
                measure = { start, end ->
                    measureCalls.incrementAndGet()
                    val lineCount = end - start
                    val lastFitting = minOf(lineCount - 1, capacityLines - 1)
                    MeasuredPageWindow(
                        lastFittingLine = lastFitting,
                        lineCount = lineCount,
                        fittingLineEnd = lastFitting + 1,
                        firstLineEnd = 1,
                    )
                },
            )
            val expectedPages = (textLength + capacityLines - 1) / capacityLines
            assertEquals("容量 $capacityLines 行时页数应合理", expectedPages, ranges.size)
            // 无字符丢失：范围首尾相接、覆盖全文，且逐页拼接 == 原文。
            assertEquals(0, ranges.first().first)
            assertEquals(textLength, ranges.last().second)
            for (index in 1 until ranges.size) {
                assertEquals(ranges[index - 1].second, ranges[index].first)
            }
            assertEquals(text, ranges.joinToString("") { text.substring(it.first, it.second) })
            // 有限次测量：每页最多翻倍 3 次（4096 → 8192 → 16384）。
            assertTrue(
                "容量 $capacityLines 时测量次数 ${measureCalls.get()} 失控",
                measureCalls.get() <= ranges.size * 4,
            )
        }
    }

    /**
     * 纯逻辑层的「新旧窗口页划分一致」：在「行高 / 断行不受 chunk 边界影响」的理想
     * layout 上，新自适应窗口与旧固定 1200 窗口必须切出完全相同的页范围。
     *
     * 真实 StaticLayout 的 HIGH_QUALITY 段级断行可能依赖 chunk 边界，JVM 测不到——
     * 这条只锁窗口循环本身；真实排版一致性靠设备侧 `pagination-diff` 日志（见报告）。
     */
    @Test(timeout = 10_000)
    fun newAdaptiveWindowMatchesLegacyWindowOnIdealizedLayout() {
        val textLength = 40_000
        val capacityLines = 5_000
        val measure: (Int, Int) -> MeasuredPageWindow = { start, end ->
            val lineCount = end - start
            val lastFitting = minOf(lineCount - 1, capacityLines - 1)
            MeasuredPageWindow(
                lastFittingLine = lastFitting,
                lineCount = lineCount,
                fittingLineEnd = lastFitting + 1,
                firstLineEnd = 1,
            )
        }
        val current = paginateRanges(textLength, initialWindow = 390, measure = measure)
        val legacy = paginateRanges(
            textLength,
            initialWindow = 390,
            legacyFixedWindow = true,
            measure = measure,
        )
        assertEquals(legacy, current)
        assertEquals((textLength + capacityLines - 1) / capacityLines, current.size)
    }

    @Test
    fun windowDoublingMakesStrictProgressBeyondMaxWindow() {
        // 4096 只是初始窗口上限，不是翻倍上限：一页更大时必须继续增长。
        assertEquals(8_192, nextPageWindow(MAX_PAGE_WINDOW, 100_000))
        assertEquals(4_097, nextPageWindow(MAX_PAGE_WINDOW, 4_097))
        assertEquals(0, nextPageWindow(MAX_PAGE_WINDOW, 0))

        var window = MIN_PAGE_WINDOW
        var steps = 0
        while (window < 100_000) {
            val next = nextPageWindow(window, 100_000)
            assertTrue("窗口必须严格增长：$window → $next", next > window)
            window = next
            steps += 1
        }
        assertEquals(100_000, window)
        assertTrue("从 $MIN_PAGE_WINDOW 到 10 万字应只需对数级步数（实际 $steps）", steps <= 10)
    }
}
