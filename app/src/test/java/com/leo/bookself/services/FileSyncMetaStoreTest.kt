package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /**
     * P1-2：写失败必须返回 false，不能吞异常。调用方原来只回读「非空」，而 baseline /
     * pending 早就有旧文件时，失败会被伪装成成功（P0-2 的「每步确认」空转）。
     */
    @Test
    fun writeFailureIsReportedAndOldContentStaysReadable() {
        val root = Files.createTempDirectory("syncfail").toFile()
        val key = "cafebabecafebabecafebabe"
        val store = FileSyncMetaStore(root)
        assertTrue(store.writeBaseline(key, record(0.2)))
        val baseDir = java.io.File(root, "base")
        assertTrue(baseDir.setWritable(false))
        try {
            assertFalse("写失败必须返回 false", store.writeBaseline(key, record(0.9)))
            // 旧基线保持完整可读（不会被半份写入破坏）。
            assertEquals(0.2, FileSyncMetaStore(root).readBaseline(key)!!.progress, 0.0)
        } finally {
            baseDir.setWritable(true)
        }
        assertTrue(store.writeBaseline(key, record(0.9)))
        assertEquals(0.9, store.readBaseline(key)!!.progress, 0.0)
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

    /**
     * 并发写同一个 pending：固定临时名 `x.json.tmp` 会互相截断，rename 后把半份 JSON
     * 变成正式文件（下次同步读到坏数据等于丢进度）。每次写必须用唯一临时名 + 原子替换。
     */
    @Test
    fun concurrentPendingWritesLeaveOneCompletePayload() {
        val root = Files.createTempDirectory("syncmeta-concurrent").toFile()
        val key = "00112233445566778899aabb"
        val store = FileSyncMetaStore(root)
        val writers = 6
        val rounds = 15
        val payloads = (0 until writers).map { writer ->
            record(progress = (writer + 1) / 100.0)
                .copy(title = "书-$writer", deviceName = "device-$writer")
        }
        val ready = java.util.concurrent.CountDownLatch(writers)
        val start = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(writers)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(writers)
        repeat(writers) { writer ->
            pool.execute {
                ready.countDown()
                start.await()
                repeat(rounds) { store.writePending(key, PendingEdit(payloads[writer], "boom", "2026-01-01T00:00:01Z")) }
                done.countDown()
            }
        }
        assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
        start.countDown()
        assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS))
        pool.shutdownNow()

        val pending = FileSyncMetaStore(root).readPending(key)
        assertNotNull(pending)
        val titles = payloads.map { it.title }
        assertTrue("必须是一份完整写入的 payload：${pending!!.record}", pending.record.title in titles)
        assertEquals("boom", pending.reason)
        val leftovers = java.io.File(root, "pending").listFiles().orEmpty()
            .filter { it.name.endsWith(".tmp") }
        assertTrue("临时文件必须清理干净：$leftovers", leftovers.isEmpty())
    }
}
