package com.leo.bookself.services

import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * P0-2 回归：记录侧车 / `home.json` 必须走「临时文件 + rename」原子写。
 *
 * 失败注入用的是把真正上线的策略函数 [writeFileAtomicallyWith] 接到假文件系统上——
 * 断言的是**生产代码**的选择（不会退回 `FILE_OVERWRITE_IF` 裸写）+ 它在写中断时的行为，
 * 不是假实现的自我实现。要证明的三件事：
 *
 * 1. 写入中途失败后，目标文件**仍是上一版完整内容**（不是 0 字节、不是半份）；
 * 2. 因此 0 字节不再由写失败产生 —— 它只会来自显式的 [SidecarStore.deleteRecord]
 *    （真墓碑）。写失败后 `isTombstone` 必须是 false，不会被当成「用户已删除」压制推送；
 * 3. 万一服务器上留下半份 JSON（老版本 / 另一台设备），读侧回退 `.bak` 拿到上一版，
 *    而不是返回 null 让 planner 用本机记录覆盖对方进度。
 */
class SidecarRecordAtomicWriteTest {

    private val settings = ServerSettings(
        profileID = "p1",
        host = "nas.local",
        share = "Books",
        username = "reader",
        folderPath = "/books",
    )

    private val relativePath = "/书.epub"
    private val key = SidecarStore.bookKeyForRelativePath(relativePath)
    private val recordPath = "/books/.bookself/records/$key.json"
    private val homePath = "/books/.bookself/home.json"

    /**
     * 假 SMB：把 [writeFileAtomicallyWith] 的策略接到内存文件上，并注入三种故障
     * （临时文件写一半失败、rename 被拒后退化直写、直写只写一半）。
     * `writeFile`（`FILE_OVERWRITE_IF` 裸写）单独计数，用来证明记录不再走它。
     */
    private class AtomicFs : SidecarFileSystem {
        val files = mutableMapOf<String, ByteArray>()
        var writeFileCalls = 0
        var atomicWrites = 0
        var directWrites = 0

        /** 临时文件写到第 N 字节后抛异常（模拟 SMB 流断在半途）。 */
        var failTempWriteAfter: Int? = null

        /** true = 临时文件句柄拿不到 DELETE（rename 会被拒）→ 回退直写。 */
        var renameRejected = false

        /** 回退直写只落前 N 字节（模拟「截断再写」中断）。 */
        var truncateDirectWriteAfter: Int? = null

        /** true = 直写落盘但回读仍返回写前内容（模拟 Samba 刚写完的缓存滞后）。 */
        var staleReadback = false

        override suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean = true

        override suspend fun mkdirs(settings: ServerSettings, password: String, path: String) = Unit

        override suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
            emptyList()

        override suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
            files[path] ?: throw IOException("STATUS_OBJECT_NAME_NOT_FOUND: $path")

        override suspend fun writeFile(
            settings: ServerSettings,
            password: String,
            path: String,
            bytes: ByteArray,
        ) {
            writeFileCalls += 1
            files[path] = bytes
        }

        override suspend fun writeFileAtomically(
            settings: ServerSettings,
            password: String,
            path: String,
            bytes: ByteArray,
            backupBytes: ByteArray?,
        ) {
            atomicWrites += 1
            val temp = "$path.tmp-test"
            writeFileAtomicallyWith(
                target = path,
                tempPath = temp,
                bytes = bytes,
                backupBytes = backupBytes,
                openTemp = { if (renameRejected) null else Any() },
                writeTemp = { _, data ->
                    // 一次性故障：这次写中断，重试（下一轮同步）时服务器已恢复正常。
                    val limit = failTempWriteAfter
                    failTempWriteAfter = null
                    if (limit != null) {
                        files[temp] = data.copyOf(minOf(limit, data.size))
                        throw IOException("注入故障：SMB 流在写入中途断开")
                    }
                    files[temp] = data
                },
                renameTemp = { _, destination ->
                    files[destination] = files[temp]!!
                    files.remove(temp)
                    true
                },
                closeTemp = { },
                readExisting = { p -> files[p] },
                writeDirect = { p, data ->
                    directWrites += 1
                    // `.bak` 刷新不注入截断：故障只发生在「写目标」这一步。
                    val limit = if (p.endsWith(".bak")) null else truncateDirectWriteAfter
                    if (limit != null && !p.endsWith(".bak")) truncateDirectWriteAfter = null
                    val stale = staleReadback && !p.endsWith(".bak")
                    if (!stale) files[p] = if (limit != null) data.copyOf(minOf(limit, data.size)) else data
                },
                remove = { p -> files.remove(p) },
            )
        }
    }

    private fun store(fs: AtomicFs) = SidecarStore(fs, settings, "")

    private fun record(
        progress: Double = 0.42,
        page: Int? = 42,
        updatedAt: String = "2026-01-01T00:00:00Z",
    ) = BookRecord(
        bookKey = key,
        relativePath = relativePath,
        title = "书",
        progress = progress,
        page = page,
        updatedAt = updatedAt,
        deviceName = "另一台设备",
    )

    /** 与 SidecarStore 内部同一套 JSON 配置，用来把「上一版完整记录」预置到服务器上。 */
    private val codec = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private fun encode(record: BookRecord): ByteArray =
        codec.encodeToString(BookRecord.serializer(), record).toByteArray()

    @Test
    fun recordSaveGoesThroughAtomicWriteAndKeepsPeerAnnotations() = runBlocking {
        val fs = AtomicFs()
        val peer = record(progress = 0.4, updatedAt = "2026-01-01T00:00:00Z")
            .copy(bookmarks = listOf(BookBookmark(id = "b1", locator = "ep:ch1", page = 3, createdAt = "2026-01-01T00:00:00Z")))
        fs.files[recordPath] = encode(peer)
        val subject = store(fs)

        subject.saveRecordPreferScalars(record(progress = 0.6))

        assertEquals("记录必须走原子写", 1, fs.atomicWrites)
        assertEquals("记录不得再用 FILE_OVERWRITE_IF 裸写", 0, fs.writeFileCalls)
        val written = codec.decodeFromString(BookRecord.serializer(), fs.files[recordPath]!!.decodeToString())
        assertEquals(0.6, written.progress, 0.0)
        assertEquals("另一台设备刚写的书签必须并集保留", 1, written.bookmarks.size)
        assertFalse(
            "临时文件必须清理",
            fs.files.keys.any { it.contains(".tmp") },
        )
    }

    /**
     * 核心回归：写入中途断流 → 目标文件仍是上一版**完整**内容。
     * 旧实现（`FILE_OVERWRITE_IF` 先截断）在这里会留下 0 字节或半份 JSON。
     */
    @Test
    fun tempWriteFailureLeavesPreviousCompleteRecord() = runBlocking {
        val fs = AtomicFs()
        val previous = record(progress = 0.42, page = 42)
        val previousBytes = encode(previous)
        fs.files[recordPath] = previousBytes
        val subject = store(fs)

        var failure: Throwable? = null
        fs.failTempWriteAfter = previousBytes.size / 2
        try {
            subject.saveRecordPreferScalars(record(progress = 0.9, page = 90))
        } catch (e: Exception) {
            failure = e
        }

        assertNotNull("写入失败必须上报给调用方（落 pending），不能静默成功", failure)
        assertArrayEquals("目标文件必须仍是上一版完整内容", previousBytes, fs.files[recordPath]!!)
        assertTrue("目标文件不得是 0 字节", fs.files[recordPath]!!.isNotEmpty())
        assertEquals(1, fs.atomicWrites)
        assertEquals(0, fs.writeFileCalls)
        assertFalse("临时文件必须清理", fs.files.keys.any { it.contains(".tmp") })
    }

    /**
     * 写失败残留 ≠ 删除墓碑。写完本书失败后：
     *  - `isTombstone` 必须 false（否则 `runSync` 会走 `suppressTombstoned` 永久压制推送）；
     *  - `loadRecord` 必须返回上一版（否则 planner 认为服务器没有记录，直接覆盖对方进度）。
     */
    @Test
    fun failedWriteIsNeitherTombstoneNorMissingRecord() = runBlocking {
        val fs = AtomicFs()
        val previousBytes = encode(record(progress = 0.42, page = 42))
        fs.files[recordPath] = previousBytes
        val subject = store(fs)

        fs.failTempWriteAfter = 8
        runCatching { subject.saveRecordPreferScalars(record(progress = 0.9, page = 90)) }

        assertFalse("写失败残留不能算墓碑（0 字节 = 用户删除）", subject.isTombstone(key))
        val loaded = subject.loadRecord(key)
        assertNotNull("写失败后必须仍读得到上一版记录，不能是「没有记录」", loaded)
        assertEquals(0.42, loaded!!.progress, 0.0)
        assertEquals(42, loaded.page)
        assertTrue("记录文件本身不能变成 0 字节", fs.files[recordPath]!!.isNotEmpty())
    }

    /**
     * 老版本 / 另一台设备在服务器上留下的半份 JSON：读侧回退 `.bak` 拿到上一版，
     * 而不是 null（旧行为会让 planner 判成「服务器没有记录」并 Push 本机记录）。
     */
    @Test
    fun halfWrittenJsonFallsBackToBackupInsteadOfLookingLikeNoRecord() = runBlocking {
        val fs = AtomicFs()
        val previousBytes = encode(record(progress = 0.42, page = 42))
        fs.files[recordPath] = previousBytes.copyOf(previousBytes.size / 2)
        fs.files["$recordPath.bak"] = previousBytes
        val subject = store(fs)

        val loaded = subject.loadRecord(key)

        assertNotNull("半份 JSON 必须回退 .bak，不能当成「没有记录」", loaded)
        assertEquals(0.42, loaded!!.progress, 0.0)
        assertFalse(subject.isTombstone(key))
    }

    /** 只有显式删除会写出 0 字节；这时才是真墓碑（`isTombstone` 为 true，读不到记录）。 */
    @Test
    fun onlyExplicitDeleteProducesEmptyTombstone() = runBlocking {
        val fs = AtomicFs()
        fs.files[recordPath] = encode(record())
        val subject = store(fs)

        assertTrue(subject.deleteRecord(key))

        assertEquals("墓碑必须是确切的 0 字节", 0, fs.files[recordPath]!!.size)
        assertTrue(subject.isTombstone(key))
        assertNull(subject.loadRecord(key))
        assertArrayEquals(
            "删除前的完整记录必须留在 .bak（人工恢复用）",
            encode(record()),
            fs.files["$recordPath.bak"]!!,
        )
        assertEquals(0, fs.writeFileCalls)
        assertFalse("临时文件必须清理", fs.files.keys.any { it.contains(".tmp") })
    }

    /** 删到一半断流：既没有墓碑也没丢记录 —— `deleteRecord` 必须回报失败。 */
    @Test
    fun failedDeleteKeepsRecordAndIsNotTreatedAsDeleted() = runBlocking {
        val fs = AtomicFs()
        val previousBytes = encode(record(progress = 0.42, page = 42))
        fs.files[recordPath] = previousBytes
        val subject = store(fs)

        fs.failTempWriteAfter = 0
        assertFalse("墓碑写失败时必须回报 false（调用方据此保留本机副本）", subject.deleteRecord(key))

        assertFalse(subject.isTombstone(key))
        assertArrayEquals(previousBytes, fs.files[recordPath]!!)
        assertNotNull(subject.loadRecord(key))
    }

    /**
     * 退路（服务器不接受 rename / 拿不到 DELETE 权限）：直写是「截断再写」，非原子。
     * 此时靠**写后回读校验 + 上一版恢复**兜底：回读不一致 → 恢复上一版并抛错。
     */
    @Test
    fun directWriteFallbackIsVerifiedAndRestoredToPreviousVersion() = runBlocking {
        val fs = AtomicFs()
        val previousBytes = encode(record(progress = 0.42, page = 42))
        fs.files[recordPath] = previousBytes
        val subject = store(fs)

        fs.renameRejected = true
        fs.truncateDirectWriteAfter = previousBytes.size / 3
        var failure: Throwable? = null
        try {
            subject.saveRecordPreferScalars(record(progress = 0.9, page = 90))
        } catch (e: Exception) {
            failure = e
        }

        assertTrue("回退直写读回不一致必须抛错", failure is IOException)
        assertArrayEquals("截断后必须恢复上一版完整内容", previousBytes, fs.files[recordPath]!!)
        assertFalse(subject.isTombstone(key))
    }

    /**
     * 服务器回读滞后（Samba 刚写完仍返回写前缓存）不算失败证据：整份旧内容不是新内容的
     * 前缀，代码应照旧返回成功，绝不把「暂时读到旧值」变成永久 pending。
     */
    @Test
    fun staleReadbackAfterDirectWriteIsNotTreatedAsFailure() = runBlocking {
        val fs = AtomicFs()
        val previousBytes = encode(record(progress = 0.42, page = 42))
        fs.files[recordPath] = previousBytes
        val subject = store(fs)

        fs.renameRejected = true
        fs.staleReadback = true
        var failure: Throwable? = null
        try {
            subject.saveRecordPreferScalars(record(progress = 0.9, page = 90))
        } catch (e: Exception) {
            failure = e
        }

        assertNull("回读成整份旧内容（缓存滞后）不应判为写坏", failure)
        assertEquals("旧内容必须原样保留，不被「恢复」逻辑再次覆盖", previousBytes, fs.files[recordPath]!!)
    }

    /** `home.json` 同样：原子写 + 半份回退 `.bak`。 */
    @Test
    fun homeIndexIsWrittenAtomicallyAndRecoversFromBackup() = runBlocking {
        val fs = AtomicFs()
        val previous = HomeIndex(
            books = listOf(HomeIndexEntry(bookKey = key, relativePath = relativePath, title = "书", lastOpened = "2026-01-01T00:00:00Z")),
        )
        fs.files[homePath] = codec.encodeToString(HomeIndex.serializer(), previous).toByteArray()
        val subject = store(fs)

        subject.saveHomeIndex(
            HomeIndex(books = listOf(HomeIndexEntry(bookKey = "other", relativePath = "/另一本.epub", title = "另一本", lastOpened = "2026-02-01T00:00:00Z"))),
        )

        assertEquals("home.json 必须走原子写", 1, fs.atomicWrites)
        assertEquals("home.json 不得再用裸写", 0, fs.writeFileCalls)
        val written = codec.decodeFromString(HomeIndex.serializer(), fs.files[homePath]!!.decodeToString())
        assertTrue("另一台设备的首页条目必须并集保留", written.books.any { it.bookKey == key })
        assertTrue(written.books.any { it.bookKey == "other" })

        // 半份主文件 + 完整 .bak → 读回上一版。
        val good = fs.files[homePath]!!
        fs.files[homePath] = good.copyOf(good.size / 2)
        fs.files["$homePath.bak"] = good
        assertNotNull("半份 home.json 必须回退 .bak", subject.loadHomeIndex())
    }
}
