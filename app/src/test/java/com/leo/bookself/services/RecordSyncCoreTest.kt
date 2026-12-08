package com.leo.bookself.services

import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.BookRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 双端阅读记录同步核心契约（与 iOS `BookRecordSyncPlanner` / `BookRecordSyncer` 同源）：
 *
 *  - 三方决策：local（本机）/ remote（服务器 sidecar）/ base（上次成功同步的基线）；
 *  - 只有两侧都相对基线变了才可能冲突；只有两侧**标量**都改且值不同才判定冲突；
 *  - 冲突时展示两份，集合（书签/笔记/标注）在两份里都取并集 → 选任意一份都不丢；
 *  - 网络失败 → 暂存本机（PendingEdit 落盘），恢复后 retryPending 重放；
 *  - 决策后远端被抢先写 → Stale，放弃本次覆盖（结果已陈旧时不覆盖）；
 *  - 状态机暴露「进行中」并在结束时落到「已同步 / 冲突 / 待重试」。
 */
class RecordSyncCoreTest {

    // ------------------------------------------------------------ fakes

    private class FakeRemote(var current: BookRecord? = null) : SidecarRemote {
        var failOnLoad: Exception? = null
        var failOnSave: Exception? = null
        var saveCount = 0
        var loadCount = 0
        var mutateOnLoadCall: Int? = null
        var mutation: (() -> Unit)? = null

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            failOnLoad?.let { throw it }
            loadCount++
            if (loadCount == mutateOnLoadCall) mutation?.invoke()
            return current
        }

        override suspend fun saveRecord(input: BookRecord) {
            failOnSave?.let { throw it }
            saveCount++
            current = input
        }
    }

    private class MemMeta : SyncMetaStore {
        val bases = mutableMapOf<String, BookRecord>()
        val pendings = mutableMapOf<String, PendingEdit>()
        override fun readBaseline(bookKey: String) = bases[bookKey]
        override fun writeBaseline(bookKey: String, record: BookRecord) { bases[bookKey] = record }
        override fun clearBaseline(bookKey: String) { bases.remove(bookKey) }
        override fun readPending(bookKey: String) = pendings[bookKey]
        override fun writePending(bookKey: String, edit: PendingEdit) { pendings[bookKey] = edit }
        override fun clearPending(bookKey: String) { pendings.remove(bookKey) }
    }

    private fun bookmark(id: String, page: Int = 1, createdAt: String = "2026-01-01T00:00:00Z") =
        BookBookmark(id = id, locator = "page:$page", page = page, label = id, createdAt = createdAt)

    private fun note(id: String, updatedAt: String = "2026-01-01T00:00:00Z", text: String = id) =
        BookNote(id = id, locator = "loc:$id", text = text, createdAt = updatedAt, updatedAt = updatedAt)

    private fun rec(
        key: String = "key",
        progress: Double = 0.0,
        page: Int? = null,
        locator: String? = null,
        bookmarks: List<BookBookmark> = emptyList(),
        notes: List<BookNote> = emptyList(),
        updatedAt: String = "2026-01-01T00:00:00Z",
        device: String = "test-device",
    ) = BookRecord(
        bookKey = key,
        relativePath = "/书.epub",
        title = "书",
        progress = progress,
        page = page,
        locator = locator,
        bookmarks = bookmarks,
        notes = notes,
        updatedAt = updatedAt,
        deviceName = device,
    )

    private fun newSyncer(
        remote: FakeRemote,
        meta: MemMeta,
        states: MutableList<BookSyncState>? = null,
    ): BookRecordSyncer {
        var tick = 0
        return BookRecordSyncer(
            remote = remote,
            meta = meta,
            now = { tick++; "2026-02-01T00:00:%02dZ".format(tick) },
            deviceName = { "test-device" },
            onState = { _, st -> states?.add(st) },
        )
    }

    private fun ids(record: BookRecord) = record.bookmarks.map { it.id }.toSet()
    private fun noteIds(record: BookRecord) = record.notes.map { it.id }.toSet()

    // ------------------------------------------------------- planner/execution

    /** 远端没有记录（第一次上服务器）→ 推送本机并建立远端。 */
    @Test
    fun remoteMissing_pushesLocalAndCreatesRemote() = runBlocking {
        val remote = FakeRemote(current = null)
        val meta = MemMeta()
        val syncer = newSyncer(remote, meta)
        val local = rec(progress = 0.3, page = 3, locator = "page:3")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(1, remote.saveCount)
        assertEquals("key", remote.current?.bookKey)
        assertEquals(0.3, remote.current!!.progress, 0.0)
        assertEquals(0.3, meta.bases["key"]!!.progress, 0.0)
    }

    /** 只有本机相对基线变了 → 快进推送（服务器不动点，不会丢本机进度）。 */
    @Test
    fun onlyLocalChanged_fastForwardsPush() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1", bookmarks = listOf(bookmark("bm-1")))
        val remote = FakeRemote(current = base.copy(updatedAt = "2026-01-10T00:00:00Z"))
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val local = base.copy(progress = 0.5, page = 5, locator = "page:5", updatedAt = "2026-01-20T00:00:00Z")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0.5, remote.current!!.progress, 0.0)
        assertEquals(0.5, meta.bases["key"]!!.progress, 0.0)
    }

    /** 只有服务器变了 → 拉取，不写服务器。 */
    @Test
    fun onlyRemoteChanged_pulls() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val remote = FakeRemote(
            current = base.copy(progress = 0.9, page = 9, locator = "page:9", updatedAt = "2026-01-20T00:00:00Z"),
        )
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.sync("key", base)

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saveCount)
        assertEquals(0.9, outcome.record.progress, 0.0)
        assertEquals(0.9, meta.bases["key"]!!.progress, 0.0)
    }

    /** 两侧内容都与基线一致 → UpToDate，且不发任何写。 */
    @Test
    fun noChanges_upToDateAndNoWrite() = runBlocking {
        val base = rec(progress = 0.4, page = 4, locator = "page:4", bookmarks = listOf(bookmark("bm-1")))
        val remote = FakeRemote(current = base)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.sync("key", base)

        assertEquals(BookSyncState.UP_TO_DATE, outcome.state)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saveCount)
    }

    /** 两端都改进度到不同值 → 冲突，两份都带并集集合（进度冲突不丢笔记书签）。 */
    @Test
    fun bothChangedScalars_conflictKeepsCollectionsOnBothSides() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1", bookmarks = listOf(bookmark("bm-base")))
        val local = base.copy(
            progress = 0.5, page = 5, locator = "page:5", updatedAt = "2026-01-20T00:00:00Z",
            notes = listOf(note("n-local")),
        )
        val remoteRecord = base.copy(
            progress = 0.9, page = 9, locator = "page:9", updatedAt = "2026-01-21T00:00:00Z",
            notes = listOf(note("n-remote")),
        )
        val remote = FakeRemote(current = remoteRecord)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Conflict)
        outcome as SyncOutcome.Conflict
        assertEquals(0.5, outcome.local.progress, 0.0)
        assertEquals(0.9, outcome.remote.progress, 0.0)
        // 两份都含三方全部集合
        assertEquals(setOf("bm-base"), ids(outcome.local))
        assertEquals(setOf("bm-base"), ids(outcome.remote))
        assertEquals(setOf("n-local", "n-remote"), noteIds(outcome.local))
        assertEquals(setOf("n-local", "n-remote"), noteIds(outcome.remote))
        assertEquals(0, remote.saveCount)
        assertEquals(BookSyncState.CONFLICT, syncer.status("key"))
        assertEquals(0.9, syncer.conflict("key")!!.remote.progress, 0.0)
    }

    /** 用户选「保留本机进度」：写入本机标量，但服务器新加的笔记仍并入，绝不丢。 */
    @Test
    fun resolveKeepLocal_preservesRemoteNotes() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val local = base.copy(progress = 0.5, page = 5, locator = "page:5", notes = listOf(note("n-local")))
        val remoteRecord = base.copy(progress = 0.9, page = 9, locator = "page:9", notes = listOf(note("n-remote")))
        val remote = FakeRemote(current = remoteRecord)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.resolveConflict("key", local, ConflictChoice.KEEP_LOCAL)

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertEquals(0.5, outcome.record.progress, 0.0)
        assertEquals(setOf("n-local", "n-remote"), noteIds(outcome.record))
        assertEquals(0.5, remote.current!!.progress, 0.0)
        assertEquals(setOf("n-local", "n-remote"), noteIds(remote.current!!))
        assertNull(syncer.conflict("key"))
        assertEquals(BookSyncState.UP_TO_DATE, syncer.status("key"))
    }

    /** 用户选「保留服务器进度」：本机新加的笔记仍并入，绝不丢。 */
    @Test
    fun resolveKeepRemote_preservesLocalNotes() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val local = base.copy(progress = 0.5, page = 5, locator = "page:5", notes = listOf(note("n-local")))
        val remoteRecord = base.copy(progress = 0.9, page = 9, locator = "page:9", notes = listOf(note("n-remote")))
        val remote = FakeRemote(current = remoteRecord)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.resolveConflict("key", local, ConflictChoice.KEEP_REMOTE)

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertEquals(0.9, outcome.record.progress, 0.0)
        assertEquals(setOf("n-local", "n-remote"), noteIds(outcome.record))
        assertEquals(setOf("n-local", "n-remote"), noteIds(remote.current!!))
    }

    /** 两端各加一个书签、进度都没动 → 不是冲突，自动并集推送。 */
    @Test
    fun bothChangedCollectionsOnly_autoMergesNoConflict() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val local = base.copy(bookmarks = listOf(bookmark("bm-local")))
        val remoteRecord = base.copy(bookmarks = listOf(bookmark("bm-remote")))
        val remote = FakeRemote(current = remoteRecord)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertEquals(setOf("bm-local", "bm-remote"), ids(outcome.record))
        assertEquals(setOf("bm-local", "bm-remote"), ids(remote.current!!))
        assertEquals(0.1, remote.current!!.progress, 0.0)
    }

    /** 服务器写入失败 → 暂存本机（PendingEdit），返回「待重试」，不丢数据。 */
    @Test
    fun saveFailure_stagesPendingPersisted() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val remote = FakeRemote(current = base).apply { failOnSave = RuntimeException("SMB write failed") }
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val local = base.copy(progress = 0.7, page = 7, locator = "page:7", notes = listOf(note("n-local")))

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Pending)
        outcome as SyncOutcome.Pending
        assertEquals(0.7, outcome.record.progress, 0.0)
        assertTrue(meta.pendings.containsKey("key"))
        assertEquals(0.7, meta.pendings["key"]!!.record.progress, 0.0)
        assertEquals(setOf("n-local"), noteIds(meta.pendings["key"]!!.record))
        assertEquals(BookSyncState.PENDING, syncer.status("key"))
    }

    /** 网络恢复后重放暂存记录 → 真正写回服务器并清空暂存。 */
    @Test
    fun retryPending_afterNetworkRecovered_syncs() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val remote = FakeRemote(current = base).apply { failOnSave = RuntimeException("timeout") }
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val local = base.copy(progress = 0.7, page = 7, locator = "page:7")

        syncer.sync("key", local) // 先失败暂存
        assertEquals(BookSyncState.PENDING, syncer.status("key"))
        assertTrue(meta.pendings.containsKey("key"))

        remote.failOnSave = null // 网络恢复
        val outcome = syncer.retryPending("key")

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(0.7, remote.current!!.progress, 0.0)
        assertFalse(meta.pendings.containsKey("key"))
        assertEquals(BookSyncState.UP_TO_DATE, syncer.status("key"))
    }

    /** 决策后另一台设备抢先写 → Stale，放弃覆盖（结果已陈旧时不覆盖）。 */
    @Test
    fun staleRemoteChange_abortsWriteWithoutOverwrite() = runBlocking {
        val base = rec(progress = 0.1, page = 1, locator = "page:1")
        val remote = FakeRemote(current = base)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val local = base.copy(progress = 0.5, page = 5, locator = "page:5", updatedAt = "2026-01-20T00:00:00Z")

        // 决策用的第一次 load 返回 base；写前 guardedSave 的第二次 load 时，
        // 模拟另一台设备抢先写了 progress 0.9。
        val otherDevice = base.copy(progress = 0.9, page = 9, locator = "page:9", updatedAt = "2026-01-22T00:00:00Z")
        remote.mutateOnLoadCall = 2
        remote.mutation = { remote.current = otherDevice }

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Stale)
        outcome as SyncOutcome.Stale
        assertEquals(0.9, outcome.record!!.progress, 0.0)
        assertEquals(0, remote.saveCount) // 没有覆盖
        assertEquals(0.9, remote.current!!.progress, 0.0) // 对方的新进度仍在
    }

    /** 状态机：先发「进行中」，结束时落到终态。 */
    @Test
    fun stateTransitions_emitInProgressThenTerminal() = runBlocking {
        val states = mutableListOf<BookSyncState>()
        val remote = FakeRemote(current = null)
        val meta = MemMeta()
        val syncer = newSyncer(remote, meta, states)
        val local = rec(progress = 0.2, page = 2, locator = "page:2")

        syncer.sync("key", local)

        assertTrue(states.first() == BookSyncState.IN_PROGRESS)
        assertEquals(BookSyncState.UP_TO_DATE, states.last())
    }

    /** 本机书 / 服务器未配置 → 明确「不同步」。 */
    @Test
    fun markNotSyncable_reportsNotSyncable() {
        val syncer = newSyncer(FakeRemote(null), MemMeta())
        val outcome = syncer.markNotSyncable("key", "本机书：不参与服务器同步")

        assertEquals(BookSyncState.NOT_SYNCABLE, outcome.state)
        assertEquals(BookSyncState.NOT_SYNCABLE, syncer.status("key"))
    }
}
