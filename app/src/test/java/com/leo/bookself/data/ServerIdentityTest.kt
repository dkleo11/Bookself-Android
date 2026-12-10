package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.ServerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * 服务器身份跨端契约：
 * `smb://<host 小写>:<port>/<share><归一化目录>`，与 iOS
 * `ReaderSyncCoordinator.identity(for:)` 逐字一致。
 *
 * 书 id（`Book.stableRemoteID(identity + "\u0000" + path)`）与缓存 key 都建立在
 * 这个身份上；两端公式一旦分叉，同一本书会派生出不同 id，阅读记录/封面按 id
 * 存储时静默失配。
 */
class ServerIdentityTest {

    private fun settings(
        host: String = "NAS.Local",
        port: Int = 445,
        share: String = "Books",
        folder: String = "library",
        username: String = "leo",
    ): ServerSettings = ServerSettings(
        host = host,
        port = port,
        share = share,
        username = username,
        folderPath = folder,
    )

    @Test
    fun matchesIOSFormulaExactly() {
        // iOS 在 host 上 lowercase()，port 永远写入（缺省 445），folder 归一化。
        assertEquals(
            "smb://nas.local:445/Books/library",
            serverIdentityFor(settings()),
        )
    }

    @Test
    fun portZeroFallsBackTo445() {
        assertEquals("smb://nas.local:445/Books/library", serverIdentityFor(settings(port = 0)))
        assertEquals("smb://nas.local:445/Books/library", serverIdentityFor(settings(port = 445)))
    }

    @Test
    fun customPortIsPreserved() {
        assertEquals("smb://nas.local:1445/Books/library", serverIdentityFor(settings(port = 1445)))
    }

    @Test
    fun folderIsNormalizedLikeSMBPaths() {
        // 反斜杠、重复斜杠、尾斜杠、相对段都归一化后再拼进身份。
        // 共享根目录在两端都是 "/"，身份因此带一个尾斜杠（与 iOS 一致）。
        assertEquals("smb://nas.local:445/Books/", serverIdentityFor(settings(folder = "/")))
        assertEquals("smb://nas.local:445/Books/", serverIdentityFor(settings(folder = "")))
        assertEquals("smb://nas.local:445/Books/library", serverIdentityFor(settings(folder = "//library//")))
        assertEquals(
            "smb://nas.local:445/Books/library/sub",
            serverIdentityFor(settings(folder = "\\library\\sub\\")),
        )
    }

    @Test
    fun identityNeverIncludesCredentials() {
        val identity = serverIdentityFor(settings(username = "leo-secret"))
        assertTrue(identity, identity.isNotEmpty())
        assertTrue("identity 不应包含用户名", !identity.contains("leo-secret"))
    }

    @Test
    fun unconfiguredServerHasEmptyIdentity() {
        // 未配置时没有「服务器身份」，调用方据此走本机回退。
        assertEquals("", serverIdentityFor(ServerSettings()))
        assertEquals("", serverIdentityFor(ServerSettings(host = "nas", share = "", username = "leo")))
    }

    @Test
    fun differentServersNeverShareIdentity() {
        val base = serverIdentityFor(settings())
        assertNotEquals(base, serverIdentityFor(settings(host = "other-nas")))
        assertNotEquals(base, serverIdentityFor(settings(share = "Comics")))
        assertNotEquals(base, serverIdentityFor(settings(folder = "comics")))
        assertNotEquals(base, serverIdentityFor(settings(port = 1445)))
    }

    @Test
    fun bookIDUsesIdentityAndPathNotJustPath() {
        // 与 iOS `LibraryStore.stableRemoteID(for:)` 同一公式：
        // SHA256(identity + "\u0000" + path) 前 16 字节 → UUID。
        val identity = serverIdentityFor(settings())
        val scoped = Book.stableRemoteID("$identity\u0000/小说/书.epub")
        // 独立算出的期望值（Python hashlib，2026-12 校验）。
        assertEquals("43366b9b-a2cb-a031-a646-073c2e92d486", scoped)
        assertEquals(scoped, UUID.fromString(scoped).toString())

        // 只按路径派生的旧 id 必须是另一个值，否则「两套公式」根本区分不出来。
        val legacy = Book.stableRemoteID("/小说/书.epub")
        assertNotEquals("legacy path-only id 不能等于 scoped id", legacy, scoped)
    }

    @Test
    fun stableRemoteIDIsCanonicalUUID() {
        val value = Book.stableRemoteID("smb://nas.local:445/Books/library\u0000/书.epub")
        assertEquals(36, value.length)
        UUID.fromString(value)
    }
}
