package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.mergeRecords
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.mergeSidecarRecordForSave
import com.leo.bookself.services.FakeSharedPreferences
import com.leo.bookself.services.FileSyncMetaStore
import com.leo.bookself.services.PendingEdit
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.SidecarRemote
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SyncOutcome
import com.leo.bookself.services.isRecordNewer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 真实协调器链路（无 Robolectric）：
 *  - 打开书以服务器记录为进度权威（本机集合只并集），且开书不写远端；
 *  - 手动同步推送必须真的把进度写进服务器（不被服务端按 updatedAt 换回旧值）；
 *  - 远端只改集合 / 同秒 / 跨设备时钟偏差都不能让旧镜像在开书时回推；
 *  - pullRecords 保留较新镜像时发布 NOT_SYNCED，随后 pushAllPending 补推；
 *  - 退出 flush 先落 pending，drain 立即绕过防抖并在远端确认后清掉 pending；
 *  - pushAllPending 的 mirror-only 扫描与「只拉不算推送」语义。
 */
class RecordSyncCoordinatorChainTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private val settings = ServerSettings(
        profileID = "p1",
        host = "nas.local",
        port = 445,
        share = "Books",
        username = "reader",
        folderPath = "/books",
    )

    private val bookPath = "/书.epub"
    private val bookKey = SidecarStore.bookKeyForRelativePath(bookPath)
    private val namespace = namespaceKeyForIdentity(serverIdentityFor(settings))

    private fun book(id: String = "book-1"): Book = Book(
        id = id,
        title = "书",
        remotePath = bookPath,
        origin = BookOrigin.server,
        remoteShelfIdentity = null,
    )

    private fun bookmark(id: String, page: Int = 1): BookBookmark = BookBookmark(
        id = id,
        locator = "page:$page",
        page = page,
        label = id,
        createdAt = "2026-01-01T00:00:00Z",
    )

    private fun rec(
        progress: Double,
        page: Int,
        updatedAt: String,
        bookmarks: List<BookBookmark> = emptyList(),
        deletions: List<RecordDeletion> = emptyList(),
    ): BookRecord = BookRecord(
        bookKey = bookKey,
        relativePath = bookPath,
        title = "书",
        progress = progress,
        page = page,
        locator = "page:$page",
        bookmarks = bookmarks,
        deletions = deletions.ifEmpty { null },
        updatedAt = updatedAt,
        deviceName = "test-device",
    )

    private fun tempRoot(): File = Files.createTempDirectory("bookself-sync-chain").toFile()

    private class MemoryRemote(var current: BookRecord? = null) : SidecarRemote {
        var loads = 0
        var saves = 0
        /** 记录文件存在但为空（墓碑）：loadRecord 返回 null，isTombstone 返回 true。 */
        var tombstoned = false
        /** 墓碑判定被读了几次：用来等「后台补推确实走到了闸门」。 */
        var tombstoneReads = 0
        /** 墓碑文件 mtime（epoch ms）；null = 服务器没提供 / 拿不到 → 回退永久压制。 */
        var tombstoneMtime: Long? = null
        var tombstoneMtimeReads = 0
        var deletes = 0
        var gate: CompletableDeferred<Unit>? = null
        val saveStarted = CompletableDeferred<Unit>()
        /** 让远端读挂住：验证其它写路径（退出 flush）是否被 bookLock 串行化。 */
        var loadGate: CompletableDeferred<Unit>? = null
        val loadStarted = CompletableDeferred<Unit>()

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            loads += 1
            loadStarted.complete(Unit)
            loadGate?.await()
            return current
        }

        override suspend fun isTombstone(bookKey: String): Boolean {
            tombstoneReads += 1
            return tombstoned
        }

        override suspend fun tombstoneModifiedAt(bookKey: String): Long? {
            tombstoneMtimeReads += 1
            return tombstoneMtime
        }

        override suspend fun deleteRecord(bookKey: String): Boolean {
            deletes += 1
            current = null
            tombstoned = true
            return true
        }

        override suspend fun saveRecord(input: BookRecord) {
            saveStarted.complete(Unit)
            gate?.await()
            saves += 1
            current = input
            tombstoned = false
        }
    }

    /**
     * 模拟真实 `SidecarStore.saveRecord` 的合并行为，专门用来复现「推成功但服务器进度没变」：
     *  - [saveRecord]（旧路径）按 `updatedAt` 选标量：服务器那份时间戳更晚时，刚推的进度被换回旧值；
     *  - [saveRecordPreferScalars]（新路径）只并集合，标量保留调用方决定的值。
     */
    private class MergeOnSaveRemote(var current: BookRecord? = null) : SidecarRemote {
        var saves = 0

        override suspend fun loadRecord(bookKey: String): BookRecord? = current

        override suspend fun saveRecord(input: BookRecord) {
            saves += 1
            val remote = current
            current = if (remote == null) input else mergeSidecarRecordForSave(input, remote)
        }

        override suspend fun saveRecordPreferScalars(input: BookRecord) {
            saves += 1
            val remote = current
            current = if (remote == null) input else mergeRecords(remote, input)
        }
    }

    private fun coordinator(
        root: File,
        remote: SidecarRemote,
        modified: Long? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        touchMirror: ((File) -> Boolean)? = null,
        deleteLocal: (String) -> Unit = {},
        onApplied: ((String, BookRecord) -> Unit)? = null,
        password: (ServerSettings) -> String = { "" },
    ): RecordSyncCoordinator {
        val runtime = RecordSyncRuntime(
            filesDir = root,
            prefs = FakeSharedPreferences(),
            loadLocal = { null },
            saveLocal = { true },
            deleteLocal = deleteLocal,
            currentSettings = { settings },
            profiles = { listOf(settings) },
            passwordFor = password,
            smb = null,
            listEntries = { _, _, _ ->
                if (modified == null) emptyList() else listOf(
                    RemoteEntry(
                        name = "$bookKey.json",
                        path = "records/$bookKey.json",
                        isDirectory = false,
                        size = 0,
                        modified = modified,
                    ),
                )
            },
            remoteFor = { _, _ -> remote },
            logW = { _, _ -> },
            logE = { _, _ -> },
        )
        val applied = onApplied ?: { _, _ -> }
        return if (touchMirror == null) {
            RecordSyncCoordinator(runtime, scope, onApplied = applied)
        } else {
            RecordSyncCoordinator(runtime, scope, onApplied = applied, touchMirror = touchMirror)
        }
    }

    private fun meta(root: File): FileSyncMetaStore =
        FileSyncMetaStore(File(root, "Records/SyncMeta/$namespace"))

    private fun mirrorFile(root: File): File =
        File(
            File(root, "Records/SyncMeta/$namespace/mirror"),
            FileSyncMetaStore.fileName(bookKey) + ".json",
        )

    private fun baselineFile(root: File): File =
        File(
            File(root, "Records/SyncMeta/$namespace/base"),
            FileSyncMetaStore.fileName(bookKey) + ".json",
        )

    /** 先写镜像（可把 mtime 调旧/调新），再写 baseline。 */
    private fun seed(
        root: File,
        base: BookRecord?,
        mirror: BookRecord?,
        mirrorNewerThanBaseline: Boolean = false,
        mirrorMtime: Long? = null,
    ): String {
        if (mirror != null) {
            val file = mirrorFile(root)
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(BookRecord.serializer(), mirror))
            file.setLastModified(mirrorMtime ?: 1_000_000L)
        }
        if (base != null) meta(root).writeBaseline(bookKey, base)
        if (mirror != null && mirrorNewerThanBaseline) {
            mirrorFile(root).setLastModified(baselineFile(root).lastModified() + 5_000L)
        }
        return bookKey
    }

    private fun readMirror(root: File): BookRecord? {
        val file = mirrorFile(root)
        if (!file.isFile) return null
        return json.decodeFromString(BookRecord.serializer(), file.readText())
    }

    /** 模拟阅读器「刚翻到新页」的保存：直接写镜像文件（mtime = now，晚于 baseline）。 */
    private fun writeMirrorAsReaderSave(root: File, record: BookRecord) {
        val file = mirrorFile(root)
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(BookRecord.serializer(), record))
        file.setLastModified(System.currentTimeMillis())
    }

    /** P1-1 的独立备份：`Records/SyncMeta/<namespace>/open-backup/<key>.open-backup.json`。 */
    private fun openBackupFile(root: File): File = File(
        File(root, "Records/SyncMeta/$namespace/open-backup"),
        FileSyncMetaStore.fileName(bookKey) + ".open-backup.json",
    )

    private fun readOpenBackup(root: File): BookRecord? {
        val file = openBackupFile(root)
        if (!file.isFile) return null
        return json.decodeFromString(BookRecord.serializer(), file.readText())
    }

    // ---------------------------------------------------------------- P0-1

    /**
     * 真实链路：pullRecords 把 0.9 写回镜像、最后 prepareOnOpen 不得再 Push 旧 0.3。
     * 远端这次只加了书签（标量仍是 0.9），原实现会在开书时把 0.3 回推。
     */
    @Test
    fun pullRecordsThenPrepareOnOpen_doesNotPushBackStaleMirror() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val remoteRecord = base.copy(
            bookmarks = listOf(bookmark("bm-remote")),
            updatedAt = "2026-01-20T00:30:00Z",
        )
        val staleMirror = rec(0.3, 30, "2026-01-01T00:00:00Z")
        seed(root, base, staleMirror)
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.pulled)
        assertEquals(0, pull.failed)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
        assertEquals(0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue("应同步成功（拉取收敛）", outcome is SyncOutcome.Synchronized)
        assertFalse("旧镜像不得写回服务器", (outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(setOf("bm-remote"), remote.current!!.bookmarks.map { it.id }.toSet())
    }

    /** 不先 pull：旧 mirror + 远端只改集合，开书也不能 Push 旧进度。 */
    @Test
    fun prepareOnOpen_remoteCollectionOnly_doesNotPushOldMirror() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val staleMirror = rec(0.3, 30, "2026-01-01T00:00:00Z")
        seed(root, base, staleMirror, mirrorMtime = 1_000_000L)
        val remote = MemoryRemote(
            base.copy(
                bookmarks = listOf(bookmark("bm-remote")),
                updatedAt = "2026-01-20T00:30:00Z",
            ),
        )
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(setOf("bm-remote"), remote.current!!.bookmarks.map { it.id }.toSet())
    }

    /**
     * 跨设备时钟偏差：镜像 updatedAt 看起来比 baseline 新，但本地 mtime 早于 baseline
     * → planner 不信这个时间戳，仍按远端/基线收敛，不回推 0.3。
     */
    @Test
    fun prepareOnOpen_clockSkewedMirror_doesNotPushBack() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val skewedMirror = rec(0.3, 30, "2026-02-01T00:00:00Z")
        seed(root, base, skewedMirror, mirrorMtime = 1_000_000L)
        val remote = MemoryRemote(
            base.copy(
                bookmarks = listOf(bookmark("bm-remote")),
                updatedAt = "2026-01-20T00:30:00Z",
            ),
        )
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
    }

    /**
     * 新语义（2026-12）：即使镜像 mtime 证明本机刚翻过页（同秒、trusted），打开书也以
     * **服务器记录**为阅读起点，且不把本机这一页推回服务器。之后用户继续翻页时的保存
     * 才会带着新位置走正常同步。
     */
    @Test
    fun prepareOnOpen_trustedLocalFlip_serverProgressStillWins() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertFalse("打开书不得把本机进度推回服务器", outcome.wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.4, outcome.record.progress, 0.0)
        assertEquals(40, outcome.record.page)
        assertEquals("服务器进度成为本机起点", 0.4, readMirror(root)!!.progress, 0.0)
        assertEquals(0.4, meta(root).readBaseline(bookKey)!!.progress, 0.0)
    }

    /** 同秒但镜像 mtime 早于 baseline（旧副本）：仍按基线收敛，不回推旧进度。 */
    @Test
    fun prepareOnOpen_sameSecondUntrustedMirror_convergesToBase() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val mirror = rec(0.3, 30, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorMtime = 1_000_000L)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
        assertEquals(0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
    }

    /**
     * 慢时钟 + trusted 镜像：本机 `updatedAt` 比基线早、mtime 更新，旧实现会把 0.5
     * 推回服务器；新语义下服务器 0.9 才是阅读起点，打开书不写远端。
     */
    @Test
    fun prepareOnOpen_slowClockLocalProgress_serverProgressWins() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T12:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T11:58:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertFalse(outcome.wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, outcome.record.progress, 0.0)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
    }

    /**
     * 冲突仍然存在，只是不再由「开书」触发：手动同步（卡片菜单）遇到同秒双端编辑
     * 必须返回 Conflict，自动路径把本机那份落成 pending 等用户选择。
     *
     * 随后打开书：以服务器 0.9 为起点，并把 pending 改写成服务器标量 —— 这条「旧进度
     * 靠 pending 的 updatedAt 复活」的路径必须断掉（requirements #4）。
     */
    @Test
    fun syncNow_sameSecondBothDevicesEdit_raisesConflictAndOpenDoesNotReviveLocal() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(rec(0.9, 90, "2026-01-20T00:00:00Z"))
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.syncNow(book(), automatic = true)

        assertTrue("同秒双端编辑不得静默覆盖", outcome is SyncOutcome.Conflict)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(BookSyncState.CONFLICT, coordinator.stateOf("book-1")?.state)
        val pending = meta(root).readPending(bookKey)
        assertNotNull("自动路径必须保留本机这份待选择", pending)
        assertEquals(0.5, pending!!.record.progress, 0.0)

        // 打开书：服务器优先，pending 改写成服务器标量，之后补推不会把 0.5 写回去。
        val open = coordinator.prepareOnOpen(book())
        assertTrue(open is SyncOutcome.Synchronized)
        assertEquals(0.9, (open as SyncOutcome.Synchronized).record.progress, 0.0)
        assertEquals("pending 必须改写成服务器进度", 0.9, meta(root).readPending(bookKey)!!.record.progress, 0.0)
        // P2-2：采纳后卡片不能再显示冲突、也不能留着旧冲突快照（否则点同步还弹旧面板）。
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)
        assertNull("采纳服务器记录后必须清掉冲突快照", coordinator.stateOf("book-1")?.conflict)

        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(0, push.pushed)
        assertEquals(0, remote.saves)
        assertEquals("补推不得复活旧进度", 0.9, remote.current!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    /** 远端只删了一个书签（只剩墓碑、标量没动）：旧镜像的 0.3 同样不能回推。 */
    @Test
    fun prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z", bookmarks = listOf(bookmark("bm-a")))
        val staleMirror = rec(0.3, 30, "2026-01-01T00:00:00Z", bookmarks = listOf(bookmark("bm-a")))
        seed(root, base, staleMirror, mirrorMtime = 1_000_000L)
        val remoteRecord = rec(
            progress = 0.9,
            page = 90,
            updatedAt = "2026-01-20T00:30:00Z",
            deletions = listOf(
                RecordDeletion(
                    id = "bm-a",
                    kind = RecordDeletion.Kind.bookmark,
                    deletedAt = "2026-01-20T00:30:00Z",
                ),
            ),
        )
        val remote = MemoryRemote(remoteRecord)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertTrue("墓碑必须保留", remote.current!!.allDeletions.isNotEmpty())
        assertTrue(remote.current!!.bookmarks.isEmpty())
    }

    // ------------------------------- 开书以服务器进度为准（server-authoritative open）

    /**
     * 用户反馈的主场景：本机读到第三章、服务器是第五章。打开书必须落在第五章，
     * 且**不得**把本机第三章写回服务器；本机新加的标注照常合并进来。
     */
    @Test
    fun prepareOnOpen_serverChapterFiveWinsOverNewerLocalMirror() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val localMirror = rec(
            0.3,
            3,
            "2026-02-01T00:00:00Z",
            bookmarks = listOf(bookmark("bm-local")),
        )
        // 本机镜像 mtime 比 baseline 新：旧实现会把它当成「真实本机改动」并优先使用/回推。
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remoteRecord = rec(
            0.55,
            5,
            "2026-01-15T00:00:00Z",
            bookmarks = listOf(bookmark("bm-remote", 5)),
        )
        val remote = MemoryRemote(remoteRecord)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertFalse("打开书不得写远端", outcome.wroteRemote)
        assertEquals(0, remote.saves)
        assertEquals("进度取服务器（第五章）", 0.55, outcome.record.progress, 0.0)
        assertEquals(5, outcome.record.page)
        assertEquals("page:5", outcome.record.locator)
        assertEquals(setOf("bm-local", "bm-remote"), outcome.record.bookmarks.map { it.id }.toSet())
        // 服务器没被本机旧进度覆盖。
        assertEquals(0.55, remote.current!!.progress, 0.0)
        assertEquals(5, remote.current!!.page)
        // 本机镜像/基线都采纳服务器进度：下一次离线打开也不会退回第三章。
        assertEquals(0.55, readMirror(root)!!.progress, 0.0)
        assertEquals(0.55, meta(root).readBaseline(bookKey)!!.progress, 0.0)
    }

    /**
     * pending 的 `updatedAt` 比服务器新（断网时读到第三章，之后服务器被另一台设备读到第五章）：
     * 打开书仍取第五章，并把 pending 改写成服务器标量，避免下一次重试把第三章推回去。
     */
    @Test
    fun prepareOnOpen_newerPendingDoesNotReviveOldProgress() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val localMirror = rec(0.3, 3, "2026-02-01T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(
                record = rec(0.3, 3, "2026-02-01T00:00:00Z"),
                reason = "断网暂存",
                stagedAt = "2026-02-01T00:00:00Z",
            ),
        )
        val remoteRecord = rec(0.55, 5, "2026-01-15T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(0.55, (outcome as SyncOutcome.Synchronized).record.progress, 0.0)
        assertEquals(0, remote.saves)
        assertEquals("pending 必须改写成服务器进度", 0.55, meta(root).readPending(bookKey)!!.record.progress, 0.0)

        // 下一轮补推：内容已与服务器一致，只清 pending，不会把第三章写回去。
        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(0, push.pushed)
        assertEquals(0, remote.saves)
        assertEquals(0.55, remote.current!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    /**
     * P1-1：本机读到第五章（无 pending，只有镜像）、服务器停在第 3 章 —— 开书采纳服务器
     * 记录前，本机第五章必须先落到独立的 open-backup；镜像被覆盖后仍可找回，且这份备份
     * 不参与任何自动/手动同步（不会被补推复活）。
     */
    @Test
    fun prepareOnOpen_overwrittenLocalProgressIsBackedUpIndependently() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val onlyLocalCopy = rec(0.55, 5, "2026-02-01T00:00:00Z")
        seed(root, base, onlyLocalCopy, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(rec(0.3, 3, "2026-01-01T00:00:00Z"))
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(0.3, (outcome as SyncOutcome.Synchronized).record.progress, 0.0)
        assertEquals(0, remote.saves)
        // 镜像被服务器值覆盖，但备份保存的是当时唯一的本机副本。
        assertEquals(0.3, readMirror(root)!!.progress, 0.0)
        val backup = readOpenBackup(root)
        assertNotNull("有真实本机进度被覆盖时必须留独立备份", backup)
        assertEquals(0.55, backup!!.progress, 0.0)
        assertEquals(5, backup.page)
        assertEquals("page:5", backup.locator)

        // 备份不参与同步：补推扫描看不到它，不会把 0.55 推回服务器，也不会被清理。
        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(0, push.pushed)
        assertEquals(0, remote.saves)
        assertEquals(0.3, remote.current!!.progress, 0.0)
        assertEquals(0.55, readOpenBackup(root)!!.progress, 0.0)
    }

    /**
     * P2-3：服务器 `updatedAt` 领先本机（2099）时，开书改写的 pending 不能沿用服务器的
     * 未来时间戳，否则开书后第一次保存会被 `mergePendingIntoLocal` 判成「旧值」，用服务器
     * 旧页盖掉刚读到的页。
     */
    @Test
    fun prepareOnOpen_rewrittenPendingUsesLocalNow_firstSaveWins() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.3, 3, "2026-01-01T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val serverRecord = rec(0.3, 3, "2099-01-01T00:00:00Z")
        meta(root).writePending(
            bookKey,
            PendingEdit(
                record = rec(0.3, 3, "2026-01-01T00:00:00Z"),
                reason = "断网暂存",
                stagedAt = "2026-01-01T00:00:00Z",
            ),
        )
        val remote = MemoryRemote(serverRecord)
        val coordinator = coordinator(root, remote)

        val open = coordinator.prepareOnOpen(book())
        assertTrue(open is SyncOutcome.Synchronized)
        assertEquals(0.3, (open as SyncOutcome.Synchronized).record.progress, 0.0)

        val rewritten = meta(root).readPending(bookKey)!!.record
        assertFalse(
            "pending 不得沿用服务器的未来 updatedAt",
            isRecordNewer(rewritten.updatedAt, iso8601Now()),
        )
        assertTrue(
            "pending 时间戳应改成本机 now",
            isRecordNewer(rewritten.updatedAt, "2026-01-01T00:00:00Z"),
        )

        // 开书后用户读到第 6 页：第一次保存必须是「更新的一份」，不能被 pending 旧页盖掉。
        writeMirrorAsReaderSave(root, rec(0.32, 6, iso8601Now()))
        val save = coordinator.syncNow(book())

        assertTrue(save is SyncOutcome.Synchronized)
        assertEquals("刚读到的页不能被服务器旧页覆盖", 6, readMirror(root)!!.page)
        assertEquals(6, remote.current!!.page)
        assertEquals(1, remote.saves)
    }

    /** P2-8：服务器无记录、本机有进度 → 首推（并创建远端记录）。 */
    @Test
    fun prepareOnOpen_serverMissingRecord_pushesLocalProgress() = runBlocking {
        val root = tempRoot()
        seed(root, base = null, mirror = rec(0.3, 3, "2026-01-01T00:00:00Z"))
        val remote = MemoryRemote(null)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue("首次同步必须真的写远端", (outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(1, remote.saves)
        assertEquals(0.3, remote.current!!.progress, 0.0)
        assertEquals(3, remote.current!!.page)
    }

    /** P2-8：服务器与本机都没有记录 → 返回 null（阅读器按空记录打开），不产生远端写。 */
    @Test
    fun prepareOnOpen_bothSidesEmpty_returnsNull() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null)
        val coordinator = coordinator(root, remote)

        assertNull(coordinator.prepareOnOpen(book()))
        assertEquals(0, remote.saves)
        assertNull(readMirror(root))
    }

    /**
     * P2-5：远端记录文件是墓碑空文件（loadRecord → null 且 isTombstone → true）时，
     * 本机进度不能被首推复活；镜像保持不动，远端保持删除状态。
     */
    @Test
    fun prepareOnOpen_tombstonedRecord_doesNotPushLocalBack() = runBlocking {
        val root = tempRoot()
        val local = rec(0.5, 5, "2026-01-01T00:00:00Z")
        seed(root, base = null, mirror = local)
        val remote = MemoryRemote(null).apply { tombstoned = true }
        val coordinator = coordinator(root, remote)

        assertNull("墓碑记录不能按『无记录』首推", coordinator.prepareOnOpen(book()))
        assertEquals(0, remote.saves)
        assertEquals(0.5, readMirror(root)!!.progress, 0.0)
        assertTrue("墓碑状态保持（不复活）", remote.tombstoned)
    }

    /**
     * P2-5 残遗（实测复现）：墓碑只拦开书首推时，`pushAllPending`（启动 + 每 3 分钟）会
     * 把本机 0.5 按「远端无记录」推回去，saves=1、tombstoned=false。闸门统一后：
     * 0 次远端写、墓碑保持 true，本机内容保留（镜像 + pending）但不推进基线。
     *
     * 一次性压制：墓碑 mtime（2026-01-10）晚于本机镜像 updatedAt（2026-01-02），
     * 属于删除前的旧副本，即使没有 pending 也必须继续压制。
     */
    @Test
    fun pushAllPending_tombstonedRecord_doesNotReviveDeletedRecord() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 5, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(null).apply {
            tombstoned = true
            tombstoneMtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        }
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals("墓碑不能被后台补推复活", 0, remote.saves)
        assertEquals(0, summary.pushed)
        assertTrue("墓碑状态保持（不复活）", remote.tombstoned)
        assertEquals("必须实际读取墓碑 mtime 才能判一次性压制", 1, remote.tombstoneMtimeReads)
        // 本机这一页不丢：镜像原位保留，并落一份 pending 供进程被杀后恢复。
        assertEquals(0.5, readMirror(root)!!.progress, 0.0)
        assertEquals(0.5, meta(root).readPending(bookKey)!!.record.progress, 0.0)
        // 基线不推进：这次没有写远端，不能记成「已同步」。
        assertEquals(0.3, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
    }

    /** 网络恢复后的 `retryPending` 与后台补推同一条链路，墓碑同样不能被它复活。 */
    @Test
    fun retryPending_tombstonedRecord_doesNotReviveDeletedRecord() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 5, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(rec(0.5, 5, "2026-01-02T00:00:00Z"), "断网暂存", "2026-01-02T00:00:00Z"),
        )
        val remote = MemoryRemote(null).apply { tombstoned = true }
        // Unconfined：retryPending 的 launch 与 syncNow 的 async 立即开始执行。
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val coordinator = coordinator(root, remote, scope = scope)

        coordinator.retryPending(listOf(book()))

        // retryPending 是 fire-and-forget：等到它真的走到墓碑闸门并发布状态。
        withTimeout(2_000) {
            while (remote.tombstoneReads == 0 || coordinator.stateOf("book-1") == null) delay(10)
        }
        assertEquals(0, remote.saves)
        assertTrue("墓碑状态保持（不复活）", remote.tombstoned)
        assertEquals(0.5, readMirror(root)!!.progress, 0.0)
        assertEquals(0.5, meta(root).readPending(bookKey)!!.record.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        scope.cancel()
    }

    /**
     * 闸门只认「墓碑空文件」，不能把 `remoteRecord == null`（真·新书）一律当墓碑：
     * 远端缺失文件时仍必须把本机进度首推上去。
     */
    @Test
    fun pushAllPending_missingRemoteRecord_stillPushesNewBook() = runBlocking {
        val root = tempRoot()
        val mirror = rec(0.3, 3, "2026-01-01T00:00:00Z")
        seed(root, base = null, mirror = mirror)
        val remote = MemoryRemote(null) // 记录文件不存在（不是墓碑）
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals(1, summary.pushed)
        assertEquals("新书仍要首推", 1, remote.saves)
        assertEquals(0.3, remote.current!!.progress, 0.0)
        assertEquals(3, remote.current!!.page)
        assertFalse(remote.tombstoned)
    }

    /**
     * 一次性压制：墓碑 + **旧 pending**（updatedAt 早于墓碑 mtime）→ 继续压制。
     * 这是「删除之前就存在的副本」，不能被当成删除后的新进度推回去。
     */
    @Test
    fun pushAllPending_tombstonePendingOlderThanMtime_staysSuppressed() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 5, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(rec(0.5, 5, "2026-01-02T00:00:00Z"), "断网暂存", "2026-01-02T00:00:00Z"),
        )
        val remote = MemoryRemote(null).apply {
            tombstoned = true
            tombstoneMtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        }
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals("旧 pending 不能复活删除", 0, remote.saves)
        assertEquals(0, summary.pushed)
        assertTrue(remote.tombstoned)
        // 压制后 pending 仍保留内容自身的 updatedAt；下一次用户读到更晚进度才可能重建。
        assertEquals(
            "2026-01-02T00:00:00Z",
            meta(root).readPending(bookKey)!!.record.updatedAt,
        )
        assertEquals(0.3, meta(root).readBaseline(bookKey)!!.progress, 0.0)
    }

    /**
     * 一次性压制：墓碑 + **新 pending**（updatedAt 晚于墓碑 mtime + 2 秒容忍）→
     * 删除之后用户又重新读出了进度，允许覆盖墓碑重建记录；远端非空、progress 正确，
     * baseline 推进、pending 清空。
     */
    @Test
    fun prepareOnOpen_tombstonePendingNewerThanMtime_rebuildsRecord() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.55, 5, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(rec(0.55, 5, "2026-01-20T00:00:00Z"), "断网暂存", "2026-01-20T00:00:00Z"),
        )
        val remote = MemoryRemote(null).apply {
            tombstoned = true
            tombstoneMtime = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()
        }
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue("删除后新进度必须允许重建", outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(1, remote.saves)
        assertFalse("墓碑被覆盖，记录已重建", remote.tombstoned)
        assertEquals(0.55, remote.current!!.progress, 0.0)
        assertEquals(5, remote.current!!.page)
        assertEquals(0.55, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    /**
     * `deleteRecord`：墓碑写成功后必须清掉本机镜像 / pending / baseline / 回退记录，
     * 否则删除前最后一页会在墓碑 mtime 之后被当成新进度重建。
     */
    @Test
    fun deleteRecord_clearsLocalMirrorPendingAndBaseline() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 5, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(rec(0.5, 5, "2026-01-02T00:00:00Z"), "断网暂存", "2026-01-02T00:00:00Z"),
        )
        var deletedLocal: String? = null
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote, deleteLocal = { deletedLocal = it })

        assertTrue("墓碑写入成功时 deleteRecord 应返回 true", coordinator.deleteRecord(book()))

        assertEquals(1, remote.deletes)
        assertTrue("远端已写墓碑", remote.tombstoned)
        assertNull("镜像必须清掉", readMirror(root))
        assertNull("pending 必须清掉", meta(root).readPending(bookKey))
        assertNull("baseline 必须清掉", meta(root).readBaseline(bookKey))
        assertEquals("回退记录也要清", "book-1", deletedLocal)
        // 清完后后台扫描不应再把旧副本当成待推送进度。
        val summary = coordinator.pushAllPending(listOf(book()))
        assertEquals(0, summary.pushed)
        assertEquals(0, remote.saves)
    }

    /**
     * P2-2：`_ui` 里残留 PENDING（断网暂存）时，开书采纳服务器记录后必须收敛成实际状态，
     * 卡片不再显示「待重试」，也没有旧冲突快照。
     */
    @Test
    fun prepareOnOpen_clearsPendingUiState() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 5, "2026-02-01T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        meta(root).writePending(
            bookKey,
            PendingEdit(rec(0.5, 5, "2026-02-01T00:00:00Z"), "断网暂存", "2026-02-01T00:00:00Z"),
        )
        val remote = MemoryRemote(rec(0.55, 5, "2026-01-15T00:00:00Z"))
        // Unconfined：seed 的 launch 立即执行完，测试不需要轮询等待状态。
        val coordinator = coordinator(
            root,
            remote,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        coordinator.seed(listOf(book()))
        assertEquals(BookSyncState.PENDING, coordinator.stateOf("book-1")?.state)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)
        assertNull(coordinator.stateOf("book-1")?.conflict)
    }

    /** 连不上服务器：打开书回退本机记录（离线不回归），且不会写任何远端。 */
    @Test
    fun prepareOnOpen_offlineFallsBackToLocalRecord() = runBlocking {
        val root = tempRoot()
        val local = rec(0.3, 3, "2026-01-01T00:00:00Z")
        seed(root, base = null, mirror = local)
        val offline = object : SidecarRemote {
            override suspend fun loadRecord(bookKey: String): BookRecord? =
                throw java.io.IOException("timeout")
            override suspend fun saveRecord(input: BookRecord) =
                throw java.io.IOException("timeout")
        }
        val coordinator = coordinator(root, offline)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue("离线时用本机记录兜底", outcome is SyncOutcome.Pending)
        assertEquals(0.3, (outcome as SyncOutcome.Pending).record.progress, 0.0)
        assertEquals(3, outcome.record.page)
    }

    /**
     * 「手动同步阅读记录」必须在服务器上真的留下第五章。
     *
     * 旧链路的两处缺陷：
     *  1) `SidecarStore.saveRecord` 会按 `updatedAt` 再选一次标量，服务器那份时间戳更晚
     *     （跨设备时钟偏差）时，刚推的第五章被静默换回第三章，调用方却拿到「成功」；
     *  2) 协调器随后把基线推进到第五章 —— 本地与服务器分叉，下一次打开书按服务器读回第三章。
     *
     * 现在推送走 `saveRecordPreferScalars`（只并集合），打开书再按服务器读一次，链路闭合。
     */
    @Test
    fun syncNow_manualPushReallyWritesChapterFiveToServer() = runBlocking {
        val root = tempRoot()
        val base = rec(0.3, 3, "2026-01-01T00:00:00Z")
        val mirror = rec(0.55, 5, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        // 服务器上的旧记录来自时钟更快的设备：时间戳比本机「现在」还晚。
        val skewedRemote = rec(0.3, 3, "2099-01-01T00:00:00Z")
        // 回归背景：旧路径在这个时间戳下确实会把刚推的进度换回旧值。
        assertEquals(
            0.3,
            mergeSidecarRecordForSave(rec(0.55, 5, "2026-01-02T00:00:00Z"), skewedRemote).progress,
            0.0,
        )
        val remote = MergeOnSaveRemote(skewedRemote)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.syncNow(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(1, remote.saves)
        assertEquals("手动同步必须真的把第五章写进服务器", 0.55, remote.current!!.progress, 0.0)
        assertEquals(5, remote.current!!.page)

        // 再次打开：以服务器记录为准（第五章），且不再写远端。
        val open = coordinator.prepareOnOpen(book())
        assertEquals(5, (open as SyncOutcome.Synchronized).record.page)
        assertEquals(0.55, open.record.progress, 0.0)
        assertEquals(1, remote.saves)
    }

    /**
     * pullRecords 保留较新镜像时也要看本机 mtime：镜像 updatedAt 因时钟偏差看起来更新、
     * 但文件早于 baseline 写过，必须按远端覆盖，不能留着它随后补推旧进度。
     */
    @Test
    fun pullRecords_clockSkewedOldMirrorIsOverwrittenInsteadOfKept() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        // 时钟快 12 天的旧镜像：updatedAt 比远端新，但内容是 0.3。
        val skewedMirror = rec(0.3, 30, "2026-02-01T00:00:00Z")
        seed(root, base, skewedMirror, mirrorMtime = 1_000_000L)
        val remoteRecord = base.copy(
            bookmarks = listOf(bookmark("bm-remote")),
            updatedAt = "2026-01-20T00:30:00Z",
        )
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.pulled)
        assertEquals(0, pull.failed)
        assertEquals("旧镜像必须被远端覆盖", 0.9, readMirror(root)!!.progress, 0.0)
        assertEquals(0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)

        // 下一轮开书 / 补推都不能把 0.3 写回服务器。
        coordinator.prepareOnOpen(book())
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
    }

    /** pull 时镜像写失败：baseline 不得推进，落 pending 让下一轮补拉/补推。 */
    @Test
    fun pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = null)
        // 镜像路径被一个非空目录占住：AtomicJsonFile 无法 rename 覆盖 → 写失败。
        val mirrorDir = mirrorFile(root)
        mirrorDir.mkdirs()
        File(mirrorDir, "occupied").writeText("x")
        val remoteRecord = rec(0.95, 95, "2026-01-21T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.failed)
        assertEquals("镜像写失败时 baseline 不能推进", 0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        val pending = meta(root).readPending(bookKey)
        assertNotNull("落 pending 以便重试", pending)
        assertEquals(0.95, pending!!.record.progress, 0.0)

        // 下一轮 pushAllPending 按 pending 收敛：远端确认后才清 pending。
        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(1, push.pushed)
        assertEquals(0.95, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    // ---------------------------------------------------------------- P1-1

    /** 本机镜像更新（尚未入队）时，pullRecords 保留镜像并发布 NOT_SYNCED，随后补推。 */
    @Test
    fun pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val remoteRecord = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        var applied: BookRecord? = null
        val pull = coordinator.pullRecords(listOf(book())) { _, record -> applied = record }

        assertEquals(1, pull.pulled)
        assertEquals(
            BookSyncState.NOT_SYNCED,
            coordinator.stateOf("book-1")?.state,
        )
        assertEquals(0.95, readMirror(root)!!.progress, 0.0)
        assertEquals(0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        // 书架回写用保留的本机进度，不闪回远端 0.9。
        assertEquals(0.95, applied!!.progress, 0.0)
        // P0-2：保留分支必须先落 pending —— 即使进程在 touch 之前被杀，下一轮仍可补推。
        assertNotNull("保留本机进度时必须先落 pending", meta(root).readPending(bookKey))

        val push = coordinator.pushAllPending(listOf(book()))

        assertEquals(1, push.pushed)
        assertEquals(1, remote.saves)
        assertEquals(0.95, remote.current!!.progress, 0.0)
        assertEquals(0.95, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull("推送确认后 pending 清空", meta(root).readPending(bookKey))
    }

    /**
     * P0-2：保留较新镜像时镜像重写失败 → baseline 不得推进，pending 落盘兜底，
     * 下一轮 pushAllPending 能把本机 0.95 推上去（旧实现会先写 baseline，丢掉这份进度）。
     */
    @Test
    fun pullRecords_newerMirrorWriteFailureKeepsBaselineAndStagesPending() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val remoteRecord = base
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        // 目录去掉写权限：readMirror 仍可读，writeMirror 无法创建临时文件 → 返回 false。
        val mirrorDir = mirrorFile(root).parentFile!!
        assertTrue(mirrorDir.setWritable(false))
        val remote = MemoryRemote(remoteRecord)
        // 远端记录文件的列目录 mtime 比 baseline 新，确保走进逐本读取。
        val modified = Instant.parse(base.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val pull = try {
            coordinator.pullRecords(listOf(book()))
        } finally {
            mirrorDir.setWritable(true)
        }

        assertEquals(1, pull.failed)
        assertEquals("镜像写失败时 baseline 不能推进", 0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(0.95, readMirror(root)!!.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        val pending = meta(root).readPending(bookKey)
        assertNotNull("镜像写失败必须落 pending", pending)
        assertEquals(0.95, pending!!.record.progress, 0.0)

        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(1, push.pushed)
        assertEquals(0.95, remote.current!!.progress, 0.0)
        assertEquals(0.95, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    /**
     * P0-2：保留较新镜像的 touch 失败（模拟 baseline 已写、mtime 没顶上去 / 进程被杀）
     * → pending 已先落盘；下一轮 pushAllPending 必须按 pending 补推，不能被
     * 「镜像 mtime 早于 baseline」判成旧镜像收敛掉。
     */
    @Test
    fun pullRecords_newerMirrorTouchFailureStillStagesPendingForPush() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val remoteRecord = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val failingCoordinator = coordinator(
            root,
            remote,
            modified,
            touchMirror = { false },
        )

        val pull = failingCoordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.failed)
        // baseline 已推进到远端（安全：pending 先于 baseline 落盘）。
        assertEquals(0.9, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(0.95, readMirror(root)!!.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, failingCoordinator.stateOf("book-1")?.state)
        val pending = meta(root).readPending(bookKey)
        assertNotNull("touch 失败必须保留 pending", pending)
        assertEquals(0.95, pending!!.record.progress, 0.0)

        // 下一轮（正常 touch）必须按 pending 把本机 0.95 补推，而不是当成旧镜像收敛。
        val coordinator = coordinator(root, remote, modified)
        val push = coordinator.pushAllPending(listOf(book()))

        assertEquals(1, push.pushed)
        assertEquals(0.95, remote.current!!.progress, 0.0)
        assertEquals(0.95, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
    }

    /** 退出 flush：镜像 + pending 必须在返回前落盘；drain 立即绕过 1.2s 防抖。 */
    @Test
    fun flushSaveWritesPendingThenDrainConfirmsAndClearsIt() = runBlocking {
        val root = tempRoot()
        val remoteRecord = rec(0.1, 1, "2026-01-01T00:00:00Z")
        val remote = MemoryRemote(remoteRecord).apply { gate = CompletableDeferred() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = coordinator(root, remote, scope = scope)
        val record = rec(0.4, 4, "2026-01-02T00:00:00Z")

        coordinator.enqueueSave(book(), record, flush = true)

        // flush 返回时镜像与 pending 都已在盘上（进程即使立刻被杀也有据可查）。
        assertEquals(0.4, readMirror(root)!!.progress, 0.0)
        assertNotNull(meta(root).readPending(bookKey))
        // 1.2s 防抖应被 flush 信号打断：远端写必须在 900ms 内开始。
        withTimeout(900) { remote.saveStarted.await() }

        remote.gate!!.complete(Unit)
        withTimeout(2_000) {
            while (remote.saves == 0) delay(10)
        }
        // 等状态落到「已同步」：commitSynced 先清 pending、handle 再发布状态，只看 pending
        // 会撞见中间的 IN_PROGRESS（测试竞态）。
        withTimeout(2_000) {
            while (coordinator.stateOf("book-1")?.state != BookSyncState.UP_TO_DATE) delay(10)
        }

        assertEquals(0.4, remote.current!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)
        scope.cancel()
    }

    /** 进程被杀留下的「mirror != baseline」没有 pending 文件，pushAllPending 要能发现并补推。 */
    @Test
    fun pushAllPending_pushesMirrorOnlyProgress() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-01T00:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-02T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals(1, summary.pushed)
        assertEquals(0, summary.conflicts)
        assertEquals(1, remote.saves)
        assertEquals(0.5, remote.current!!.progress, 0.0)
    }

    /** 镜像与基线一致 → 不做任何远端往返。 */
    @Test
    fun pushAllPending_equalMirrorAndBaselineAvoidsNetwork() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-01T00:00:00Z")
        seed(root, base, base, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals(0, summary.pushed)
        assertEquals(0, remote.loads)
        assertEquals(0, remote.saves)
    }

    /** 「只拉了远端」不能算作推送（Synchronized.wroteRemote=false）。 */
    @Test
    fun pushAllPending_pullOnlyIsNotCountedAsPush() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val staleMirror = rec(0.3, 30, "2026-01-01T00:00:00Z")
        seed(root, base, staleMirror, mirrorMtime = 1_000_000L)
        val remote = MemoryRemote(rec(0.9, 90, "2026-01-21T00:00:00Z"))
        val coordinator = coordinator(root, remote)

        val summary = coordinator.pushAllPending(listOf(book()))

        assertEquals(0, summary.pushed)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
    }

    // ---------------------------------------------- P1-1（镜像丢失的信任面）

    /**
     * P1-1：镜像文件丢失、baseline 仍在时，手动同步（卡片菜单 / syncNow）不能把
     * `stubRecord`（只有书架 progress、page/locator=null、updatedAt=1970）当成本机改动
     * 推上去 —— 旧实现会把远端 page/locator 清空。
     */
    @Test
    fun syncNow_missingMirrorWithBaseline_doesNotClearRemotePageOrLocator() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = null) // 只剩 baseline：镜像被外部删掉 / 上次写失败
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.syncNow(book().copy(progress = 0.9))

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertFalse((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals("不得清空远端", 0, remote.saves)
        assertEquals(90, remote.current!!.page)
        assertEquals("page:90", remote.current!!.locator)
        // 镜像按 baseline 重建（含 page/locator），而不是留一份 stub。
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
        assertEquals(90, readMirror(root)!!.page)
        assertEquals("page:90", readMirror(root)!!.locator)
    }

    /** 收紧 P1-1 不能误伤首同步：既无镜像也无 baseline 时仍按远端/合并收敛。 */
    @Test
    fun syncNow_noMirrorAndNoBaseline_convergesInsteadOfClobberingRemote() = runBlocking {
        val root = tempRoot()
        val remoteRecord = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.syncNow(book().copy(progress = 0.1))

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
    }

    // ------------------------------------------- P1-2（baseline/pending 写失败）

    /**
     * P1-2：baseline 写入失败必须被识别。旧实现只判 `readBaseline != null`，而保留分支
     * 必然已有旧 baseline —— 写失败也会「确认通过」，随后 touch 用旧基线 mtime 比较也
     * 通过，下一轮凭旧基线判成一次本不该有的冲突。
     */
    @Test
    fun pullRecords_baselineWriteFailureIsNotConfirmed() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remoteRecord = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)
        val baseDir = baselineFile(root).parentFile!!
        assertTrue(baseDir.setWritable(false))

        val pull = try {
            coordinator.pullRecords(listOf(book()))
        } finally {
            baseDir.setWritable(true)
        }

        assertEquals(1, pull.failed)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        // baseline 停在旧值：没有被当成「已推进」。
        assertEquals(0.4, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(0.95, readMirror(root)!!.progress, 0.0)
        assertEquals(0.95, meta(root).readPending(bookKey)!!.record.progress, 0.0)

        // 下一轮：baseline 没推进，planner 会看到「两端都改」→ 一次显式冲突（用户可择），
        // 但本机 0.95 与 pending 都还在，既不静默覆盖远端也不丢本地这一页。
        // 与旧实现的差别是：上一轮已经如实上报「未确认」（failed=1 + NOT_SYNCED），
        // 而不是假装成功、让用户在毫无提示的情况下撞见冲突。
        val outcome = coordinator.syncNow(book(), automatic = true)
        assertTrue("baseline 未推进时两端都改应显式冲突", outcome is SyncOutcome.Conflict)
        assertEquals(0.95, meta(root).readPending(bookKey)!!.record.progress, 0.0)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(0, remote.saves)
    }

    /** P1-2 同类：pending 写失败不能被当成「已暂存」，此时不得推进 baseline。 */
    @Test
    fun pullRecords_pendingWriteFailureDoesNotAdvanceBaseline() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        // pending 路径被目录占住：readPending 仍是 null，writePending 无法落盘。
        val pendingPath = File(
            File(root, "Records/SyncMeta/$namespace/pending"),
            FileSyncMetaStore.fileName(bookKey) + ".json",
        )
        pendingPath.mkdirs()
        File(pendingPath, "occupied").writeText("x")
        val remoteRecord = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.failed)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        assertEquals("暂存失败时 baseline 不能推进", 0.4, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(0.95, readMirror(root)!!.progress, 0.0)
        assertNull(meta(root).readPending(bookKey))
        assertEquals(0, remote.saves)
    }

    // --------------------------------------------- P1-3（pullRecords 与 planner 同口径）

    /**
     * P1-3：同秒（或本机时钟慢）的真实本机翻页在 pullRecords 里也必须保留。
     * 旧实现要求 `mirror.updatedAt > remote.updatedAt`，同秒会被判成「不更新」→ 远端
     * 整份覆盖，丢掉本机这一页（planner 那边已经按 mtime 证据改过，这里漏了）。
     */
    @Test
    fun pullRecords_sameSecondLocalProgressIsKeptAndPushed() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val sameSecond = "2026-01-21T00:00:00Z"
        val localMirror = rec(0.95, 95, sameSecond)
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remoteRecord = rec(0.9, 90, sameSecond) // 与镜像同一秒
        val remote = MemoryRemote(remoteRecord)
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        var applied: BookRecord? = null
        val pull = coordinator.pullRecords(listOf(book())) { _, record -> applied = record }

        assertEquals(1, pull.pulled)
        assertEquals("同秒本机进度不能被远端覆盖", 0.95, readMirror(root)!!.progress, 0.0)
        assertEquals(0.95, applied!!.progress, 0.0)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)

        val push = coordinator.pushAllPending(listOf(book()))
        assertEquals(1, push.pushed)
        assertEquals(0.95, remote.current!!.progress, 0.0)
    }

    // ------------------------------------------- P0-1（flush 不再等 bookLock）

    /**
     * P0-1：退出 flush **不再等待** pullRecords 的 bookLock（旧契约已废弃）。
     *
     * 旧实现用 `runBlocking { bookLock.withLock { ... } }` 串行 flush 与 pull：NAS 睡眠时
     * 后台同步持锁 30–300s，onDispose / ON_STOP 在**主线程**被挂住 → Input dispatching
     * timed out（ANR）；且被杀时镜像与 pending 都还没写，恰好丢掉这次要保的那一页。
     *
     * 新语义：flush 在调用线程同步落盘（KB 级原子写，0–2ms），不碰任何协程锁。与 pull 的
     * 交叉改由**写入代次**判决 —— pull 在 SMB 读之前取号，flush 写入推进代次，pull 写回前
     * 发现号变了就放弃本轮写（那份内容 + pending 会在下一轮被推送）。最终盘上仍是退出页 0.96。
     *
     * 交错：pull 读到 0.95 并准备重写 mirror/pending；flush 写入退出页 0.96。
     */
    @Test
    fun flushDuringPull_doesNotWaitForBookLockAndStillKeepsNewestPage() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        val localMirror = rec(0.95, 95, "2026-01-22T00:00:00Z")
        seed(root, base, localMirror, mirrorNewerThanBaseline = true)
        val remoteRecord = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val remote = MemoryRemote(remoteRecord).apply {
            loadGate = CompletableDeferred()
            // drain 的远端写永不确认：让 pending 停在 flush 写下的那份，便于断言。
            gate = CompletableDeferred()
        }
        val modified = Instant.parse(remoteRecord.updatedAt).toEpochMilli() + 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = coordinator(root, remote, modified, scope = scope)

        val pull = scope.async { coordinator.pullRecords(listOf(book())) }
        // pull 已拿到 bookLock 并挂在远端读上。
        withTimeout(2_000) { remote.loadStarted.await() }

        val flushDone = java.util.concurrent.CountDownLatch(1)
        val flushThread = Thread {
            coordinator.enqueueSave(book(), rec(0.96, 96, "2026-01-22T00:00:05Z"), flush = true)
            flushDone.countDown()
        }
        flushThread.start()
        // P0-1（旧契约已废弃）：旧断言要求「flush 必须等 bookLock、400ms 内完不成」——
        // 那正是主线程 ANR 的来源。新语义：flush 立刻落盘，不碰协程锁。
        assertTrue(
            "P0-1 新契约：退出 flush 必须立刻落盘，不能等 pullRecords 的 bookLock（否则主线程 ANR）",
            flushDone.await(400, java.util.concurrent.TimeUnit.MILLISECONDS),
        )

        remote.loadGate!!.complete(Unit)
        withTimeout(5_000) { pull.await() }
        assertTrue(
            "pull 释放锁后 flush 必须完成",
            flushDone.await(5_000, java.util.concurrent.TimeUnit.MILLISECONDS),
        )
        flushThread.join(5_000)
        scope.cancel()

        assertEquals("退出页不能被 pull 的旧快照覆盖", 0.96, readMirror(root)!!.progress, 0.0)
        val pending = meta(root).readPending(bookKey)
        assertNotNull(pending)
        assertEquals(0.96, pending!!.record.progress, 0.0)
    }

    // ------------------------------------------- 同步结束后的状态对账（防残留未同步）

    /**
     * 指纹未变（服务器文件 mtime 在基线时间之后 2 秒容忍窗内）的已一致书：
     * pull 必须显式落成「已同步」，不能因为跳过就什么都不发布。
     *
     * 对应 iOS「state 默认 notSynced + pull 跳过指纹未变的书」的 Android 变体：
     * 卡片图标由 `_ui[book.id]` 驱动，一旦这里留着一条过期的 NOT_SYNCED，用户
     * 同步完成后仍然看到「未同步」。
     */
    @Test
    fun pullRecords_unchangedFingerprintPublishesUpToDateWhenConsistent() = runBlocking {
        val root = tempRoot()
        val base = rec(0.5, 50, "2026-01-20T00:00:00Z")
        // 镜像与基线内容一致：本机没有待推送改动。
        seed(root, base, mirror = base)
        val remote = MemoryRemote(base)
        // 服务器 mtime 比基线记录时间早 5 秒（跨设备时钟偏差）：AND-P1-07 之后
        // 判定只比上一轮枚举的 (modified, size)，与设备时钟无关。
        val modified = Instant.parse(base.updatedAt).toEpochMilli() - 5_000L
        val coordinator = coordinator(root, remote, modified)

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(0, pull.pulled)
        assertEquals(0, pull.failed)
        assertEquals("指纹未变不能逐本读", 0, remote.loads)
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)
    }

    /**
     * 冷启动 `seed()` 标出的 NOT_SYNCED，若这次推送其实已经落盘并推进了基线
     * （handle 的状态发布被后到的 seed 覆盖 / 进程内竞态），pull 跳过这本书时
     * 必须按磁盘证据把它对账回「已同步」，不能让图标永久残留。
     */
    @Test
    fun pullRecords_clearsStaleNotSyncedOnceBaselineMatchesMirror() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val pushed = rec(0.9, 90, "2026-01-21T00:00:00Z")
        // 冷启动：镜像已是推送后的内容，基线还是旧的 → seed 标 NOT_SYNCED。
        seed(root, base, pushed, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(pushed)
        val modified = Instant.parse(pushed.updatedAt).toEpochMilli() - 5_000L
        // Unconfined：seed 的 launch 立即执行完，测试不用轮询。
        val coordinator = coordinator(
            root,
            remote,
            modified,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()

        coordinator.seed(listOf(book()))
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)

        // 推送已落盘：基线推进到这份内容（UI 发布丢失）。
        meta(root).writeBaseline(bookKey, pushed)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(0, pull.pulled)
        assertEquals(0, remote.loads)
        assertEquals(BookSyncState.UP_TO_DATE, coordinator.stateOf("book-1")?.state)
    }

    /** 指纹未变但镜像比基线新：本机有未推送改动 → 必须保持「未同步（待推送）」。 */
    @Test
    fun pullRecords_unchangedFingerprintKeepsNotSyncedForUnpushedLocalChanges() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val local = rec(0.6, 60, "2026-01-22T00:00:00Z")
        seed(root, base, local, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val modified = Instant.parse(base.updatedAt).toEpochMilli() - 5_000L
        val coordinator = coordinator(root, remote, modified)

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(0, pull.pulled)
        assertEquals(0, remote.loads)
        assertEquals(BookSyncState.NOT_SYNCED, coordinator.stateOf("book-1")?.state)
        assertNotNull("待推送状态必须能解释为什么", coordinator.stateOf("book-1")?.reason)
    }

    /** 本轮远端读取失败 → 卡片如实显示「失败」，不能沿用旧的未同步/空白状态。 */
    @Test
    fun pullRecords_remoteReadFailurePublishesFailedState() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val offline = object : SidecarRemote {
            override suspend fun loadRecord(bookKey: String): BookRecord? =
                throw java.io.IOException("timeout")
            override suspend fun saveRecord(input: BookRecord) =
                throw java.io.IOException("timeout")
        }
        val coordinator = coordinator(root, offline)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(1, pull.failed)
        assertEquals(BookSyncState.FAILED, coordinator.stateOf("book-1")?.state)
    }

    /** 本机与服务器都没有记录：不建状态、不画图标（未同步只用于「有改动没推」）。 */
    @Test
    fun pullRecords_noRecordAnywhereLeavesNoBadge() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null)
        val coordinator = coordinator(root, remote)

        val pull = coordinator.pullRecords(listOf(book()))

        assertEquals(0, pull.pulled)
        assertEquals(0, pull.failed)
        assertNull("无记录的书不应有同步状态", coordinator.stateOf("book-1"))
    }

    /** 对账只修过期状态：用户还没选的冲突快照（含两份记录）必须原样保留。 */
    @Test
    fun pullRecords_reconcileKeepsConflictSnapshot() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val local = rec(0.6, 60, "2026-01-22T00:00:00Z")
        seed(root, base, local, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(rec(0.8, 80, "2026-01-25T00:00:00Z"))
        val modified = Instant.parse("2026-01-25T00:00:00Z").toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        val outcome = coordinator.syncNow(book(), automatic = true)
        assertTrue("两端都改且标量不同 → 冲突", outcome is SyncOutcome.Conflict)
        assertEquals(BookSyncState.CONFLICT, coordinator.stateOf("book-1")?.state)
        assertNotNull(coordinator.stateOf("book-1")?.conflict)

        coordinator.pullRecords(listOf(book()))

        assertEquals(BookSyncState.CONFLICT, coordinator.stateOf("book-1")?.state)
        assertNotNull("冲突弹窗的两份记录不能被对账清掉", coordinator.stateOf("book-1")?.conflict)
    }

    // --------------------------------------- 跨端进度一致（服务器进度应用回书架）

    /**
     * 开书采纳服务器进度后，必须通过 `onApplied` 回写书架：详情页/书库显示 66%，
     * 阅读器也按同一份记录落页。本机 books 表的 2% 不能留着（本机 updatedAt 更新也不行）。
     */
    @Test
    fun prepareOnOpen_appliesServerProgressToShelfCallback() = runBlocking {
        val root = tempRoot()
        val local = rec(0.02, 2, "2026-02-01T00:00:00Z")
        seed(root, base = local, mirror = local, mirrorNewerThanBaseline = true)
        val remoteRecord = rec(0.6553, 154, "2026-01-15T00:00:00Z")
        val remote = MemoryRemote(remoteRecord)
        var applied: BookRecord? = null
        val coordinator = coordinator(root, remote, onApplied = { _, record -> applied = record })

        val outcome = coordinator.prepareOnOpen(book().copy(progress = 0.02))

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertEquals(0.6553, (outcome as SyncOutcome.Synchronized).record.progress, 0.0)
        assertEquals("开书后书架必须采用服务器进度", 0.6553, applied!!.progress, 0.0)
        assertEquals(154, applied.page)
        assertEquals("开书不写远端", 0, remote.saves)
    }

    /**
     * 指纹未变（本轮枚举的 modified/size 与上一轮相同）也要防书架漂移：
     * baseline 已经是服务器 66%，但 books 表停在 2% 时，不读远端、不写盘，
     * 直接把 baseline 交给 onPulled 回写书架，否则列表永远显示 2%。
     */
    @Test
    fun pullRecords_unchangedFingerprintStillAppliesBaselineToShelf() = runBlocking {
        val root = tempRoot()
        val base = rec(0.6553, 154, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val remote = MemoryRemote(base)
        val modified = Instant.parse(base.updatedAt).toEpochMilli() + 1_000L
        val coordinator = coordinator(root, remote, modified)

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()

        var applied: BookRecord? = null
        val pull = coordinator.pullRecords(listOf(book().copy(progress = 0.02))) { _, record ->
            applied = record
        }

        assertEquals("指纹未变不应逐本读远端", 0, remote.loads)
        assertEquals(0, pull.pulled)
        assertEquals(0, pull.failed)
        assertEquals("baseline 的服务器进度必须回写书架", 0.6553, applied!!.progress, 0.0)
        assertEquals(154, applied.page)
        // 只回写书架：镜像/基线保持原样，没有远端写入。
        assertEquals(0.6553, readMirror(root)!!.progress, 0.0)
        assertEquals(0.6553, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertEquals(0, remote.saves)
    }

    /** 书架进度已与 baseline 一致 → 不做多余回写（避免每轮同步反复刷新书架）。 */
    @Test
    fun pullRecords_unchangedFingerprintWithMatchingShelfDoesNotReapply() = runBlocking {
        val root = tempRoot()
        val base = rec(0.6553, 154, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val remote = MemoryRemote(base)
        val modified = Instant.parse(base.updatedAt).toEpochMilli() + 1_000L
        val coordinator = coordinator(root, remote, modified)

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()

        var applied: BookRecord? = null
        val pull = coordinator.pullRecords(listOf(book().copy(progress = 0.6553))) { _, record ->
            applied = record
        }

        assertEquals(0, remote.loads)
        assertEquals(0, pull.pulled)
        assertNull("进度一致时不应回写", applied)
    }

    /**
     * 服务器副本比 baseline 还旧（不回退进度），但 baseline 与书架不一致时同样要回写：
     * 书架落后于已知的服务器进度，列表不能继续显示旧百分比。
     */
    @Test
    fun pullRecords_remoteOlderThanBaselineStillAppliesBaselineToShelf() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val staleRemote = rec(0.3, 30, "2026-01-10T00:00:00Z")
        val remote = MemoryRemote(staleRemote)
        val modified = Instant.parse(base.updatedAt).toEpochMilli() + 10_000L
        val coordinator = coordinator(root, remote, modified)

        var applied: BookRecord? = null
        val pull = coordinator.pullRecords(listOf(book().copy(progress = 0.02))) { _, record ->
            applied = record
        }

        assertEquals(1, remote.loads)
        assertEquals(0, pull.pulled)
        assertEquals("不回退到旧远端，仍以 baseline 回写书架", 0.9, applied!!.progress, 0.0)
        assertEquals(0.9, readMirror(root)!!.progress, 0.0)
        assertEquals(0, remote.saves)
    }

    // ================================================= P0-1 不变量（flush 不再等 bookLock）

    /**
     * I4 纯函数部分：只有盘上记录**严格更新**时才拦截写入。
     * 解析失败不阻止新内容落盘（宁可写，也不能因为一条坏时间戳永久卡住进度）。
     */
    @Test
    fun mirrorSupersedesOnlyWhenDiskIsStrictlyNewer() {
        val older = rec(0.5, 50, "2026-01-20T00:00:00Z")
        val newer = rec(0.9, 90, "2026-01-21T00:00:00Z")
        val coordinator = coordinator(tempRoot(), MemoryRemote())

        assertFalse("盘上没有记录 → 不拦截", coordinator.mirrorSupersedes(null, newer))
        assertTrue("盘上更新 → 拦截", coordinator.mirrorSupersedes(newer, older))
        assertFalse("盘上更旧 → 允许写入", coordinator.mirrorSupersedes(older, newer))
        assertFalse("同一时刻 → 允许写入", coordinator.mirrorSupersedes(newer, newer))
        assertFalse(
            "时间戳不可解析 → 允许写入",
            coordinator.mirrorSupersedes(older.copy(updatedAt = "not-a-date"), newer),
        )
    }

    /**
     * I9 / I12：退出 flush 在**调用线程**同步落盘，不等 SMB、不等协程锁。
     *
     * 远端两个闸门全程挂住（模拟 NAS 睡眠 / SMB 往返 60s）。旧实现在这里 `runBlocking`
     * 等 bookLock，主线程被挂住 → ANR。新实现必须毫秒级返回，且镜像与 pending 已在盘上。
     */
    @Test
    fun flushReturnsImmediatelyWithoutTouchingSMB() = runBlocking {
        val root = tempRoot()
        val base = rec(0.5, 50, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val remote = MemoryRemote(base).apply {
            loadGate = CompletableDeferred()
            gate = CompletableDeferred()
        }
        val coordinator = coordinator(root, remote, null)

        val startedAt = System.nanoTime()
        coordinator.enqueueSave(book(), rec(0.6, 60, "2026-01-22T00:00:00Z"), flush = true)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000

        assertTrue(
            "P0-1：退出 flush 必须立即返回（实测 ${elapsedMs}ms），不能等 SMB / 协程锁",
            elapsedMs < 20,
        )
        assertEquals("镜像必须已落盘", 0.6, readMirror(root)!!.progress, 0.0)
        assertNotNull("pending 必须已落盘（下次前台重试）", meta(root).readPending(bookKey))
        // 注意：不断言 `remote.loads == 0`。flush 返回后异步 drain 会立刻发起 SMB 读 ——
        // 那是设计意图（flush 只保证「落盘 + 不阻塞」，远端推送仍走后台）。
        // 这条用例只锁「不阻塞」和「返回时已落盘」两件事。
    }

    /**
     * I4 端到端：用一条 `updatedAt` 更旧的记录 flush，不能把盘上更新的镜像覆盖掉
     * （典型：perform 拿到锁后 SMB 走了 60s，期间用户退出写了更新的一页）。
     */
    @Test
    fun flushWithOlderRecordDoesNotClobberNewerMirror() = runBlocking {
        val root = tempRoot()
        val newer = rec(0.96, 96, "2026-01-22T00:00:05Z")
        seed(root, newer, mirror = newer)
        val coordinator = coordinator(root, MemoryRemote(newer), null)

        coordinator.enqueueSave(book(), rec(0.50, 50, "2026-01-22T00:00:00Z"), flush = true)

        assertEquals("更旧的记录不能覆盖更新镜像", 0.96, readMirror(root)!!.progress, 0.0)
    }

    /**
     * I7：同一本书并发 flush 只留「最新一份」，且文件永远可解析（原子替换，无半份 JSON）。
     */
    @Test
    fun concurrentFlushKeepsNewestRecordAndParseableFile() = runBlocking {
        val root = tempRoot()
        val base = rec(0.0, 0, "2026-01-20T00:00:00Z")
        seed(root, base, mirror = base)
        val coordinator = coordinator(root, MemoryRemote(base), null)

        val threads = (1..8).map { i ->
            Thread {
                coordinator.enqueueSave(
                    book(),
                    rec(i / 10.0, i * 10, "2026-01-22T00:00:0${i}Z"),
                    flush = true,
                )
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(5_000) }

        val mirror = readMirror(root)
        assertNotNull("并发写后文件必须仍可解析（不能出现半份 JSON）", mirror)
        assertEquals("最终必须是 updatedAt 最大的那一份", 0.8, mirror!!.progress, 0.0)
    }

    // ============================================ P1-2（drain 的镜像写回与 perform 同锁 / 同代次）

    /**
     * 「读远端 → 写远端」窗口内另一台设备抢写：第 2 次 [loadRecord] 起返回 [other]。
     * 用来稳定复现 `guardedSave` 的 compare-before-write 失败（Stale）。
     */
    private class RacedWriteRemote(
        private val base: BookRecord,
        private val other: BookRecord,
    ) : SidecarRemote {
        var loads = 0
        var saves = 0
        var current: BookRecord = base

        override suspend fun loadRecord(bookKey: String): BookRecord? {
            loads += 1
            if (loads >= 2) current = other
            return current
        }

        override suspend fun saveRecord(input: BookRecord) {
            saves += 1
            current = input
        }
    }

    /**
     * P1-2：drain 的镜像写回必须与 perform 的「读改写」同一条代次判决。
     *
     * 场景：第 12 页的推送正在 SMB 往返（`saveRecord` 被闸门挂住），用户又翻到第 13 页
     * ——非 flush 保存会立刻落镜像（设计如此，不等 bookLock）。此时若 handle 在锁外
     * 用第 12 页那份 outcome 回写镜像，它带的 `updatedAt` 是「推送时刻」（比用户翻页
     * 时更新），`mirrorSupersedes` 的时间戳守卫拦不住，第 13 页会被抹成第 12 页；
     * 队列已 remove、非 flush 路径又没有 pending，进程被杀后无从恢复。
     *
     * 断言点放在 `onApplied` 回调里：`handle` 的旧实现在回调**之前**写镜像，
     * 所以回调里读到盘上的就是「这一轮同步结束时用户手上有没有那一页」。
     */
    @Test
    fun drainMirrorWriteBackKeepsPageSavedDuringSmbRoundTrip() = runBlocking {
        val root = tempRoot()
        val base = rec(0.10, 10, "2026-01-01T00:00:00Z")
        seed(root, base, base)
        val remote = MemoryRemote(base).apply { gate = CompletableDeferred() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val seenAtApply = AtomicReference<Double?>(null)
        val coordinator = coordinator(root, remote, scope = scope, onApplied = { _, _ ->
            seenAtApply.compareAndSet(null, readMirror(root)?.progress)
        })

        // 第 12 页入队并开始推送（flush 绕过 1.2s 防抖），SMB 写被闸门挂住。
        coordinator.enqueueSave(book(), rec(0.42, 42, "2026-01-02T00:00:00Z"), flush = true)
        withTimeout(2_000) { remote.saveStarted.await() }

        // 用户在这段时间里翻到第 13 页（非 flush：立即落镜像）。
        coordinator.enqueueSave(book(), rec(0.43, 43, "2026-01-02T00:00:01Z"), flush = false)
        assertEquals("并发翻页必须立即落镜像", 0.43, readMirror(root)!!.progress, 0.0)

        remote.gate!!.complete(Unit)
        withTimeout(2_000) {
            while (seenAtApply.get() == null) delay(5)
        }

        assertEquals(
            "drain 的镜像写回不许覆盖 SMB 往返期间新落盘的第 13 页",
            0.43,
            seenAtApply.get()!!,
            0.0,
        )
        scope.cancel()
    }

    // ================================================= P1-3（Stale 重试保留本页）

    /**
     * P1-3：`guardedSave` 判 Stale（另一台设备在「读远端 → 写远端」窗口内写了同一本书）后，
     * 重试必须**保留本机的进度/页码**，不能整份换成远端。
     *
     * 旧实现 `local = outcome.record`：重试时 local == remote，planner 判 UpToDate →
     * `commitSynced(远端)` 覆写 baseline、清 pending，镜像与书架都退回对方那一页 ——
     * 用户看到「同步成功，进度却退了一页」，且这一页永久丢失。
     *
     * 这里对方只加了一个书签（标量没动），所以正确行为是「集合并集 + 本机标量」的 Push：
     * 第 42 页推上去，对方的书签也不丢。
     */
    @Test
    fun staleRetryKeepsLocalPageInsteadOfReplacingWholeRecord() = runBlocking {
        val root = tempRoot()
        val base = rec(0.10, 10, "2026-01-01T00:00:00Z")
        // 本机镜像：用户刚读到第 42 页（晚于 baseline）。
        val local = rec(0.42, 42, "2026-01-02T00:00:00Z")
        seed(root, base, local, mirrorNewerThanBaseline = true)
        // 对方在窗口内写入了同一个记录 + 一个新书签。
        val other = base.copy(bookmarks = listOf(bookmark("bm-other")))

        val remote = RacedWriteRemote(base, other)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.syncNow(book())

        assertEquals("Stale 后必须真的重试一次（首读 + 判写 + 重读 + 写入确认）", 4, remote.loads)
        assertEquals(1, remote.saves)
        assertTrue("重试必须收敛为已同步", outcome is SyncOutcome.Synchronized)
        assertEquals("本机第 42 页必须推上去，不能被对方第 10 页替换", 0.42, remote.current.progress, 0.0)
        assertEquals(42, remote.current.page)
        assertEquals("镜像必须仍是本机第 42 页", 0.42, readMirror(root)!!.progress, 0.0)
        assertEquals("baseline 必须记本机第 42 页", 0.42, meta(root).readBaseline(bookKey)!!.progress, 0.0)
        assertNull("成功同步后不能残留 pending", meta(root).readPending(bookKey))
        assertEquals(
            "对方在窗口内加的书签不能丢（集合走并集）",
            1,
            remote.current.bookmarks.count { it.id == "bm-other" },
        )
    }

    // ======================================= 同步状态收敛（IN_PROGRESS 不许永久残留）

    /** 测试夹具：把协调器状态强制设成指定 RecordSyncUi（模拟历史遗留 / 竞态遗留的 IN_PROGRESS）。 */
    private fun forceUiState(coordinator: RecordSyncCoordinator, bookId: String, ui: RecordSyncUi) {
        val method = RecordSyncCoordinator::class.java.getDeclaredMethod(
            "publish",
            String::class.java,
            RecordSyncUi::class.java,
        )
        method.isAccessible = true
        method.invoke(coordinator, bookId, ui)
    }

    /**
     * 未预期异常（例：加密配置读取 / 远端构造抛错）此前会直接从 `perform` 冒出 drain
     * 协程：worker 死在 IN_PROGRESS、`workers` 仍留着已结束的 Job，之后这本书保存不再
     * 拉起新 worker，pull 对账又把 IN_PROGRESS 当「同步器在跑」跳过 —— 卡片一直转圈且
     * 进度永不再同步。修复后：落 FAILED 终态 + 清掉 worker，下一次保存可重新同步成功。
     */
    @Test
    fun drainUnexpectedExceptionPublishesFailedAndCleansWorkerForNextSave() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var broken = true
        val applied = mutableListOf<Double>()
        val coordinator = coordinator(
            root,
            remote,
            scope = scope,
            password = { if (broken) throw IllegalStateException("keystore unavailable") else "" },
            onApplied = { _, record -> synchronized(applied) { applied += record.progress } },
        )
        val b = book()

        coordinator.enqueueSave(b, rec(0.2, 2, "2026-01-01T00:00:02Z"), flush = true)
        withTimeout(3_000) {
            while (coordinator.stateOf(b.id)?.state != BookSyncState.FAILED) delay(5)
        }
        val failed = coordinator.stateOf(b.id)!!
        assertTrue(
            "异常原因必须写进可见状态：${failed.reason}",
            failed.reason.orEmpty().contains("keystore unavailable"),
        )
        assertTrue("本机镜像已落盘，远端装配失败不能丢这一页", 0.2 == readMirror(root)!!.progress)

        broken = false
        coordinator.enqueueSave(b, rec(0.9, 9, "2026-01-01T00:00:09Z"), flush = true)
        withTimeout(3_000) {
            while (coordinator.stateOf(b.id)?.state != BookSyncState.UP_TO_DATE) delay(5)
        }
        assertEquals("worker 必须被清掉，下一次保存能重新拉起并推上去", 0.9, remote.current?.progress ?: 0.0, 0.0)
        assertEquals(0.9, synchronized(applied) { applied.last() }, 0.0)
        scope.cancel()
    }

    /**
     * 协程取消（作用域关闭）不是同步失败：worker 被取消后状态必须从 IN_PROGRESS 落到
     * 「未同步，稍后重试」，不能留在转圈态。旧实现没有 finally，取消后 IN_PROGRESS 永久残留。
     */
    @Test
    fun drainCancellationClearsInProgressInsteadOfStuckSpinner() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null).apply { loadGate = CompletableDeferred() }
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        val coordinator = coordinator(root, remote, scope = scope)
        val b = book()

        coordinator.enqueueSave(b, rec(0.2, 2, "2026-01-01T00:00:02Z"), flush = true)
        withTimeout(2_000) { remote.loadStarted.await() }
        withTimeout(2_000) {
            while (coordinator.stateOf(b.id)?.state != BookSyncState.IN_PROGRESS) delay(5)
        }

        job.cancel()
        withTimeout(2_000) {
            while (coordinator.stateOf(b.id)?.state == BookSyncState.IN_PROGRESS) delay(5)
        }
        val after = coordinator.stateOf(b.id)!!
        assertEquals(BookSyncState.NOT_SYNCED, after.state)
        assertTrue("原因要能提示稍后重试：${after.reason}", after.reason.orEmpty().contains("中断"))
    }

    /**
     * P2-2：worker 先 publish(IN_PROGRESS) 再等 bookLock；若在等锁期间被取消，
     * 旧实现绕过 performAndHandle 的取消兜底，状态永久停在 IN_PROGRESS。
     */
    @Test
    fun cancellationWhileWaitingForBookLockClearsInProgressInsteadOfStuckSpinner() = runBlocking {
        val root = tempRoot()
        val base = rec(0.66, 66, "2026-01-01T00:00:00Z")
        seed(root, base, base)
        val remote = MemoryRemote(base).apply { loadGate = CompletableDeferred() }
        val modified = Instant.parse(base.updatedAt).toEpochMilli() + 10_000L
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        val coordinator = coordinator(root, remote, modified = modified, scope = scope)
        val b = book().copy(progress = 0.66)

        // pullRecords 占住 bookLock 并挂在远端读上。
        val pullScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pull = pullScope.async { coordinator.pullRecords(listOf(b)) }
        withTimeout(2_000) { remote.loadStarted.await() }

        // enqueueSave 拉起 worker：它 publish(IN_PROGRESS) 后阻塞在 bookLock 等待上。
        coordinator.enqueueSave(b, rec(0.7, 70, "2026-01-01T00:00:07Z"), flush = true)
        withTimeout(2_000) {
            while (coordinator.stateOf(b.id)?.state != BookSyncState.IN_PROGRESS) delay(5)
        }
        delay(50) // 让 worker 走到 bookLock.lock() 挂起（远端读仍被 loadGate 挂住）

        job.cancel()
        withTimeout(2_000) {
            while (coordinator.stateOf(b.id)?.state == BookSyncState.IN_PROGRESS) delay(5)
        }
        val after = coordinator.stateOf(b.id)!!
        assertEquals(
            "等 bookLock 期间取消也必须收敛成 NOT_SYNCED，不能停在 IN_PROGRESS",
            BookSyncState.NOT_SYNCED,
            after.state,
        )
        assertTrue("原因要能提示稍后重试：${after.reason}", after.reason.orEmpty().contains("中断"))

        pullScope.cancel()
        remote.loadGate?.complete(Unit)
        runCatching { withTimeout(2_000) { pull.await() } }
        Unit
    }

    /**
     * `handle` 的书架回写回调抛错：旧实现从 handle 直接冒出 drain worker → 状态永远
     * IN_PROGRESS。修复后落 FAILED（不谎报 UP_TO_DATE），worker 被清掉可继续重试。
     */
    @Test
    fun drainOnAppliedFailurePublishesFailedInsteadOfStuckInProgress() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val attempts = AtomicInteger(0)
        val coordinator = coordinator(root, remote, scope = scope, onApplied = { _, _ ->
            attempts.incrementAndGet()
            throw IllegalStateException("shelf write failed")
        })
        val b = book()

        coordinator.enqueueSave(b, rec(0.3, 3, "2026-01-01T00:00:03Z"), flush = true)
        withTimeout(3_000) {
            while (coordinator.stateOf(b.id)?.state != BookSyncState.FAILED) delay(5)
        }
        val failed = coordinator.stateOf(b.id)!!
        assertTrue("原因要指明回写书架失败：${failed.reason}", failed.reason.orEmpty().contains("回写书架失败"))
        assertEquals("远端已写入的记录必须保留", 0.3, remote.current?.progress ?: 0.0, 0.0)

        coordinator.enqueueSave(b, rec(0.5, 5, "2026-01-01T00:00:05Z"), flush = true)
        withTimeout(3_000) { while (attempts.get() < 2) delay(5) }
        scope.cancel()
    }

    /**
     * `syncNow`（手动同步 / 推送扫描入口）遇到 `perform` 外层的未预期异常时，旧实现
     * 直接把异常抛给调用方（UI 协程崩溃、状态不收敛）；修复后返回 `SyncOutcome.Failed`
     * 并把状态落成 FAILED。
     */
    @Test
    fun syncNowUnexpectedExceptionReturnsFailedInsteadOfThrowing() = runBlocking {
        val root = tempRoot()
        val remote = MemoryRemote(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = coordinator(
            root,
            remote,
            scope = scope,
            password = { throw IllegalStateException("keystore unavailable") },
        )
        val b = book()

        val outcome = coordinator.syncNow(b)

        assertTrue("未预期异常必须收敛成 SyncOutcome.Failed", outcome is SyncOutcome.Failed)
        val ui = coordinator.stateOf(b.id)!!
        assertEquals(BookSyncState.FAILED, ui.state)
        assertTrue(ui.reason.orEmpty().contains("keystore unavailable"))
        scope.cancel()
    }

    /**
     * pull 对账不能永远跳过 IN_PROGRESS：没有存活 worker 的 IN_PROGRESS 是 worker 异常 /
     * 取消退出后的遗留转圈态，必须按磁盘证据重算（这里镜像==基线 → UP_TO_DATE）。
     */
    @Test
    fun pullRecordsReconcileHealsStaleInProgressWithoutWorker() = runBlocking {
        val root = tempRoot()
        val base = rec(0.66, 66, "2026-01-01T00:00:00Z")
        seed(root, base, base)
        val modified = Instant.parse(base.updatedAt).toEpochMilli()
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote, modified = modified)

        // AND-P1-07：先用当前枚举种子上一轮指纹（服务器记录未变 → 本轮不该逐本读）。
        coordinator.primeServerStampsForTests()
        val b = book().copy(progress = 0.66)

        forceUiState(coordinator, b.id, RecordSyncUi(BookSyncState.IN_PROGRESS))
        val pull = coordinator.pullRecords(listOf(b))

        assertEquals(0, pull.pulled)
        assertEquals(
            "无 worker 的 IN_PROGRESS 必须被对账收敛成终态，不能一直转圈",
            BookSyncState.UP_TO_DATE,
            coordinator.stateOf(b.id)?.state,
        )
    }

    /**
     * 冷启动 `seed` 只允许保留「有存活 worker」的 IN_PROGRESS：旧实现无条件保留
     * IN_PROGRESS，若 worker 已死（异常 / 取消），种子扫描不会清掉它 → 永久转圈。
     */
    @Test
    fun seedDoesNotKeepStaleInProgressWithoutWorker() = runBlocking {
        val root = tempRoot()
        val mirror = rec(0.42, 42, "2026-01-01T00:00:00Z")
        seed(root, base = null, mirror = mirror)
        val remote = MemoryRemote(null)
        val coordinator = coordinator(root, remote)
        val b = book()

        forceUiState(coordinator, b.id, RecordSyncUi(BookSyncState.IN_PROGRESS))
        coordinator.seed(listOf(b))
        withTimeout(2_000) {
            while (coordinator.stateOf(b.id)?.state == BookSyncState.IN_PROGRESS) delay(5)
        }

        assertEquals(
            "没有存活 worker 的 IN_PROGRESS 必须按磁盘证据重算成未同步",
            BookSyncState.NOT_SYNCED,
            coordinator.stateOf(b.id)?.state,
        )
    }
}
