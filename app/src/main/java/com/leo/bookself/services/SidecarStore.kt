package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.model.mergeRecords
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import android.os.Build
import java.io.IOException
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
            val positionProgress = if (entry.progress.isFinite()) entry.progress.coerceIn(0.0, 1.0) else 0.0
            val stateProgress = if (state.progress.isFinite()) state.progress.coerceIn(0.0, 1.0) else 0.0
            // P2-1：位置块可能来自一条陈旧完成条目（isFinished=true, progress=1.0），
            // 状态块却是另一条取消条目（isFinished=false）。两者状态字段不同时，位置块的
            // 100% 不能拼进合并结果——否则全新设备（无本机状态时间）应用后会重新归一成
            // 已读完。改为取状态获胜（取消）条目的 <1 进度，没有合法值则兜底 0。
            val positionStateDiffers = position.isFinished != entry.isFinished ||
                (iso8601Parse(position.updatedAt) ?: Instant.MIN) !=
                (iso8601Parse(entry.updatedAt) ?: Instant.MIN)
            val progress = if (!entry.isFinished && positionProgress >= 1.0 && positionStateDiffers) {
                if (stateProgress < 1.0) stateProgress else 0.0
            } else {
                positionProgress
            }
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
    private val smb: SidecarFileSystem,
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

        /** 阅读计划写回确认最多重试次数（与 iOS `readingPlanWriteAttempts` 一致）。 */
        const val READING_PLAN_WRITE_ATTEMPTS = 3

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

        fun deviceName(): String =
            runCatching { Build.MODEL }.getOrNull().orEmpty().ifBlank { "Android" }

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

    /**
     * 缺失文件 / 空墓碑 → null（iOS 语义）。
     *
     * P0-2：主文件**非空但解不出完整记录** = 上一次写入中断留下的半份 JSON。旧实现把它
     * 当「服务器上没有记录」返回 null，planner 于是直接 `Push(local)`，把另一台设备刚写的
     * 进度/标注整份顶掉。原子写在写前会把上一版完整内容刷进 `<key>.json.bak`，所以这里
     * 回退 `.bak`：读回的是上一版，而不是「没有记录」。
     *
     * 空文件仍然是墓碑（跨端契约：iOS 同样以空文件表达删除），不在此处改写语义——原子写
     * 落地后，本 App 只会在 [deleteRecord] 里写出 0 字节，写失败不会再留下 0 字节残骸。
     */
    override suspend fun loadRecord(bookKey: String): BookRecord? {
        val path = recordPath(bookKey)
        val data = try {
            smb.readFile(settings, password, path)
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        decodeRecord(data)?.let { return it }
        // 半份 / 坏 JSON：按 .bak 恢复上一版完整记录，避免被当成「没有记录」。
        val backup = try {
            smb.readFile(settings, password, "$path.bak")
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            null
        }
        return backup?.let { decodeRecord(it) }
    }

    private fun decodeRecord(data: ByteArray): BookRecord? =
        runCatching { json.decodeFromString<BookRecord>(data.decodeToString()) }.getOrNull()

    /**
     * 空文件 = 删除墓碑（见 [deleteRecord]）。缺失文件返回 false：那是「从未同步过」，
     * 不是删除，开书仍应把本机进度首推上去。
     */
    override suspend fun isTombstone(bookKey: String): Boolean {
        val data = try {
            smb.readFile(settings, password, recordPath(bookKey))
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            if (isNotFound(e)) return false
            throw e
        }
        return data.isEmpty()
    }

    /**
     * 墓碑文件的最后修改时间：列 records 父目录，按文件名匹配本 key。
     *
     * 返回 null：文件已不存在（和 [isTombstone] 之间有竞态）或服务器没提供时间。
     * 目录读取本身的 IO 异常照常抛出，由调用方捕获后按「拿不到证据」回退到压制
     * （保守，不复活删除）。
     */
    override suspend fun tombstoneModifiedAt(bookKey: String): Long? {
        val name = fileNameFor(bookKey)
        val entries = smb.list(settings, password, recordsPath)
        return entries.firstOrNull { !it.isDirectory && it.name == name }?.modified
    }

    override suspend fun saveRecord(input: BookRecord) {
        var record = input
        if (record.bookKey.isEmpty()) record.bookKey = bookKeyForRelativePath(record.relativePath)
        if (record.deviceName.isEmpty()) record.deviceName = deviceName()
        record = cleanRecordForWrite(record)

        ensureContainer()

        // AND-P1-17：`runCatching{}.getOrNull()` 会把取消吞成「服务器上没有这份记录」，
        // 于是取消中的同步继续拿着「无远端」结论去覆盖写。
        val remote = try {
            loadRecord(record.bookKey)
        } catch (e: Exception) {
            rethrowCancellation(e)
            null
        }
        if (remote != null) {
            // 服务器上另一台设备可能刚写了书签/笔记/标注。无条件按字段合并：
            // 标量取较新一方，集合按 id 并集，避免本地更新时把对方的集合整条覆盖掉。
            record = mergeSidecarRecordForSave(record, remote)
        }

        // 合并后的最终记录再清洗一次（较新一方可能自带 NaN 进度 / 负页码）。
        record = cleanRecordForWrite(record).copy(updatedAt = iso8601Now(), deviceName = deviceName())
        writeRecordAtomically(recordPath(record.bookKey), json.encodeToString(record).toByteArray())
    }

    /**
     * 记录侧车 / 首页索引的唯一写入口：临时文件 + rename（rename 失败才回退直写并
     * 读回校验）。**不能**用 `SidecarFileSystem.writeFile`——它是 `FILE_OVERWRITE_IF`
     * 裸写，先截断再分块写；断在半途会留下 0 字节文件（读侧当作「用户删除」的墓碑，
     * 永久压制推送）或半份 JSON（读侧当作「没有记录」，直接覆盖另一台设备的进度）。
     *
     * `.bak` 由实现层在写前刷新为上一版完整内容，配合 [loadRecord] 的坏文件回退。
     */
    private suspend fun writeRecordAtomically(path: String, bytes: ByteArray) {
        smb.writeFileAtomically(settings, password, path, bytes, backupBytes = null)
    }

    /**
     * 显式推送：标量保留调用方已经决定的值，服务端只做集合并集（含删除墓碑）。
     *
     * `mergeRecords(remote, record)` 以 [input] 为底 → progress / page / locator / updatedAt
     * 都是调用方这份；另一台设备新加的书签、笔记、标注照样并进来，删除墓碑照样生效。
     * 与 [saveRecord] 的区别只有一处：**不再用 updatedAt 决定标量由谁获胜**。
     */
    override suspend fun saveRecordPreferScalars(input: BookRecord) {
        var record = input
        if (record.bookKey.isEmpty()) record.bookKey = bookKeyForRelativePath(record.relativePath)
        if (record.deviceName.isEmpty()) record.deviceName = deviceName()
        record = cleanRecordForWrite(record)

        ensureContainer()

        // AND-P1-17：`runCatching{}.getOrNull()` 会把取消吞成「服务器上没有这份记录」，
        // 于是取消中的同步继续拿着「无远端」结论去覆盖写。
        val remote = try {
            loadRecord(record.bookKey)
        } catch (e: Exception) {
            rethrowCancellation(e)
            null
        }
        if (remote != null) {
            // 只并集合：标量是 sync planner 已经裁决过的结果，服务端不得再改。
            record = mergeRecords(remote, record)
        }

        record = cleanRecordForWrite(record).copy(updatedAt = iso8601Now(), deviceName = deviceName())
        writeRecordAtomically(recordPath(record.bookKey), json.encodeToString(record).toByteArray())
    }

    /**
     * Tombstone: an empty file reads back as "no record".
     *
     * 墓碑也必须**原子上写**：旧实现直接 `FILE_OVERWRITE_IF` 截断，写一半被杀进程会留下
     * 0 字节（这次算「删对了」）或半份旧 JSON（这次算「没删」）——两者都不可预测。原子写
     * 保证「要么还是删除前的完整记录，要么就是确切的 0 字节墓碑」。
     *
     * @return true 仅当远端确认写入；false 时调用方不得清掉本机唯一副本（否则既没墓碑、
     * 也没本机记录）。保留 best-effort 语义：异常不抛给 UI，只回报没写成功。
     */
    // AND-P1-17：`runCatching{...}.isSuccess` 把取消也算成「删除失败」，上层会当成
    // 真实 tombstone 写失败去重试，取消信号就此丢失。
    override suspend fun deleteRecord(bookKey: String): Boolean = try {
        writeRecordAtomically(recordPath(bookKey), ByteArray(0))
        true
    } catch (e: Exception) {
        rethrowCancellation(e)
        false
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
        writeRecordAtomically(
            recordPath(restored.bookKey),
            json.encodeToString(cleanRecordForWrite(restored)).toByteArray(),
        )
    }

    // MARK: - Home shelf record

    /** 首页内容记录文件：与侧车同一容器，放共享文件夹内，多端可读写。 */
    val homeIndexPath: String
        get() = join(containerPath, "home.json")

    /** 读 home.json；不存在 / 空文件 → null。坏 JSON 回退 `.bak`（半份 = 写入中断）。IO 错误照常抛。 */
    suspend fun loadHomeIndex(): HomeIndex? {
        val data = try {
            smb.readFile(settings, password, homeIndexPath)
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        decodeHomeIndex(data)?.let { return it }
        // P0-2：非空但解不出 = 半份 JSON（写入中断）。原子写留下的 `.bak` 是上一版完整
        // 索引；读它而不是 null，避免调用方以为「服务器没有首页记录」并把本机 index 覆盖上去。
        val backup = try {
            smb.readFile(settings, password, "$homeIndexPath.bak")
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            null
        }
        return backup?.let { decodeHomeIndex(it) }
    }

    private fun decodeHomeIndex(data: ByteArray): HomeIndex? =
        runCatching { json.decodeFromString(HomeIndex.serializer(), data.decodeToString()) }.getOrNull()

    /**
     * 写入合并后的首页记录。写前再读一次服务器副本并合并：SMB 没有 CAS，
     * 这一步把「另一台设备更新的 lastOpened 被旧结果覆盖」的窗口缩到最小。
     * 写入走原子写：`home.json` 被截断会让所有设备的首页内容一起退回/错乱。
     */
    suspend fun saveHomeIndex(index: HomeIndex) {
        ensureContainer()
        // AND-P1-17：取消不能被当成「读不到最新首页记录」，否则会在取消后继续合并写入。
        val latest = try {
            loadHomeIndex()
        } catch (e: Exception) {
            rethrowCancellation(e)
            null
        }
        val merged = HomeIndex.merged(index, latest)
        writeRecordAtomically(
            homeIndexPath,
            json.encodeToString(HomeIndex.serializer(), merged).toByteArray(),
        )
    }

    // MARK: - Reading plan record

    /** 阅读计划文件：`.bookself/reading-plan.json`（与书籍记录同一容器，不碰 bookKey 契约）。 */
    val readingPlanPath: String
        get() = join(containerPath, "reading-plan.json")

    /**
     * 读阅读计划；不存在 / 空文件 → null；坏 JSON → null。
     *
     * P1-2：主文件读失败或只有半份 JSON 时回退同目录 `.bak`（原子写/直接覆盖失败前
     * 保留的上一次完整副本），避免把「主文件暂时不可读」误当成「服务器没有计划」，
     * 进而用本机 plan 重建并覆盖另一台设备刚写的 goalUpdatedAt/days。
     */
    suspend fun loadReadingPlan(): ReadingPlanRecord? = loadReadingPlanSnapshot().record

    /** 带来源的读取结果：写回确认只接受主文件（读到 `.bak` 说明主文件仍是坏的）。 */
    internal suspend fun loadReadingPlanSnapshot(): ReadingPlanSnapshot {
        val primary = try {
            readPlanText(readingPlanPath)
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            logW("阅读计划主文件读取失败，回退 .bak：${e.message}", e)
            null
        }
        val main = decodeReadingPlan(primary)
        if (main != null) return ReadingPlanSnapshot(main, ReadingPlanSource.MAIN)
        val backup = try {
            readPlanText("$readingPlanPath.bak")
        } catch (_: Exception) {
            null
        }
        val recovered = decodeReadingPlan(backup)
        if (recovered != null && primary != null) {
            logW("阅读计划主文件损坏，已回退 .bak", null)
        }
        return ReadingPlanSnapshot(
            record = recovered,
            source = if (recovered != null) ReadingPlanSource.BACKUP else ReadingPlanSource.MISSING,
        )
    }

    /** 日志在 JVM 单测里没有 Android Runtime：失败不能反过来把业务异常吞成崩溃。 */
    private fun logW(message: String, error: Throwable?) {
        runCatching { android.util.Log.w("Bookself", message, error) }
    }

    private suspend fun readPlanText(path: String): String? {
        val data = try {
            smb.readFile(settings, password, path)
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            if (isNotFound(e)) return null
            throw e
        }
        return if (data.isEmpty()) null else data.decodeToString()
    }

    /**
     * 写阅读计划：写前重读服务器副本并合并（SMB 没有 CAS，尽量缩小与另一台设备的
     * 覆盖窗口；读取失败时 [loadReadingPlan] 会回退 `.bak`），写入走临时文件 + rename，
     * 避免另一台设备/另一 Android 客户端读到半份 JSON。
     *
     * P1-2 与 iOS `performReadingPlanWrite` 同口径：
     * - **每次写前**都刷新 `.bak`，且备份必须是一份可解码的完整计划；
     * - 写完**回读主文件**重算 merge 确认；读到 `.bak` 或内容不一致就重读重合并，
     *   最多 [READING_PLAN_WRITE_ATTEMPTS] 次，仍不收敛则抛错让调用方保留本机 pending。
     */
    suspend fun saveReadingPlan(plan: ReadingPlanRecord) {
        var intended = plan.copy(
            version = maxOf(plan.version, 1),
            dailyGoalMinutes = ReadingPlanRecord.normalizedGoal(plan.dailyGoalMinutes),
            days = ReadingPlanRecord.sanitizedDays(plan.days),
        )
        ensureContainer()
        repeat(READING_PLAN_WRITE_ATTEMPTS) { attempt ->
            val snapshot = loadReadingPlanSnapshot()
            val latest = snapshot.record
            val merged = if (latest == null) intended else ReadingPlanRecord.merged(intended, latest)
            val output = merged.copy(
                version = maxOf(intended.version, latest?.version ?: 1),
                updatedAt = iso8601Now(),
                deviceName = deviceName(),
            )
            // `.bak` 必须是可解码的一份：优先用服务器上现有的有效计划；主文件损坏时
            // loadReadingPlanSnapshot 已回退 `.bak`；都没有就用本次输出。绝不能把
            // 写坏的半份主文件复制成 `.bak`。
            val backup = snapshot.record ?: output
            smb.writeFileAtomically(
                settings, password, readingPlanPath,
                json.encodeToString(ReadingPlanRecord.serializer(), output).toByteArray(),
                json.encodeToString(ReadingPlanRecord.serializer(), backup).toByteArray(),
            )
            // 等服务器释放临时文件 / 删除句柄（Samba 上立刻读偶尔会读到写前内容）。
            kotlinx.coroutines.delay(100)
            val readBack = loadReadingPlanSnapshot()
            val confirmed = readBack.record
            if (readBack.source == ReadingPlanSource.MAIN && confirmed != null &&
                ReadingPlanRecord.sameContent(output, confirmed)
            ) {
                return
            }
            // 另一台设备同时在写：保留本次（含对方刚写进来的）内容再重试。
            intended = output
        }
        throw IOException("阅读计划回读未确认（已重试 $READING_PLAN_WRITE_ATTEMPTS 次），保留本机待重试")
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
 * 阅读计划读取来源：写回确认只接受 [MAIN]；[BACKUP] 表示主文件仍损坏/缺失。
 */
internal enum class ReadingPlanSource { MAIN, BACKUP, MISSING }

internal data class ReadingPlanSnapshot(
    val record: ReadingPlanRecord?,
    val source: ReadingPlanSource,
)

/**
 * 阅读计划 JSON 解码（纯函数，便于单测）：
 * `null` / 空文本 / 坏 JSON（含写入途中的半份文件）→ null，由调用方决定回退 `.bak`
 * 还是按本机 plan 重建。
 */
internal fun decodeReadingPlan(text: String?): ReadingPlanRecord? {
    if (text.isNullOrBlank()) return null
    return runCatching { readingPlanJson.decodeFromString<ReadingPlanRecord>(text) }.getOrNull()
}

private val readingPlanJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    prettyPrint = true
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
    /**
     * 记录文件存在但内容为空（[SidecarStore.deleteRecord] 写下的删除墓碑）。
     *
     * 只用于「服务器无记录」时的首推判定：墓碑按「已删除」处理，不能把本机进度
     * 推回去复活。默认 false（内存 fake / 不支持墓碑语义的远端无需实现）。
     * 缺失文件不是墓碑（那是「从未同步过」，应该首推）。
     */
    suspend fun isTombstone(bookKey: String): Boolean = false

    /**
     * 墓碑文件的最后修改时间（epoch ms）。只用于「一次性压制」：本机待推送记录的
     * updatedAt 若晚于墓碑 mtime + 容忍窗口，说明是删除之后用户又读出的新进度，允许
     * 覆盖墓碑重建记录；否则继续压制。
     *
     * 返回 null（fake / 服务器没提供时间）或抛出 IO 异常（调用方捕获）= 拿不到证据，
     * 必须回退到「永久压制」：删除即删除，不能因为时间未知就复活。
     */
    suspend fun tombstoneModifiedAt(bookKey: String): Long? = null

    /** 写删除墓碑（空文件）。@return true 仅当远端确认写入；默认 false（fake / 只读远端）。 */
    suspend fun deleteRecord(bookKey: String): Boolean = false

    suspend fun saveRecord(input: BookRecord)

    /**
     * 显式推送（退出确认 / 手动同步 / 冲突裁决）：调用方已经决定采用这份标量
     * （progress / page / locator），服务端只允许按 id 并集补充其它设备新增的集合，
     * 不得再用 `updatedAt` 把标量换回服务端的旧值。
     *
     * 为什么必须分开：`SidecarStore.saveRecord` 为了不覆盖另一台设备刚写的书签/笔记，
     * 会先按 `updatedAt` 选标量再合并。跨设备时钟偏差（或服务端那份时间戳更晚）时，
     * 这次本该落地的进度会被静默换回旧值 —— 调用方拿到「成功」、基线也推进到新进度，
     * 但服务器上仍是旧进度，下一次打开书又跳回旧页。
     *
     * 默认实现回落到 [saveRecord]，内存 fake 无需重写。
     */
    suspend fun saveRecordPreferScalars(input: BookRecord) {
        saveRecord(input)
    }
}

/**
 * 本机同步元数据端口：上次成功同步的基线 + 待重试记录。实现见 LocalRecordStore.kt。
 *
 * P1-2：写入必须返回是否真的落盘（旧实现吞异常，调用方只回读「非空」确认，
 * 旧文件会让写失败伪装成成功），调用方还应做内容回读比对。
 */
interface SyncMetaStore {
    fun readBaseline(bookKey: String): BookRecord?

    /** @return true 仅当原子写成功；失败不能让调用方当成已确认。 */
    fun writeBaseline(bookKey: String, record: BookRecord): Boolean
    fun clearBaseline(bookKey: String)
    fun readPending(bookKey: String): PendingEdit?

    /** @return true 仅当原子写成功；失败不能让调用方当成已暂存。 */
    fun writePending(bookKey: String, edit: PendingEdit): Boolean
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

    /**
     * @param suppressed true = 本机内容保留但**不推送**（当前唯一来源是远端墓碑）。
     * 这类结果不该当成「网络失败待重试」，协调器据此避免打失败标记、不弹重试提示。
     */
    data class Pending(
        val record: BookRecord,
        val reason: String,
        val suppressed: Boolean = false,
    ) : SyncOutcome {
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

    /**
     * @param localTrusted 本机镜像是否在基线之后写过（协调器按 mirror/baseline 文件的
     * 本地 mtime 判定，不受跨设备时钟偏差影响）。true 时 `updatedAt` 相等或偏慢都可能
     * 是真实的本机改动，必须保留（同秒双端编辑落为冲突而不是静默 Pull）；只有 false
     * （镜像文件确实早于基线文件，说明它不是上次同步之后写的）才按旧镜像收敛到基线，
     * 不把旧进度以当前时间推回服务器（P0-1）。
     */
    fun plan(
        local: BookRecord,
        remote: BookRecord?,
        base: BookRecord?,
        localTrusted: Boolean = true,
    ): SyncPlan {
        if (remote == null) return SyncPlan.Push(local)

        // ── 取消事实不可被 Pull 覆盖（对齐 iOS `BookRecordSyncPlanner.plan`）──────────
        // `recordForSave` 的取消短路只保护直写；阅读记录的主保存路径走
        // `plan → saveRecordPreferScalars`，这里没有裁决。服务器上一条更早写出、
        // 但所在设备时钟更快（或延迟推送）的旧 1.0 会让 `isBodyNewer` 判远端新 →
        // `Pull(remote)` → `commitSynced` 清掉取消 pending，取消事实从记录层消失
        //（实测 `plan(取消, 服务器 1.0, base=null) -> Pull`）。
        //
        // 与 `recordForSave` 逐条同构的四条判据（字段映射见下）：
        //  1. `local.isCancelFact` —— 本机记录**明确**带 `cancelled=true`。旧记录没有这个
        //     键（`cancelled == null`）时 isCancelFact 为 false，走原来的合并路径：不能把
        //     「0 进度」或「有事件时间」本身当成取消证据，否则会把一次普通阅读判成取消；
        //  2. `finishedChangedAt != null` —— 本机取消事件时间。缺它无法与服务器比较，
        //     不能退回 `updatedAt`（那是写入时刻，见 `BookRecord.finishedChangedAt` 注释）；
        //  3. `!remote.isCancelFact` —— 服务器不是取消事实（两端都取消时不需要保护）；
        //  4. 服务器**没有更晚**的完成事件：缺事件时间（旧客户端写出的 1.0）一律不能
        //     推翻本机取消；只有「取消之后另一台设备确实重新读完」才让服务器赢。
        // 命中时标量取本机、集合仍按并集 —— 与 iOS `merged(local: remote, remote: local)`
        // 同构（Kotlin 的 `mergeRecords(remote, local)` 以第二个参数为标量底）。
        if (local.isCancelFact && !remote.isCancelFact) {
            val cancelAt = iso8601Parse(local.finishedChangedAt)
            val remoteFinish = iso8601Parse(remote.finishedChangedAt)
            if (cancelAt != null && (remoteFinish == null || remoteFinish <= cancelAt)) {
                return SyncPlan.Push(mergeRecords(remote, local))
            }
        }

        if (base == null) {
            val chosen =
                if (isBodyNewer(local, remote)) mergeRecords(remote, local) else mergeRecords(local, remote)
            return if (sameBody(chosen, remote)) SyncPlan.Pull(remote) else SyncPlan.Push(chosen)
        }

        // P0-1 防护：以协调器的本机 mtime 证据（localTrusted）为唯一优先判据。
        // 只有镜像文件确实早于基线文件（localTrusted == false）时，才把镜像当作旧副本
        // 收敛到基线（保留本机独有的集合）。localTrusted == true 时，即使 updatedAt
        // 与基线同秒或本机时钟偏慢，也是基线之后真实写下的本机改动，必须保留：
        // 同秒双端都改会走冲突，不得被秒级时间戳压成静默 Pull（P0-1 第二修）。
        val staleMirror = !localTrusted
        val effectiveLocal = if (staleMirror) {
            if (collectionsEqual(local, base)) base else mergeRecords(local, base)
        } else {
            local
        }

        val localChanged = bodyDiffers(effectiveLocal, base)
        val remoteChanged = bodyDiffers(remote, base)
        if (!localChanged && !remoteChanged) return SyncPlan.UpToDate(base)
        if (localChanged && !remoteChanged) return SyncPlan.Push(mergeRecords(remote, effectiveLocal))
        if (!localChanged && remoteChanged) return SyncPlan.Pull(remote)

        // 两端都改：集合并集；标量再按「是否都改且值不同」判断冲突。
        val union = mergeRecords(effectiveLocal, remote)
        val localSide = withScalars(union, effectiveLocal)
        val remoteSide = withScalars(union, remote)
        val localScalarChanged = scalarDiffers(effectiveLocal, base)
        val remoteScalarChanged = scalarDiffers(remote, base)
        return when {
            localScalarChanged && remoteScalarChanged && scalarDiffers(effectiveLocal, remote) ->
                SyncPlan.Conflict(localSide, remoteSide)
            localScalarChanged -> SyncPlan.Push(localSide)
            remoteScalarChanged -> SyncPlan.Push(remoteSide)
            // 只改了集合、或两端标量恰好一致：按时间取较新一方，集合已并集。
            else -> SyncPlan.Push(if (isBodyNewer(effectiveLocal, remote)) localSide else remoteSide)
        }
    }

    /** 取 `base` 的记录内容（含并集集合），但标量用 `scalars` 的。 */
    fun withScalars(base: BookRecord, scalars: BookRecord): BookRecord = base.copy(
        progress = scalars.progress,
        page = scalars.page,
        locator = scalars.locator,
        updatedAt = scalars.updatedAt,
        deviceName = scalars.deviceName.ifBlank { base.deviceName },
        // 完成状态事件时间属于标量：标量取谁，它就跟谁走；否则一次合并会把
        // 「用户真正读完 / 取消的时刻」换成另一端的写入时刻。
        finishedChangedAt = scalars.finishedChangedAt,
        // 取消事实同样属于标量：合并 / 打开书重写 pending 时不能丢，否则
        // 0 进度的取消记录会退化成「空记录」被清掉。
        cancelled = scalars.cancelled,
    )

    /**
     * 标量（进度 / 页码 / 位置 / 完成事件）是否有差异。进度用极小 epsilon 抵御浮点噪声。
     *
     * `page` 是**本地排版**的产物（`persistProgress` 写 `index + 1`）：同一处正文在字号 /
     * 页边距不同的设备上页号必然不同（250/500 对 333/667）。两端都带跨排版 locator
     * （`ep:<章节>:<偏移>`）时，位置权威是 locator + progress，页码不参与判据，否则
     * 「两端字号不同 + 各自翻过页」会被判成两端都改了进度，弹一次没有意义的冲突框，
     * 选中方还会把另一套排版的 page 写进对方记录。locator 缺失 / 只有旧 `page:` 形式时
     * （PDF、存量记录）页码仍是唯一位置信息，照旧参与比较。
     */
    fun scalarDiffers(a: BookRecord, b: BookRecord): Boolean {
        val progressDelta = kotlin.math.abs(a.progress - b.progress)
        val pageComparable = !(a.isLayoutAnchoredPosition() && b.isLayoutAnchoredPosition())
        return progressDelta > 1e-9 ||
            (pageComparable && a.page != b.page) ||
            (a.locator ?: "") != (b.locator ?: "") ||
            a.finishedChangedAt != b.finishedChangedAt ||
            a.cancelled != b.cancelled
    }

    /** 记录的位置是否锚在正文（`ep:` 跨排版 locator）而不是本地页号。 */
    private fun BookRecord.isLayoutAnchoredPosition(): Boolean =
        ReaderLocator.parse(locator) is ReaderLocator.Target.Chapter

    /** 墓碑集合是否相同（顺序无关，按 kind/id/deletedAt 排序后逐项比）。 */
    fun deletionsEqual(a: BookRecord, b: BookRecord): Boolean =
        a.allDeletions.sortedWith(deletionOrder) == b.allDeletions.sortedWith(deletionOrder)

    private val deletionOrder: Comparator<RecordDeletion> =
        compareBy<RecordDeletion>({ it.kind.name }, { it.id }, { it.deletedAt })

    /** 集合（书签 / 笔记 / 标注 / PDF 划线 + 删除墓碑）是否完全相同（顺序无关，按 id 排序后逐项比）。 */
    fun collectionsEqual(a: BookRecord, b: BookRecord): Boolean =
        a.bookmarks.sortedBy { it.id } == b.bookmarks.sortedBy { it.id } &&
            a.notes.sortedBy { it.id } == b.notes.sortedBy { it.id } &&
            a.highlights.sortedBy { it.id } == b.highlights.sortedBy { it.id } &&
            a.pdfMarks.sortedBy { it.id } == b.pdfMarks.sortedBy { it.id } &&
            a.allPdfMarkDeletions.map { it.lowercase() }.sorted() ==
            b.allPdfMarkDeletions.map { it.lowercase() }.sorted() &&
            deletionsEqual(a, b)

    /** 记录「内容」是否不同（忽略 updatedAt / deviceName 这些元数据）。 */
    fun bodyDiffers(a: BookRecord, b: BookRecord): Boolean =
        scalarDiffers(a, b) || !collectionsEqual(a, b)

    fun sameBody(a: BookRecord, b: BookRecord): Boolean = !bodyDiffers(a, b)

    fun isBodyNewer(candidate: BookRecord, reference: BookRecord): Boolean =
        isRecordNewer(candidate.updatedAt, reference.updatedAt)
}

/** P2-5 残遗：墓碑抑制的固定原因（UI 据此把它与普通网络失败区分开）。 */
const val TOMBSTONE_SUPPRESSED_REASON: String =
    "服务器上这本书的记录已删除（墓碑），本机内容保留但不再推送"

/**
 * 墓碑重建容忍窗口（毫秒）。
 *
 * 本机 pending 的 `updatedAt` 与本机时钟同源，墓碑 mtime 来自服务器时钟；2 秒用于吸收
 * 正常 NTP 抖动，不覆盖真实时钟偏差。超出窗口仍判错的风险见
 * `docs/AGENT-ANDROID-SERVER-PROGRESS-REPORT.md`「时钟偏差限制」。
 */
const val TOMBSTONE_REBUILD_TOLERANCE_MS: Long = 2_000L

/**
 * 空记录判定：这条记录没有任何可保留的内容（标量 + 全部集合 / 墓碑）。
 *
 * 对齐 iOS `BookRecordSyncer.isEmptyBody` 的 9 项，外加一条**取消事实例外**（iOS 用
 * 调用侧的 `isCancelFact` 守卫实现同一效果）：真实 186 本取消后进度就是 0、
 * page/locator 都是 nil，但它是带取消事件时间的持久事实，判成空记录会被直写守卫
 * 当成「服务器可以覆盖」而清掉。
 *
 * 只看集合里的 `pdfMarks` / `deletions` / `pdfMarkDeletions` 是本轮补的：旧实现漏了这三项，
 * 于是一条只有 PDF 划线或删除墓碑的记录会被判成空记录，写前守卫放弃「服务器已被抢先」
 * 的判定、直接覆盖另一端刚画的线。
 */
internal fun isEmptyRecordBody(record: BookRecord): Boolean =
    !record.isCancelFact &&
        record.progress == 0.0 &&
        record.page == null &&
        record.locator == null &&
        record.bookmarks.isEmpty() &&
        record.notes.isEmpty() &&
        record.highlights.isEmpty() &&
        record.allDeletions.isEmpty() &&
        record.pdfMarks.isEmpty() &&
        record.allPdfMarkDeletions.isEmpty()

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
    /** 墓碑 mtime 拿不到 / 判定失败时的诊断出口；默认静默（单测 / 纯 JVM 不需要 Log）。 */
    private val logW: (String, Throwable?) -> Unit = { _, _ -> },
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
    suspend fun sync(bookKey: String, local: BookRecord, localTrusted: Boolean = true): SyncOutcome =
        runSync(bookKey, local, resolveChoice = null, localTrusted = localTrusted)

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
        localTrusted: Boolean = true,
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
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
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
            BookRecordSyncPlanner.plan(local, remoteNow, meta.readBaseline(bookKey), localTrusted)
        }

        // P2-5（残遗）：远端记录文件存在但内容为空 = deleteRecord 写下的墓碑。planner 对
        // `remote == null` 一律 Push，guardedSave 的 compare-before-write 也因为读不到记录
        // 而放行 → 后台补推（pushAllPending / retryPending）、开书后保存都会把已删除的记录
        // 复活。所有推送路径都汇到 runSync，这里在唯一的 Push 决策点统一拦：
        //  - 只认「墓碑空文件」；缺失文件 isTombstone=false，新书仍按首推（不能一律当墓碑）。
        //  - **一次性压制**：本机待推送记录的 updatedAt 晚于墓碑 mtime + 容忍窗口 →
        //    用户是删除之后又读出了新进度，允许覆盖墓碑重建；旧副本继续压制。
        //  - mtime 拿不到 / 解析失败 → 回退永久压制（没有证据就不复活删除）。
        //  - 压制时本机内容保留（镜像 + pending），但不写远端、不推进 baseline。
        if (plan is SyncPlan.Push && remoteNow == null && isRemoteTombstone(bookKey)) {
            if (allowsTombstoneRebuild(bookKey, local)) {
                logW("墓碑早于本机待推送进度，允许覆盖重建：$bookKey", null)
            } else {
                return suppressTombstoned(bookKey, local)
            }
        }

        return execute(bookKey, plan, remoteNow)
    }

    /**
     * 墓碑「一次性压制」判据：本机待推送记录是否晚于墓碑 mtime + [TOMBSTONE_REBUILD_TOLERANCE_MS]。
     *
     * 时间跨度两端时钟不同源（本机 pending updatedAt 是本机时钟，墓碑 mtime 是服务器时钟），
     * 2 秒容忍只吸收正常 NTP 抖动；超出后仍可能有偏差（见报告「时钟偏差限制」）：
     *  - 本机时钟慢 → 删除后真实的新进度可能被判成旧副本，继续压制（不复活，不丢本机内容）；
     *  - 本机时钟快 → 删除前的旧副本可能被判成新进度，覆盖重建（墓碑丢失）。
     * 拿不到 mtime / updatedAt 一律返回 false（保守压制）。
     */
    private suspend fun allowsTombstoneRebuild(bookKey: String, local: BookRecord): Boolean {
        val mtime = try {
            remote.tombstoneModifiedAt(bookKey)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            logW("读取墓碑 mtime 失败，回退永久压制：$bookKey（${e.message}）", e)
            return false
        }
        if (mtime == null) {
            logW("墓碑 mtime 不可用（服务器未提供或文件已消失），回退永久压制：$bookKey", null)
            return false
        }
        val localMillis = iso8601Parse(local.updatedAt)?.toEpochMilli()
        if (localMillis == null) {
            logW("本机记录 updatedAt 无法解析，回退永久压制：$bookKey（${local.updatedAt}）", null)
            return false
        }
        return localMillis > mtime + TOMBSTONE_REBUILD_TOLERANCE_MS
    }

    /**
     * 远端记录是否是墓碑（空文件）。判不了（网络异常 / 服务器已切换）按「不是墓碑」处理：
     * 随后 guardedSave 的 loadRecord 会同样失败并走暂存本机，不会写远端。缺失文件不是
     * 墓碑（[SidecarRemote.isTombstone] 的 not-found 返回 false），新书仍按首推。
     */
    private suspend fun isRemoteTombstone(bookKey: String): Boolean = try {
        remote.isTombstone(bookKey)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        rethrowCancellation(e)  // AND-P1-17：取消必须上抛
        false
    }

    /**
     * 墓碑压制：远端记录已被删除，本机这一份**保留**但本次不推送。
     *
     * 不推进 baseline、不清 pending：pending 让进程被杀后本机内容仍在；返回
     * `Pending(suppressed = true)` 而不是 `Synchronized`，否则 commitSynced 会清掉
     * pending、把这次「没写」记成已同步。pending 保留内容自身的 updatedAt：下一次
     * 用户真的读到更晚的进度时，`allowsTombstoneRebuild` 会按墓碑 mtime 放行重建；
     * 旧副本始终被压制。
     */
    private fun suppressTombstoned(bookKey: String, record: BookRecord): SyncOutcome {
        val kept = cleanRecordForWrite(record).copy(
            deviceName = record.deviceName.ifBlank { deviceName() },
        )
        val existing = meta.readPending(bookKey)
        // 已有 pending 且内容没变就不重写：墓碑是永久抑制，避免每轮同步都写一次盘。
        if (existing == null || BookRecordSyncPlanner.bodyDiffers(existing.record, kept)) {
            meta.writePending(bookKey, PendingEdit(kept, TOMBSTONE_SUPPRESSED_REASON, now()))
        }
        remember(bookKey, BookSyncState.PENDING)
        return SyncOutcome.Pending(kept, TOMBSTONE_SUPPRESSED_REASON, suppressed = true)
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
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
            return SaveResult.Failure(e)
        }
        if (expectedRemote == null) {
            if (current != null && !isEmptyBody(current)) return SaveResult.Stale(current)
        } else if (current == null || current != expectedRemote) {
            return SaveResult.Stale(current)
        }
        return try {
            // 显式推送：标量已由 planner 裁决，只让服务端并集合；否则跨设备时钟偏差
            // 会让服务端按 updatedAt 把这份刚决定的进度换回旧值（保存"成功"但进度没变）。
            remote.saveRecordPreferScalars(record)
            SaveResult.Ok
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            rethrowCancellation(e)  // AND-P1-17：取消必须上抛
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

    private fun isEmptyBody(record: BookRecord): Boolean = isEmptyRecordBody(record)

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

