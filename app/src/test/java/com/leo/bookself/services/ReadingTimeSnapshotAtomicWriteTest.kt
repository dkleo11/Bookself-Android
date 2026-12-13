package com.leo.bookself.services

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读时长快照必须走原子写。
 *
 * 裸 `writeFile` 是 `FILE_OVERWRITE_IF`（先截断）再分块写：进程被杀 / WiFi 切蜂窝断在
 * 两步之间就留下 0 字节或半份 JSON。读侧（[ReadingTimeSync.run] / [ReadingTimeSync.legacySegments]）
 * 只能整份跳过坏快照，而合并语义是「同设备取 max」——这一轮丢掉的秒数再也补不回来，
 * 用户看到「今日阅读 0 分钟」且当天统计永久偏少。
 *
 * 断言的是**生产代码的选择**（走 `writeFileAtomically`、裸 `writeFile` 一次都不调），
 * 不是假实现的自我实现；同时验证传给原子写的 `.bak` 是可解码的上一版。
 */
class ReadingTimeSnapshotAtomicWriteTest {

    private val settings = ServerSettings(
        profileID = "p1",
        host = "nas.local",
        share = "Books",
        username = "reader",
        folderPath = "/books",
    )

    private val day = "2026-12-13"
    private val directory = "/books/.bookself/reading-time-v1"
    private val ownPath = "$directory/android-fixture.json"

    /** 内存假 SMB：记录走的是哪条写路径，并保留「写失败即上一版仍完整」所需的备份。 */
    private class SnapshotFs : SidecarFileSystem {
        val files = mutableMapOf<String, ByteArray>()
        var rawWrites = 0
        var atomicWrites = 0
        var lastBackup: ByteArray? = null

        override suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean =
            files.containsKey(path)

        override suspend fun mkdirs(settings: ServerSettings, password: String, path: String) = Unit

        override suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
            files.keys.filter { it.startsWith("$path/") }.map {
                RemoteEntry(
                    name = it.substringAfterLast('/'),
                    path = it,
                    isDirectory = false,
                    size = files.getValue(it).size.toLong(),
                )
            }

        override suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
            files[path] ?: throw SMBApiException(
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value,
                SMB2MessageCommandCode.SMB2_CREATE,
                "不存在：$path",
                null,
            )

        override suspend fun writeFile(
            settings: ServerSettings,
            password: String,
            path: String,
            bytes: ByteArray,
        ) {
            // 裸写 = 先截断再写，正是这条测试要拦住的路径。
            rawWrites += 1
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
            lastBackup = backupBytes
            files[path] = bytes
        }
    }

    private fun decode(bytes: ByteArray): Map<String, Double> =
        Json.decodeFromString(bytes.decodeToString())

    @Test
    fun ownSnapshotIsWrittenAtomicallyAndNeverTruncatedInPlace() = runBlocking {
        val fs = SnapshotFs()
        fs.files["$directory/iphone.json"] = Json.encodeToString(mapOf(day to 30.0)).encodeToByteArray()

        val totals = ReadingTimeSync.run(fs, settings, password = "pw", id = "android-fixture", days = mapOf(day to 90.0))

        assertEquals("裸 writeFile 是「先截断再写」，快照不能走它", 0, fs.rawWrites)
        assertEquals(1, fs.atomicWrites)
        assertEquals(mapOf(day to 90.0), decode(fs.files.getValue(ownPath)))
        // 返回值是**对端**合计（本机当天秒数由调用方另行相加），对端 30 秒仍要读到。
        assertEquals(30.0, totals[day]!!, 0.0)
    }

    @Test
    fun rewriteKeepsPreviousSnapshotAsDecodableBackup() = runBlocking {
        val fs = SnapshotFs()
        val previous = mapOf(day to 60.0)
        fs.files[ownPath] = Json.encodeToString(previous).encodeToByteArray()

        ReadingTimeSync.run(fs, settings, password = "pw", id = "android-fixture", days = mapOf(day to 20.0))

        assertEquals(0, fs.rawWrites)
        // 同设备取 max：重试不会把已有 60 秒写回 20 秒。
        assertEquals(mapOf(day to 60.0), decode(fs.files.getValue(ownPath)))
        val backup = fs.lastBackup
        assertNotNull("原子写必须带上一版内容做 .bak", backup)
        assertEquals("备份必须是可解码的完整上一版", previous, decode(backup!!))
    }

    @Test
    fun legacySnapshotWriteIsAlsoAtomic() = runBlocking {
        val fs = SnapshotFs()
        val path = "$directory/android-fixture.json"
        fs.files[path] = Json.encodeToString(mapOf(day to 60.0)).encodeToByteArray()

        ReadingTimeSync.writeLegacySnapshot(
            fs, settings, password = "pw", id = "android-fixture", days = mapOf(day to 45.0, "2026-12-12" to 10.0),
        )

        assertEquals(0, fs.rawWrites)
        assertEquals(1, fs.atomicWrites)
        val written = decode(fs.files.getValue(path))
        assertEquals(60.0, written[day]!!, 0.0)
        assertEquals(10.0, written["2026-12-12"]!!, 0.0)
        assertTrue("旧快照同样要留可解码的上一版", fs.lastBackup != null)
    }
}
