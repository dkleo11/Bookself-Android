package com.leo.bookself.model

import com.leo.bookself.services.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AND-P0-01` 回归：加密存储不可用时不能把异常抛到 UI / 同步线程上，
 * 并且「解不开」必须与「没设过密码」区分开（`AND-P1-15` 的前提）。
 *
 * 用 [FakeSecureStore] 模拟换机恢复后的 `AEADBadTagException`：真实
 * `EncryptedSharedPreferences` 在 Keystore 主密钥失配时就是抛这个。
 */
class ServerSettingsStoreTest {

    private class FakeSecureStore(
        var failRead: Boolean = false,
        var failWrite: Boolean = false,
    ) : SecureStringStore {
        val values = mutableMapOf<String, String>()
        var resetCount = 0

        override fun get(key: String): String? {
            if (failRead) {
                throw IllegalStateException("java.security.GeneralSecurityException: AEADBadTagException")
            }
            return values[key]
        }

        override fun put(key: String, value: String) {
            if (failWrite) throw IllegalStateException("Android Keystore 不可用")
            values[key] = value
        }

        override fun remove(key: String) {
            values.remove(key)
        }

        override fun reset() {
            resetCount += 1
            values.clear()
        }
    }

    private fun store(secure: FakeSecureStore, prefs: FakeSharedPreferences = FakeSharedPreferences()) =
        ServerSettingsStore(prefs, secure)

    @Test
    fun passwordRoundTripUsesScopedKey() {
        val secure = FakeSecureStore()
        val store = store(secure)

        store.setPassword("home-pass", store.settings)

        assertEquals("home-pass", store.passwordFor(store.settings))
        assertFalse("正常读取不该被标记为 unavailable", store.readPassword(store.settings).unavailable)
        assertTrue(
            "密码应写在 profile 分区键上：${secure.values.keys}",
            secure.values.keys.any { it.startsWith("bookself.smbPassword.") },
        )
    }

    /** 变异点：把 readPassword 的 try/catch 去掉，本用例会以 AEADBadTagException 直接崩掉。 */
    @Test
    fun readFailureIsReportedAsUnavailableInsteadOfCrashing() {
        val secure = FakeSecureStore(failRead = true)
        val store = store(secure)

        val read = store.readPassword(store.settings)

        assertEquals("解不开时只能给空密码", "", read.value)
        assertTrue("必须标记 unavailable，UI 才能不把空串当成「用户清空」", read.unavailable)
        assertEquals("passwordFor 是旧 API，仍不能抛异常", "", store.passwordFor(store.settings))
    }

    /** 变异点：去掉 setPassword 的 try/catch + 重建重试，本用例会以 Keystore 异常崩掉。 */
    @Test
    fun writeFailureRebuildsOnceThenRecovers() {
        val secure = FakeSecureStore(failWrite = true)
        val store = store(secure)

        store.setPassword("home-pass", store.settings)

        assertEquals("写失败应触发一次加密存储重建", 1, secure.resetCount)

        secure.failWrite = false
        store.setPassword("home-pass", store.settings)

        assertEquals("重建后的第二次写入必须成功", "home-pass", store.passwordFor(store.settings))
    }

    /**
     * `AND-P1-01` 回归：多线程同时读 `profiles` / 写 `settings` / `addProfile`。
     *
     * 之前只有 `ensureLoaded` 加了锁，其余方法直接迭代 / 修改同一个 `MutableList`
     * → `ConcurrentModificationException`、丢写、越界。变异点：去掉任一方法的
     * `@Synchronized`，本用例要么抛异常，要么配置条数对不上。
     */
    @Test
    fun concurrentWritersKeepProfilesConsistent() {
        val store = store(FakeSecureStore())
        store.settings // 触发首次加载，先建出 legacy 配置

        val threads = 8
        val iterations = 100
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(threads)
        val start = java.util.concurrent.CountDownLatch(1)
        repeat(threads) { t ->
            pool.submit {
                start.await()
                repeat(iterations) { i ->
                    try {
                        when ((t + i) % 4) {
                            0 -> store.profiles
                            1 -> store.settings
                            2 -> store.addProfile("并发-$t-$i")
                            else -> store.settings = store.settings.copy(
                                cacheLimitBytes = 50L * 1024 * 1024 * (i + 1),
                            )
                        }
                    } catch (e: Throwable) {
                        errors.add(e)
                    }
                }
            }
        }
        start.countDown()
        pool.shutdown()
        check(pool.awaitTermination(120, java.util.concurrent.TimeUnit.SECONDS)) { "压测线程未在 120s 内结束" }

        assertTrue(
            "并发读写抛了异常：" + (errors.firstOrNull()?.let { "${it::class.java.simpleName}: ${it.message}" } ?: ""),
            errors.isEmpty(),
        )
        // 每线程 100 次里 (t+i)%4==2 有 25 次，8 线程共 200 次 addProfile，加 legacy 共 201 条。
        val expected = 1 + threads * (iterations / 4)
        val actual = store.profiles.size
        assertEquals("并发 addProfile 丢了配置（丢写 = 没锁住）", expected, actual)
        assertEquals("配置 id 必须唯一，不能出现同 id 双条", actual, store.profiles.map { it.profileID }.distinct().size)
    }
}
