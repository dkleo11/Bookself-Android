package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.FakeSharedPreferences
import com.leo.bookself.services.FileSyncMetaStore
import com.leo.bookself.services.PendingEdit
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.SidecarRemote
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SyncOutcome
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

/**
 * 真实协调器链路（无 Robolectric）：
 *  - pullRecords 写 mirror 后 prepareOnOpen 不得把旧进度回推（P0-1 残留）；
 *  - 远端只改集合 / 同秒 / 跨设备时钟偏差都不能让旧镜像触发 Push；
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

        override suspend fun saveRecord(input: BookRecord) {
            saveStarted.complete(Unit)
            gate?.await()
            saves += 1
            current = input
        }
    }

    private fun coordinator(
        root: File,
        remote: SidecarRemote,
        modified: Long? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        touchMirror: ((File) -> Boolean)? = null,
    ): RecordSyncCoordinator {
        val runtime = RecordSyncRuntime(
            filesDir = root,
            prefs = FakeSharedPreferences(),
            loadLocal = { null },
            saveLocal = { true },
            currentSettings = { settings },
            profiles = { listOf(settings) },
            passwordFor = { "" },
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
        return if (touchMirror == null) {
            RecordSyncCoordinator(runtime, scope)
        } else {
            RecordSyncCoordinator(runtime, scope, touchMirror = touchMirror)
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
     * P0-1 第二修：同秒时间戳（ISO-8601 只到秒），但镜像文件 mtime 在 baseline 之后
     * → 这是真实的本机翻页，必须推送；不能再被秒级时间戳当成旧镜像覆盖。
     */
    @Test
    fun prepareOnOpen_sameSecondTrustedLocalFlip_isPushedNotOverwritten() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        outcome as SyncOutcome.Synchronized
        assertTrue("同秒真实翻页必须推送", outcome.wroteRemote)
        assertEquals(1, remote.saves)
        assertEquals(0.5, remote.current!!.progress, 0.0)
        assertEquals(0.5, readMirror(root)!!.progress, 0.0)
        assertEquals(0.5, meta(root).readBaseline(bookKey)!!.progress, 0.0)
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
     * P0-1 第二修（慢时钟）：本机 `updatedAt` 比基线早，但镜像文件在 baseline 之后
     * 写过（mtime 证据）→ 整段阅读进度必须保留并推送，不得被压回基线。
     */
    @Test
    fun prepareOnOpen_slowClockTrustedProgress_isNotDiscarded() = runBlocking {
        val root = tempRoot()
        val base = rec(0.9, 90, "2026-01-20T12:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T11:58:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(base)
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue(outcome is SyncOutcome.Synchronized)
        assertTrue((outcome as SyncOutcome.Synchronized).wroteRemote)
        assertEquals(0.5, remote.current!!.progress, 0.0)
        assertEquals(0.5, meta(root).readBaseline(bookKey)!!.progress, 0.0)
    }

    /**
     * P0-1 第二修：同秒双端都改了进度，且 mtime 证明本机改动真实存在
     * → 必须冲突（两份待选），不能压成本机旧镜像后静默 Pull；自动路径保留本机 pending。
     */
    @Test
    fun prepareOnOpen_sameSecondBothDevicesEdit_raisesConflictNotSilentPull() = runBlocking {
        val root = tempRoot()
        val base = rec(0.4, 40, "2026-01-20T00:00:00Z")
        val mirror = rec(0.5, 50, "2026-01-20T00:00:00Z")
        seed(root, base, mirror, mirrorNewerThanBaseline = true)
        val remote = MemoryRemote(rec(0.9, 90, "2026-01-20T00:00:00Z"))
        val coordinator = coordinator(root, remote)

        val outcome = coordinator.prepareOnOpen(book())

        assertTrue("同秒双端编辑不得静默 Pull", outcome is SyncOutcome.Conflict)
        assertEquals(0, remote.saves)
        assertEquals(0.9, remote.current!!.progress, 0.0)
        assertEquals(BookSyncState.CONFLICT, coordinator.stateOf("book-1")?.state)
        val pending = meta(root).readPending(bookKey)
        assertNotNull("自动路径必须保留本机这份待选择", pending)
        assertEquals(0.5, pending!!.record.progress, 0.0)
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

    // ------------------------------------------- P1-4（flush 与 pull 的锁序）

    /**
     * P1-4：退出 flush 与 pullRecords 的保留分支必须共用 bookLock。
     * 交错：pull 读到 0.95 并准备重写 mirror/pending；flush 写入退出页 0.96。
     * 旧实现 flush 不持锁 → pull 用 0.95 覆盖 mirror 与 pending，进程在 drain 推走之前
     * 被杀就丢这一页。持锁后 flush 必须等 pull 释放，最终盘上是 0.96。
     */
    @Test
    fun flushDuringPull_waitsForBookLockAndKeepsNewestPage() = runBlocking {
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
        assertFalse(
            "退出 flush 必须等 pullRecords 的 bookLock，不能带外写 mirror/pending",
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
}
