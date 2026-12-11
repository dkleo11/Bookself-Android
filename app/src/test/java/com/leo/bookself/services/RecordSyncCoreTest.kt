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
import java.io.IOException
import java.time.Instant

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
        /** 记录文件存在但内容为空（墓碑）；loadRecord 由 current=null 表达。 */
        var tombstoned = false
        var tombstoneMtime: Long? = null
        var failOnTombstoneMtime: Exception? = null

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            failOnLoad?.let { throw it }
            loadCount++
            if (loadCount == mutateOnLoadCall) mutation?.invoke()
            return current
        }

        override suspend fun isTombstone(bookKey: String): Boolean = tombstoned

        override suspend fun tombstoneModifiedAt(bookKey: String): Long? {
            failOnTombstoneMtime?.let { throw it }
            return tombstoneMtime
        }

        override suspend fun saveRecord(input: BookRecord) {
            failOnSave?.let { throw it }
            saveCount++
            current = input
            tombstoned = false
        }
    }

    private class MemMeta : SyncMetaStore {
        val bases = mutableMapOf<String, BookRecord>()
        val pendings = mutableMapOf<String, PendingEdit>()
        override fun readBaseline(bookKey: String) = bases[bookKey]
        override fun writeBaseline(bookKey: String, record: BookRecord): Boolean {
            bases[bookKey] = record
            return true
        }

        override fun clearBaseline(bookKey: String) { bases.remove(bookKey) }
        override fun readPending(bookKey: String) = pendings[bookKey]
        override fun writePending(bookKey: String, edit: PendingEdit): Boolean {
            pendings[bookKey] = edit
            return true
        }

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

    /**
     * 一次性压制：墓碑 mtime 晚于本机记录 updatedAt（删除前的旧副本）→ 不写远端、
     * 不推进基线，返回 suppressed（本机内容保留在 pending）。
     */
    @Test
    fun tombstoneOlderLocal_isSuppressedWithoutRemoteWrite() = runBlocking {
        val mtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        val remote = FakeRemote(current = null).apply {
            tombstoned = true
            tombstoneMtime = mtime
        }
        val meta = MemMeta()
        val syncer = newSyncer(remote, meta)
        val local = rec(progress = 0.5, page = 5, locator = "page:5", updatedAt = "2026-01-02T00:00:00Z")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Pending)
        assertTrue("墓碑旧副本必须标记 suppressed", (outcome as SyncOutcome.Pending).suppressed)
        assertEquals(0, remote.saveCount)
        assertNull(meta.bases["key"])
        assertEquals(0.5, meta.pendings["key"]!!.record.progress, 0.0)
    }

    /** 边界：恰好等于 mtime + 2 秒容忍不算「更新」（必须严格晚于容忍窗口）。 */
    @Test
    fun tombstoneLocalAtToleranceBoundary_isStillSuppressed() = runBlocking {
        val mtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        val remote = FakeRemote(current = null).apply {
            tombstoned = true
            tombstoneMtime = mtime
        }
        val syncer = newSyncer(remote, MemMeta())
        val local = rec(progress = 0.5, page = 5, updatedAt = "2026-01-10T00:00:02Z")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Pending)
        assertTrue((outcome as SyncOutcome.Pending).suppressed)
        assertEquals(0, remote.saveCount)
    }

    /** 一次性压制：本机 updatedAt 晚于墓碑 mtime + 2 秒 → 覆盖墓碑重建，远端非空。 */
    @Test
    fun tombstoneNewerLocal_rebuildsRemoteRecord() = runBlocking {
        val remote = FakeRemote(current = null).apply {
            tombstoned = true
            tombstoneMtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        }
        val meta = MemMeta()
        val syncer = newSyncer(remote, meta)
        val local = rec(progress = 0.55, page = 5, locator = "page:5", updatedAt = "2026-01-20T00:00:00Z")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(1, remote.saveCount)
        assertFalse("墓碑已被覆盖重建", remote.tombstoned)
        assertEquals(0.55, remote.current!!.progress, 0.0)
        assertEquals(0.55, meta.bases["key"]!!.progress, 0.0)
    }

    /** mtime 拿不到（服务器异常）→ 没有证据，回退永久压制并写日志。 */
    @Test
    fun tombstoneMtimeUnavailable_fallsBackToSuppressionAndLogs() = runBlocking {
        val remote = FakeRemote(current = null).apply {
            tombstoned = true
            failOnTombstoneMtime = IOException("stat failed")
        }
        val meta = MemMeta()
        var logged: String? = null
        val syncer = BookRecordSyncer(
            remote = remote,
            meta = meta,
            now = { "2026-02-01T00:00:00Z" },
            deviceName = { "test-device" },
            logW = { message, _ -> logged = message },
        )
        val local = rec(progress = 0.9, page = 9, updatedAt = "2026-01-20T00:00:00Z")

        val outcome = syncer.sync("key", local)

        assertTrue(outcome is SyncOutcome.Pending)
        assertTrue((outcome as SyncOutcome.Pending).suppressed)
        assertEquals(0, remote.saveCount)
        assertNull(meta.bases["key"])
        assertTrue("拿不到 mtime 必须留日志", logged.orEmpty().contains("永久压制"))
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

    /**
     * P0-1（回归）：pullRecords 已把 baseline 推进到 0.9，但本机镜像仍是打开前的 0.3。
     * 协调器按 mtime 判定镜像早于 baseline（localTrusted=false）→ 下次开书 syncNow
     * 必须拉取服务器版本，绝不能把 0.3 以当前时间推回。
     */
    @Test
    fun staleMirrorAfterPull_pullsInsteadOfPushingBackOldProgress() = runBlocking {
        val base = rec(
            progress = 0.9, page = 90, locator = "page:90",
            updatedAt = "2026-01-20T00:00:00Z",
        )
        val remote = FakeRemote(current = base)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val staleMirror = rec(
            progress = 0.3, page = 30, locator = "page:30",
            updatedAt = "2026-01-01T00:00:00Z",
        )

        val outcome = syncer.sync("key", staleMirror, localTrusted = false)

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertFalse("旧镜像不得写回服务器", outcome.wroteRemote)
        assertEquals(0, remote.saveCount)
        assertEquals(0.9, outcome.record.progress, 0.0)
        assertEquals(90, outcome.record.page)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(0.9, meta.bases["key"]!!.progress, 0.0)
    }

    /** 同一场景 planner 本身就不能给出 Push：本地比基线旧且 mtime 不可信时收敛到基线。 */
    @Test
    fun planner_staleMirrorOlderThanBaseNeverPushes() {
        val base = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T00:00:00Z")
        val staleMirror = rec(progress = 0.3, page = 30, locator = "page:30", updatedAt = "2026-01-01T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(staleMirror, base, base, localTrusted = false)

        assertFalse("旧镜像不得触发 Push", plan is SyncPlan.Push)
        val record = when (plan) {
            is SyncPlan.UpToDate -> plan.record
            is SyncPlan.Pull -> plan.record
            else -> null
        }
        assertEquals(0.9, record!!.progress, 0.0)
    }

    /**
     * P0-1 残留（planner 级契约）：远端只改了集合、本机镜像与基线同秒，但 mtime
     * 证明镜像早于 baseline（旧副本）→ 集合取并集可以 Push，但标量必须是基线的 0.9。
     */
    @Test
    fun planner_remoteCollectionOnlyWithSameSecondLocalScalars_neverPushesOldProgress() {
        val base = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T00:00:00Z")
        val local = rec(
            progress = 0.3, page = 30, locator = "page:30",
            updatedAt = "2026-01-20T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local", page = 30)),
        )
        val remote = base.copy(bookmarks = listOf(bookmark("bm-remote")), updatedAt = "2026-01-20T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(local, remote, base, localTrusted = false)

        val record = when (plan) {
            is SyncPlan.UpToDate -> plan.record
            is SyncPlan.Pull -> plan.record
            is SyncPlan.Push -> plan.record
            else -> null
        }
        assertEquals("旧进度不得写回", 0.9, record!!.progress, 0.0)
        assertEquals(90, record.page)
        assertEquals("page:90", record.locator)
        // 本机独有的书签不能丢。
        assertEquals(setOf("bm-local", "bm-remote"), record.bookmarks.map { it.id }.toSet())
    }

    /**
     * P0-1 第二修（planner 级契约）：mtime 证明镜像是 baseline 之后写的（localTrusted=true）
     * → 与基线同秒的真实翻页必须保留，不能被秒级时间戳压成 UpToDate/Pull。
     */
    @Test
    fun planner_sameSecondTrustedLocalFlipIsKept() {
        val base = rec(progress = 0.4, page = 40, locator = "page:40", updatedAt = "2026-01-20T00:00:00Z")
        val local = rec(progress = 0.5, page = 50, locator = "page:50", updatedAt = "2026-01-20T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(local, base, base, localTrusted = true)

        assertTrue("同秒真实翻页必须 Push", plan is SyncPlan.Push)
        assertEquals(0.5, (plan as SyncPlan.Push).record.progress, 0.0)
        assertEquals(50, plan.record.page)
    }

    /**
     * P0-1 第二修（慢时钟）：本机 updatedAt 比基线早，但镜像 mtime 在 baseline 之后
     * → 整段阅读进度必须保留并推送，不能被「时间戳不比基线新」压回基线。
     */
    @Test
    fun planner_slowClockTrustedLocalProgressIsKept() {
        val base = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T12:00:00Z")
        val local = rec(progress = 0.5, page = 50, locator = "page:50", updatedAt = "2026-01-20T11:58:00Z")

        val plan = BookRecordSyncPlanner.plan(local, base, base, localTrusted = true)

        assertTrue("慢时钟下的真实本机进度必须 Push", plan is SyncPlan.Push)
        assertEquals(0.5, (plan as SyncPlan.Push).record.progress, 0.0)
    }

    /**
     * P0-1 第二修（冲突不被降级）：同秒双端都改了进度且值不同，mtime 可信
     * → 必须 Conflict（两份待选），不能压成本机已同步后的静默 Pull。
     */
    @Test
    fun planner_sameSecondTrustedBothSidesConflictInsteadOfSilentPull() {
        val base = rec(progress = 0.4, page = 40, locator = "page:40", updatedAt = "2026-01-20T00:00:00Z")
        val local = rec(progress = 0.5, page = 50, locator = "page:50", updatedAt = "2026-01-20T00:00:00Z")
        val remote = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(local, remote, base, localTrusted = true)

        assertTrue("同秒双端编辑必须走冲突", plan is SyncPlan.Conflict)
        plan as SyncPlan.Conflict
        assertEquals(0.5, plan.local.progress, 0.0)
        assertEquals(0.9, plan.remote.progress, 0.0)
    }

    /**
     * P0-1 第二修：远端只改集合、本机同秒真实翻页 + 独有书签，且 mtime 可信
     * → 本机标量保留，集合仍并集，不能因为「远端变了」就把本机进度压回基线。
     */
    @Test
    fun planner_remoteCollectionOnlyWithTrustedSameSecondLocalFlipKeepsProgress() {
        val base = rec(progress = 0.4, page = 40, locator = "page:40", updatedAt = "2026-01-20T00:00:00Z")
        val local = rec(
            progress = 0.5, page = 50, locator = "page:50",
            updatedAt = "2026-01-20T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local", page = 50)),
        )
        val remote = base.copy(bookmarks = listOf(bookmark("bm-remote")), updatedAt = "2026-01-20T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(local, remote, base, localTrusted = true)

        assertTrue(plan is SyncPlan.Push)
        val record = (plan as SyncPlan.Push).record
        assertEquals(0.5, record.progress, 0.0)
        assertEquals(50, record.page)
        assertEquals(setOf("bm-local", "bm-remote"), record.bookmarks.map { it.id }.toSet())
    }

    /** 远端与基线完全相同、本机镜像同秒但 mtime 早于 baseline：旧副本收敛 UpToDate，不写服务器。 */
    @Test
    fun planner_untrustedSameSecondMirrorConvergesToBase() {
        val base = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T00:00:00Z")
        val local = rec(progress = 0.3, page = 30, locator = "page:30", updatedAt = "2026-01-20T00:00:00Z")

        val plan = BookRecordSyncPlanner.plan(local, base, base, localTrusted = false)

        assertEquals(SyncPlan.UpToDate(base), plan)
    }

    /** 旧镜像里若有本机独有的书签：集合保留，但进度必须用基线，不能回退。 */
    @Test
    fun staleMirrorWithLocalBookmark_keepsCollectionWithoutProgressRegression() = runBlocking {
        val base = rec(progress = 0.9, page = 90, locator = "page:90", updatedAt = "2026-01-20T00:00:00Z")
        val remote = FakeRemote(current = base)
        val meta = MemMeta().apply { bases["key"] = base }
        val syncer = newSyncer(remote, meta)
        val staleMirror = rec(
            progress = 0.3, page = 30, locator = "page:30",
            updatedAt = "2026-01-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local", page = 30)),
        )

        val outcome = syncer.sync("key", staleMirror, localTrusted = false)

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertEquals(0.9, outcome.record.progress, 0.0)
        assertEquals(setOf("bm-local"), ids(outcome.record))
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(setOf("bm-local"), ids(remote.current!!))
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
        // 真实保存路径每次落盘都会把 updatedAt 推进到「写入时刻」；本地改动比基线新才算
        // 本机新改动（与基线同秒会被判成旧镜像，见 P0-1 的 staleMirror 规则）。
        val local = base.copy(
            progress = 0.7, page = 7, locator = "page:7",
            updatedAt = "2026-01-02T00:00:00Z",
            notes = listOf(note("n-local")),
        )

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
        val local = base.copy(
            progress = 0.7, page = 7, locator = "page:7",
            updatedAt = "2026-01-02T00:00:00Z",
        )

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
