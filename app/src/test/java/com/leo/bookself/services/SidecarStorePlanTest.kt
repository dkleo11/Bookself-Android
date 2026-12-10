package com.leo.bookself.services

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
 * `SidecarStore` 的阅读计划读/写回退（P1-2）：
 *  - 主文件半份/坏 JSON → 读 `.bak`；主文件有效 → 以主文件为准；
 *  - 每次成功写都刷新 `.bak`，且 `.bak` 永远是完整可解码的一份；
 *  - 写后回读主文件确认，失败（读到 .bak / 内容不一致）会重读重合并，最多 3 次。
 */
class SidecarStorePlanTest {

    private val settings = ServerSettings(
        profileID = "p1",
        host = "nas.local",
        share = "Books",
        username = "reader",
        folderPath = "/books",
    )

    private val planPath = "/books/.bookself/reading-plan.json"

    private class FakeFs : SidecarFileSystem {
        val files = mutableMapOf<String, ByteArray>()
        var atomicWrites = 0
        var corruptMainAfterWrite = false

        override suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean =
            files.containsKey(path)

        override suspend fun mkdirs(settings: ServerSettings, password: String, path: String) = Unit

        override suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
            emptyList()

        override suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
            files[path] ?: throw IOException("not found: $path")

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
            if (corruptMainAfterWrite) {
                // 模拟另一台设备 / 旧客户端在我们回读前写坏主文件（只发生一次）。
                corruptMainAfterWrite = false
                files[path] = bytes.copyOf(bytes.size / 2)
            }
        }
    }

    private fun plan(
        goal: Int = 30,
        goalAt: String = "",
        days: Map<String, Map<String, Double>> = emptyMap(),
        updatedAt: String = "2026-01-01T00:00:00Z",
    ) = ReadingPlanRecord(
        version = 1,
        dailyGoalMinutes = goal,
        goalUpdatedAt = goalAt,
        days = days,
        updatedAt = updatedAt,
    )

    private val codec = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private fun encode(record: ReadingPlanRecord): ByteArray =
        codec.encodeToString(ReadingPlanRecord.serializer(), record).toByteArray()

    @Test
    fun corruptMainFallsBackToBackup() = runBlocking {
        val fs = FakeFs()
        val good = plan(
            goal = 45,
            goalAt = "2026-12-08T00:00:00Z",
            days = mapOf("2026-12-08" to mapOf("device-a" to 600.0)),
        )
        val encoded = encode(good)
        fs.files[planPath] = encoded.copyOf(encoded.size / 2) // 半份 JSON
        fs.files["$planPath.bak"] = encoded
        val store = SidecarStore(fs, settings, "")

        val snapshot = store.loadReadingPlanSnapshot()

        assertEquals(ReadingPlanSource.BACKUP, snapshot.source)
        assertEquals(45, snapshot.record!!.dailyGoalMinutes)
        assertEquals("2026-12-08T00:00:00Z", snapshot.record!!.goalUpdatedAt)
        assertEquals(600.0, snapshot.record!!.days["2026-12-08"]!!["device-a"]!!, 0.0)
    }

    @Test
    fun missingMainFallsBackToBackup() = runBlocking {
        val fs = FakeFs()
        fs.files["$planPath.bak"] = encode(plan(goal = 60, goalAt = "2026-12-09T00:00:00Z"))
        val store = SidecarStore(fs, settings, "")

        val snapshot = store.loadReadingPlanSnapshot()

        assertEquals(ReadingPlanSource.BACKUP, snapshot.source)
        assertEquals(60, snapshot.record!!.dailyGoalMinutes)
    }

    @Test
    fun validMainWinsOverBackup() = runBlocking {
        val fs = FakeFs()
        fs.files[planPath] = encode(plan(goal = 45))
        fs.files["$planPath.bak"] = encode(plan(goal = 30))
        val store = SidecarStore(fs, settings, "")

        val snapshot = store.loadReadingPlanSnapshot()

        assertEquals(ReadingPlanSource.MAIN, snapshot.source)
        assertEquals(45, snapshot.record!!.dailyGoalMinutes)
    }

    @Test
    fun corruptMainAndCorruptBackupReportMissingInsteadOfGarbage() = runBlocking {
        val fs = FakeFs()
        fs.files[planPath] = "{\"dailyGoalMinutes\":".toByteArray()
        fs.files["$planPath.bak"] = "not json".toByteArray()
        val store = SidecarStore(fs, settings, "")

        assertNull(store.loadReadingPlan())
        assertEquals(ReadingPlanSource.MISSING, store.loadReadingPlanSnapshot().source)
    }

    /** 每次成功写都刷新 .bak：备份应是写前服务器上的有效计划，而不是很久以前的旧文件。 */
    @Test
    fun successfulWriteRefreshesBackupWithPreviousValidPlan() = runBlocking {
        val fs = FakeFs()
        val before = plan(goal = 30, goalAt = "2026-12-01T00:00:00Z")
        fs.files[planPath] = encode(before)
        fs.files["$planPath.bak"] = encode(plan(goal = 5, goalAt = "2025-01-01T00:00:00Z"))
        val store = SidecarStore(fs, settings, "")

        store.saveReadingPlan(
            plan(
                goal = 45,
                goalAt = "2026-12-08T00:00:00Z",
                days = mapOf("2026-12-08" to mapOf("me" to 600.0)),
            ),
        )

        val main = decodeReadingPlan(fs.files[planPath]!!.decodeToString())!!
        val backup = decodeReadingPlan(fs.files["$planPath.bak"]!!.decodeToString())!!
        assertEquals(1, fs.atomicWrites)
        assertEquals(45, main.dailyGoalMinutes)
        assertEquals(30, backup.dailyGoalMinutes)
        assertEquals("2026-12-01T00:00:00Z", backup.goalUpdatedAt)
    }

    /**
     * 回读确认：第一次写后主文件被写坏 → 回退 .bak 不算确认，重读重合并再写；
     * 第二次主文件有效且内容收敛才返回。最终 .bak 也必须可解码。
     */
    @Test
    fun readbackFailureRetriesAndConverges() = runBlocking {
        val fs = FakeFs()
        val initial = plan(
            goal = 30,
            goalAt = "2026-12-01T00:00:00Z",
            days = mapOf("2026-12-08" to mapOf("peer" to 60.0)),
        )
        fs.files[planPath] = encode(initial)
        fs.corruptMainAfterWrite = true
        val store = SidecarStore(fs, settings, "")

        store.saveReadingPlan(
            plan(
                goal = 45,
                goalAt = "2026-12-08T00:00:00Z",
                days = mapOf("2026-12-08" to mapOf("me" to 600.0)),
            ),
        )

        assertEquals(2, fs.atomicWrites)
        val main = decodeReadingPlan(fs.files[planPath]!!.decodeToString())!!
        assertEquals(45, main.dailyGoalMinutes)
        assertEquals(600.0, main.days["2026-12-08"]!!["me"]!!, 0.0)
        assertNotNull(main.days["2026-12-08"]!!["peer"])
        val backup = decodeReadingPlan(fs.files["$planPath.bak"]!!.decodeToString())
        assertNotNull(backup)
    }

    /**
     * 主文件被外部写坏、`.bak` 仍是上一次完整计划：本次写的 `.bak` 必须刷新为那份可解码
     * 计划，绝不能把坏主文件复制进备份（与 iOS `performReadingPlanWrite` 同口径）。
     */
    @Test
    fun corruptMainWriteRefreshesBackupFromLastValidCopy() = runBlocking {
        val fs = FakeFs()
        val corrupt = encode(plan(goal = 10, goalAt = "2026-11-01T00:00:00Z"))
        fs.files[planPath] = corrupt.copyOf(corrupt.size / 2)
        fs.files["$planPath.bak"] = encode(plan(goal = 30, goalAt = "2026-12-01T00:00:00Z"))
        val store = SidecarStore(fs, settings, "")

        store.saveReadingPlan(
            plan(
                goal = 45,
                goalAt = "2026-12-08T00:00:00Z",
                days = mapOf("2026-12-08" to mapOf("me" to 600.0)),
            ),
        )

        val main = decodeReadingPlan(fs.files[planPath]!!.decodeToString())!!
        val backup = decodeReadingPlan(fs.files["$planPath.bak"]!!.decodeToString())
        assertNotNull("备份必须仍可解码", backup)
        assertEquals(45, main.dailyGoalMinutes)
        assertEquals(30, backup!!.dailyGoalMinutes)
        assertEquals("2026-12-01T00:00:00Z", backup.goalUpdatedAt)
    }

    /** `.bak` 写入失败/缺失不能阻断主文件写入（读取端退回旧行为）。 */
    @Test
    fun atomicWriteStillWritesMainWhenBackupBytesAbsent() = runBlocking {
        val fs = FakeFs()
        val store = SidecarStore(fs, settings, "")

        store.writePlanForTest(encode(plan(goal = 45)))

        assertNotNull(fs.files[planPath])
    }

    private suspend fun SidecarStore.writePlanForTest(bytes: ByteArray) {
        // 直接走 saveReadingPlan 的路径更真实；这个 helper 只用于「空服务器」场景。
        saveReadingPlan(decodeReadingPlan(bytes.decodeToString())!!)
    }
}

/**
 * `writeFileAtomicallyWith` 的纯策略单测（P1-2）：
 *  - rename 成功/失败、DELETE 权限申请失败都要落到正确路径；
 *  - `.bak` 在任何一次写之前刷新；临时文件无论成败都清理。
 */
class SmbAtomicWriteTest {

    private class FakeHandle(val name: String)

    private class Recorder {
        val files = mutableMapOf<String, ByteArray>()
        val ops = mutableListOf<String>()
        var denyDelete = false
        var renameOk = true
        var openAlsoFails = false
    }

    private fun run(
        recorder: Recorder,
        backupBytes: ByteArray? = null,
    ) {
        writeFileAtomicallyWith(
            target = "/x.json",
            tempPath = "/x.json.tmp-1",
            bytes = "new".toByteArray(),
            backupBytes = backupBytes,
            openTemp = { withDelete ->
                recorder.ops += "open(delete=$withDelete)"
                when {
                    recorder.openAlsoFails -> null
                    withDelete && recorder.denyDelete -> null
                    else -> FakeHandle("temp")
                }
            },
            writeTemp = { handle, data ->
                recorder.ops += "writeTemp(${handle.name})"
                recorder.files["/x.json.tmp-1"] = data
            },
            renameTemp = { _, destination ->
                recorder.ops += "rename($destination)"
                if (recorder.renameOk) {
                    recorder.files[destination] = recorder.files["/x.json.tmp-1"]!!
                    recorder.files.remove("/x.json.tmp-1")
                }
                recorder.renameOk
            },
            closeTemp = { handle -> recorder.ops += "close(${handle.name})" },
            readExisting = { path ->
                recorder.ops += "read($path)"
                recorder.files[path]
            },
            writeDirect = { path, data ->
                recorder.ops += "write($path)"
                recorder.files[path] = data
            },
            remove = { path ->
                recorder.ops += "remove($path)"
                recorder.files.remove(path)
            },
        )
    }

    @Test
    fun successRefreshesBackupBeforeMainWrite() {
        val fs = Recorder().apply { files["/x.json"] = "old".toByteArray() }
        run(fs)
        assertArrayEquals("old".toByteArray(), fs.files["/x.json.bak"])
        assertArrayEquals("new".toByteArray(), fs.files["/x.json"])
        assertFalse(fs.files.containsKey("/x.json.tmp-1"))
        val backupAt = fs.ops.indexOf("write(/x.json.bak)")
        val writeAt = fs.ops.indexOf("rename(/x.json)")
        assertTrue("备份必须早于主文件落盘", backupAt >= 0 && backupAt < writeAt)
    }

    @Test
    fun explicitBackupBytesWinOverCurrentTarget() {
        val fs = Recorder().apply { files["/x.json"] = "broken-half".toByteArray() }
        run(fs, backupBytes = "valid-last-good".toByteArray())
        assertArrayEquals("valid-last-good".toByteArray(), fs.files["/x.json.bak"])
    }

    @Test
    fun renameFailureFallsBackToDirectOverwrite() {
        val fs = Recorder().apply {
            files["/x.json"] = "old".toByteArray()
            renameOk = false
        }
        run(fs)
        assertArrayEquals("old".toByteArray(), fs.files["/x.json.bak"])
        assertArrayEquals("new".toByteArray(), fs.files["/x.json"])
        assertTrue(fs.ops.contains("write(/x.json)"))
        assertFalse(fs.files.containsKey("/x.json.tmp-1"))
    }

    @Test
    fun deleteMaskDeniedFallsBackWithoutThrowing() {
        val fs = Recorder().apply {
            files["/x.json"] = "old".toByteArray()
            denyDelete = true
        }
        run(fs)
        // 先申请 DELETE 失败，再用普通写句柄打开临时文件并 rename。
        assertTrue(fs.ops.contains("open(delete=true)"))
        assertTrue(fs.ops.contains("open(delete=false)"))
        assertArrayEquals("new".toByteArray(), fs.files["/x.json"])
        assertArrayEquals("old".toByteArray(), fs.files["/x.json.bak"])
        assertFalse(fs.files.containsKey("/x.json.tmp-1"))
    }

    @Test
    fun tempOpenFailureFallsBackToDirectWrite() {
        val fs = Recorder().apply {
            files["/x.json"] = "old".toByteArray()
            openAlsoFails = true
        }
        run(fs)
        assertArrayEquals("new".toByteArray(), fs.files["/x.json"])
        assertArrayEquals("old".toByteArray(), fs.files["/x.json.bak"])
        assertTrue(fs.ops.contains("write(/x.json)"))
        assertFalse(fs.files.containsKey("/x.json.tmp-1"))
    }

    @Test
    fun noExistingTargetDoesNotWriteBackup() {
        val fs = Recorder()
        run(fs)
        assertFalse(fs.files.containsKey("/x.json.bak"))
        assertArrayEquals("new".toByteArray(), fs.files["/x.json"])
    }
}
