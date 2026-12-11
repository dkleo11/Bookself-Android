package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.FileNotFoundException

/**
 * 收藏夹 Store 的删除 / 重命名 / 写前合并（与 iOS `ShelfCollectionStore` 同口径）：
 *  - 删除只移除目标收藏夹，成员书目不受影响，删不存在的 id 报友好错误；
 *  - 重命名 trim 后落盘、成员不变，空名 / 超长 / 与其它收藏夹重名被拒；
 *  - 写入重读远端最新快照后按意图重放：另一台设备同时加的成员不会被本机旧快照覆盖，
 *    改名撞上远端同名收藏夹时成员取并集、移除原 id（不留下两份同名）；
 *  - 服务器侧走原子写，文件不存在按空列表处理。
 */
class ShelfCollectionStoreTest {

    private val settings = ServerSettings(
        profileID = "collections",
        host = "nas.local",
        share = "Books",
        username = "reader",
        folderPath = "/books",
    )

    private val collectionsPath = "/books/.bookself/collections-v1.json"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    /** 服务器 sidecar 的内存假实现：整份写入落 map，原子写计数用于断言走的是原子路径。 */
    private class FakeFs : SidecarFileSystem {
        val files = mutableMapOf<String, ByteArray>()
        var atomicWrites = 0

        override suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean =
            files.containsKey(path)

        override suspend fun mkdirs(settings: ServerSettings, password: String, path: String) = Unit

        override suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
            emptyList()

        override suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
            files[path] ?: throw FileNotFoundException("not found: $path")

        override suspend fun writeFile(settings: ServerSettings, password: String, path: String, bytes: ByteArray) {
            files[path] = bytes
        }

        override suspend fun writeFileAtomically(
            settings: ServerSettings,
            password: String,
            path: String,
            bytes: ByteArray,
            backupBytes: ByteArray?,
        ) {
            backupBytes?.let { files["$path.bak"] = it }
            files[path] = bytes
            atomicWrites += 1
        }
    }

    /** 按调用顺序返回预设内容的存储：第 1 次读 = 本机 load 的快照，第 2 次读 = 写前重读的远端最新。 */
    private class SequencedStorage(private val contents: MutableList<String?>) : ShelfCollectionStorage {
        var writeCount = 0
        var lastWritten: String? = null
        var lastBackup: String? = null

        override suspend fun read(): String? {
            check(contents.isNotEmpty()) { "读次数超出预设" }
            return contents.removeAt(0)
        }

        override suspend fun write(encoded: String, backup: String?) {
            writeCount += 1
            lastWritten = encoded
            lastBackup = backup
        }
    }

    private fun serverStore(fs: FakeFs) = ShelfCollectionStore(fs, settings, "")

    private fun encoded(vararg collections: ShelfCollection): String = json.encodeToString(collections.toList())

    private fun <T> io(block: suspend () -> T): T = runBlocking { block() }

    /** 跑一个会抛错的 store 操作，返回错误（没抛就让测试失败）。 */
    private fun errorOf(block: suspend () -> Unit): Throwable {
        val captured = runBlocking { runCatching { block() }.exceptionOrNull() }
        if (captured == null) fail("预期抛出错误，但没有")
        return captured!!
    }

    private fun sample() = listOf(
        ShelfCollection("a", "想读", listOf("x.epub")),
        ShelfCollection("b", "已买", emptyList()),
        ShelfCollection("c", "文学", listOf("y.epub", "z.epub")),
    )

    // region Store：删除

    @Test
    fun deleteRemovesTargetAndPersistsAtomically() {
        val fs = FakeFs()
        val store = serverStore(fs)
        io {
            store.create("想读")
            store.create("已读完")
        }
        val first = io { store.load() }.first { it.name == "想读" }

        val remaining = io { store.delete(first.id) }

        assertEquals(listOf("已读完"), remaining.map { it.name })
        assertEquals(listOf("已读完"), io { store.load() }.map { it.name })
        assertTrue("服务器收藏夹必须走原子写", fs.atomicWrites >= 2)
        assertNotNull("第二次写入应留下 .bak", fs.files["$collectionsPath.bak"])
    }

    @Test
    fun deleteUnknownCollectionFailsWithFriendlyMessage() {
        val fs = FakeFs()
        val store = serverStore(fs)
        io { store.create("想读") }

        val error = errorOf { store.delete("missing") }
        assertEquals("这个收藏夹已不存在，请刷新书库后重试。", error.message)
    }

    @Test
    fun deleteKeepsMembersAnotherDeviceAddedMeanwhile() {
        // 本机快照里 b 还是空的；写前重读发现另一台设备刚把 new.epub 加进 b。
        val stale = encoded(
            ShelfCollection("a", "想读", listOf("x.epub")),
            ShelfCollection("b", "已买", emptyList()),
        )
        val latest = encoded(
            ShelfCollection("a", "想读", listOf("x.epub")),
            ShelfCollection("b", "已买", listOf("new.epub")),
        )
        val storage = SequencedStorage(mutableListOf(stale, latest))
        val store = ShelfCollectionStore(storage)

        val remaining = io { store.delete("a") }

        assertEquals(listOf("b"), remaining.map { it.id })
        assertEquals("另一台设备加的成员被本机旧快照覆盖了", listOf("new.epub"), remaining.single().bookKeys)
        assertEquals(1, storage.writeCount)
    }

    // endregion

    // region Store：重命名

    @Test
    fun renameTrimsNameKeepsMembersAndPersists() {
        val fs = FakeFs()
        val store = serverStore(fs)
        val id = io { store.create("想读", bookKey = "x.epub") }.single().id

        val renamed = io { store.rename(id, "  新想读  ") }

        assertEquals("新想读", renamed.single().name)
        assertEquals(listOf("x.epub"), renamed.single().bookKeys)
        val persisted = io { store.load() }
        assertEquals("新想读", persisted.single().name)
        assertEquals(listOf("x.epub"), persisted.single().bookKeys)
    }

    @Test
    fun renameRejectsBlankAndOverlongNames() {
        val fs = FakeFs()
        val store = serverStore(fs)
        val id = io { store.create("想读") }.single().id

        val blank = errorOf { store.rename(id, "   ") }
        assertEquals("收藏夹名称需为 1 至 80 个字符。", blank.message)

        val tooLong = errorOf { store.rename(id, "书".repeat(81)) }
        assertEquals("收藏夹名称需为 1 至 80 个字符。", tooLong.message)

        // 失败不得改动已落盘的列表。
        assertEquals(listOf("想读"), io { store.load() }.map { it.name })
    }

    @Test
    fun renameRejectsNameAlreadyUsedByAnotherCollection() {
        val fs = FakeFs()
        val store = serverStore(fs)
        io { store.create("想读") }
        val second = io { store.create("已读完") }.first { it.name == "已读完" }

        val error = errorOf { store.rename(second.id, " 想读 ") }
        assertEquals("当前书库已有同名收藏夹，请换一个名称。", error.message)
        assertEquals(listOf("想读", "已读完"), io { store.load() }.map { it.name })
    }

    @Test
    fun renameAllowsKeepingItsOwnName() {
        val fs = FakeFs()
        val store = serverStore(fs)
        val id = io { store.create("想读", bookKey = "x.epub") }.single().id

        val renamed = io { store.rename(id, "想读") }

        assertEquals(1, renamed.size)
        assertEquals(listOf("x.epub"), renamed.single().bookKeys)
    }

    @Test
    fun renameUsesLatestRemoteSnapshotSoAnotherDeviceMembersSurvive() {
        val stale = encoded(ShelfCollection("a", "想读", listOf("x.epub")))
        val latest = encoded(ShelfCollection("a", "想读", listOf("x.epub", "y.epub")))
        val storage = SequencedStorage(mutableListOf(stale, latest))
        val store = ShelfCollectionStore(storage)

        val renamed = io { store.rename("a", "读过") }

        assertEquals("读过", renamed.single().name)
        assertEquals("另一台设备加的成员丢了", listOf("x.epub", "y.epub"), renamed.single().bookKeys)
    }

    // endregion

    // region 写前合并：重名合并 / 新增 / 移出

    @Test
    fun renameCollisionMergesMembersIntoExistingAndRemovesOriginal() {
        val remote = listOf(
            ShelfCollection("a", "想读", listOf("x.epub")),
            ShelfCollection("b", "已读完", listOf("y.epub")),
        )
        val merged = applyCollectionEdit(
            local = remote,
            remote = remote,
            edit = ShelfCollectionEdit.Rename("b", "想读"),
        )

        assertEquals(listOf("a"), merged.map { it.id })
        assertEquals("想读", merged.single().name)
        assertEquals("重名合并时成员丢了", listOf("x.epub", "y.epub"), merged.single().bookKeys)
    }

    @Test
    fun renameDoesNotResurrectCollectionDeletedByAnotherDevice() {
        val local = listOf(ShelfCollection("a", "想读", listOf("x.epub")))
        val merged = applyCollectionEdit(
            local = local,
            remote = emptyList(),
            edit = ShelfCollectionEdit.Rename("a", "读过"),
        )

        assertTrue(merged.isEmpty())
    }

    @Test
    fun createMergesIntoExistingSameNameCollection() {
        val local = listOf(ShelfCollection("new", "想读", listOf("z.epub")))
        val remote = listOf(ShelfCollection("old", "想读", listOf("x.epub")))
        val merged = applyCollectionEdit(local, remote, ShelfCollectionEdit.Create("new"))

        assertEquals(listOf("old"), merged.map { it.id })
        assertEquals(listOf("x.epub", "z.epub"), merged.single().bookKeys)
    }

    @Test
    fun addKeepsLocalOnlyCollectionsAndIsIdempotent() {
        val local = listOf(
            ShelfCollection("a", "想读", listOf("x.epub")),
            ShelfCollection("only-local", "本机新建", listOf("z.epub")),
        )
        val remote = listOf(ShelfCollection("a", "想读", emptyList()))
        val merged = applyCollectionEdit(local, remote, ShelfCollectionEdit.Add("x.epub", "a"))

        assertEquals(listOf("a", "only-local"), merged.map { it.id })
        assertEquals(listOf("x.epub"), merged.first { it.id == "a" }.bookKeys)
    }

    @Test
    fun removeOnlyRemovesTargetKey() {
        val local = listOf(ShelfCollection("a", "想读", listOf("x.epub", "y.epub")))
        val remote = listOf(ShelfCollection("a", "想读", listOf("x.epub", "y.epub", "remote.epub")))
        val merged = applyCollectionEdit(local, remote, ShelfCollectionEdit.Remove("x.epub", "a"))

        assertEquals(listOf("y.epub", "remote.epub"), merged.single().bookKeys)
    }

    @Test
    fun deleteDoesNotRemoveCollectionAddedLocallyButNotOnServer() {
        val local = listOf(
            ShelfCollection("a", "想读", emptyList()),
            ShelfCollection("local-only", "本机新建", listOf("z.epub")),
        )
        val merged = applyCollectionEdit(local, emptyList(), ShelfCollectionEdit.Delete("a"))

        assertEquals(listOf("local-only"), merged.map { it.id })
        assertEquals(listOf("z.epub"), merged.single().bookKeys)
    }

    // endregion

    // region 读取边界

    @Test
    fun loadTreatsMissingFileAsEmptyAndCreatesOnFirstWrite() {
        val fs = FakeFs()
        val store = serverStore(fs)

        assertTrue(io { store.load() }.isEmpty())
        val created = io { store.create("想读") }
        assertEquals(listOf("想读"), created.map { it.name })
        assertEquals(1, created.size)
        assertEquals(1, fs.atomicWrites)
        assertTrue(fs.files.containsKey(collectionsPath))
    }

    @Test
    fun toggleAddsAndRemovesMemberOnLatestSnapshot() {
        val fs = FakeFs()
        val store = serverStore(fs)
        val id = io { store.create("想读") }.single().id

        assertEquals(listOf("x.epub"), io { store.toggle("x.epub", id) }.single().bookKeys)
        assertTrue(io { store.toggle("x.epub", id) }.single().bookKeys.isEmpty())
    }

    // endregion

    // region 规则层（仓库 / UI 共用同一判据）

    @Test
    fun rulesDeleteRemovesOnlyTarget() {
        val remaining = ShelfCollectionRules.delete(sample(), "b")
        assertEquals(listOf("a", "c"), remaining.map { it.id })
        assertEquals(listOf("x.epub"), remaining.first { it.id == "a" }.bookKeys)
        assertEquals(listOf("y.epub", "z.epub"), remaining.first { it.id == "c" }.bookKeys)
    }

    @Test
    fun rulesRenameTrimsAndRejectsDuplicatesOfOthers() {
        val renamed = ShelfCollectionRules.rename(sample(), "c", "  新文学  ")
        assertEquals("新文学", renamed.first { it.id == "c" }.name)
        assertNull(renamed.firstOrNull { it.id == "c" && it.name == "想读" })

        val error = errorOfThrow {
            ShelfCollectionRules.rename(sample(), "b", " 想读 ")
        }
        assertEquals("当前书库已有同名收藏夹，请换一个名称。", error.message)
    }

    /** 同步代码用的错误捕获（`errorOf` 的 suspend 版本用不上时）。 */
    private fun errorOfThrow(block: () -> Unit): Throwable {
        val captured = runCatching { block() }.exceptionOrNull()
        if (captured == null) fail("预期抛出错误，但没有")
        return captured!!
    }

    // endregion
}
