package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.mergeRecords
import kotlinx.serialization.json.Json
import android.os.Build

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

        fun bookKeyForRelativePath(path: String): String =
            Hashing.sha256Hex(path.trim()).take(24)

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

    /** 集合（书签 / 笔记 / 标注）是否完全相同（顺序无关，按 id 排序后逐项比）。 */
    fun collectionsEqual(a: BookRecord, b: BookRecord): Boolean =
        a.bookmarks.sortedBy { it.id } == b.bookmarks.sortedBy { it.id } &&
            a.notes.sortedBy { it.id } == b.notes.sortedBy { it.id } &&
            a.highlights.sortedBy { it.id } == b.highlights.sortedBy { it.id }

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
        val staged = cleanRecordForWrite(record).copy(
            updatedAt = now(),
            deviceName = record.deviceName.ifBlank { deviceName() },
        )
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
        } catch (e: Exception) {
            SaveResult.Failure(e)
        }
    }

    private fun mergePendingIntoLocal(bookKey: String, local: BookRecord): BookRecord {
        val pending = meta.readPending(bookKey) ?: return local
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

