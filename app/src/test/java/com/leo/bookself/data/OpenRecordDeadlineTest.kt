package com.leo.bookself.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * P1-1 回归：开书对 SMB 的等待必须有硬上限。
 *
 * 关键点不是「协程超时能不能工作」，而是**阻塞 IO 让 `withTimeout` 失效**这一点：
 * smbj 的读写是阻塞 socket 调用，取消一个正在阻塞的协程不会打断它，`withTimeoutOrNull
 * { blockingCall() }` 要等阻塞调用自己返回才生效（最坏 30s 连接 + 60s 读超时 → 阅读器
 * 白屏）。所以等待方必须挂在一个**可取消的挂起点**（`await()`）上，被等待的工作放在
 * 另一个作用域里。下面的用例用 `Thread.sleep` 模拟「不响应取消的阻塞 transport」，
 * 用 `awaitCancellation` 模拟「永不返回的挂起 transport」，都要求 200ms 上限内返回。
 */
class OpenRecordDeadlineTest {

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Test
    fun blockingTransportThatIgnoresCancellationStillReturnsOnDeadline() = runBlocking {
        val scope = newScope()
        val started = CountDownLatch(1)
        val began = System.nanoTime()

        val outcome = runWithinDeadline(scope, 200L) {
            started.countDown()
            // 假 transport：阻塞在 socket 读里 5 秒，完全不响应协程取消。
            Thread.sleep(5_000L)
            "server-record"
        }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        assertTrue("阻塞调用必须已经开始（否则用例没测到目标路径）", started.await(1, TimeUnit.SECONDS))
        assertEquals("阻塞 IO 不可取消时也必须按上限返回", DeadlineOutcome.TimedOut, outcome)
        assertTrue("200ms 上限却等了 ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun suspendedTransportThatNeverReturnsTimesOutOnDeadline() = runBlocking {
        val scope = newScope()
        val began = System.nanoTime()

        val outcome = runWithinDeadline(scope, 200L) { awaitCancellation() }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        assertEquals(DeadlineOutcome.TimedOut, outcome)
        assertTrue("200ms 上限却等了 ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    /** 正常路径不受影响：服务器可达时结果原样返回（包括 null —— 不能用 null 表示超时）。 */
    @Test
    fun fastCallReturnsItsValueIncludingNull() = runBlocking {
        val scope = newScope()

        assertEquals(DeadlineOutcome.Done("record"), runWithinDeadline(scope, 1_000L) { "record" })
        // null 是合法结果（协调器用它表示「本机也没有记录」），不能被当成超时。
        val nullable = runWithinDeadline<String?>(scope, 1_000L) { null }
        assertEquals(DeadlineOutcome.Done(null), nullable)
    }

    /** 异常要如实带回（调用方据此区分「连不上」与「超时」并给不同提示）。 */
    @Test
    fun failureIsReportedNotSwallowed() = runBlocking {
        val scope = newScope()
        val failure = IllegalStateException("SMB 操作失败")

        val outcome = runWithinDeadline<String>(scope, 1_000L) { throw failure }

        assertTrue(outcome is DeadlineOutcome.Failed)
        assertEquals(failure, (outcome as DeadlineOutcome.Failed).error)
    }

    /** 上限口径：开书预算远小于 socket 预算（30s 连接 / 60s 读），否则白屏照旧。 */
    @Test
    fun openDeadlineIsShorterThanSocketBudgets() {
        assertTrue(
            "开书时限必须明显短于 SMB 连接/读超时，否则兜底仍然来不及",
            OPEN_RECORD_DEADLINE_MS in 1_000L..10_000L,
        )
    }
}
