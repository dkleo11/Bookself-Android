package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「断网暂存可重试」的持久化契约：PendingEdit 与基线必须跨实例（≈ 重启）可读，
 * 损坏文件只当作没有数据，不能让同步把自己卡死。
 */
class FileSyncMetaStoreTest {

    private fun record(progress: Double = 0.42) = BookRecord(
        bookKey = "abcd1234abcd1234abcd1234",
        relativePath = "/书.epub",
        title = "书",
        progress = progress,
        page = 7,
        locator = "page:7",
        updatedAt = "2026-01-01T00:00:00Z",
        deviceName = "test-device",
    )

    @Test
    fun pendingEdit_survivesReopen() {
        val root = Files.createTempDirectory("syncmeta").toFile()
        val key = "abcd1234abcd1234abcd1234"
        val store = FileSyncMetaStore(root)
        val staged = record()
        store.writePending(key, PendingEdit(staged, "SMB timeout", "2026-01-01T00:00:01Z"))

        // 新实例 = 进程重启后重新构造；暂存必须还在。
        val reopened = FileSyncMetaStore(root)
        val pending = reopened.readPending(key)
        assertNotNull(pending)
        assertEquals(0.42, pending!!.record.progress, 0.0)
        assertEquals(7, pending.record.page)
        assertEquals("SMB timeout", pending.reason)

        reopened.clearPending(key)
        assertNull(reopened.readPending(key))
    }

    @Test
    fun baseline_roundTripAndClear() {
        val root = Files.createTempDirectory("syncbase").toFile()
        val key = "feedfacefeedfacefeedface"
        val store = FileSyncMetaStore(root)
        store.writeBaseline(key, record(0.2))
        assertEquals(0.2, FileSyncMetaStore(root).readBaseline(key)!!.progress, 0.0)
        store.clearBaseline(key)
        assertNull(store.readBaseline(key))
    }

    @Test
    fun corruptFile_readsAsMissing() {
        val root = Files.createTempDirectory("syncbad").toFile()
        val store = FileSyncMetaStore(root)
        val key = "deadbeefdeadbeefdeadbeef"
        store.readPending(key) // 确保目录存在
        val file = java.io.File(java.io.File(root, "pending"), FileSyncMetaStore.fileName(key) + ".json")
        file.parentFile?.mkdirs()
        file.writeText("{not json")
        assertNull(store.readPending(key))
        assertTrue(file.exists())
    }

    @Test
    fun fileName_isPathSafe() {
        assertEquals("abcd1234", FileSyncMetaStore.fileName("abcd1234"))
        val unsafe = FileSyncMetaStore.fileName("../../etc/passwd")
        assertTrue(unsafe.none { it == '/' || it == '.' })
    }
}
