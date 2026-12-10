package com.leo.bookself.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 翻页落盘的防抖/异步行为：主线程只投递请求，连续请求合并成一次 IO 写。 */
class DebouncedFileSaverTest {

    @Test
    fun burstCoalescesIntoOneBackgroundWrite() = runBlocking {
        val dir = Files.createTempDirectory("bookself-debounce").toFile()
        val target = File(dir, "library.json")
        val writes = AtomicInteger(0)
        val encodeThread = AtomicReference<String>()
        val callerThread = Thread.currentThread().name
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val saver = DebouncedFileSaver(target, scope, debounceMs = 120) {
                encodeThread.set(Thread.currentThread().name)
                "{\"write\":${writes.incrementAndGet()}}"
            }
            val startedAt = System.nanoTime()
            repeat(25) { saver.requestSave() }
            val callMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("requestSave must return without encoding/writing", callMillis < 500)

            withTimeout(5_000) {
                while (!target.isFile) delay(10)
            }
            assertEquals("a burst must produce exactly one write", 1, writes.get())
            assertEquals("{\"write\":1}", target.readText())
            assertNotEquals("encode must not run on the caller thread", callerThread, encodeThread.get())
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    @Test
    fun requestWhileWriteInProgressDoesNotBlockCaller() = runBlocking {
        val dir = Files.createTempDirectory("bookself-debounce-slow").toFile()
        val target = File(dir, "library.json")
        val encodeStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val saver = DebouncedFileSaver(target, scope, debounceMs = 0) {
                encodeStarted.countDown()
                release.await(3, TimeUnit.SECONDS)
                "payload"
            }
            saver.requestSave(immediate = true)
            assertTrue(encodeStarted.await(3, TimeUnit.SECONDS))
            val startedAt = System.nanoTime()
            saver.requestSave(immediate = true)
            val callMillis = (System.nanoTime() - startedAt) / 1_000_000
            assertTrue("requestSave must not wait for the in-flight write", callMillis < 200)
            release.countDown()
        } finally {
            release.countDown()
            scope.cancel()
            dir.deleteRecursively()
        }
    }
}
