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
}
