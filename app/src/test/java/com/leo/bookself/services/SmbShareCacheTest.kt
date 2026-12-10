package com.leo.bookself.services

import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 「收藏夹读取失败：SMB 操作失败：DiskShare has already been closed」的回归测试。
 *
 * 根因是两条，都只跟生命周期逻辑有关，可以完全用 fake 共享在 JVM 上复现：
 * 1. 缓存复用条件只校验了 `Connection`，没有校验 `DiskShare` 自己是否已被关掉；
 * 2. 使用与关闭没有共用同一把闸门，关闭可以落在别人的在途操作中间。
 *
 * 真实环境里 `DiskShare` 是 smbj 在 `Session.close()/logoff()` 里关的（服务器踢会话 /
 * 传输层断开），和 TCP 连接是否还在无关，所以线上偶发、重启后消失。
 */
class SmbShareCacheTest {

    /** 等价于 DiskShare：close() 之后任何发包都会抛 "DiskShare has already been closed"。 */
    private class FakeShare : AutoCloseable {
        var closed = false
        var closeCalls = 0
        var closeFailure: Throwable? = null

        override fun close() {
            closeCalls += 1
            closeFailure?.let { throw it }
            closed = true
        }

        fun use(): String {
            if (closed) throw SMBRuntimeException("DiskShare has already been closed")
            return "ok"
        }
    }

    private fun cache(shareCloser: (FakeShare) -> Unit = { it.close() }) =
        SmbShareCache<FakeShare>(isOpen = { !it.closed }, close = shareCloser)

    // MARK: - 根因 1：缓存的共享已经关了，不能再复用

    @Test
    fun closedCachedShareIsNotReused() {
        val cache = cache()
        cache.locked {
            val share = FakeShare()
            cache.install("host|445|books|user|pw", share)
            assertSame(share, cache.reusable("host|445|books|user|pw"))

            // 底层把共享关掉（Session.logoff/close → Share.close），但 TCP 连接仍在。
            share.close()

            assertNull("已关闭的共享必须判定为不可复用", cache.reusable("host|445|books|user|pw"))
        }
    }

    @Test
    fun reusableShareSurvivesWhenKeyMatchesAndShareIsOpen() {
        val cache = cache()
        cache.locked {
            val share = FakeShare()
            cache.install("k", share)
            assertSame(share, cache.reusable("k"))
            assertTrue(share.closeCalls == 0)
        }
    }

    @Test
    fun differentKeyNeverReusesCachedShare() {
        val cache = cache()
        cache.locked {
            val share = FakeShare()
            cache.install("hostA|445|books|user|pw", share)
            assertNull(cache.reusable("hostB|445|books|user|pw"))
        }
    }

    @Test
    fun installingNewShareClosesThePreviousOne() {
        val cache = cache()
        cache.locked {
            val first = FakeShare()
            cache.install("k", first)
            val second = FakeShare()
            cache.install("k", second)
            assertEquals("旧共享必须先关掉，避免泄漏 tree connect", 1, first.closeCalls)
            assertEquals(0, second.closeCalls)
            assertSame(second, cache.reusable("k"))
        }
    }

    // MARK: - 根因 2：关闭必须等在途操作结束（A 关闭时 B 不能正在用）

    @Test
    fun discardWaitsForInFlightUse() {
        val cache = cache()
        val share = FakeShare()
        cache.locked { cache.install("k", share) }

        val using = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())

        val user = Thread {
            cache.locked {
                share.use() // 在途操作：必须在任何 close 之前完成
                order += "use"
                using.countDown()
                release.await(5, TimeUnit.SECONDS)
                order += "use-end"
            }
        }
        val closer = Thread {
            using.await(5, TimeUnit.SECONDS)
            cache.locked {
                cache.discard()
                order += "close"
            }
        }

        user.start()
        closer.start()
        assertTrue("在途操作没开始", using.await(5, TimeUnit.SECONDS))
        Thread.sleep(150)
        assertEquals("关闭不能落在在途操作中间", listOf("use"), order.toList())

        release.countDown()
        user.join(5000)
        closer.join(5000)
        assertEquals(listOf("use", "use-end", "close"), order.toList())
        assertEquals(1, share.closeCalls)
    }

    @Test
    fun discardIsIdempotentAndSwallowsCloseFailure() {
        val cache = cache { share ->
            share.closeFailure = IOException("Tree disconnect failed")
            share.close()
        }
        cache.locked {
            cache.install("k", FakeShare())
            cache.discard()
            cache.discard()
            assertNull(cache.cached)
            assertNull(cache.reusable("k"))
        }
    }

    // MARK: - 一次性故障必须被「丢弃 + 重连一次」吸收，而不是冒到 UI

    @Test
    fun staleShareIsDiscardedAndRetriedOnce() {
        var opened = 0
        var discarded = 0
        val stale = FakeShare().also { it.close() } // 缓存里那个已经被关掉的共享

        val result = withStaleShareRetry(
            isStale = Throwable::isStaleShareError,
            open = {
                opened += 1
                if (opened == 1) stale else FakeShare()
            },
            discard = { discarded += 1 },
        ) { share -> share.use() }

        assertEquals("ok", result)
        assertEquals("必须重连一次", 2, opened)
        assertEquals("重连前必须先丢弃旧连接", 1, discarded)
    }

    @Test
    fun nonStaleFailureIsNotRetried() {
        var opened = 0
        var discarded = 0
        val missing = IOException("SMB 操作失败：STATUS_OBJECT_NAME_NOT_FOUND")

        try {
            withStaleShareRetry(
                isStale = Throwable::isStaleShareError,
                open = { opened += 1; FakeShare() },
                discard = { discarded += 1 },
            ) { throw missing }
            fail("缺文件这类业务错误必须原样上抛")
        } catch (e: IOException) {
            assertSame(missing, e)
        }
        assertEquals(1, opened)
        assertEquals(0, discarded)
    }

    @Test
    fun retryHappensOnlyOnceWhenShareDiesAgain() {
        var opened = 0
        var discarded = 0
        try {
            withStaleShareRetry(
                isStale = Throwable::isStaleShareError,
                open = { opened += 1; FakeShare().also { it.close() } },
                discard = { discarded += 1 },
            ) { share -> share.use() }
            fail("重连后仍失败必须上抛，不能死循环")
        } catch (e: SMBRuntimeException) {
            assertTrue(e.message!!.contains("already been closed"))
        }
        assertEquals(2, opened)
        assertEquals(1, discarded)
    }

    // MARK: - 异常识别：只认「共享已关闭」，别把业务错误当连接问题

    @Test
    fun recognizesStaleShareInsideWrappedCauseChain() {
        val wrapped = IOException("SMB 操作失败：DiskShare has already been closed",
            SMBRuntimeException("DiskShare has already been closed"))
        assertTrue(wrapped.isStaleShareError())
        assertTrue(SMBRuntimeException("DiskShare has already been closed").isStaleShareError())
    }

    @Test
    fun doesNotTreatBusinessErrorsAsStaleShare() {
        assertFalse(IOException("STATUS_OBJECT_NAME_NOT_FOUND").isStaleShareError())
        assertFalse(SMBRuntimeException("Connection is not established").isStaleShareError())
        assertFalse(NullPointerException().isStaleShareError())
    }
}
