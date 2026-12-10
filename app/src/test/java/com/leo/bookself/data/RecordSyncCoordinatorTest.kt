package com.leo.bookself.data

import com.leo.bookself.model.BookRecord
import com.leo.bookself.services.SidecarRemote
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /**
     * P1-1：进程被杀在「镜像已落盘、远端未确认」之间时没有 pending 文件；
     * pushAllPending 的 mirror-vs-baseline 扫描必须把这类改动识别出来（补推）。
     */
    @Test
    fun mirrorOnlyProgressIsDetectedAsMissingPush() {
        val base = record()
        val newerMirror = base.copy(progress = 0.7, page = 7, updatedAt = "2026-01-02T00:00:00Z")
        assertTrue(mirrorNeedsPush(newerMirror, base, "key"))
        // 比基线还旧的镜像同样要被扫描到：planner 会收敛为拉取，而不是把旧值推回去。
        val staleMirror = base.copy(progress = 0.2, page = 2, updatedAt = "2025-12-01T00:00:00Z")
        assertTrue(mirrorNeedsPush(staleMirror, base, "key"))
        // 镜像与基线一致 → 不需要额外 SMB 往返。
        assertFalse(mirrorNeedsPush(base, base, "key"))
        assertFalse(mirrorNeedsPush(null, base, "key"))
        // 缺基线（首次同步）= 需要推。
        assertTrue(mirrorNeedsPush(base, null, "key"))
        // 空记录没有阅读内容，不算改动。
        assertFalse(mirrorNeedsPush(BookRecord(bookKey = "key"), null, "key"))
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
