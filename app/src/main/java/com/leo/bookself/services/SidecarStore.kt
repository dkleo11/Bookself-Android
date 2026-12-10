package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.model.mergeRecords
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import android.os.Build
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// MARK: - Home shelf record (cross-device "recent reading")

/**
 * 首页内容记录的一条：哪本书、最近一次打开时间与当时的进度，以及「已读完」状态。
 *
 * 同时写在服务器 `<图书文件夹>/.bookself/home.json` 与本机
 * `filesDir/Records/Home/<server identity>.json`（离线镜像）。日期是
 * ISO-8601 无小数秒，与侧车同一格式，iOS 读写逐字段兼容。
 *
 * `isFinished` 是后加的字段：旧 home.json 没有这个键，解码默认未读完，
 * 新端写出的 JSON 旧端会当作未知键忽略，两端向前/向后都兼容。
 * `updatedAt` 是「已读完状态」的修改时间：翻页只刷新 `lastOpened`/`progress`，
 * 不得改动 `updatedAt`，这样另一台设备较新的状态不会被普通阅读覆盖。
 */
@Serializable
data class HomeIndexEntry(
    var bookKey: String = "",
    var relativePath: String = "",
    var title: String = "",
    var lastOpened: String = "",
    var progress: Double = 0.0,
    var updatedAt: String = "",
    var deviceName: String = "",
    var isFinished: Boolean = false,
)

@Serializable
data class HomeIndex(
    var version: Int = 1,
    var books: List<HomeIndexEntry> = emptyList(),
    var updatedAt: String = iso8601Now(),
) {
    companion object {
        /**
         * 合并首页记录，两个字段族各自独立决胜（与 iOS `HomeIndex.combine` 逐条一致）：
         *
         * 1. 阅读位置（`lastOpened` / `progress` / `deviceName`）：取 `lastOpened`
         *    更晚的一条；时间相同再比 `updatedAt`、进度，最后取前者（确定性）。
         * 2. 已读完状态（`isFinished` + `updatedAt`）：取 `updatedAt` 更晚的一条，
         *    即「最后一次改状态」的设备获胜；时间相同时未读完获胜，所以同步可以
         *    取消已读完，不会被另一端残留的 true 钉住。
         *
         * 两者互不影响：普通翻页刷新 `lastOpened` 不会把另一台设备更晚的完成
         * 状态冲掉，完成状态也不会改写最近打开排序（排序只看 `lastOpened`）。
         * 输出按 lastOpened 倒序、最多 300 条，与 iOS 相同。
         */
        fun merged(local: HomeIndex?, remote: HomeIndex?): HomeIndex {
            val byKey = LinkedHashMap<String, HomeIndexEntry>()
            for (entry in (local?.books ?: emptyList()) + (remote?.books ?: emptyList())) {
                if (entry.bookKey.isBlank()) continue
                val existing = byKey[entry.bookKey]
                byKey[entry.bookKey] = if (existing == null) entry else combine(existing, entry)
            }
            val books = byKey.values.sortedWith(
                compareByDescending<HomeIndexEntry> { iso8601Parse(it.lastOpened) ?: Instant.MIN }
                    .thenByDescending { it.updatedAt }
                    .thenBy { it.bookKey }
            ).take(300)
            return HomeIndex(1, books, iso8601Now())
        }

        /** 同一 bookKey 的两条记录合成一条；结果与参数顺序无关。 */
        internal fun combine(a: HomeIndexEntry, b: HomeIndexEntry): HomeIndexEntry {
            val position = if (isNewerPosition(a, b)) a else b
            val other = if (position === a) b else a
            val state = if (isNewerState(a, b)) a else b
            var entry = position.copy(
                updatedAt = state.updatedAt,
                isFinished = state.isFinished,
            )
            if (entry.relativePath.isBlank()) entry = entry.copy(relativePath = other.relativePath)
            if (entry.title.isBlank()) entry = entry.copy(title = other.title)
            if (entry.bookKey.isBlank()) entry = entry.copy(bookKey = other.bookKey)
            val progress = if (entry.progress.isFinite()) entry.progress.coerceIn(0.0, 1.0) else 0.0
            return entry.copy(progress = progress)
        }

        private fun isNewerPosition(a: HomeIndexEntry, b: HomeIndexEntry): Boolean {
            val aOpened = iso8601Parse(a.lastOpened) ?: Instant.MIN
            val bOpened = iso8601Parse(b.lastOpened) ?: Instant.MIN
            if (aOpened != bOpened) return aOpened > bOpened
            val aUpdated = iso8601Parse(a.updatedAt) ?: Instant.MIN
            val bUpdated = iso8601Parse(b.updatedAt) ?: Instant.MIN
            if (aUpdated != bUpdated) return aUpdated > bUpdated
            return a.progress > b.progress
        }

        /** `updatedAt` 更晚者获胜；同一时刻「未读完」获胜（取消已读优先，两端一致）。 */
        private fun isNewerState(a: HomeIndexEntry, b: HomeIndexEntry): Boolean {
            val aUpdated = iso8601Parse(a.updatedAt) ?: Instant.MIN
            val bUpdated = iso8601Parse(b.updatedAt) ?: Instant.MIN
            if (aUpdated != bUpdated) return aUpdated > bUpdated
            if (a.isFinished != b.isFinished) return !a.isFinished
            return true
        }
    }
}

/**
 * 阅读计划侧车（跨端共享）：每日目标 + 按「天 × 设备」记录的阅读秒数。
 *
 * 独立文件 `<图书文件夹>/.bookself/reading-plan.json`，不写进每本书的
 * `records/<bookKey>.json`：bookKey / locator / deletions 契约完全不动；
 * 老客户端不认识这个文件，直接忽略。
 *
 * 字段与 iOS `ReadingPlanRecord` 同名同义；时间戳是 ISO-8601 无小数秒字符串。
 * 合并规则见 [merged]：目标取 `goalUpdatedAt` 更晚的一方；每天每台设备取
 * `max(秒数)`（与既有 `ReadingTimeSync.mergeDevice` 语义一致，重试 / 重复同步
 * 永远不会把时长翻倍或回退）。缺失字段一律按默认值解码（兼容旧数据 / 半份 JSON）。
 */
@Serializable
data class ReadingPlanRecord(
    var version: Int = 1,
    var dailyGoalMinutes: Int = DEFAULT_GOAL_MINUTES,
    var goalUpdatedAt: String = "",
    var days: Map<String, Map<String, Double>> = emptyMap(),
    var updatedAt: String = "",
    var deviceName: String = "",
) {
    companion object {
        const val DEFAULT_GOAL_MINUTES = 30
        const val GOAL_MIN = 5
        const val GOAL_MAX = 180
        const val DAY_LIMIT = 86400.0

        fun normalizedGoal(value: Int): Int =
            if (value in GOAL_MIN..GOAL_MAX) value else DEFAULT_GOAL_MINUTES

        fun sanitizedSeconds(value: Double): Double =
            if (value.isFinite()) value.coerceIn(0.0, DAY_LIMIT) else 0.0

        fun isDayKey(key: String): Boolean = ReadingTimeSync.dayPattern.matches(key)

        fun sanitizedDays(input: Map<String, Map<String, Double>>): Map<String, Map<String, Double>> {
            val output = LinkedHashMap<String, Map<String, Double>>()
            for ((day, devices) in input) {
                if (!isDayKey(day)) continue
                val cleaned = LinkedHashMap<String, Double>()
                for ((device, seconds) in devices) {
                    val id = device.trim()
                    val value = sanitizedSeconds(seconds)
                    if (id.isEmpty() || value <= 0.0) continue
                    cleaned[id] = maxOf(cleaned[id] ?: 0.0, value)
                }
                if (cleaned.isNotEmpty()) output[day] = cleaned
            }
            return output
        }

        /** 结果与参数顺序无关：目标按修改时间取较晚；每天每台设备取较大秒数。 */
        fun merged(local: ReadingPlanRecord, remote: ReadingPlanRecord): ReadingPlanRecord {
            val localTime = stampDate(local.goalUpdatedAt)
            val remoteTime = stampDate(remote.goalUpdatedAt)
            val goal = when {
                localTime != remoteTime -> if (localTime > remoteTime) local else remote
                local.dailyGoalMinutes != remote.dailyGoalMinutes ->
                    if (local.dailyGoalMinutes > remote.dailyGoalMinutes) local else remote
                else -> null
            }
            // 同秒同值但时间串格式不同时也要收敛到同一份（取字典序较大者）。
            val goalStamp = when {
                goal != null -> goal.goalUpdatedAt
                else -> maxOf(local.goalUpdatedAt, remote.goalUpdatedAt)
            }

            val mergedDays = LinkedHashMap<String, Map<String, Double>>()
            for (source in listOf(local.days, remote.days)) {
                for ((day, devices) in source) {
                    if (!isDayKey(day)) continue
                    val existing = (mergedDays[day] ?: emptyMap()).toMutableMap()
                    for ((device, seconds) in devices) {
                        val id = device.trim()
                        if (id.isEmpty()) continue
                        val value = sanitizedSeconds(seconds)
                        if (value <= 0.0) continue
                        existing[id] = maxOf(existing[id] ?: 0.0, value)
                    }
                    if (existing.isNotEmpty()) {
                        mergedDays[day] = existing.toList()
                            .sortedBy { it.first }
                            .toMap(LinkedHashMap())
                    }
                }
            }

            return ReadingPlanRecord(
                version = maxOf(local.version, remote.version),
                dailyGoalMinutes = normalizedGoal(
                    goal?.dailyGoalMinutes ?: local.dailyGoalMinutes
                ),
                goalUpdatedAt = goalStamp,
                days = mergedDays.toList().sortedBy { it.first }.toMap(LinkedHashMap()),
                updatedAt = laterStamp(local.updatedAt, remote.updatedAt),
            )
        }

        /** 各设备当天秒数求和 = 当天总阅读秒数（按 86400 封顶）。 */
        fun totals(plan: ReadingPlanRecord): Map<String, Double> {
            val totals = LinkedHashMap<String, Double>()
            for ((day, devices) in plan.days) {
                totals[day] = sanitizedSeconds(devices.values.sumOf { sanitizedSeconds(it) })
            }
            return totals
        }

        /** 除本机外的其他设备当天秒数合计（写回本机 peer 快照，供首页 / 设置页显示）。 */
        fun peerTotals(plan: ReadingPlanRecord, deviceID: String): Map<String, Double> {
            val totals = LinkedHashMap<String, Double>()
            for ((day, devices) in plan.days) {
                val sum = devices.entries.sumOf { entry ->
                    if (entry.key == deviceID) 0.0 else sanitizedSeconds(entry.value)
                }
                val clamped = sanitizedSeconds(sum)
                if (clamped > 0.0) totals[day] = clamped
            }
            return totals
        }

        /** 旧阅读时长快照（`deviceID → day → seconds`）转成计划里的「天 → 设备 → 秒」。 */
        fun daysFromDeviceSegments(segments: Map<String, Map<String, Double>>): Map<String, Map<String, Double>> {
            val days = LinkedHashMap<String, MutableMap<String, Double>>()
            for ((device, snapshot) in segments) {
                val id = device.trim()
                if (id.isEmpty()) continue
                for ((day, seconds) in snapshot) {
                    if (!isDayKey(day)) continue
                    val value = sanitizedSeconds(seconds)
                    if (value <= 0.0) continue
                    val devices = days.getOrPut(day) { LinkedHashMap() }
                    devices[id] = maxOf(devices[id] ?: 0.0, value)
                }
            }
            return days.toList().sortedBy { it.first }.toMap(LinkedHashMap())
        }

        /** 从计划里取出某台设备自己的「天 → 秒」（写回旧快照用）。 */
        fun ownDays(plan: ReadingPlanRecord, deviceID: String): Map<String, Double> {
            val days = LinkedHashMap<String, Double>()
            for ((day, devices) in plan.days) {
                val seconds = devices[deviceID] ?: continue
                val value = sanitizedSeconds(seconds)
                if (value > 0.0) days[day] = value
            }
            return days
        }

        /** 除 `updatedAt` / `deviceName` 外的内容是否一致（避免无改动也反复写服务器）。 */
        fun sameContent(a: ReadingPlanRecord, b: ReadingPlanRecord): Boolean =
            a.dailyGoalMinutes == b.dailyGoalMinutes &&
                a.goalUpdatedAt == b.goalUpdatedAt &&
                a.days == b.days

        fun formatStamp(instant: Instant): String =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .withZone(ZoneOffset.UTC)
                .format(instant)

        fun stampDate(value: String?): Instant =
            iso8601Parse(value) ?: Instant.MIN

        fun laterStamp(a: String, b: String): String {
            val da = stampDate(a)
            val db = stampDate(b)
            if (da != db) return if (da > db) a else b
            if (a.isEmpty()) return b
            if (b.isEmpty()) return a
            return maxOf(a, b)
        }
    }
}

/**
 * Reads/writes per-book records over SMB: `<folderPath>/.bookself/records/<bookKey>.json`.
 * bookKey = SHA256(relativePath) first 24 hex chars — identical to iOS, so the
 * same server folder is shared by both platforms.
 */
class SidecarStore(
    private val smb: SmbClient,
    private val settings: ServerSettings,
    private val password: String,
) : SidecarRemote {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    companion object {
        const val CONTAINER = ".bookself"
        const val RECORDS = "records"

        /**
         * 服务器书的侧车 key：与 iOS `SidecarStore.bookKey(forRelativePath:)` 逐字一致——
         * 先 `SmbClient.normalizePath`（补前导 `/`、折叠 `//`、去 `./` `..`、`\`→`/`），
         * 再取 SHA-256 前 24 个 hex 字符。
         *
         * 只 trim 不归一化时，`书.epub` 与 `/书.epub`、`/a//b.epub` 会算出不同 key，
         * 两端各写一份 `<key>.json`，表现为「iPad 上的进度 Android 看不到」。
         */
        fun bookKeyForRelativePath(path: String): String {
            val trimmed = path.trim()
            val normalized = if (trimmed.isEmpty()) "" else SmbClient.normalizePath(trimmed)
            return Hashing.sha256Hex(normalized).take(24)
        }

        /** 1.0.1 之前的公式（只 trim）；只用于升级时读回旧记录文件。 */
        fun legacyBookKeyForRelativePath(path: String): String =
            Hashing.sha256Hex(path.trim()).take(24)

        /** 旧 key 候选：原样路径 + 去掉前导 `/` 的历史形态（迁移前可能没补 `/`）。 */
        fun legacyBookKeysForPath(path: String): List<String> =
            listOf(
                legacyBookKeyForRelativePath(path),
                legacyBookKeyForRelativePath(path.trim().removePrefix("/")),
            ).distinct()

        fun deviceName(): String = Build.MODEL ?: "Android"

        /** Join share-relative path: "/" and "" both mean share root. */
        fun join(base: String, component: String): String {
            var head = base.trim()
            while (head.length > 1 && head.endsWith("/")) head = head.dropLast(1)
            if (head == "/") head = ""
            return "$head/$component"
        }
    }

    val folderPath: String get() = settings.normalizedFolderPath()
    val containerPath: String get() = join(folderPath, CONTAINER)
    val recordsPath: String get() = join(containerPath, RECORDS)

    suspend fun ensureContainer() {
        if (smb.exists(settings, password, containerPath)) return
        smb.mkdirs(settings, password, containerPath)
        if (!smb.exists(settings, password, containerPath)) {
            // Retry once: another device may have created it concurrently.
            smb.mkdirs(settings, password, containerPath)
        }
        smb.mkdirs(settings, password, recordsPath)
    }

    private fun recordPath(bookKey: String): String =
        join(recordsPath, fileNameFor(bookKey))

    private fun fileNameFor(bookKey: String): String {
        val safe = bookKey.trim().filter { ch ->
            ch.code < 128 && (ch.isLetterOrDigit() || ch == '-' || ch == '_')
        }
        val base = safe.ifEmpty { bookKeyForRelativePath(bookKey.trim()) }
        return "$base.json"
    }

    /** Missing file / empty tombstone / broken JSON → null (iOS semantics). */
    override suspend fun loadRecord(bookKey: String): BookRecord? {
        val path = recordPath(bookKey)
        val data = try {
            smb.readFile(settings, password, path)
        } catch (e: Exception) {
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        return runCatching { json.decodeFromString<BookRecord>(data.decodeToString()) }.getOrNull()
    }

    override suspend fun saveRecord(input: BookRecord) {
        var record = input
        if (record.bookKey.isEmpty()) record.bookKey = bookKeyForRelativePath(record.relativePath)
        if (record.deviceName.isEmpty()) record.deviceName = deviceName()
        record = cleanRecordForWrite(record)

        ensureContainer()

        val remote = runCatching { loadRecord(record.bookKey) }.getOrNull()
        if (remote != null) {
            // 服务器上另一台设备可能刚写了书签/笔记/标注。无条件按字段合并：
            // 标量取较新一方，集合按 id 并集，避免本地更新时把对方的集合整条覆盖掉。
            record = mergeSidecarRecordForSave(record, remote)
        }

        // 合并后的最终记录再清洗一次（较新一方可能自带 NaN 进度 / 负页码）。
        record = cleanRecordForWrite(record).copy(updatedAt = iso8601Now(), deviceName = deviceName())
        smb.writeFile(settings, password, recordPath(record.bookKey), json.encodeToString(record).toByteArray())
    }

    /** Tombstone: an empty file reads back as "no record". Best effort. */
    suspend fun deleteRecord(bookKey: String) {
        runCatching {
            smb.writeFile(settings, password, recordPath(bookKey), ByteArray(0))
        }
    }

    /**
     * 原样写一条记录（不改 `updatedAt` / `deviceName`）。
     *
     * 只用于升级迁移：旧 key 读到的记录复制到新 key 时，绝不能把「迁移时刻」冒充成
     * 「内容时刻」——那会让另一台设备更新的进度在后续同步里被判成「旧的一方」。
     */
    suspend fun restoreRecord(record: BookRecord) {
        var restored = record
        if (restored.bookKey.isEmpty()) restored.bookKey = bookKeyForRelativePath(restored.relativePath)
        ensureContainer()
        smb.writeFile(
            settings, password, recordPath(restored.bookKey),
            json.encodeToString(cleanRecordForWrite(restored)).toByteArray(),
        )
    }

    // MARK: - Home shelf record

    /** 首页内容记录文件：与侧车同一容器，放共享文件夹内，多端可读写。 */
    val homeIndexPath: String
        get() = join(containerPath, "home.json")

    /** 读 home.json；不存在 / 空文件 / 坏 JSON → null。IO 错误照常抛。 */
    suspend fun loadHomeIndex(): HomeIndex? {
        val data = try {
            smb.readFile(settings, password, homeIndexPath)
        } catch (e: Exception) {
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        return runCatching { json.decodeFromString(HomeIndex.serializer(), data.decodeToString()) }.getOrNull()
    }

    /**
     * 写入合并后的首页记录。写前再读一次服务器副本并合并：SMB 没有 CAS，
     * 这一步把「另一台设备更新的 lastOpened 被旧结果覆盖」的窗口缩到最小。
     */
    suspend fun saveHomeIndex(index: HomeIndex) {
        ensureContainer()
        val latest = runCatching { loadHomeIndex() }.getOrNull()
        val merged = HomeIndex.merged(index, latest)
        smb.writeFile(settings, password, homeIndexPath, json.encodeToString(HomeIndex.serializer(), merged).toByteArray())
    }

    // MARK: - Reading plan record

    /** 阅读计划文件：`.bookself/reading-plan.json`（与书籍记录同一容器，不碰 bookKey 契约）。 */
    val readingPlanPath: String
        get() = join(containerPath, "reading-plan.json")

    /** 读阅读计划；不存在 / 空文件 → null；坏 JSON → null（下次写入按本机重建）。 */
    suspend fun loadReadingPlan(): ReadingPlanRecord? {
        val data = try {
            smb.readFile(settings, password, readingPlanPath)
        } catch (e: Exception) {
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        return runCatching {
            json.decodeFromString<ReadingPlanRecord>(data.decodeToString())
        }.onFailure {
            android.util.Log.w("Bookself", "阅读计划侧车损坏，按缺省处理：${it.message}", it)
        }.getOrNull()
    }

    /**
     * 写阅读计划：写前再读一次服务器副本并合并（SMB 没有 CAS，尽量缩小与另一台设备的
     * 覆盖窗口）。时间戳是 ISO-8601 无小数秒字符串。
     */
    suspend fun saveReadingPlan(plan: ReadingPlanRecord) {
        var output = plan.copy(
            version = maxOf(plan.version, 1),
            dailyGoalMinutes = ReadingPlanRecord.normalizedGoal(plan.dailyGoalMinutes),
            days = ReadingPlanRecord.sanitizedDays(plan.days),
        )
        ensureContainer()
        val latest = runCatching { loadReadingPlan() }.getOrNull()
        if (latest != null) output = ReadingPlanRecord.merged(output, latest)
        output = output.copy(updatedAt = iso8601Now(), deviceName = deviceName())
        smb.writeFile(
            settings, password, readingPlanPath,
            json.encodeToString(ReadingPlanRecord.serializer(), output).toByteArray(),
        )
    }

    private fun isNotFound(e: Exception): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val text = (t.message ?: "") + t.javaClass.name
            if (text.contains("not exist", true) ||
                text.contains("not found", true) ||
                text.contains("NoSuchFile", true) ||
                text.contains("OBJECT_NAME_NOT_FOUND", true) ||
                text.contains("STATUS_OBJECT_PATH_NOT_FOUND", true) ||
                text.contains("BKID", true)
            ) return true
            t = t.cause
        }
        return false
    }
}

/**
 * Sidecar 保存前的合并（BUGFIX 报告第 2 条）：本地与服务器两份记录都存在时
 * **无条件**按字段合并，避免本地 updatedAt 更新或相等时把另一台设备新加的
 * 书签/笔记/标注整条覆盖。`mergeRecords(local, remote)` 以第二个参数为底，
 * 所以把较新的一方放第二位，标量（progress/page/locator）取较新一方。
 */
internal fun mergeSidecarRecordForSave(local: BookRecord, remote: BookRecord): BookRecord =
    if (isRecordNewer(remote.updatedAt, local.updatedAt)) {
        mergeRecords(local, remote)
    } else {
        mergeRecords(remote, local)
    }

// =====================================================================
// 阅读记录同步核心：手动同步 / 不同步 / 进行中状态 / 失败暂存 / 冲突选择
//
// 三层，全部零 Android 依赖（可 JVM 单测）：
//   1. BookRecordSyncPlanner —— 纯决策：根据 local / remote / base 算同步计划。
//   2. SidecarRemote / SyncMetaStore —— 可替换的 IO 端口（SMB 读写 + 本机元数据）。
//   3. BookRecordSyncer —— 执行器：串起基线、待重试日志与陈旧保护，供阅读器/书库接线。
//
// 旧 loadRecord / saveRecord / deleteRecord 的签名与侧车 JSON 格式保持不变；
// 这里只新增同步入口，由调用方（ReaderView / LibraryRepository）按需接线。
// =====================================================================

/** 同步状态。UI 用它渲染「手动同步 / 不同步 / 进行中 / 已同步 / 待重试 / 冲突 / 失败」。 */
enum class BookSyncState {
    NOT_SYNCABLE, // 不同步：本机书，或服务器未配置（记录只在本机）
    NOT_SYNCED,   // 尚未同步 / 需要重试（含「结果已陈旧而放弃覆盖」）
    IN_PROGRESS,  // 进行中
    UP_TO_DATE,   // 已同步（含刚推、刚拉）
    PENDING,      // 失败已暂存本机，等待重试
    CONFLICT,     // 两端都改，等待用户选择保留哪份进度
    FAILED        // 硬失败（本机元数据损坏等）
}

/** 冲突时用户的选择：保留本机进度 / 保留服务器进度。集合（笔记/书签/标注）永远取并集。 */
enum class ConflictChoice { KEEP_LOCAL, KEEP_REMOTE }

/** 冲突快照：两份完整记录，集合已取并集，仅标量（progress/page/locator）不同。 */
data class SyncConflict(val local: BookRecord, val remote: BookRecord)

/** 网络失败暂存的一条待重试记录（含来源说明），落本机文件，重启后仍可重放。 */
@kotlinx.serialization.Serializable
data class PendingEdit(
    val record: BookRecord,
    val reason: String,
    val stagedAt: String,
)

/** 远端（sidecar）读写端口。SidecarStore 已实现本接口的签名，测试用内存假实现。 */
interface SidecarRemote {
    suspend fun loadRecord(bookKey: String): BookRecord?
    suspend fun saveRecord(input: BookRecord)
}

/** 本机同步元数据端口：上次成功同步的基线 + 待重试记录。实现见 LocalRecordStore.kt。 */
interface SyncMetaStore {
    fun readBaseline(bookKey: String): BookRecord?
    fun writeBaseline(bookKey: String, record: BookRecord)
    fun clearBaseline(bookKey: String)
    fun readPending(bookKey: String): PendingEdit?
    fun writePending(bookKey: String, edit: PendingEdit)
    fun clearPending(bookKey: String)
}

/** 纯决策结果。`Push`/`Pull` 携带要落盘的记录，`Conflict` 携带两份待选记录。 */
sealed interface SyncPlan {
    data class UpToDate(val record: BookRecord) : SyncPlan
    data class Push(val record: BookRecord) : SyncPlan
    data class Pull(val record: BookRecord) : SyncPlan
    data class Conflict(val local: BookRecord, val remote: BookRecord) : SyncPlan
}

/** 执行结果，`state` 直接映射 UI 状态。 */
sealed interface SyncOutcome {
    val state: BookSyncState

    data class Synchronized(val record: BookRecord, val wroteRemote: Boolean) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.UP_TO_DATE
    }

    data class Conflict(val local: BookRecord, val remote: BookRecord) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.CONFLICT
    }

    data class Pending(val record: BookRecord, val reason: String) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.PENDING
    }

    /** 决策后被别的设备抢先更新：本次不覆盖，调用方应重跑一次同步。 */
    data class Stale(val record: BookRecord?) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.NOT_SYNCED
    }

    data class Failed(val reason: String) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.FAILED
    }

    data class NotSyncable(val reason: String) : SyncOutcome {
        override val state: BookSyncState get() = BookSyncState.NOT_SYNCABLE
    }
}

/**
 * 纯同步决策（无 IO）。要点：
 *  - 只有「本机与基线不同」且「服务器与基线不同」才算两端都改；
 *  - 两端都改时集合（书签/笔记/标注）永远取并集 → 进度冲突不丢笔记书签；
 *  - 仅当两端**标量**（progress/page/locator）都改了且值不同才判定冲突；
 *  - 无基线（首次同步 / 重启后首开）不做冲突判定：收敛为并集，标量取较新一方，
 *    避免重启后把正常差异误报成冲突。
 */
object BookRecordSyncPlanner {

    fun plan(local: BookRecord, remote: BookRecord?, base: BookRecord?): SyncPlan {
        if (remote == null) return SyncPlan.Push(local)

        if (base == null) {
            val chosen =
                if (isBodyNewer(local, remote)) mergeRecords(remote, local) else mergeRecords(local, remote)
            return if (sameBody(chosen, remote)) SyncPlan.Pull(remote) else SyncPlan.Push(chosen)
        }

        val localChanged = bodyDiffers(local, base)
        val remoteChanged = bodyDiffers(remote, base)
        if (!localChanged && !remoteChanged) return SyncPlan.UpToDate(base)
        if (localChanged && !remoteChanged) return SyncPlan.Push(mergeRecords(remote, local))
        if (!localChanged && remoteChanged) return SyncPlan.Pull(remote)

        // 两端都改：集合并集；标量再按「是否都改且值不同」判断冲突。
        val union = mergeRecords(local, remote)
        val localSide = withScalars(union, local)
        val remoteSide = withScalars(union, remote)
        val localScalarChanged = scalarDiffers(local, base)
        val remoteScalarChanged = scalarDiffers(remote, base)
        return when {
            localScalarChanged && remoteScalarChanged && scalarDiffers(local, remote) ->
                SyncPlan.Conflict(localSide, remoteSide)
            localScalarChanged -> SyncPlan.Push(localSide)
            remoteScalarChanged -> SyncPlan.Push(remoteSide)
            // 只改了集合、或两端标量恰好一致：按时间取较新一方，集合已并集。
            else -> SyncPlan.Push(if (isBodyNewer(local, remote)) localSide else remoteSide)
        }
    }

    /** 取 `base` 的记录内容（含并集集合），但标量用 `scalars` 的。 */
    fun withScalars(base: BookRecord, scalars: BookRecord): BookRecord = base.copy(
        progress = scalars.progress,
        page = scalars.page,
        locator = scalars.locator,
        updatedAt = scalars.updatedAt,
        deviceName = scalars.deviceName.ifBlank { base.deviceName },
    )

    /** 标量（进度 / 页码 / 位置）是否有差异。进度用极小 epsilon 抵御浮点噪声。 */
    fun scalarDiffers(a: BookRecord, b: BookRecord): Boolean {
        val progressDelta = kotlin.math.abs(a.progress - b.progress)
        return progressDelta > 1e-9 ||
            a.page != b.page ||
            (a.locator ?: "") != (b.locator ?: "")
    }

    /** 墓碑集合是否相同（顺序无关，按 kind/id/deletedAt 排序后逐项比）。 */
    fun deletionsEqual(a: BookRecord, b: BookRecord): Boolean =
        a.allDeletions.sortedWith(deletionOrder) == b.allDeletions.sortedWith(deletionOrder)

    private val deletionOrder: Comparator<RecordDeletion> =
        compareBy<RecordDeletion>({ it.kind.name }, { it.id }, { it.deletedAt })

    /** 集合（书签 / 笔记 / 标注 + 删除墓碑）是否完全相同（顺序无关，按 id 排序后逐项比）。 */
    fun collectionsEqual(a: BookRecord, b: BookRecord): Boolean =
        a.bookmarks.sortedBy { it.id } == b.bookmarks.sortedBy { it.id } &&
            a.notes.sortedBy { it.id } == b.notes.sortedBy { it.id } &&
            a.highlights.sortedBy { it.id } == b.highlights.sortedBy { it.id } &&
            deletionsEqual(a, b)

    /** 记录「内容」是否不同（忽略 updatedAt / deviceName 这些元数据）。 */
    fun bodyDiffers(a: BookRecord, b: BookRecord): Boolean =
        scalarDiffers(a, b) || !collectionsEqual(a, b)

    fun sameBody(a: BookRecord, b: BookRecord): Boolean = !bodyDiffers(a, b)

    fun isBodyNewer(candidate: BookRecord, reference: BookRecord): Boolean =
        isRecordNewer(candidate.updatedAt, reference.updatedAt)
}

/**
 * 可接线的同步执行器。典型接线（阅读器 / 书库）：
 * ```
 * val syncer = BookRecordSyncer(SidecarStore(smb, settings, pwd), FileSyncMetaStore.forContext(ctx))
 * val outcome = syncer.sync(bookKey, localRecord)   // 手动同步 / 后台同步都走它
 * when (outcome) {
 *   is SyncOutcome.Conflict -> 显示两份 progress，用户选后调用 resolveConflict()
 *   is SyncOutcome.Pending  -> 弹失败提示（数据已暂存本机，可稍后重试）
 *   ...
 * }
 * ```
 * 本机书不接这里：直接返回 `SyncOutcome.NotSyncable`（见 `markNotSyncable`）。
 */
class BookRecordSyncer(
    private val remote: SidecarRemote,
    private val meta: SyncMetaStore,
    private val now: () -> String = { iso8601Now() },
    private val deviceName: () -> String = { SidecarStore.deviceName() },
    private val onState: ((String, BookSyncState) -> Unit)? = null,
) {
    private val states = mutableMapOf<String, BookSyncState>()
    private val conflicts = mutableMapOf<String, SyncConflict>()

    @Synchronized
    fun status(bookKey: String): BookSyncState =
        states[bookKey]
            ?: if (meta.readPending(bookKey) != null) BookSyncState.PENDING else BookSyncState.NOT_SYNCED

    @Synchronized
    fun conflict(bookKey: String): SyncConflict? = conflicts[bookKey]

    /** 本机书 / 服务器未配置：明确「不同步」，供 UI 显示对应状态。 */
    fun markNotSyncable(bookKey: String, reason: String): SyncOutcome {
        remember(bookKey, BookSyncState.NOT_SYNCABLE)
        return SyncOutcome.NotSyncable(reason)
    }

    /** 手动同步 / 后台同步统一入口。`local` 是这台设备当前的记录。 */
    suspend fun sync(bookKey: String, local: BookRecord): SyncOutcome =
        runSync(bookKey, local, resolveChoice = null)

    /** 用户在冲突弹窗里选了某份进度后调用。集合仍取两份并集，不丢笔记书签。 */
    suspend fun resolveConflict(bookKey: String, local: BookRecord, choice: ConflictChoice): SyncOutcome =
        runSync(bookKey, local, resolveChoice = choice)

    /** 网络恢复后重放上次暂存的记录。 */
    suspend fun retryPending(bookKey: String): SyncOutcome {
        val edit = meta.readPending(bookKey)
            ?: return SyncOutcome.Failed("没有待重试的同步记录")
        return runSync(bookKey, edit.record, resolveChoice = null)
    }

    // ---------------------------------------------------------------

    private suspend fun runSync(
        bookKey: String,
        localInput: BookRecord,
        resolveChoice: ConflictChoice?,
    ): SyncOutcome {
        remember(bookKey, BookSyncState.IN_PROGRESS)
        val local = mergePendingIntoLocal(bookKey, localInput)

        // 读远端：失败（断网/超时）即暂存本机，绝不丢用户这一份。
        val remoteNow = try {
            remote.loadRecord(bookKey)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程取消不是网络失败：不能写 pending / 改同步状态，原样交回上层。
            throw e
        } catch (e: Exception) {
            return stagePending(bookKey, local, e)
        }

        val plan: SyncPlan = if (resolveChoice != null) {
            if (remoteNow == null) {
                if (resolveChoice == ConflictChoice.KEEP_LOCAL) SyncPlan.Push(local)
                else return SyncOutcome.NotSyncable("服务器上没有可保留的版本")
            } else {
                val union = mergeRecords(local, remoteNow)
                val chosen = when (resolveChoice) {
                    ConflictChoice.KEEP_LOCAL -> BookRecordSyncPlanner.withScalars(union, local)
                    ConflictChoice.KEEP_REMOTE -> BookRecordSyncPlanner.withScalars(union, remoteNow)
                }
                SyncPlan.Push(chosen)
            }
        } else {
            BookRecordSyncPlanner.plan(local, remoteNow, meta.readBaseline(bookKey))
        }

        return execute(bookKey, plan, remoteNow)
    }

    private suspend fun execute(
        bookKey: String,
        plan: SyncPlan,
        remoteNow: BookRecord?,
    ): SyncOutcome = when (plan) {
        is SyncPlan.UpToDate -> commitSynced(bookKey, plan.record, wroteRemote = false)
        is SyncPlan.Pull -> commitSynced(bookKey, plan.record, wroteRemote = false)

        is SyncPlan.Push -> {
            val record = cleanRecordForWrite(plan.record).copy(
                updatedAt = now(),
                deviceName = plan.record.deviceName.ifBlank { deviceName() },
            )
            when (val saved = guardedSave(bookKey, record, remoteNow)) {
                is SaveResult.Ok -> commitSynced(bookKey, record, wroteRemote = true)
                is SaveResult.Stale -> {
                    remember(bookKey, BookSyncState.NOT_SYNCED)
                    SyncOutcome.Stale(saved.current)
                }
                is SaveResult.Failure -> stagePending(bookKey, record, saved.error)
            }
        }

        is SyncPlan.Conflict -> {
            setConflict(bookKey, SyncConflict(plan.local, plan.remote))
            remember(bookKey, BookSyncState.CONFLICT)
            SyncOutcome.Conflict(plan.local, plan.remote)
        }
    }

    private fun commitSynced(bookKey: String, record: BookRecord, wroteRemote: Boolean): SyncOutcome {
        meta.writeBaseline(bookKey, record)
        meta.clearPending(bookKey)
        clearConflict(bookKey)
        remember(bookKey, BookSyncState.UP_TO_DATE)
        return SyncOutcome.Synchronized(record, wroteRemote)
    }

    private fun stagePending(bookKey: String, record: BookRecord, error: Throwable): SyncOutcome {
        val reason = error.message ?: error.javaClass.simpleName
        // 保留内容自身的 updatedAt。pending 的语义是「用户最后一次读到这份内容的时间」，
        // 用 now() 会让「失败时刻」冒充内容时刻：两天后联网时，另一台设备更新的进度会被
        // 当成「旧的一方」，被这份 pending 覆盖（跨设备进度静默回退）。
        val staged = cleanRecordForWrite(record).copy(
            deviceName = record.deviceName.ifBlank { deviceName() },
        )
        // stagedAt 才是「暂存时刻」，单独记在 PendingEdit 里。
        meta.writePending(bookKey, PendingEdit(staged, reason, now()))
        remember(bookKey, BookSyncState.PENDING)
        return SyncOutcome.Pending(staged, reason)
    }

    /**
     * 「结果已陈旧时不覆盖」：写前重读远端，若与本次决策依据的快照不一致（另一台设备
     * 刚写过，含同秒写入），放弃本次写入并回报 Stale，交给调用方重跑。SMB 没有原子 CAS，
     * 这是尽力而为的 compare-before-write。
     */
    private suspend fun guardedSave(
        bookKey: String,
        record: BookRecord,
        expectedRemote: BookRecord?,
    ): SaveResult {
        val current = try {
            remote.loadRecord(bookKey)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return SaveResult.Failure(e)
        }
        if (expectedRemote == null) {
            if (current != null && !isEmptyBody(current)) return SaveResult.Stale(current)
        } else if (current == null || current != expectedRemote) {
            return SaveResult.Stale(current)
        }
        return try {
            remote.saveRecord(record)
            SaveResult.Ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SaveResult.Failure(e)
        }
    }

    private fun mergePendingIntoLocal(bookKey: String, local: BookRecord): BookRecord {
        val pending = meta.readPending(bookKey) ?: return local
        // pending 的 updatedAt 现在保留「用户读到该内容的时间」；与本地镜像比较时
        // 取较新一方做底，集合按 id 并集（mergeRecords 已处理墓碑）。
        return if (isRecordNewer(pending.record.updatedAt, local.updatedAt)) {
            mergeRecords(local, pending.record)
        } else {
            mergeRecords(pending.record, local)
        }
    }

    private fun isEmptyBody(record: BookRecord): Boolean =
        record.progress == 0.0 &&
            record.page == null &&
            record.locator == null &&
            record.bookmarks.isEmpty() &&
            record.notes.isEmpty() &&
            record.highlights.isEmpty()

    @Synchronized
    private fun setConflict(bookKey: String, conflict: SyncConflict) {
        conflicts[bookKey] = conflict
    }

    @Synchronized
    private fun clearConflict(bookKey: String) {
        conflicts.remove(bookKey)
    }

    @Synchronized
    private fun remember(bookKey: String, state: BookSyncState) {
        states[bookKey] = state
        onState?.invoke(bookKey, state)
    }

    private sealed interface SaveResult {
        data object Ok : SaveResult
        data class Stale(val current: BookRecord?) : SaveResult
        data class Failure(val error: Exception) : SaveResult
    }
}

