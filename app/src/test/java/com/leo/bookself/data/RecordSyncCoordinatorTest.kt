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
        try {
            remote.isTombstone("key")
            fail("切换服务器后不应读取墓碑状态")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, fake.tombstoneReads)
        try {
            remote.tombstoneModifiedAt("key")
            fail("切换服务器后不应读取墓碑 mtime")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, fake.tombstoneMtimeReads)
        try {
            remote.deleteRecord("key")
            fail("切换服务器后不应写删除墓碑")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, fake.deletes)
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
        fake.tombstone = true
        assertTrue("墓碑判定必须转发到底层", remote.isTombstone("key"))
        assertEquals(1, fake.tombstoneReads)
        fake.tombstoneMtime = 123_456L
        assertEquals("墓碑 mtime 必须转发到底层", 123_456L, remote.tombstoneModifiedAt("key"))
        assertEquals(1, fake.tombstoneMtimeReads)
        assertTrue("删除墓碑必须转发到底层", remote.deleteRecord("key"))
        assertEquals(1, fake.deletes)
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
        var preferSaves = 0
        var current: BookRecord? = null

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            loads++
            return current
        }

        override suspend fun saveRecord(input: BookRecord) {
            saves++
            current = input
        }

        override suspend fun saveRecordPreferScalars(input: BookRecord) {
            preferSaves++
            current = input
        }

        var tombstone = false
        var tombstoneReads = 0
        var tombstoneMtime: Long? = null
        var tombstoneMtimeReads = 0
        var deletes = 0

        override suspend fun isTombstone(bookKey: String): Boolean {
            tombstoneReads++
            return tombstone
        }

        override suspend fun tombstoneModifiedAt(bookKey: String): Long? {
            tombstoneMtimeReads++
            return tombstoneMtime
        }

        override suspend fun deleteRecord(bookKey: String): Boolean {
            deletes++
            tombstone = true
            current = null
            return true
        }
    }

    // -------------------------------- 打开书：服务器进度优先（纯决策）

    private fun bookmark(id: String) = com.leo.bookself.model.BookBookmark(
        id = id,
        locator = "loc-$id",
        page = 1,
        label = id,
        createdAt = "2026-01-01T00:00:00Z",
    )

    /**
     * 打开书：服务器有记录时，即使本机 `updatedAt` 更新、进度更靠后，也取服务器进度；
     * 本机的书签/笔记/标注照常并集进来（只加不减）。
     */
    @Test
    fun chooseRecordOnOpen_serverProgressWinsAndLocalCollectionsAreMerged() {
        val local = record().copy(
            progress = 0.3,
            page = 3,
            locator = "page:3",
            updatedAt = "2026-02-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        val remote = record().copy(
            progress = 0.55,
            page = 5,
            locator = "page:5",
            updatedAt = "2026-01-15T00:00:00Z",
            bookmarks = listOf(bookmark("bm-remote")),
        )

        val chosen = chooseRecordOnOpen(remote = remote, local = local)

        assertEquals(OpenRecordSource.SERVER, chosen.source)
        assertEquals("进度取服务器（第五章）", 0.55, chosen.record!!.progress, 0.0)
        assertEquals(5, chosen.record!!.page)
        assertEquals("page:5", chosen.record!!.locator)
        assertEquals("2026-01-15T00:00:00Z", chosen.record!!.updatedAt)
        assertEquals(setOf("bm-local", "bm-remote"), chosen.record!!.bookmarks.map { it.id }.toSet())
    }

    /** 服务器没有该书记录：本机是唯一副本，整份用本机。 */
    @Test
    fun chooseRecordOnOpen_usesLocalWhenServerHasNoRecord() {
        val local = record().copy(progress = 0.3, page = 3)

        val chosen = chooseRecordOnOpen(remote = null, local = local)

        assertEquals(OpenRecordSource.LOCAL, chosen.source)
        assertEquals(0.3, chosen.record!!.progress, 0.0)
        assertEquals(3, chosen.record!!.page)
    }

    @Test
    fun chooseRecordOnOpen_reportsNoneWhenBothMissing() {
        val chosen = chooseRecordOnOpen(remote = null, local = null)
        assertEquals(OpenRecordSource.NONE, chosen.source)
        assertEquals(null, chosen.record)
    }

    /** pending 与镜像都在时，集合取并集（pending 标量更新的一方为准）。 */
    @Test
    fun localRecordsForOpen_unionsPendingAndMirrorCollections() {
        val mirror = record().copy(
            progress = 0.3,
            page = 3,
            updatedAt = "2026-01-10T00:00:00Z",
            bookmarks = listOf(bookmark("bm-mirror")),
        )
        val pending = record().copy(
            progress = 0.4,
            page = 4,
            updatedAt = "2026-01-12T00:00:00Z",
            bookmarks = listOf(bookmark("bm-pending")),
        )

        val merged = localRecordsForOpen(pending = pending, mirror = mirror)!!

        assertEquals(0.4, merged.progress, 0.0)
        assertEquals(4, merged.page)
        assertEquals(setOf("bm-mirror", "bm-pending"), merged.bookmarks.map { it.id }.toSet())
    }

    /** 显式推送同样要过「服务器没被切走」的闸门，并通过后原样交给底层。 */
    @Test
    fun scopedRemote_preferScalarsIsGatedAndForwarded() = runBlocking {
        val fake = RecordingRemote()
        val blocked = ServerScopedRemote(
            fake,
            isSameServer = { false },
            changedMessage = "服务器配置已切换，本次未写入",
        )
        try {
            blocked.saveRecordPreferScalars(record())
            fail("切换服务器后不应写入")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("切换"))
        }
        assertEquals(0, fake.preferSaves)

        val ok = ServerScopedRemote(fake, isSameServer = { true }, changedMessage = "不应触发")
        ok.saveRecordPreferScalars(record().copy(progress = 0.7, page = 7))
        assertEquals(1, fake.preferSaves)
        assertEquals(0.7, fake.current!!.progress, 0.0)
        assertEquals(7, fake.current!!.page)
    }
}
