package com.leo.bookself.data

import com.leo.bookself.model.BookRecord
import com.leo.bookself.services.SidecarRemote
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 切换服务器/目录时的安全边界：
 *  - 同步元数据（基线/暂存）按「服务器地址 + 目录」分命名空间，同路径同名书不串记录；
 *  - 执行中配置被切换 → 所有远端读写被拒绝，不会把记录写到新服务器。
 */
class RecordSyncCoordinatorTest {

    private fun record() = BookRecord(
        bookKey = "key",
        relativePath = "/书.epub",
        title = "书",
        progress = 0.5,
        page = 5,
        updatedAt = "2026-01-01T00:00:00Z",
    )

    @Test
    fun namespaceKey_separatesServersAndFolders() {
        val a = syncNamespaceKey("smb://hostA/share", "/books")
        val otherHost = syncNamespaceKey("smb://hostB/share", "/books")
        val otherFolder = syncNamespaceKey("smb://hostA/share", "/comics")
        assertNotEquals(a, otherHost)
        assertNotEquals(a, otherFolder)
        assertEquals(a, syncNamespaceKey("smb://hostA/share", "/books"))
    }

    @Test
    fun bookIdentityNamespaceMatchesProfileNamespace() {
        // Book.remoteShelfIdentity 与 ServerSettings 的 profile 身份都是「URL|目录」。
        val identity = "smb://hostA/share|/books"
        assertEquals(
            syncNamespaceKey("smb://hostA/share", "/books"),
            namespaceKeyForIdentity(identity),
        )
        assertNotEquals(
            namespaceKeyForIdentity(identity),
            namespaceKeyForIdentity("smb://hostA/share|/comics"),
        )
    }

    @Test
    fun scopedRemote_refusesReadAndWriteAfterConfigChange() = runBlocking {
        val fake = RecordingRemote()
        val remote = ServerScopedRemote(fake, isSameServer = { false }, changedMessage = "服务器配置已切换，本次未写入")
        try {
            remote.saveRecord(record())
            fail("切换服务器后不应写入")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("切换"))
        }
        assertEquals(0, fake.saves)
        try {
            remote.loadRecord("key")
            fail("切换服务器后不应读取")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, fake.loads)
    }

    @Test
    fun scopedRemote_delegatesWhileServerUnchanged() = runBlocking {
        val fake = RecordingRemote()
        val remote = ServerScopedRemote(fake, isSameServer = { true }, changedMessage = "不应触发")
        assertEquals(null, remote.loadRecord("key"))
        remote.saveRecord(record())
        assertEquals(1, fake.loads)
        assertEquals(1, fake.saves)
        assertEquals(0.5, fake.current!!.progress, 0.0)
    }

    private class RecordingRemote : SidecarRemote {
        var loads = 0
        var saves = 0
        var current: BookRecord? = null

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            loads++
            return current
        }

        override suspend fun saveRecord(input: BookRecord) {
            saves++
            current = input
        }
    }
}
