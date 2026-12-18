package com.leo.bookself.services

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AND-P2-08` 回归：`.bak` 只写不读 → 主文件坏了，收藏夹静默变空，下一次写入再把空列表落盘。
 *
 * 修复后：主文件解析不了 / 为空时回退 `.bak`，恢复成功后立刻回写修复主文件；
 * 主文件本来不存在才算首次运行；两边都坏时保持旧行为（抛错，不悄悄返回空）。
 */
class ShelfCollectionRecoveryTest {

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private class FakeStorage(
        var main: String? = null,
        var backup: String? = null,
    ) : ShelfCollectionStorage {
        var writeCount = 0
        var lastWritten: String? = null
        var lastBackup: String? = null

        override suspend fun read(): String? = main

        override suspend fun write(encoded: String, backup: String?) {
            writeCount += 1
            lastWritten = encoded
            lastBackup = backup
            main = encoded
            if (backup != null) this.backup = backup
        }

        override suspend fun readBackup(): String? = backup
    }

    private fun encoded(vararg items: ShelfCollection): String = json.encodeToString(items.toList())

    private fun decode(text: String?): List<ShelfCollection> =
        text?.let { json.decodeFromString<List<ShelfCollection>>(it) } ?: emptyList()

    private fun sample() = listOf(
        ShelfCollection("a", "想读", listOf("x.epub", "y.epub")),
        ShelfCollection("b", "在读", listOf("z.pdf")),
    )

    private fun store(storage: ShelfCollectionStorage) = ShelfCollectionStore(storage)

    private fun io(block: suspend () -> Unit) = runBlocking { block() }

    @Test
    fun corruptMainFallsBackToBackupAndRepairsIt() = io {
        val good = encoded(*sample().toTypedArray())
        val storage = FakeStorage(main = "{\"broken\": ", backup = good)

        val loaded = store(storage).load()

        assertEquals("坏主文件必须从 .bak 恢复，而不是返回空列表", sample(), loaded)
        assertEquals("恢复后必须把 .bak 内容回写主文件", good, storage.main)
        assertEquals(1, storage.writeCount)
        assertEquals("回写时 `.bak` 仍是同一份内容", good, storage.lastBackup)
    }

    @Test
    fun blankMainFallsBackToBackup() = io {
        val good = encoded(*sample().toTypedArray())
        val storage = FakeStorage(main = "   \n", backup = good)

        assertEquals("空主文件同样按损坏处理", sample(), store(storage).load())
        assertEquals(good, storage.main)
    }

    @Test
    fun missingMainStillRestoresFromBackup() = io {
        val good = encoded(*sample().toTypedArray())
        val storage = FakeStorage(main = null, backup = good)

        assertEquals("主文件被删掉也要能恢复", sample(), store(storage).load())
        assertEquals(good, storage.main)
    }

    @Test
    fun firstRunWithNoFilesReturnsEmptyAndWritesNothing() = io {
        val storage = FakeStorage()

        assertTrue(store(storage).load().isEmpty())
        assertEquals("首次运行不该产生任何写入", 0, storage.writeCount)
    }

    @Test
    fun bothCorruptKeepsThrowingInsteadOfSilentlyEmptying() = io {
        val storage = FakeStorage(main = "{\"broken\": ", backup = "also-broken")
        val store = store(storage)

        val error = runBlocking { kotlin.runCatching { store.load() }.exceptionOrNull() }
        assertNotNull("主文件和备份都坏时必须报错，不能返回空列表（否则下次写入会抹掉数据）", error)
        assertEquals("不该在两边都坏时写任何东西", 0, storage.writeCount)
    }

    @Test
    fun persistUsesRecoveredBaseSoEditsDoNotWipeExistingCollections() = io {
        val good = encoded(ShelfCollection("a", "想读", listOf("x.epub")))
        val storage = FakeStorage(main = "not-json-at-all", backup = good)
        val store = store(storage)

        val after = store.create("新收藏夹")

        val names = after.map { it.name }.toSet()
        assertTrue("新建后必须保留从 .bak 恢复出来的旧收藏夹：$names", names.contains("想读"))
        assertTrue(names.contains("新收藏夹"))
        assertEquals("落盘内容必须与返回值一致", after, decode(storage.lastWritten))
    }

    /**
     * 夹具自检：`FakeStorage.write` 必须真的把内容记到 `main`，
     * 否则上面的断言全成了空转。
     */
    @Test
    fun fakeStorageReflectsWrites() = io {
        val storage = FakeStorage()
        storage.write("hello", backup = "prev")
        assertEquals("hello", storage.read())
        assertEquals("prev", storage.readBackup())
        assertEquals(1, storage.writeCount)
    }
}
