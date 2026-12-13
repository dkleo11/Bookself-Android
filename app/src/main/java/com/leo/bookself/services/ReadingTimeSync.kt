package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import kotlinx.serialization.json.Json

internal object ReadingTimeSync {
    val dayPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun sanitized(value: Double): Double = if (value.isFinite()) value.coerceIn(0.0, 86400.0) else 0.0

    fun totals(snapshots: Iterable<Map<String, Double>>): Map<String, Double> = buildMap {
        for (snapshot in snapshots) for ((day, seconds) in snapshot) {
            if (dayPattern.matches(day)) put(day, sanitized((get(day) ?: 0.0) + sanitized(seconds)))
        }
    }

    fun mergeDevice(previous: Map<String, Double>, current: Map<String, Double>): Map<String, Double> =
        (previous.keys + current.keys).filter(dayPattern::matches).associateWith { day ->
            maxOf(sanitized(previous[day] ?: 0.0), sanitized(current[day] ?: 0.0))
        }

    suspend fun run(smb: SidecarFileSystem, settings: ServerSettings, password: String, id: String, days: Map<String, Double>): Map<String, Double> {
        val directory = SmbClient.normalizePath(settings.folderPath + "/.bookself/reading-time-v1")
        smb.mkdirs(settings, password, directory)
        val name = "$id.json"
        val ownPath = "$directory/$name"
        val previous = try {
            Json.decodeFromString<Map<String, Double>>(smb.readFile(settings, password, ownPath).decodeToString())
        } catch (error: Exception) {
            val missing = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SMBApiException>().any {
                it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_NO_SUCH_FILE
            }
            if (!missing) throw error
            emptyMap()
        }
        val snapshot = mergeDevice(previous, days)
        // 原子写：裸 `writeFile` 是「先截断再分块写」，中途断线留下 0 字节 / 半份 JSON。
        // 快照坏掉的后果是这台设备当天的时长从合计里消失（读侧只能跳过整份文件），
        // 而合并语义是「同设备取 max」，丢一轮就再也补不回来。
        smb.writeFileAtomically(
            settings, password, ownPath, Json.encodeToString(snapshot).encodeToByteArray(),
            backupBytes = runCatching { Json.encodeToString(previous).encodeToByteArray() }.getOrNull(),
        )
        return totals(smb.list(settings, password, directory).filter {
            !it.isDirectory && it.name != name && it.name.endsWith(".json")
        }.mapNotNull { entry ->
            // 一台设备写了半截 / 非数字的 JSON 不能让整次统计失败（表现为
            // 「今日阅读 0 分钟」且再也不更新）；坏文件跳过即可。
            runCatching {
                Json.decodeFromString<Map<String, Double>>(
                    smb.readFile(settings, password, entry.path).decodeToString(),
                )
            }.onFailure {
                android.util.Log.w("Bookself", "阅读时长快照不可读，已跳过：${entry.path}", it)
            }.getOrNull()
        })
    }

    // ---------------------------------------------------------------
    // 阅读计划侧车（daily goal + per-day reading time）
    // ---------------------------------------------------------------

    private fun isMissing(error: Throwable): Boolean {
        var t: Throwable? = error
        while (t != null) {
            if (t is SMBApiException) {
                return t.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND ||
                    t.status == NtStatus.STATUS_NO_SUCH_FILE ||
                    t.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND
            }
            val text = (t.message ?: "") + t.javaClass.name
            if (text.contains("not exist", true) || text.contains("not found", true) ||
                text.contains("NoSuchFile", true) || text.contains("OBJECT_NAME_NOT_FOUND", true) ||
                text.contains("OBJECT_PATH_NOT_FOUND", true)
            ) return true
            t = t.cause
        }
        return false
    }

    /**
     * 读旧版阅读时长目录（`.bookself/reading-time-v1/<deviceID>.json`）：
     * `设备 ID → 天 → 秒`。目录不存在 → 空；坏文件 / 读失败的文件跳过，
     * 不能让一份坏快照把整次计划同步拖垮。
     */
    suspend fun legacySegments(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
    ): Map<String, Map<String, Double>> {
        val directory = SmbClient.normalizePath(settings.folderPath + "/.bookself/reading-time-v1")
        val entries = try {
            smb.list(settings, password, directory)
        } catch (e: Exception) {
            if (isMissing(e)) return emptyMap()
            throw e
        }
        val segments = LinkedHashMap<String, Map<String, Double>>()
        for (entry in entries) {
            if (entry.isDirectory || !entry.name.endsWith(".json")) continue
            val snapshot = runCatching {
                Json.decodeFromString<Map<String, Double>>(
                    smb.readFile(settings, password, entry.path).decodeToString(),
                )
            }.onFailure {
                android.util.Log.w("Bookself", "旧阅读时长快照不可读，已跳过：${entry.path}", it)
            }.getOrNull() ?: continue
            val id = entry.name.removeSuffix(".json")
            if (id.isNotEmpty()) segments[id] = snapshot
        }
        return segments
    }

    /** 把本机当天秒数写回旧快照（同设备取 max，与 [run] 语义一致）。混合版本兼容用。 */
    suspend fun writeLegacySnapshot(
        smb: SidecarFileSystem,
        settings: ServerSettings,
        password: String,
        id: String,
        days: Map<String, Double>,
    ) {
        val directory = SmbClient.normalizePath(settings.folderPath + "/.bookself/reading-time-v1")
        smb.mkdirs(settings, password, directory)
        val path = "$directory/$id.json"
        val previous = try {
            Json.decodeFromString<Map<String, Double>>(smb.readFile(settings, password, path).decodeToString())
        } catch (e: Exception) {
            if (!isMissing(e)) throw e
            emptyMap()
        }
        val merged = mergeDevice(previous, days)
        // 与 [run] 同口径：旧版快照也是多设备共享的合计来源，写坏一份就少一份时长。
        smb.writeFileAtomically(
            settings, password, path, Json.encodeToString(merged).encodeToByteArray(),
            backupBytes = runCatching { Json.encodeToString(previous).encodeToByteArray() }.getOrNull(),
        )
    }

    /**
     * 由本机状态构造待同步记录（纯函数，可 JVM 单测）。
     *
     * 目标编辑时间：目标与上次成功同步的基线一致 → 沿用基线的 `goalUpdatedAt`
     * （本机没改过，哪怕基线时间是空串也原样沿用，避免每次同步都刷新成 now）；
     * 改过 → 本次同步时刻算修改时间；从未同步过（无基线）→ 空串，让服务器上
     * 已有的目标优先，避免新装设备用默认 30 分钟盖掉别人的设置。
     */
    fun localPlan(
        goalMinutes: Int,
        ownDays: Map<String, Double>,
        deviceID: String,
        baseline: ReadingPlanRecord?,
        now: String,
    ): ReadingPlanRecord {
        val goal = ReadingPlanRecord.normalizedGoal(goalMinutes)
        val goalStamp = when {
            baseline == null -> ""
            baseline.dailyGoalMinutes == goal -> baseline.goalUpdatedAt
            else -> now
        }
        val days = LinkedHashMap<String, Map<String, Double>>()
        for ((day, seconds) in ownDays) {
            if (!ReadingPlanRecord.isDayKey(day)) continue
            val value = ReadingPlanRecord.sanitizedSeconds(seconds)
            if (value <= 0.0) continue
            days[day] = mapOf(deviceID to value)
        }
        return ReadingPlanRecord(
            version = 1,
            dailyGoalMinutes = goal,
            goalUpdatedAt = goalStamp,
            days = days.toList().sortedBy { it.first }.toMap(LinkedHashMap()),
            updatedAt = now,
        )
    }

    /** 其他设备当天秒数合计（与 [ReadingPlanRecord.peerTotals] 同一口径）。 */
    fun peers(plan: ReadingPlanRecord, deviceID: String): Map<String, Double> =
        ReadingPlanRecord.peerTotals(plan, deviceID)

    /**
     * 阅读计划的一次完整同步：读远端 → 合并 → （内容有变时）写回 → 返回合并结果。
     * 网络失败直接抛出，由调用方暂存 pending 并保留本机值。
     */
    suspend fun runPlan(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
        local: ReadingPlanRecord,
    ): PlanRunOutcome {
        // 吸收旧版快照（混合版本期间旧客户端只写 reading-time-v1），
        // 这样升级后历史时长不会从统计里消失；同设备按 max 合并，不重复计数。
        val legacy = legacySegments(smb, settings, password)
        val seeded = if (legacy.isEmpty()) local else ReadingPlanRecord.merged(
            local,
            ReadingPlanRecord(days = ReadingPlanRecord.daysFromDeviceSegments(legacy)),
        )
        val store = SidecarStore(smb, settings, password)
        val remote = store.loadReadingPlan()
        val merged = if (remote == null) seeded else ReadingPlanRecord.merged(seeded, remote)
        val wroteRemote = remote == null || !ReadingPlanRecord.sameContent(remote, merged)
        if (wroteRemote) {
            store.saveReadingPlan(merged)
        }
        return PlanRunOutcome(merged, wroteRemote)
    }

    /** 一次计划同步的合并结果 + 是否真的写了服务器（设置页给结论用）。 */
    data class PlanRunOutcome(
        val plan: ReadingPlanRecord,
        val wroteRemote: Boolean,
    )
}
