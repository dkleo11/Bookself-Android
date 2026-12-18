package com.leo.bookself.services

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * AND-P0-02（页位图缓存 AB-BA 死锁）与 AND-P0-03（close 与渲染互斥）的回归。
 *
 * 两条都是并发契约，必须真的开线程跑：
 *  - P0-02：容量 1（每次 put 都触发淘汰回调 → retire 要拿 monitor）时，多线程同时
 *    `get → pin → unpin`（旧 bitmapFor 路径，lock → cache）与 `put`（旧 prefetch 路径，
 *    cache → 淘汰回调 → lock）。旧实现会互等对方持有的锁而永久卡住；
 *  - P0-03：渲染进行中调用 close，底层句柄必须等渲染跑完再释放。
 *
 * 这里不碰 android.graphics：用 [PdfPageCacheStore]（生产类）的假条目 + 假时钟模拟。
 */
class PdfRenderLockTest {

    private class Page(val id: Int, val bytes: Int = 100) {
        @Volatile
        var released: Boolean = false
    }

    private fun store(maxBytes: Int = 100) = PdfPageCacheStore<Int, Page>(
        maxBytes = maxBytes,
        sizeOf = { it.bytes },
        isReleased = { it.released },
        release = { it.released = true },
        clock = { clock },
    )

    private var clock: Long = 1_000L

    // ---- AND-P0-02：死锁回归 ----

    @Test(timeout = 30_000)
    fun capacityOneStoreFinishesConcurrentGetPutWithoutDeadlock() {
        val store = store(maxBytes = 100) // 容量 = 1 条：每次 put 都会淘汰并触发 retire
        val threads = 8
        val iterations = 2_000
        val pool = Executors.newFixedThreadPool(threads)
        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        var seq = 0

        repeat(threads) { worker ->
            pool.execute {
                try {
                    start.await()
                    repeat(iterations) { i ->
                        val key = (i + worker) % 4
                        when (i % 3) {
                            // 写路径：等价 prefetch / bitmapFor 的 cache.put（会触发淘汰回调）
                            0 -> store.put(key, Page(seq++, 100))
                            // 读路径：等价 bitmapFor 的 cache.get + pin/unpin
                            1 -> {
                                val page = store.get(key)
                                if (page != null) {
                                    store.pin(page)
                                    store.unpin(page)
                                }
                            }
                            // 读写混合：等价「命中就跳过，否则渲染后写入」
                            else -> if (store.get(key) == null) store.put(key, Page(seq++, 100))
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        val finished = done.await(20, TimeUnit.SECONDS)
        pool.shutdownNow()
        assertTrue(
            "并发 get/put/pin/unpin 卡住超过 20 秒：缓存锁顺序回退成 AB-BA 死锁了（AND-P0-02）",
            finished,
        )
        assertTrue("并发访问抛异常: ${errors.map { it.toString() }}", errors.isEmpty())
        assertTrue(
            "容量 1 的缓存任何时刻不得存超过 1 条，实际 ${store.entryCount()}",
            store.entryCount() <= 1,
        )
        assertTrue("字节预算不得超过 maxBytes，实际 ${store.sizeBytes()}", store.sizeBytes() <= 100)
        assertEquals("所有条目都被 pin/unpin 平账", 0, store.pinnedCount())
    }

    @Test(timeout = 30_000)
    fun concurrentClearAndPutDoesNotDeadlock() {
        val store = store(maxBytes = 100)
        val pool = Executors.newFixedThreadPool(6)
        val errors = Collections.synchronizedList(ArrayList<Throwable>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(6)
        repeat(3) { worker ->
            pool.execute {
                try {
                    start.await()
                    repeat(1_500) { i ->
                        store.put((i + worker) % 3, Page(i, 100))
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        repeat(3) {
            pool.execute {
                try {
                    start.await()
                    repeat(300) {
                        store.clear()
                        store.purgeRetired()
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        val finished = done.await(20, TimeUnit.SECONDS)
        pool.shutdownNow()
        assertTrue("clear 与 put 并发卡死：锁顺序回退成 AB-BA 死锁了（旧 clear 持 lock 去 evictAll）", finished)
        assertTrue("并发访问抛异常: ${errors.map { it.toString() }}", errors.isEmpty())
    }

    @Test
    fun pinnedPageSurvivesEvictionUntilUnpinned() {
        val store = store(maxBytes = 100)
        val pinned = Page(1, 100)
        store.put(1, pinned)
        store.pin(pinned)
        store.put(2, Page(2, 100)) // 容量 1：把 pinned 挤出去（进 retired，但被 pin 住）
        clock += 60_000
        store.purgeRetired()
        assertFalse("被 pin 住的位图不得回收", pinned.released)
        assertEquals(2, store.get(2)?.id)

        store.unpin(pinned)
        clock += 60_000
        store.purgeRetired()
        assertTrue("unpin 过了宽限期后应回收", pinned.released)
        assertNull("已回收的条目不能再被取到", store.get(1))
    }

    @Test
    fun evictionHonoursGracePeriodThenReleases() {
        val store = store(maxBytes = 100)
        val first = Page(1, 100)
        store.put(1, first)
        store.put(2, Page(2, 100))
        assertFalse("宽限期内不回收", first.released)
        clock += 1_300L
        store.purgeRetired()
        assertTrue("过了 1.2s 宽限期才回收", first.released)
    }

    // ---- AND-P0-03：close 与渲染/文本提取互斥 ----

    @Test(timeout = 30_000)
    fun closeWaitsForInFlightRenderBeforeReleasing() {
        val gate = PdfCloseGate()
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val events = Collections.synchronizedList(ArrayList<String>())
        var result: String? = "unset"

        val worker = thread(name = "fake-render") {
            result = runBlocking {
                gate.withResource {
                    events.add("render-start")
                    entered.countDown()
                    allowFinish.await(15, TimeUnit.SECONDS)
                    events.add("render-end")
                    "page"
                }
            }
        }
        assertTrue("渲染应已开始", entered.await(15, TimeUnit.SECONDS))

        val closer = thread(name = "fake-close") {
            runBlocking { gate.close { events.add("release") } }
        }
        Thread.sleep(400)
        assertFalse(
            "渲染进行中不得释放底层句柄（旧 close 不拿互斥锁就 renderer.close() → 崩溃）",
            events.contains("release"),
        )

        allowFinish.countDown()
        worker.join(15_000)
        closer.join(15_000)
        assertEquals(listOf("render-start", "render-end", "release"), events.toList())
        assertEquals("已在跑的渲染要正常返回结果", "page", result)
    }

    @Test(timeout = 30_000)
    fun afterCloseNewWorkIsRejectedAndReleaseHappensOnce() = runBlocking {
        val gate = PdfCloseGate()
        var releases = 0
        gate.close { releases++ }
        gate.close { releases++ } // 重复关闭只释放一次
        assertEquals(1, releases)
        assertTrue(gate.isClosed)
        val ran = gate.withResource { "不该执行" }
        assertNull("关闭后新渲染/提取必须直接返回 null", ran)
    }

    @Test(timeout = 30_000)
    fun concurrentRenderAndCloseNeverRunsReleaseInsideWork() {
        val gate = PdfCloseGate()
        val violations = Collections.synchronizedList(ArrayList<String>())
        var inFlight = 0
        var released = false
        val lock = Any()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(6)
        val done = CountDownLatch(6)
        repeat(5) {
            pool.execute {
                try {
                    start.await()
                    repeat(400) {
                        runBlocking {
                            gate.withResource {
                                synchronized(lock) {
                                    if (released) violations.add("work-after-release")
                                    inFlight++
                                }
                                synchronized(lock) { inFlight-- }
                                "ok"
                            }
                        }
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        pool.execute {
            try {
                start.await()
                Thread.sleep(5)
                runBlocking {
                    gate.close {
                        synchronized(lock) {
                            if (inFlight != 0) violations.add("release-while-rendering=$inFlight")
                            released = true
                        }
                    }
                }
            } finally {
                done.countDown()
            }
        }
        start.countDown()
        assertTrue("并发渲染 + close 必须都能结束", done.await(20, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue("违反互斥：$violations", violations.isEmpty())
    }
}
