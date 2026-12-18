package com.leo.bookself.data

import android.content.Context
import android.content.SharedPreferences
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.model.cleanRecord
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.model.mergeRecords
import com.leo.bookself.services.BookRecordSyncPlanner
import com.leo.bookself.services.isRecordNewer
import com.leo.bookself.services.isSmbMissingError
import com.leo.bookself.services.BookRecordSyncer
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.FileSyncMetaStore
import com.leo.bookself.services.Hashing
import com.leo.bookself.services.LocalRecordStore
import com.leo.bookself.services.OpenRecordBackupStore
import com.leo.bookself.services.PendingEdit
import com.leo.bookself.services.ReadingPlanRecord
import com.leo.bookself.services.ReadingTimeSync
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.SidecarRemote
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SmbClient
import com.leo.bookself.services.SyncConflict
import com.leo.bookself.services.SyncOutcome
import com.leo.bookself.services.TOMBSTONE_REBUILD_TOLERANCE_MS
import com.leo.bookself.services.TOMBSTONE_SUPPRESSED_REASON
import com.leo.bookself.services.clearRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 书库卡片要渲染的一条同步状态。`reason` 只用于失败/冲突的说明文案。 */
data class RecordSyncUi(
    val state: BookSyncState,
    val conflict: SyncConflict? = null,
    val reason: String? = null,
)

/**
 * 同步协调器依赖的运行时端口。
 *
 * 生产实现由 [RecordSyncCoordinator] 的 Context 构造函数装配；JVM 单测用临时目录 +
 * 内存 fake，把「真实 pullRecords → prepareOnOpen → pushAllPending → drain」整条链路
 * 跑起来（不需要 Robolectric / 真实 NAS）。
 */
internal class RecordSyncRuntime(
    val filesDir: File,
    val prefs: SharedPreferences,
    val loadLocal: (bookId: String) -> BookRecord?,
    val saveLocal: (BookRecord) -> Boolean,
    val currentSettings: () -> ServerSettings,
    val profiles: () -> List<ServerSettings>,
    val passwordFor: (ServerSettings) -> String,
    /** 阅读计划同步专用；测试环境可为 null（plan 同步直接返回未配置）。 */
    val smb: SmbClient?,
    val listEntries: suspend (ServerSettings, String, String) -> List<RemoteEntry>,
    val remoteFor: (ServerSettings, String) -> SidecarRemote,
    val logW: (String, Throwable?) -> Unit = { message, error ->
        runCatching { android.util.Log.w("Bookself", message, error) }
    },
    val logE: (String, Throwable?) -> Unit = { message, error ->
        runCatching { android.util.Log.e("Bookself", message, error) }
    },
    /** 删除本机回退记录（`Records/<bookId>.json`）。默认 no-op：单测运行时无需实现。 */
    val deleteLocal: (bookId: String) -> Unit = {},
)

/**
 * 阅读记录同步的接线层（Android 专有，iOS 对应 `BookRecordSyncer` 的调用方）。
 *
 * 职责：
 *  1. **长期写入队列**：阅读器每页进度先落本机镜像（崩溃/杀进程不丢），再按书串行
 *     合并成一次 SMB 同步；翻页连发只会在最后一次触发远端写（防抖 + 合并）。
 *  2. **断网暂存可重试**：网络失败由 `BookRecordSyncer` 落 `PendingEdit`，恢复后
 *     刷新书库 / 手动同步都会重放。打开书本身不再重放：开书以服务器记录为进度权威
 *     （见 [prepareOnOpen]），避免把本机旧进度在开书瞬间推回服务器。
 *  3. **服务器 + 目录命名空间**：本机镜像、基线（base）与暂存（pending）都放在
 *     `Records/SyncMeta/<服务器+目录哈希>/` 下。两台服务器（或两个目录）上同路径
 *     同名书各有独立记录，不串基线、不串待重试、也不串本机进度。执行中若配置被
 *     切换，`ServerScopedRemote` 拒绝任何远端读写，记录留在本机待重试，绝不会写到
 *     用户切过去的另一台服务器。
 *  4. **状态出口**：`ui` 把 `BookSyncState` 映射成按 book.id 索引的 Flow，供卡片图标
 *     与失败/冲突弹窗使用。本机书不进入这里（UI 层直接不显示同步入口）。
 *
 * 侧车 JSON 与 `bookKey` 契约不变：远端仍只认 `SidecarStore` 的
 * `SHA256(relativePath) 前 24 hex`；本机镜像不写进侧车，只落在应用私有目录。
 *
 * 已知限制（不本次修）：服务器书的 `Book.id` 由 `remotePath` 派生，两台服务器上
 * 同路径同名书 id 相同。本类已用「服务器+目录」命名空间隔离自己的数据，但
 * `RecordRouter` / 书库本身仍按 id 索引，跨服务器切换时的旧书 id 冲突需单独迁移。
 */
class RecordSyncCoordinator internal constructor(
    private val runtime: RecordSyncRuntime,
    private val scope: CoroutineScope,
    /** 同步成功/拉到较新记录后，把标量回写到书架（进度、页码），让列表与侧车一致。 */
    private val onApplied: (bookId: String, record: BookRecord) -> Unit = { _, _ -> },
    /**
     * 把镜像文件 mtime 顶到「现在」，让下一轮 `mirrorModifiedAtOrAfterBaseline` 认这份
     * 保留的本机进度为可信。返回 false / 抛异常都按失败处理（P0-2 写序）；测试注入失败。
     */
    private val touchMirror: (File) -> Boolean = { file ->
        file.setLastModified(System.currentTimeMillis())
    },
) {
    constructor(
        context: Context,
        settingsStore: ServerSettingsStore,
        smb: SmbClient,
        scope: CoroutineScope,
        onApplied: (bookId: String, record: BookRecord) -> Unit = { _, _ -> },
    ) : this(defaultRuntime(context, settingsStore, smb), scope, onApplied)

    private val prefs: SharedPreferences get() = runtime.prefs
    private val mirrorJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private val _ui = MutableStateFlow<Map<String, RecordSyncUi>>(emptyMap())
    val ui: StateFlow<Map<String, RecordSyncUi>> = _ui.asStateFlow()

    /**
     * 状态发布序号与每本书最后一次发布的序号。
     *
     * [seed] 是「按磁盘快照重建状态」的异步扫描：扫描期间同步流程可能刚推完并发布
     * `UP_TO_DATE`。没有序号时 seed 会用旧快照整表覆盖，把刚同步完的书重新标回
     * 「未同步」——这正是「同步完成后仍显示未同步」的竞态来源。seed 只允许覆盖
     * 序号 ≤ 扫描起点的条目。
     *
     * 用 [ConcurrentHashMap] 而不是 `guard` 保护：seed 在 `_ui.update` 的 lambda 里
     * 读序号，若这里也拿 `guard`，就会与 `guard → _ui.update` 的调用路径形成反向
     * 锁序（StateFlow 内部锁 → guard），存在死锁风险。
     */
    private val stateSeq = AtomicLong(0L)
    private val stateRevs = ConcurrentHashMap<String, Long>()

    // 队列与锁共用一把轻量锁；真正的 SMB 串行由每本书的 Mutex 负责。
    private val guard = Any()
    private val bookLocks = mutableMapOf<String, Mutex>()
    /** 同一镜像文件（namespace + bookKey）的写入串行锁；不同书仍可并行。 */
    private val mirrorLocks = mutableMapOf<String, Mutex>()
    private val queued = mutableMapOf<String, BookRecord>()
    private val workers = mutableMapOf<String, Job>()
    private val flushNow = mutableSetOf<String>()
    /** 每本书一个「打断防抖」信号：退出/后台 flush 不再等满 1.2 秒才开始 SMB。 */
    private val debounceSignals = mutableMapOf<String, Channel<Unit>>()
    /** 阅读计划同步串行锁：同一时刻只允许一次「读远端 → 合并 → 写回 → 更新本机」。 */
    private val planLock = Mutex()
    private var lastPlanSyncAt = 0L

    companion object {
        /** 翻页防抖：连续翻页只在停下 1.2 秒后同步一次；退出/后台立即 flush。 */
        private const val DEBOUNCE_MS = 1200L
        private const val META_ROOT = "Records/SyncMeta"

        /** 生产装配：Context / ServerSettingsStore / SmbClient → 可测试的运行时端口。 */
        private fun defaultRuntime(
            context: Context,
            settingsStore: ServerSettingsStore,
            smb: SmbClient,
        ): RecordSyncRuntime {
            val app = context.applicationContext
            val local = LocalRecordStore(app)
            return RecordSyncRuntime(
                filesDir = app.filesDir,
                prefs = app.getSharedPreferences("bookself", Context.MODE_PRIVATE),
                loadLocal = { bookId -> local.loadRecord(bookId) },
                saveLocal = { record -> local.saveRecord(record) },
                deleteLocal = { bookId -> local.deleteRecord(bookId) },
                currentSettings = { settingsStore.settings },
                profiles = { settingsStore.profiles },
                passwordFor = { settings -> settingsStore.passwordFor(settings) },
                smb = smb,
                listEntries = { settings, password, path -> smb.list(settings, password, path) },
                remoteFor = { settings, password -> SidecarStore(smb, settings, password) },
            )
        }
        private const val FAIL_FLAG_PREFIX = "bookself.reader.syncFailed."
        /** 阅读计划同步最小间隔：回到书库 / 网络恢复很频繁，不能每次都敲服务器。 */
        private const val PLAN_SYNC_INTERVAL_MS = 60_000L
        private const val PLAN_META_DIR = "plan"
        /** AND-P1-08：与 iOS `ReadingPlanLockPolicy` 对齐的等待 / 退避 / 陈旧参数。 */
        private const val PLAN_LOCK_WAIT_MS = 15_000L
        private const val PLAN_LOCK_INITIAL_BACKOFF_MS = 250L
        private const val PLAN_LOCK_MAX_BACKOFF_MS = 3_000L

        /** 同设备其他进程：必须 > 单次 SMB 超时（60s），否则会把活锁当死锁删掉。 */
        private const val PLAN_LOCK_SAME_DEVICE_OBSERVATION_MS = 120_000L
        private const val PLAN_LOCK_FOREIGN_OBSERVATION_MS = 300_000L
        private const val PLAN_GOAL_KEY = "bookself.readingPlan.dailyGoalMinutes"
        private const val PLAN_DAYS_PREFIX = "bookself.readingPlan.seconds."
        private const val PLAN_DEVICE_KEY = "bookself.readingTime.deviceID"
        private const val PLAN_PEER_PREFIX = "bookself.readingTime.peerSeconds."
        /** 镜像写锁上限：超出就清掉没人持有的锁，避免按书路径无限增长。 */
        private const val MAX_MIRROR_LOCKS = 64
    }

    // ------------------------------------------------------- reading plan

    /**
     * 阅读计划（每日目标 + 阅读时长）也走服务器侧车：
     * `.bookself/reading-plan.json`，与书籍记录同一套串行 / 身份 / 待重试语义，
     * 但不动 `records/<bookKey>.json` 的字段契约。
     *
     * 触发点与记录重试一致（[retryPending]：书库刷新成功 / 网络恢复后）。
     * 断网失败时本机值不动，快照落到 `Records/SyncMeta/<server>/plan/pending.json`，
     * 下次同步自动重放。
     */
    fun syncReadingPlan(force: Boolean = false) {
        scope.launch { syncReadingPlanNow(force) }
    }

    /**
     * 阅读计划的 await 版本：设置页「立即同步」/「同步阅读计划」需要拿到成功或失败
     * 原因；前台被动同步也按顺序 await 它，保证「先推后拉」。
     *
     * 非强制调用按 60 秒节流（返回「刚刚同步过」），强制调用（手动同步 / 前台轮询）
     * 一律真正读远端并合并。
     */
    suspend fun syncReadingPlanNow(force: Boolean = false): ReadingPlanSyncResult {
        val snapshot = runtime.currentSettings()
        if (!snapshot.isConfigured) {
            return ReadingPlanSyncResult(success = false, message = "还没有配置服务器")
        }
        val namespace = namespaceOf(snapshot)
            ?: return ReadingPlanSyncResult(success = false, message = "还没有配置服务器")
        val now = System.currentTimeMillis()
        if (!force && now - lastPlanSyncAt < PLAN_SYNC_INTERVAL_MS) {
            return ReadingPlanSyncResult(success = true, message = "刚刚同步过")
        }
        synchronized(guard) { lastPlanSyncAt = now }
        val password = runtime.passwordFor(snapshot)
        return runPlanSync(snapshot, namespace, password)
    }

    private suspend fun runPlanSync(
        snapshot: ServerSettings,
        namespace: String,
        password: String,
    ): ReadingPlanSyncResult = planLock.withLock {
        val smb = runtime.smb
            ?: return@withLock ReadingPlanSyncResult(success = false, message = "同步运行环境未配置 SMB")
        // 排队 / 执行期间换了服务器或目录：本次结果作废，不写新服务器。
        if (namespaceOf() != namespace) {
            return@withLock ReadingPlanSyncResult(
                success = false,
                message = "服务器配置已改变，本次计划同步作废",
            )
        }
        val deviceID = planDeviceID()
        val planDir = File(runtime.filesDir, "$META_ROOT/$namespace/$PLAN_META_DIR")
        val baseline = readPlanFile(planDir, "base.json")
        val local = ReadingTimeSync.localPlan(
            goalMinutes = prefs.getInt(PLAN_GOAL_KEY, ReadingPlanRecord.DEFAULT_GOAL_MINUTES),
            ownDays = planOwnDays(),
            deviceID = deviceID,
            baseline = baseline,
            now = iso8601Now(),
        )
        val pending = readPlanFile(planDir, "pending.json")
        var staged = if (pending == null) local else ReadingPlanRecord.merged(local, pending)

        // 先落本机待重试副本：SMB 写入途中被杀进程，这份快照还在。
        writePlanFile(planDir, "pending.json", staged)

        // AND-P1-08：写之前必须拿到跨端写锁（与 iOS `reading-plan.lock` 同一协议）。
        // 无锁写 + 事后回读确认也修不好「A 读、B 写、A 再写」的交错，只会把对方那笔盖掉。
        val goalAtStart = ReadingPlanRecord.normalizedGoal(
            prefs.getInt(PLAN_GOAL_KEY, ReadingPlanRecord.DEFAULT_GOAL_MINUTES),
        )
        val lease = try {
            acquireReadingPlanLock(smb, snapshot, password)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("阅读计划写锁获取失败（本机改动已保留）：${e.message}", e)
            return@withLock ReadingPlanSyncResult(
                success = false,
                message = "阅读计划同步失败：${e.message ?: e.javaClass.simpleName}",
            )
        } ?: return@withLock ReadingPlanSyncResult(
            success = false,
            message = "阅读计划写锁等待超时（15 秒）：另一台设备正在同步，本机改动已保留，稍后会自动重试。",
        )

        val outcome = try {
            ReadingTimeSync.runPlan(smb, snapshot, password, staged)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("阅读计划同步失败（已暂存本机）：${e.message}", e)
            return@withLock ReadingPlanSyncResult(
                success = false,
                message = "阅读计划同步失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            // 无论成功 / 失败 / 取消都要放锁，否则别的设备要等 300 秒才回收。
            releaseReadingPlanLock(smb, snapshot, password, lease)
        }
        val merged = outcome.plan
        val wroteRemote = outcome.wroteRemote
        // AND-P1-08（对齐 iOS `ReadingPlanGoalGuard`）：同步窗口内用户改了目标，
        // 就不能把这次合并结果里的旧目标 apply 回去——UI 刚改的值会被这轮覆盖。
        // 用当前目标 + 新的 goalUpdatedAt 覆盖，下一轮 LWW 也站在用户这一侧。
        val goalNow = ReadingPlanRecord.normalizedGoal(
            prefs.getInt(PLAN_GOAL_KEY, ReadingPlanRecord.DEFAULT_GOAL_MINUTES),
        )
        val effectivePlan = if (goalNow != goalAtStart) {
            merged.copy(dailyGoalMinutes = goalNow, goalUpdatedAt = iso8601Now())
        } else {
            merged
        }
        if (namespaceOf() != namespace) {
            return@withLock ReadingPlanSyncResult(
                success = false,
                message = "服务器配置已改变，本次计划同步作废",
                wroteRemote = wroteRemote,
            )
        }
        applyPlan(effectivePlan, snapshot, deviceID)
        writePlanFile(planDir, "base.json", effectivePlan)
        File(planDir, "pending.json").delete()
        // 把本机时长写回旧目录，旧客户端也能看到这台设备的进度（尽力而为）。
        try {
            ReadingTimeSync.writeLegacySnapshot(
                smb, snapshot, password, deviceID,
                ReadingPlanRecord.ownDays(merged, deviceID),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("旧阅读时长快照写入失败（不影响计划同步）：${e.message}", e)
        }
        ReadingPlanSyncResult(
            success = true,
            message = if (wroteRemote) "阅读计划已上传并合并" else "阅读计划已是最新",
            wroteRemote = wroteRemote,
        )
    }

    // -------------------------------------- 阅读计划分布式写锁（AND-P1-08）

    /** 锁持有者元数据：字段名与 iOS `ReadingPlanLockOwner` 一致，两端互读同一份 owner.json。 */
    @kotlinx.serialization.Serializable
    private data class ReadingPlanLockOwner(
        val token: String,
        val deviceID: String,
        val processID: Int,
        val heartbeat: Int,
        val phase: String,
        val startedAt: String,
    )

    private data class ReadingPlanLockLease(val token: String, val deviceID: String, val processID: Int)

    /** 锁目录：`.bookself/reading-plan.lock`（与 iOS `readingPlanLockPath` 同位置同名）。 */
    private val readingPlanLockPath: String = "${SidecarStore.CONTAINER}/reading-plan.lock"

    private val readingPlanLockOwnerPath: String
        get() = "$readingPlanLockPath/owner.json"

    /** 本进程正持有的锁 token：同一进程内两个协程交错时不能把自己判成陈旧锁。 */
    private val activePlanLockTokens = ConcurrentHashMap.newKeySet<String>()

    /** 单调时钟观察到的锁指纹（token|pid|phase），只用于陈旧判定。 */
    @Volatile
    private var planLockObservation: Pair<String, Long>? = null

    /**
     * 抢锁，返回 null 表示 15 秒内没抢到（另一台设备正在同步）。
     *
     * 与 iOS `SidecarStore.acquireReadingPlanLock` 同协议：
     * 1. `mkdir reading-plan.lock` 成功 = 抢到（SMB 没有 CAS，靠目录不可重复创建）；
     * 2. 写好 `owner.json`（token / deviceID / processID / phase），失败就把目录回滚；
     * 3. 目录已存在 → 读 owner 判定陈旧：同设备其他进程 120s、其他设备 300s，
     *    **只用单调时钟观察同一指纹的持续时长**，不拿服务器 mtime 减本机时钟
     *    （设备时钟快 30 秒就会误删别人还活着的锁）。
     */
    private suspend fun acquireReadingPlanLock(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
    ): ReadingPlanLockLease? {
        val deviceID = planDeviceID()
        val processID = android.os.Process.myPid()
        val token = UUID.randomUUID().toString()
        val deadline = System.nanoTime() + PLAN_LOCK_WAIT_MS * 1_000_000L
        var backoff = PLAN_LOCK_INITIAL_BACKOFF_MS
        while (true) {
            if (smb.createDirectoryIfAbsent(settings, password, readingPlanLockPath)) {
                val lease = ReadingPlanLockLease(token, deviceID, processID)
                return try {
                    writePlanLockOwner(smb, settings, password, lease, phase = "acquired", heartbeat = 0)
                    activePlanLockTokens.add(token)
                    planLockObservation = null
                    lease
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    runCatching { smb.delete(settings, password, readingPlanLockOwnerPath) }
                    runCatching { smb.removeDirectoryIfPresent(settings, password, readingPlanLockPath) }
                    throw e
                }
            }
            if (readingPlanLockIsStale(smb, settings, password, deviceID, processID)) {
                runCatching { smb.delete(settings, password, readingPlanLockOwnerPath) }
                runCatching { smb.removeDirectoryIfPresent(settings, password, readingPlanLockPath) }
                planLockObservation = null
                continue
            }
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) return null
            delay(minOf(backoff, remainingMs))
            backoff = minOf(backoff * 2, PLAN_LOCK_MAX_BACKOFF_MS)
        }
    }

    private suspend fun readingPlanLockIsStale(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
        deviceID: String,
        processID: Int,
    ): Boolean {
        val text = try {
            String(smb.readFile(settings, password, readingPlanLockOwnerPath), Charsets.UTF_8)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 读不到 ≠ 锁死了：网络 / 权限抖动时绝不能删别人的锁。
            if (!e.isSmbMissingError()) return false
            // 对手刚建目录还没写 owner.json → 按「无元数据」观察。
            return observePlanLock("absent", PLAN_LOCK_FOREIGN_OBSERVATION_MS)
        }
        if (text.isBlank()) return observePlanLock("absent", PLAN_LOCK_FOREIGN_OBSERVATION_MS)
        val owner = runCatching { mirrorJson.decodeFromString<ReadingPlanLockOwner>(text) }.getOrNull()
            ?: return observePlanLock("corrupt|${text.length}", PLAN_LOCK_FOREIGN_OBSERVATION_MS)
        if (owner.token in activePlanLockTokens) {
            planLockObservation = null
            return false
        }
        if (owner.deviceID == deviceID && owner.processID == processID) {
            // 同设备同进程、但 token 已不在活跃集合：本进程留下的残锁（上次异常退出），可立即回收。
            planLockObservation = null
            return true
        }
        val threshold = if (owner.deviceID == deviceID) {
            PLAN_LOCK_SAME_DEVICE_OBSERVATION_MS
        } else {
            PLAN_LOCK_FOREIGN_OBSERVATION_MS
        }
        return observePlanLock("${owner.token}|${owner.processID}|${owner.phase}", threshold)
    }

    private fun observePlanLock(fingerprint: String, thresholdMs: Long): Boolean {
        val now = System.nanoTime()
        val previous = planLockObservation
        if (previous == null || previous.first != fingerprint) {
            planLockObservation = fingerprint to now
            return false
        }
        return (now - previous.second) / 1_000_000L >= thresholdMs
    }

    private suspend fun writePlanLockOwner(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
        lease: ReadingPlanLockLease,
        phase: String,
        heartbeat: Int,
    ) {
        val owner = ReadingPlanLockOwner(
            token = lease.token,
            deviceID = lease.deviceID,
            processID = lease.processID,
            heartbeat = heartbeat,
            phase = phase,
            startedAt = iso8601Now(),
        )
        smb.writeFileAtomically(
            settings,
            password,
            readingPlanLockOwnerPath,
            mirrorJson.encodeToString(owner).toByteArray(Charsets.UTF_8),
        )
    }

    private suspend fun releaseReadingPlanLock(
        smb: SmbClient,
        settings: ServerSettings,
        password: String,
        lease: ReadingPlanLockLease,
    ) {
        activePlanLockTokens.remove(lease.token)
        planLockObservation = null
        // 只删自己的锁：owner.json 的 token 不符说明锁已被别人回收并重建。
        val owned = runCatching {
            val text = String(smb.readFile(settings, password, readingPlanLockOwnerPath), Charsets.UTF_8)
            mirrorJson.decodeFromString<ReadingPlanLockOwner>(text).token == lease.token
        }.getOrDefault(false)
        if (!owned) return
        runCatching { smb.delete(settings, password, readingPlanLockOwnerPath) }
        runCatching { smb.removeDirectoryIfPresent(settings, password, readingPlanLockPath) }
    }

    private fun planDeviceID(): String =
        prefs.getString(PLAN_DEVICE_KEY, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(PLAN_DEVICE_KEY, it).apply() }

    /** 本机各天阅读秒数（只包含本机设备，不含其他设备）。 */
    private fun planOwnDays(): Map<String, Double> {
        val days = LinkedHashMap<String, Double>()
        for ((key, value) in prefs.all) {
            if (!key.startsWith(PLAN_DAYS_PREFIX)) continue
            val day = key.removePrefix(PLAN_DAYS_PREFIX)
            if (!ReadingTimeSync.dayPattern.matches(day)) continue
            val seconds = when (value) {
                is Long -> value.toDouble()
                is Int -> value.toDouble()
                is Float -> value.toDouble()
                is Double -> value
                else -> continue
            }
            days[day] = ReadingPlanRecord.sanitizedSeconds(seconds)
        }
        return days
    }

    /** 写回本机：目标（UI 下一次刷新即可读到）与其他设备当天秒数合计（显示用快照）。 */
    private fun applyPlan(plan: ReadingPlanRecord, settings: ServerSettings, deviceID: String) {
        val goal = ReadingPlanRecord.normalizedGoal(plan.dailyGoalMinutes)
        if (prefs.getInt(PLAN_GOAL_KEY, ReadingPlanRecord.DEFAULT_GOAL_MINUTES) != goal) {
            prefs.edit().putInt(PLAN_GOAL_KEY, goal).apply()
        }
        // peer 键与 ReadingPlan.kt 同一格式：整体覆盖，不与旧快照相加。
        val prefix = PLAN_PEER_PREFIX +
            "${settings.serverURLText}|${SmbClient.normalizePath(settings.folderPath)}|"
        val edit = prefs.edit()
        for (key in prefs.all.keys.filter { it.startsWith(prefix) }) edit.remove(key)
        for ((day, seconds) in ReadingTimeSync.peers(plan, deviceID)) {
            edit.putLong(prefix + day, seconds.toLong())
        }
        edit.apply()
    }

    private fun readPlanFile(directory: File, name: String): ReadingPlanRecord? {
        val file = File(directory, name)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) null else mirrorJson.decodeFromString<ReadingPlanRecord>(text)
        }.getOrNull()
    }

    private fun writePlanFile(directory: File, name: String, record: ReadingPlanRecord) {
        runCatching {
            directory.mkdirs()
            AtomicJsonFile.write(File(directory, name), mirrorJson.encodeToString(record))
        }.onFailure {
            runtime.logE("阅读计划同步元数据写入失败：${it.message}", it)
        }
    }

    // --------------------------------------------------------------- status

    fun isSyncable(book: Book): Boolean =
        book.originResolved == BookOrigin.server && book.remotePath != null &&
            (book.remoteShelfIdentity == null || book.remoteShelfIdentity == serverIdentity())

    fun stateOf(bookId: String): RecordSyncUi? = _ui.value[bookId]

    /**
     * 服务器身份（不含用户名/密码）：切换服务器或目录即视为另一个记录空间。
     *
     * 与 iOS `ReaderSyncCoordinator.identity(for:)` 逐字一致：
     * `smb://<host 小写>:<port>/<share><归一化目录>`，port 缺省补 445。
     * 书 id（`Book.stableRemoteID(identity + "\u0000" + path)`）依赖它，
     * 两端公式必须相同，否则同一本书在两端派生出不同 id。
     */
    fun serverIdentity(settings: ServerSettings = runtime.currentSettings()): String =
        serverIdentityFor(settings)

    /** 当前配置的命名空间目录名；服务器未配置时为 null（只走本机回退）。 */
    private fun namespaceOf(settings: ServerSettings = runtime.currentSettings()): String? =
        if (!settings.isConfigured) null
        else namespaceKeyForIdentity(serverIdentity(settings))

    /**
     * 书所属的服务器身份。老数据没有 [Book.remoteShelfIdentity] 时按当前配置算，
     * 这样升级前的书仍走原来的命名空间。
     */
    private fun identityFor(
        book: Book,
        settings: ServerSettings = runtime.currentSettings(),
    ): String? = book.remoteShelfIdentity
        ?: settings.takeIf { it.isConfigured }?.let { serverIdentity(it) }

    /** 书属于哪套 profile（按 host/share/folder 身份匹配，不按当前选择）。 */
    private fun profileForIdentity(identity: String?): ServerSettings? {
        if (identity.isNullOrBlank()) return null
        return runtime.profiles().firstOrNull { serverIdentity(it) == identity }
    }

    /** 服务器书的侧车 key：只看 remotePath，不受「当前哪台服务器」影响。 */
    private fun mirrorKey(book: Book): String? =
        book.remotePath?.takeIf { book.originResolved == BookOrigin.server && it.isNotBlank() }
            ?.let { SidecarStore.bookKeyForRelativePath(it) }

    /**
     * 这本书的记录该落在哪个命名空间：优先按书自己的服务器身份（= 所属 profile），
     * 老书/无身份才用当前配置。这样切 profile 后读旧服务器的书，进度也不会写进新服务器。
     */
    private fun namespaceFor(book: Book, settings: ServerSettings = runtime.currentSettings()): String? =
        identityFor(book, settings)?.let { namespaceKeyForIdentity(it) }
            ?: if (settings.isConfigured) namespaceKeyForIdentity(serverIdentity(settings)) else null

    private fun metaFor(namespace: String): FileSyncMetaStore =
        FileSyncMetaStore(File(runtime.filesDir, "$META_ROOT/$namespace"))

    private fun keyFor(book: Book): String? =
        mirrorKey(book)?.takeIf { isSyncable(book) }

    private fun stubRecord(book: Book): BookRecord {
        val key = mirrorKey(book).orEmpty()
        return BookRecord(
            bookKey = key,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
            progress = book.progress,
            // 没有本机镜像时让远端时间一定更新，避免把「空记录」当成新改动推上去。
            updatedAt = "1970-01-01T00:00:00Z",
        )
    }

    /** 本机镜像（服务器书日常进度的落脚点）。UI 离线时也用它兜底展示。 */
    fun localMirror(book: Book): BookRecord? {
        val key = mirrorKey(book) ?: return null
        val namespace = namespaceFor(book) ?: return runCatching { runtime.loadLocal(book.id) }.getOrNull()
        readMirror(namespace, key)?.let { return it }
        // 兼容升级前写在 Records/<book.id>.json 的回退记录（可能已经是唯一副本）。
        return runCatching { runtime.loadLocal(book.id) }.getOrNull()
    }

    /**
     * 镜像缺失时的兜底：用 baseline 重建本机记录（P1-1）。
     * 基线是上次成功同步时远端那份内容的快照，含 page/locator；比从书架进度拼出的
     * [stubRecord] 可信得多，不会把远端标量清空。
     */
    private fun baselineRecord(book: Book): BookRecord? {
        val key = mirrorKey(book) ?: return null
        val namespace = namespaceFor(book) ?: return null
        return runCatching { metaFor(namespace).readBaseline(key) }.getOrNull()
    }

    // --------------------------------------------------------------- queue

    /**
     * 阅读器日常保存入口（服务器书）。立即返回：本机镜像与远端同步都在仓库的
     * 长生命周期 scope 上执行，组合销毁不会取消（P0 进度丢失问题）。
     */
    fun enqueueSave(book: Book, record: BookRecord, flush: Boolean = false) {
        val key = mirrorKey(book)
        val settings = runtime.currentSettings()
        val identity = identityFor(book, settings)
        val namespace = namespaceFor(book, settings)
        val prepared = if (key == null) {
            record.copy(bookKey = book.id)
        } else {
            record.copy(
                bookKey = key,
                relativePath = book.remotePath.orEmpty(),
                title = book.title.ifEmpty { record.title },
            )
        }
        // 先落本机镜像：即使下一次防抖同步还没开始就被杀进程，这一页也在。
        // 镜像按「书所属 profile」的命名空间落盘，切 profile 后也不会写进当前服务器的记录。
        // `flush = true` 是退出 / 退后台的最后一次保存：必须确认镜像与 pending 都已落盘
        // 才返回（进程随即可能被杀），所以这里是**同步**的。
        //
        // P0-1：同步 ≠ 拿 bookLock。本机两步写都是 KB 级原子写（0–2ms），直接在当前线程
        // 执行；与 pullRecords / perform 的「读 mirror → 改写」交叉由写入代次（generation）
        // + 记录文件锁（withRecordLock / saveMirrorNow）判决，不再靠「SMB 往返期间一直
        // 持有的 bookLock」。旧实现在这里 runBlocking 等 bookLock：NAS 睡眠时后台同步
        // 持锁 30–300s，onDispose / ON_STOP 在**主线程**被挂住 → Input dispatching timed
        // out（ANR）；且被杀时镜像/pending 都还没写，恰好丢掉这次要保的那一页。
        val activeIdentity = settings.takeIf { it.isConfigured }?.let { serverIdentity(it) }
        if (flush) {
            val written = saveMirrorNow(book, prepared, namespace, key)
            // P1-1：退出只保证镜像落盘、不等远端确认。远端写仍可能被系统杀进程
            // 打断；这里同步落一份 pending，下一次前台 pushAllPending 会按它重试
            // （同步若在进程存活期间成功，BookRecordSyncer.commitSynced 会清掉它）。
            if (written && key != null && namespace != null &&
                identity != null && identity == activeIdentity
            ) {
                runCatching {
                    metaFor(namespace).writePending(
                        key,
                        PendingEdit(
                            record = prepared,
                            reason = "退出时远端尚未确认，等待下次同步",
                            stagedAt = iso8601Now(),
                        ),
                    )
                }
            }
        } else {
            // P1-4：非 flush 的镜像写入同样走 saveMirrorNow（内部同一条代次/守卫），
            // 它不再等待 bookLock，所以也不必 launch：翻页即可落盘（1–2ms），
            // 远端写仍由下面的队列 + drain 合并成一次 SMB。
            saveMirrorNow(book, prepared, namespace, key)
        }
        if (key == null) return
        // 书属于另一套 profile：远端不可用（密码/配置都在那台名下），但本机镜像已经落在
        // 它自己的命名空间；切回那台后由 pushAllPending / retryPending 补推（开书不再推送，
        // P2-10：旧注释说「seed/prepareOnOpen 会同步上去」已过期）。
        if (identity != null && identity != activeIdentity) {
            publish(
                book.id,
                RecordSyncUi(
                    BookSyncState.NOT_SYNCED,
                    reason = if (profileForIdentity(identity) == null) {
                        "这本书所属的服务器配置已删除，进度保存在本机副本"
                    } else {
                        "这本书属于其他服务器，进度已保存在它的本机副本；切回后同步"
                    },
                ),
            )
            return
        }
        synchronized(guard) {
            queued[book.id] = prepared
            if (flush) {
                flushNow += book.id
                // 退出/后台的 flush 必须绕过 1.2 秒防抖：直接打断正在等待的 drain。
                debounceSignals[book.id]?.trySend(Unit)
            }
            if (workers[book.id] == null) {
                val wakeup = Channel<Unit>(Channel.CONFLATED)
                debounceSignals[book.id] = wakeup
                workers[book.id] = scope.launch { drain(book, wakeup) }
            }
        }
        markDirty(book.id)
    }

    private suspend fun drain(book: Book, wakeup: Channel<Unit>) {
        try {
            while (true) {
                val snapshot = synchronized(guard) {
                    Triple(queued.containsKey(book.id), book.id in flushNow, queued[book.id])
                }
                val (hasWork, immediate, current) = snapshot
                if (!hasWork) {
                    // 收尾时再查一次，避免「判空」与「入队」之间丢记录。
                    val finished = synchronized(guard) {
                        if (queued.containsKey(book.id)) false
                        else {
                            workers.remove(book.id)
                            debounceSignals.remove(book.id)
                            // P1-4：bookLock 不能在这里移除 —— pullRecords / 退出 flush 与
                            // drain 是并发调用方，删掉 map 条目后同一本书会存在两把不同的
                            // Mutex，串行化失效（旧代码正是这样产生「带外写互相覆盖」）。
                            // 条目数上限就是书架里同步书的数量，可以接受。
                            true
                        }
                    }
                    if (finished) return
                    continue
                }
                if (!immediate) {
                    // 防抖等待可被 flush 打断：醒来后下一轮会看到 flushNow，立即同步。
                    withTimeoutOrNull(DEBOUNCE_MS) { wakeup.receive() }
                }
                val toSync = synchronized(guard) {
                    val latest = queued.remove(book.id) ?: current
                    flushNow.remove(book.id)
                    latest
                } ?: continue
                publish(book.id, RecordSyncUi(BookSyncState.IN_PROGRESS))
                // P1-2：handle 必须与 perform 同一把 bookLock（与 syncNow 一致）。它在
                // Conflict 分支会写 pending、在镜像写回失败时置失败位；锁外执行时，
                // 与 pullRecords / 下一轮 perform 的「读 mirror → 改写」交叉，两边都可能
                // 用自己那份过期快照覆盖对方。
                //
                // 状态收敛：performAndHandle 把未预期异常落成 FAILED 终态、取消落回
                // NOT_SYNCED；这里再兜一层，绝不让 worker 无声死在 IN_PROGRESS。
                try {
                    bookLock(book.id).withLock {
                        performAndHandle(book, toSync, null, fromQueue = true, automatic = true)
                    }
                } catch (e: CancellationException) {
                    // P2-2：等 bookLock 期间被取消不会进入 performAndHandle，取消兜底必须
                    // 覆盖这段等待：仍在 IN_PROGRESS 时落回「未同步，稍后重试」再重抛。
                    if (_ui.value[book.id]?.state == BookSyncState.IN_PROGRESS) {
                        publish(
                            book.id,
                            RecordSyncUi(
                                BookSyncState.NOT_SYNCED,
                                reason = "同步被中断，进度已保存在本机，稍后重试",
                            ),
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    val reason = e.message ?: e.javaClass.simpleName
                    runtime.logE("阅读记录同步 worker 异常（${book.title}）：$reason", e)
                    if (_ui.value[book.id]?.state == BookSyncState.IN_PROGRESS) {
                        publish(
                            book.id,
                            RecordSyncUi(BookSyncState.FAILED, reason = "同步异常：$reason"),
                        )
                    }
                    runCatching { markFailure(book.id) }
                }
            }
        } finally {
            // 异常 / 取消退出时 worker 还留在 `workers` 里 → 这本书以后再也不会有新
            // worker（enqueueSave 看到非空就不再拉起），对账也会把 IN_PROGRESS 当
            // 「同步器在跑」跳过。只清自己这一代：按每代唯一的 wakeup Channel 识别，
            // 避免误删刚接手的新 worker。
            synchronized(guard) {
                if (debounceSignals[book.id] === wakeup) {
                    workers.remove(book.id)
                    debounceSignals.remove(book.id)
                }
            }
        }
    }

    /**
     * `perform + handle` 在 bookLock 内的统一收口（drain / syncNow 共用）。
     *
     * 同步状态机必须永远收敛到终态：未预期异常（例如读取加密配置失败、远端构造失败、
     * 回写书架回调抛错）若直接从 drain 协程抛出，worker 会死在 IN_PROGRESS 且
     * `workers` 还留着已结束的 Job → 之后这本书保存不再入队、pull 对账跳过 IN_PROGRESS，
     * 卡片一直转圈、进度也不再同步。这里把异常落成 FAILED 终态并把结果交回调用方。
     *
     * 协程取消（作用域关闭）不是同步失败：不写 pending / 不打失败标记，只把仍在
     * IN_PROGRESS 的条目落回「未同步，稍后重试」后原样抛出，让 worker finally 清掉表项。
     */
    private suspend fun performAndHandle(
        book: Book,
        local: BookRecord,
        choice: ConflictChoice?,
        fromQueue: Boolean,
        automatic: Boolean,
    ): SyncOutcome = try {
        val (namespace, outcome) = perform(book, local, choice, fromQueue)
        handle(book, namespace, outcome, automatic)
        outcome
    } catch (e: CancellationException) {
        if (_ui.value[book.id]?.state == BookSyncState.IN_PROGRESS) {
            publish(
                book.id,
                RecordSyncUi(
                    BookSyncState.NOT_SYNCED,
                    reason = "同步被中断，进度已保存在本机，稍后重试",
                ),
            )
        }
        throw e
    } catch (e: Exception) {
        val reason = e.message ?: e.javaClass.simpleName
        runtime.logE("阅读记录同步异常（${book.title}）：$reason", e)
        publish(book.id, RecordSyncUi(BookSyncState.FAILED, reason = "同步异常：$reason"))
        runCatching { markFailure(book.id) }.onFailure {
            runtime.logW("写入同步失败标记失败（${book.title}）：${it.message}", it)
        }
        SyncOutcome.Failed(reason)
    }

    // --------------------------------------------------------- manual sync

    /** 手动同步（卡片菜单）。结果同时写回 `ui`，调用方只负责弹窗。 */
    suspend fun syncNow(
        book: Book,
        choice: ConflictChoice? = null,
        automatic: Boolean = false,
    ): SyncOutcome {
        val deferred = scope.async {
            bookLock(book.id).withLock {
                val pendingConflict = _ui.value[book.id]?.conflict
                val queuedLatest = synchronized(guard) { queued[book.id] }
                // P1-1：镜像缺失时不要直接退化成 stubRecord（只有书架 progress、
                // page/locator 为空、updatedAt=1970）。baseline 存在说明这台设备同步
                // 成功过，那份基线比书架进度更可信，用它重建本机记录；stub 只留给
                // 「既没有镜像也没有基线」的首同步。
                val localRecord = if (choice != null) {
                    pendingConflict?.local ?: queuedLatest ?: localMirror(book)
                        ?: baselineRecord(book) ?: stubRecord(book)
                } else {
                    queuedLatest ?: localMirror(book) ?: pendingConflict?.local
                        ?: baselineRecord(book) ?: stubRecord(book)
                }
                performAndHandle(
                    book,
                    localRecord,
                    choice,
                    fromQueue = queuedLatest != null,
                    automatic = automatic,
                )
            }
        }
        return deferred.await()
    }

    /**
     * 打开服务器书时决定「显示哪一份记录」。
     *
     * 产品语义（2026-12 调整）：**服务器可达且该书记录存在时，进度/页码一律以服务器为准**，
     * 即使本机镜像或 pending 的 updatedAt 更新；本机只贡献书签/笔记/标注（并集，只加不减）。
     * 服务器没有该书记录 → 本机是唯一副本，沿用原路径（首次同步会把本机进度推上去）；
     * 连不上服务器 → 返回本机记录兜底（离线不回归）。
     *
     * 打开书**不写远端书籍记录**：这里刻意不再调用 [syncNow]。旧实现只要本机有未同步改动
     * 就同步一次，于是「本机旧进度 + 本机镜像 mtime 较新」会在开书时把旧进度推回服务器，
     * 正好和「服务器优先」相反。补推交给手动同步 / 书库刷新（[pushAllPending] / [retryPending]）。
     *
     * 注意：「不写远端」只对 `records/<key>.json`（记录侧车）成立。采纳成功后 [onApplied]
     * 回写书架，进度/页码真的变化时会经 `scheduleHomeSync`（3 秒防抖）写远端 `home.json`
     * （写的是服务器值）；[syncReadingPlan] 也可能写 `reading-plan.json`。报告/注释不应把
     * 它说成「完全不写远端」（P2-1）。
     *
     * 采纳前若本机有真实进度（progress>0 或 page!=null）且与服务器标量不同，会先写一份独立
     * 备份 `open-backup/<key>.open-backup.json`（P1-1）。该目录不参与任何自动/手动同步
     * （[FileSyncMetaStore.readPending] / `pendingBookKeys()` / [pullRecords] 都不枚举它），
     * 只供用户手工恢复被覆盖的本机位置。
     */
    suspend fun prepareOnOpen(book: Book): SyncOutcome? {
        // 开书是用户回到 app 后最稳定的触发点：顺带把阅读计划（目标 + 时长）并进侧车，
        // 内部有 60 秒节流，不会每次开书都敲服务器。
        syncReadingPlan()
        if (!isSyncable(book)) return null
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return null
        val namespace = namespaceOf(settings) ?: return null
        val key = keyFor(book) ?: return null
        val meta = metaFor(namespace)

        // 先读服务器：能读到时它就是进度的权威，本机时间戳再新也不采用。
        val remoteClient = runtime.remoteFor(settings, runtime.passwordFor(settings))
        val remote = try {
            withContext(Dispatchers.IO) {
                bookLock(book.id).withLock { remoteClient.loadRecord(key) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("打开书读取服务器记录失败，显示本机进度：${e.message}", e)
            return localFallbackOnOpen(book, namespace, key, meta)
        }

        if (remote != null) {
            val adopted = withContext(Dispatchers.IO) {
                bookLock(book.id).withLock { adoptRemoteRecord(book, namespace, key, meta, remote) }
            }
            // 书架卡片同步采用服务器进度，否则列表还停在本机旧页，看起来像「没生效」。
            onApplied(book.id, adopted.record)
            // P2-2：采纳后清掉卡片上残留的冲突/待重试状态，否则点「同步阅读记录」
            // 仍会拿内存里的旧冲突快照弹窗，和刚采纳的服务器进度不一致。
            if (adopted.wroteLocal) publishAdoptedState(book.id, adopted)
            // 服务器记录原样（+本机集合）作为本次阅读的起点；`wroteRemote=false` 明确
            // 表示这次没有、也不该有记录侧车的远端写入。
            return SyncOutcome.Synchronized(adopted.record, wroteRemote = false)
        }

        // 服务器上没有这本书的记录。先读本机副本：墓碑是「一次性压制」还是一次重建，
        // 取决于本机待推送记录的 updatedAt 是否晚于墓碑 mtime。
        val (pending, mirror) = withContext(Dispatchers.IO) {
            val pendingNow = runCatching { meta.readPending(key) }.getOrNull()
            val mirrorNow = readMirror(namespace, key)
                ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
            pendingNow to mirrorNow
        }

        // 先判墓碑：记录文件存在但内容为空（deleteRecord 的删除语义）。按「无记录」首推
        // 会把本机旧进度写回去，等于复活一条被删除的记录。
        // 判不了（远端异常/旧 fake）才退回旧行为，并在报告里注明风险。
        val tombstoned = try {
            withContext(Dispatchers.IO) {
                bookLock(book.id).withLock { remoteClient.isTombstone(key) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("打开书判定服务器记录墓碑失败：${e.message}", e)
            false
        }
        if (tombstoned) {
            val tombstoneMillis = try {
                withContext(Dispatchers.IO) {
                    bookLock(book.id).withLock { remoteClient.tombstoneModifiedAt(key) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                runtime.logW("打开书读取墓碑 mtime 失败：${e.message}", e)
                null
            }
            val local = localRecordsForOpen(pending?.record, mirror)
            val localMillis = iso8601Parse(local?.updatedAt)?.toEpochMilli()
            // mtime 拿不到 / 本机没有可解析的时间 → 没证据，保守压制（不复活删除）。
            val rebuild = tombstoneMillis != null && localMillis != null &&
                localMillis > tombstoneMillis + TOMBSTONE_REBUILD_TOLERANCE_MS
            if (!rebuild) {
                runtime.logW("服务器上这本书的记录已删除（墓碑），本机副本不晚于墓碑 mtime，本次不首推：$key", null)
                // null → 阅读器退回本机副本展示；不写 pending、不推送，墓碑保持删除状态。
                return null
            }
            runtime.logW("本机进度晚于墓碑 mtime（删除后重新阅读），允许覆盖重建：$key", null)
        }

        // 服务器上没有这本书的记录：本机是唯一副本，有内容就沿用原同步路径把它推上去。
        if (pending == null && !hasBody(mirror)) return null
        return syncNow(book, automatic = true)
    }

    /**
     * 删除服务器书阅读记录：先写远端墓碑，再把本机镜像 / pending / baseline / 回退记录
     * 一并清掉。
     *
     * 为什么必须清本机副本：只写墓碑的话，删除前最后一页还留在 mirror/pending 里，
     * 下一轮同步在墓碑 mtime 之后会把它当成「删除后重新读出的新进度」覆盖重建，删除
     * 等于没删。
     *
     * 远端墓碑写失败时不清本机副本：否则既没有墓碑，也没有本机唯一副本，进度直接丢。
     * @return true 仅当墓碑写成功且本机副本已清。
     */
    suspend fun deleteRecord(book: Book): Boolean {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return false
        val namespace = namespaceOf(settings) ?: return false
        val key = keyFor(book) ?: return false
        val remote = ServerScopedRemote(
            runtime.remoteFor(settings, runtime.passwordFor(settings)),
            isSameServer = { runtime.currentSettings().isConfigured && namespaceOf() == namespace },
            changedMessage = "服务器配置已切换，本次未删除",
        )
        val deleted = withContext(Dispatchers.IO) {
            bookLock(book.id).withLock {
                val written = try {
                    remote.deleteRecord(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    runtime.logW("删除阅读记录：写远端墓碑失败：${e.message}", e)
                    false
                }
                if (written) {
                    // 顺序：镜像 → pending/baseline → 本机回退记录。清完前不会再有读者
                    // 读到旧副本；bookLock 保证与在途同步 / pull 的写序不交叉。
                    deleteMirror(namespace, key)
                    metaFor(namespace).clearRecord(key)
                    runtime.deleteLocal(book.id)
                }
                written
            }
        }
        if (!deleted) return false
        synchronized(guard) {
            queued.remove(book.id)
            flushNow.remove(book.id)
            debounceSignals[book.id]?.trySend(Unit)
        }
        _ui.update { it - book.id }
        return true
    }

    /**
     * 连不上服务器：只能显示本机副本。
     *
     * 返回 `Pending(本机记录)` 而不是 `null`：`null` 会让阅读器再走一次
     * `Repo.records.load`（又一次 SMB 超时），而 `Synchronized` 会假装「和服务器一致」。
     * `Pending` 在阅读器里的含义就是「这份进度只在本机」，与现状一致。
     */
    private suspend fun localFallbackOnOpen(
        book: Book,
        namespace: String,
        key: String,
        meta: FileSyncMetaStore,
    ): SyncOutcome? {
        val (pending, mirror) = withContext(Dispatchers.IO) {
            val pendingNow = runCatching { meta.readPending(key) }.getOrNull()
            val mirrorNow = readMirror(namespace, key)
                ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
            pendingNow to mirrorNow
        }
        val local = localRecordsForOpen(pending?.record, mirror) ?: return null
        if (!hasBody(local)) return null
        return SyncOutcome.Pending(local, "连不上服务器，显示本机保存的阅读进度")
    }

    /**
     * 采纳服务器记录后收敛卡片状态（P2-2）。
     *
     * 采纳前 `_ui` 里可能残留 CONFLICT/PENDING（自动冲突暂存、断网失败等）。开书既然已经
     * 以服务器记录为起点，就要把状态改成「实际剩余工作量」：
     *  - 镜像（服务器标量 + 本机集合）与基线仍有差异 → NOT_SYNCED，等补推本机标注；
     *  - 完全一致 → UP_TO_DATE。
     * 两者都不携带 `conflict` 快照，书库再点「同步阅读记录」不会弹旧冲突面板。
     */
    private fun publishAdoptedState(bookId: String, adopted: OpenAdoption) {
        publish(
            bookId,
            if (adopted.hasUnsyncedLocal) {
                RecordSyncUi(
                    BookSyncState.NOT_SYNCED,
                    reason = "已采用服务器进度，本机新增的标注待合并",
                )
            } else {
                RecordSyncUi(BookSyncState.UP_TO_DATE)
            },
        )
    }

    /** 开书采纳服务器记录的结果：展示记录 + 本机写入是否发生 + 是否仍有本机改动待补推。 */
    private data class OpenAdoption(
        val record: BookRecord,
        val wroteLocal: Boolean,
        val hasUnsyncedLocal: Boolean,
    )

    /**
     * 把服务器记录采纳为本机起点，返回给阅读器展示的记录。
     *
     * 三份本机写入各自的作用：
     *  - **镜像 = 展示记录**：离线兜底与「服务器权威」一致；否则下一次 [pullRecords]
     *    会看到「mtime 较新的本机镜像」，把旧进度当成待推送改动保留下来并回推。
     *  - **pending = 展示记录 + 本机 now**（仅原本有 pending 时）：旧 pending 的 updatedAt
     *    可能比服务器新，留着它会在下一次重试的 `mergePendingIntoLocal` 里赢过服务器进度，
     *    把旧进度又推回服务器。改写成服务器标量即断掉这条复活路径；时间戳必须用本机 now
     *    （P2-3）——沿用服务器的未来时间戳会让开书后第一次保存被判成「旧值」，用服务器
     *    旧页覆盖刚读到的页。
     *  - **基线 = 服务器原样**：本机独有的集合才算「待合并改动」，下一轮 [pushAllPending]
     *    只补推集合并集（planner 以基线标量为底，不会带旧进度）。
     *
     * P1-1：覆盖本机镜像/基线前，若本机记录有真实标量且与服务器不同，先写一份
     * [OpenRecordBackupStore] 独立备份（不参与同步），避免「离线读完 → 进程被杀 →
     * 联网先开书」时第 5 章唯一副本被服务器第 3 章直接覆盖且无处找回。
     */
    private suspend fun adoptRemoteRecord(
        book: Book,
        namespace: String,
        key: String,
        meta: FileSyncMetaStore,
        remote: BookRecord,
    ): OpenAdoption {
        val pending = runCatching { meta.readPending(key) }.getOrNull()
        val mirror = readMirror(namespace, key)
            ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
        val local = localRecordsForOpen(pending?.record, mirror)
        val chosen = chooseRecordOnOpen(remote, local).record ?: remote
        // 期间切了服务器/目录：本次采纳作废，只把服务器记录交还阅读器，不写任何本机状态。
        if (namespaceOf() != namespace) {
            return OpenAdoption(chosen, wroteLocal = false, hasUnsyncedLocal = false)
        }
        // P1-1：本机有真实进度且与服务器标量不同 → 覆盖前落独立备份。
        // 目录是 `open-backup/`，不会被 readPending/readBaseline/pendingBookKeys 枚举，
        // 也不会被 pushAllPending / retryPending / pullRecords 自动推回服务器。
        if (local != null && needsOpenBackup(local, remote)) {
            val store = openBackupFor(namespace)
            val path = store.fileFor(key).absolutePath
            if (runCatching { store.write(key, local) }.getOrDefault(false)) {
                runtime.logW("开书采纳服务器进度，被覆盖的本机进度已备份：$path", null)
            } else {
                runtime.logW("开书采纳服务器进度，本机进度备份写入失败（覆盖后不可恢复）：$path", null)
            }
        }
        // 写序与 pullRecords 的 P0-2 一致：镜像 → pending → 基线。任何一步失败都不推进
        // 基线，下一轮 pull/planner 会按旧的「两端都改」收敛，而不会把旧进度推上去。
        if (!writeMirror(namespace, key, chosen)) {
            runtime.logW("打开书写入本机镜像失败，本次仅显示服务器记录：$key", null)
            return OpenAdoption(chosen, wroteLocal = false, hasUnsyncedLocal = false)
        }
        val now = iso8601Now()
        var staged = true
        if (pending != null) {
            staged = runCatching {
                meta.writePending(
                    key,
                    PendingEdit(
                        // 内容 = 服务器标量 + 本机集合；时间戳 = 本机 now（P2-3），
                        // 让开书后的第一次保存一定是「更新的一份」。
                        record = chosen.copy(updatedAt = now),
                        reason = "打开书时以服务器进度为准，本机标注待合并",
                        stagedAt = now,
                    ),
                )
            }.onFailure { runtime.logW("打开书改写暂存记录失败：${it.message}", it) }
                .getOrDefault(false)
        }
        if (!staged) {
            return OpenAdoption(chosen, wroteLocal = true, hasUnsyncedLocal = true)
        }
        runCatching { meta.writeBaseline(key, remote) }.onFailure {
            runtime.logW("打开书写入同步基线失败：${it.message}", it)
        }
        // 剩余本机改动：镜像（服务器标量 + 本机集合）与基线（服务器原样）是否仍有差异。
        // 只差集合 → 等补推；完全一致 → 已同步。基线写失败时这里同样会返回 true。
        val residual = mirrorDiffersFromBaseline(namespace, book, key, meta)
        return OpenAdoption(chosen, wroteLocal = true, hasUnsyncedLocal = residual)
    }

    /** P1-1 的备份判据：本机有真实阅读位置且与服务器标量不同，覆盖才会造成损失。 */
    private fun needsOpenBackup(local: BookRecord, remote: BookRecord): Boolean =
        (local.progress > 0.0 || local.page != null) &&
            BookRecordSyncPlanner.scalarDiffers(local, remote)

    private fun openBackupFor(namespace: String): OpenRecordBackupStore =
        OpenRecordBackupStore.forMetaRoot(File(runtime.filesDir, "$META_ROOT/$namespace"))

    /** 服务器刷新成功（网络恢复）后重放暂存记录。 */
    fun retryPending(books: List<Book>) {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return
        val namespace = namespaceOf(settings) ?: return
        // 阅读计划与书籍记录同一触发点：书库刷新成功 / 网络恢复后把目标与时长并进侧车。
        syncReadingPlan()
        scope.launch {
            val meta = metaFor(namespace)
            for (book in books) {
                if (namespaceOf() != namespace) break // 期间切了服务器：不复用旧身份
                if (!isSyncable(book)) continue
                val key = keyFor(book) ?: continue
                val pending = runCatching { meta.readPending(key) }.getOrNull() ?: continue
                syncNow(book, automatic = true)
            }
        }
    }

    /**
     * 「立即同步」/ 前台被动同步的第一步：把本机未同步改动（内存队列 + 断网 pending）
     * 全部推到服务器。与 [retryPending] 不同，这里 await 完才返回，调用方据此保证
     * 「先推后拉」；自动路径不弹冲突面板，只把状态写进 [ui] 供卡片图标显示。
     */
    suspend fun pushAllPending(books: List<Book>): PushSummary {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return PushSummary(0, 0, 0)
        val namespace = namespaceOf(settings) ?: return PushSummary(0, 0, 0)
        val meta = metaFor(namespace)
        var pushed = 0
        var conflicts = 0
        for (book in books) {
            if (namespaceOf() != namespace) break
            if (!isSyncable(book)) continue
            val key = keyFor(book) ?: continue
            val hasQueued = synchronized(guard) { queued.containsKey(book.id) }
            // 小文件 IO 必须在 IO 线程：fullSync 由设置页 Main scope 调用，547 本书 ×
            // 多份 readPending/readMirror/readBaseline 会把主线程卡出 jank（P1-1）。
            val hasPending = withContext(Dispatchers.IO) {
                runCatching { meta.readPending(key) }.getOrNull() != null
            }
            // P1-1：进程被杀在「镜像已落盘、远端未确认」之间时没有 pending；
            // 统一扫描 mirror != baseline 的差异，让 3 分钟轮询 / 手动同步能补推。
            val hasMirrorDiff = !hasPending && !hasQueued && withContext(Dispatchers.IO) {
                mirrorDiffersFromBaseline(namespace, book, key, meta)
            }
            if (!hasPending && !hasQueued && !hasMirrorDiff) continue
            val outcome = runCatching { syncNow(book, automatic = true) }.getOrElse { e ->
                if (e is CancellationException) throw e
                SyncOutcome.Failed(e.message ?: e.javaClass.simpleName)
            }
            when (outcome) {
                // 只有真的写了服务器才算「推送」；UpToDate/Pull 也返回 Synchronized，
                // 不能把「只拉了远端」算成推送（P1-1 状态语义）。
                is SyncOutcome.Synchronized -> if (outcome.wroteRemote) pushed += 1
                is SyncOutcome.Conflict -> conflicts += 1
                else -> Unit
            }
        }
        val remaining = withContext(Dispatchers.IO) {
            runCatching { meta.pendingBookKeys().size }.getOrDefault(0)
        }
        return PushSummary(pushed, conflicts, remaining)
    }

    /**
     * 测试用种子：把**当前服务器枚举**直接当作「上一轮指纹」写进本机。
     *
     * 用例要验证「服务器记录没变 → 不逐本读远端」，在 AND-P1-07 之后这需要一份
     * 上一轮枚举的指纹（不再看 NAS mtime 与记录 updatedAt），所以由用例显式把
     * 环境推进到「已按新口径同步过一轮」的状态，而不是依赖设备时钟比较。
     */
    internal suspend fun primeServerStampsForTests(): Int {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return 0
        val namespace = namespaceOf(settings) ?: return 0
        val password = runtime.passwordFor(settings)
        val recordsPath = SidecarStore.join(
            SidecarStore.join(settings.normalizedFolderPath(), SidecarStore.CONTAINER),
            SidecarStore.RECORDS,
        )
        val stamps = runtime.listEntries(settings, password, recordsPath)
            .filter { !it.isDirectory && it.name.endsWith(".json") }
            .associate {
                it.name.removeSuffix(".json") to RecordStamp(modified = it.modified ?: 0L, size = it.size)
            }
        stamps.forEach { (key, stamp) -> writeStamp(namespace, key, stamp) }
        return stamps.size
    }

    /**
     * 拉服务器上比本机基线更新的阅读记录（手动同步 / 前台被动同步）。
     *
     * 与 iOS `pullRecords` 同口径：
     * - 一次列目录拿到每份记录的修改时间，比基线还旧的书直接跳过，不逐本读；
     * - 本机有 pending / 刚入队未写的书跳过，避免服务器旧副本盖回本机改动；
     * - 读到的远端记录写进基线；服务器副本比本机基线还旧时不回退；
     * - 通过 [onPulled] 把进度回写书架（首页由 home.json 管，这里不动 lastOpened）。
     */
    suspend fun pullRecords(
        books: List<Book>,
        onPulled: (bookId: String, record: BookRecord) -> Unit = { _, _ -> },
    ): PullSummary {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return PullSummary(0, 0)
        val namespace = namespaceOf(settings) ?: return PullSummary(0, 0)
        val password = runtime.passwordFor(settings)
        val recordsPath = SidecarStore.join(
            SidecarStore.join(settings.normalizedFolderPath(), SidecarStore.CONTAINER),
            SidecarStore.RECORDS,
        )
        val remote = runtime.remoteFor(settings, password)
        // AND-P1-07：一次目录枚举同时拿 (modified, size)，作为这份记录的服务器端指纹。
        val serverStamps = try {
            runtime.listEntries(settings, password, recordsPath)
                .filter { !it.isDirectory && it.name.endsWith(".json") }
                .associate {
                    it.name.removeSuffix(".json") to RecordStamp(
                        modified = it.modified ?: 0L,
                        size = it.size,
                    )
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runtime.logW("拉取记录：列目录失败，本轮跳过：${e.message}", e)
            return PullSummary(0, 0)
        }
        val meta = metaFor(namespace)
        // 上一轮枚举到的指纹快照：只和它比，绝不再和记录内容里的 updatedAt 比。
        val knownStamps = readStamps(namespace).toMutableMap()
        var pulled = 0
        var failed = 0
        // 本轮逐本读取失败 / 写入未确认的书：对账时据此如实落 FAILED / 保留原因，
        // 不再像旧实现那样只累加计数、状态原样不动。
        val failedBookIds = mutableSetOf<String>()
        val unconfirmedBookIds = mutableSetOf<String>()
        for (book in books) {
            if (namespaceOf() != namespace) break
            if (!isSyncable(book)) continue
            val key = keyFor(book) ?: continue
            val result = withContext(Dispatchers.IO) {
                bookLock(book.id).withLock {
                    // P0-1：进 bookLock 后、**SMB 读之前**取写入代次。期间若有 flush / perform
                    // 写了更新的内容，本轮写回作废（不能用过期快照覆盖更新的一页）。
                    val gen0 = generationOf(namespace, key)
                    // 排队等待期间又写了未同步改动：这一轮不能拉。
                    if (runCatching { meta.readPending(key) }.getOrNull() != null ||
                        synchronized(guard) { queued.containsKey(book.id) }
                    ) {
                        return@withLock PullReadResult.Skip
                    }
                    val baseline = runCatching { meta.readBaseline(key) }.getOrNull()
                    val serverStamp = serverStamps[key]
                    val knownStamp = knownStamps[key]
                    // AND-P1-07：只比服务器自己前后两次枚举的 (modified, size)。
                    // 没有上一轮指纹（首次拉取 / 升级后首轮）时保守地读一次远端。
                    if (serverStamp != null &&
                        !recordNeedsPull(serverStamp, knownStamp, iso8601Parse(baseline?.updatedAt)?.toEpochMilli())
                    ) {
                        // 指纹未变（服务器文件没动）也要防书架漂移：base 里已经是服务器进度，
                        // 但 books 表可能还停在旧百分比（例如上次 pull 只写了镜像、书架没刷新，
                        // 或用户从另一台设备读到 66% 后本机一直显示 2%）。不再读远端，直接把
                        // baseline 回写书架。progress 为 0 的墓碑/空记录不会被当成进度应用。
                        return@withLock baseline
                            ?.takeIf { recordProgressDriftsFromBook(it, book.progress) }
                            ?.let { PullReadResult.BaselineDrift(it) }
                            ?: PullReadResult.Skip
                    }
                    val remoteRecord = try {
                        remote.loadRecord(key)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        runtime.logW("拉取阅读记录失败（$key）：${e.message}", e)
                        return@withLock PullReadResult.Failed
                    }
                    if (remoteRecord == null) return@withLock PullReadResult.Skip
                    if (baseline != null && isRecordNewer(baseline.updatedAt, remoteRecord.updatedAt)) {
                        // 远端副本比基线还旧：不回退进度，但基线若与书架不一致同样要回写。
                        return@withLock if (recordProgressDriftsFromBook(baseline, book.progress)) {
                            PullReadResult.BaselineDrift(baseline)
                        } else {
                            PullReadResult.Skip
                        }
                    }
                    // P0-1：镜像必须先落盘，baseline 才能推进。写镜像失败时 baseline 保持旧值，
                    // 下一轮 pull 会重新读到这份远端记录；同时落 pending 让 pushAllPending 能重试。
                    val mirror = readMirror(namespace, key)
                        ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
                    // 「镜像更新」不能只看 updatedAt：跨设备时钟偏差会让旧镜像看起来更新。
                    // 只有镜像文件确实在 baseline 之后写过（本机 mtime 证据），才保留它；
                    // 否则按远端整份覆盖，避免 pull 之后再被 pushAllPending 回推旧进度。
                    //
                    // P1-3：与主 planner（BookRecordSyncPlanner.plan）同口径 —— 判据是
                    // 「镜像文件在 baseline 之后写过（本机 mtime 证据）」+「内容与基线不同
                    // （真有本机改动）」，不再用严格 `updatedAt` 比大小。旧实现要求
                    // mirror.updatedAt > remote.updatedAt：同秒、或本机时钟慢的真实翻页会被
                    // 远端整份覆盖（planner 那边已经改过，这里漏了）。
                    val localDiffersFromBase = mirror != null && (
                        if (baseline != null) BookRecordSyncPlanner.bodyDiffers(mirror, baseline)
                        else BookRecordSyncPlanner.bodyDiffers(mirror, remoteRecord)
                        )
                    val mirrorIsNewer = localDiffersFromBase &&
                        mirrorModifiedAtOrAfterBaseline(namespace, key)
                    if (mirror != null && mirrorIsNewer) {
                        // 本机有尚未入队的更新镜像：保留它，baseline 推进到远端，交给 planner
                        // 推送。状态不能报「已同步」，否则书架会漏报本机待推进度。
                        //
                        // P0-2：写序必须是「镜像确认 → pending → baseline → touch mtime」。
                        // 旧实现先写 baseline 再 touch：两步之间被杀 / setLastModified 失败
                        // 时，镜像 mtime 早于 baseline，下一轮会把它当旧镜像用 baseline 覆盖，
                        // 且没有 pending 兜底 —— 静默丢本机进度。
                        // 1) 先原子重写镜像并确认成功：旧镜像内容已读出，但不能假设盘上
                        //    副本仍完整；写失败时 baseline 不动，并尽量落 pending 让下一轮重试。
                        if (!writeMirror(namespace, key, mirror, gen0)) {
                            val reason = "保留本机进度时镜像写入失败，稍后重试"
                            runCatching {
                                meta.writePending(key, PendingEdit(mirror, reason, iso8601Now()))
                            }
                            return@withLock PullReadResult.Unconfirmed(reason)
                        }
                        // 2) 先落 pending（并回读确认）：这是 baseline 与 mtime 之间的安全网。
                        //    进程在 3) 之后、touch 之前被杀，或 touch 失败，下一轮
                        //    pushAllPending 仍会按这份记录补推，不会被收敛成旧镜像。
                        val stageReason = "本机有尚未推送的进度，等待下一轮推送"
                        val staged = runCatching {
                            meta.writePending(
                                key,
                                PendingEdit(mirror, stageReason, iso8601Now()),
                            ) && meta.readPending(key)?.record?.let { sameSyncContent(it, mirror) } == true
                        }.getOrDefault(false)
                        if (!staged) {
                            return@withLock PullReadResult.Unconfirmed(
                                "保留本机进度时暂存失败，稍后重试",
                            )
                        }
                        // 3) 镜像与 pending 都确认后才推进 baseline。
                        // P1-2：确认必须是「写入成功 + 回读内容一致」。旧实现只判
                        // `readBaseline != null`，而保留分支必然已有旧 baseline：写失败时
                        // 旧文件同样非空 → 被当成成功，随后 touch 用旧 baseline 的 mtime
                        // 比较也通过，下一轮就凭旧基线判成一次本不该有的冲突。
                        val baselineOk = runCatching {
                            meta.writeBaseline(key, remoteRecord) &&
                                meta.readBaseline(key)?.let { sameSyncContent(it, remoteRecord) } == true
                        }.getOrDefault(false)
                        if (!baselineOk) {
                            return@withLock PullReadResult.Unconfirmed(
                                "保留本机进度时基线写入失败，稍后重试",
                            )
                        }
                        // 4) baseline 在 mirror 之后写：touch 到不早于 baseline。失败时
                        //    pending 已在盘上，不静默推进；上报未确认让下一轮补推。
                        val touched = runCatching {
                            touchMirror(mirrorFile(namespace, key)) &&
                                mirrorModifiedAtOrAfterBaseline(namespace, key)
                        }.getOrDefault(false)
                        if (!touched) {
                            return@withLock PullReadResult.Unconfirmed(
                                "镜像时间戳未能晚于基线，进度已暂存，稍后重试",
                            )
                        }
                        // 回写书架用「保留的本机镜像」而不是远端值，列表不会闪回旧进度。
                        // AND-P1-07：本轮已经读到远端内容，记下它这一轮枚举的指纹，
                        // 下一轮才能靠 (modified, size) 判定「服务器没动」。
                        serverStamp?.let {
                            knownStamps[key] = it
                            writeStamp(namespace, key, it)
                        }
                        return@withLock PullReadResult.Got(mirror, needsPush = true)
                    }
                    val written = writeMirror(namespace, key, remoteRecord, gen0)
                    if (!written) {
                        val reason = "拉取到服务器记录但本机镜像写入失败，稍后重试"
                        runCatching {
                            meta.writePending(
                                key,
                                PendingEdit(
                                    record = remoteRecord,
                                    reason = reason,
                                    stagedAt = iso8601Now(),
                                ),
                            )
                        }
                        return@withLock PullReadResult.Unconfirmed(reason)
                    }
                    meta.writeBaseline(key, remoteRecord)
                    // AND-P1-07：镜像与基线都落好后才推进指纹。
                    serverStamp?.let {
                        knownStamps[key] = it
                        writeStamp(namespace, key, it)
                    }
                    PullReadResult.Got(remoteRecord, needsPush = false)
                }
            }
            when (result) {
                is PullReadResult.Failed -> {
                    failed += 1
                    failedBookIds += book.id
                    continue
                }
                is PullReadResult.Unconfirmed -> {
                    failed += 1
                    unconfirmedBookIds += book.id
                    publish(
                        book.id,
                        RecordSyncUi(BookSyncState.NOT_SYNCED, reason = result.reason),
                    )
                    continue
                }
                is PullReadResult.Skip -> continue
                is PullReadResult.BaselineDrift -> {
                    // 服务器文件没变，但 base 比书架新：只回写本机书架，不计「拉取」，
                    // 也不触发任何远端写，不改变 pending / baseline / 镜像。
                    onPulled(book.id, result.record)
                    continue
                }
                is PullReadResult.Got -> {
                    val record = result.record
                    if (result.needsPush) {
                        publish(
                            book.id,
                            RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未推送的本机进度"),
                        )
                    } else {
                        publish(book.id, RecordSyncUi(BookSyncState.UP_TO_DATE))
                    }
                    onPulled(book.id, record)
                    pulled += 1
                }
            }
        }
        // 关键：pull 结束前按磁盘证据对账本次扫描到的每本书。旧实现只给 Got 的书发布
        // 状态，Skip（指纹未变 / 无记录 / 有 pending）与 Failed 的书原样不动 —— 已同步
        // 的书若残留 NOT_SYNCED，图标会一直消失不掉。
        reconcilePullStates(namespace, books, failedBookIds, unconfirmedBookIds, meta)
        return PullSummary(pulled, failed)
    }

    private sealed interface PullReadResult {
        data object Skip : PullReadResult
        data object Failed : PullReadResult
        data class Unconfirmed(val reason: String) : PullReadResult
        /** 远端没有新内容，但本机基线进度与书架不一致：交给 onPulled 回写书架。 */
        data class BaselineDrift(val record: BookRecord) : PullReadResult
        data class Got(val record: BookRecord, val needsPush: Boolean) : PullReadResult
    }

    /**
     * pull 结束后的状态对账（防「同步完成后卡片仍显示未同步」）。
     *
     * 旧实现只给本轮真正读到远端记录（[PullReadResult.Got]）的书发布状态；指纹未变、
     * 服务器无记录、本机有 pending / 在途队列的书一律 [PullReadResult.Skip]，`_ui`
     * 原样不动。于是任何遗留的 NOT_SYNCED（冷启动 [seed] 与推送发布的竞态、上一轮
     * 本机写入未确认等）在这本书被跳过时会永久留在卡片上 —— 这是 iOS「state 默认
     * notSynced + pull 跳过指纹未变的书」问题的 Android 变体：同步已经完成，图标却
     * 消失不掉。
     *
     * 这里按磁盘证据（镜像 / 基线 / pending / 队列）给本次扫描到的每本书重新定状态：
     *  - 有本机改动未确认（pending 或在途队列）→ 未同步（已是 PENDING 则保留）；
     *  - 本轮远端读取失败 → 失败（不再沿用可能过期的未同步）；
     *  - 镜像与基线内容一致 / 本机没有镜像但基线在 → 已同步；
     *  - 镜像比基线多出内容 → 未同步（待补推）；
     *  - 两边都没有记录 → 移除条目（UI 不画图标）。
     * CONFLICT（用户正在选）与 IN_PROGRESS（同步器在跑）不覆盖；Unconfirmed 已在
     * 循环里发布带具体原因的未同步，也不覆盖。
     *
     * 状态本身是内存里的 [ui]（StateFlow，发布即触发 Compose 刷新）；跨进程的
     * 「已同步」不另存：重启后由 [seed] 按 mirror / baseline 重新推导，磁盘上的
     * baseline 与 pending 就是持久证据。
     */
    private suspend fun reconcilePullStates(
        namespace: String,
        books: List<Book>,
        failedBookIds: Set<String>,
        unconfirmedBookIds: Set<String>,
        meta: FileSyncMetaStore,
    ) {
        val entries = withContext(Dispatchers.IO) {
            val computed = mutableMapOf<String, RecordSyncUi?>()
            for (book in books) {
                if (namespaceOf() != namespace) break
                if (!isSyncable(book)) continue
                val key = keyFor(book) ?: continue
                val current = _ui.value[book.id]?.state
                if (current == BookSyncState.CONFLICT || book.id in unconfirmedBookIds) {
                    continue
                }
                // 正在跑的 worker：它自己会发布 IN_PROGRESS → 最终状态，对账此时下结论
                // 会把刚推完的书短暂打回「未同步」。
                if (synchronized(guard) { workers.containsKey(book.id) }) continue
                // 没有活着的 worker 却停在 IN_PROGRESS：worker 异常 / 取消退出后遗留的
                // 转圈状态。不能按旧实现那样把 IN_PROGRESS 一律当「同步器在跑」跳过，
                // 否则它会永远留在卡片上；继续按下面的磁盘证据重新定状态（一致 →
                // UP_TO_DATE / 无记录 → 移除 / 有待推改动 → NOT_SYNCED）。
                val pending = runCatching { meta.readPending(key) }.getOrNull()
                val queuedNow = synchronized(guard) { queued.containsKey(book.id) }
                if (pending != null || queuedNow) {
                    if (current == BookSyncState.PENDING) continue
                    computed[book.id] =
                        RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未推送的本机进度")
                    continue
                }
                if (book.id in failedBookIds) {
                    computed[book.id] =
                        RecordSyncUi(BookSyncState.FAILED, reason = "拉取服务器记录失败，稍后重试")
                    continue
                }
                val mirror = readMirror(namespace, key)
                    ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
                val baseline = runCatching { meta.readBaseline(key) }.getOrNull()
                // 本机元数据两份都读不到，而上一轮是硬失败（不是「未同步」的软状态）：
                // 保留失败，别把真正的错误清成「无记录」。
                if (current == BookSyncState.FAILED && mirror == null && baseline == null) continue
                computed[book.id] = when {
                    mirror == null && baseline == null -> null
                    mirror == null -> RecordSyncUi(BookSyncState.UP_TO_DATE)
                    !hasBody(mirror) && baseline == null -> null
                    mirrorNeedsPush(mirror, baseline, key) ->
                        RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未推送的本机进度")
                    else -> RecordSyncUi(BookSyncState.UP_TO_DATE)
                }
            }
            computed
        }
        if (entries.isEmpty()) return
        _ui.update { current ->
            val next = current.toMutableMap()
            for ((bookId, ui) in entries) {
                if (ui == null) next.remove(bookId) else next[bookId] = ui
            }
            next
        }
    }

    /** 冷启动播种状态：有暂存 → 待重试；本机镜像与基线不同 → 未同步。 */
    fun seed(books: List<Book>) {
        val settings = runtime.currentSettings()
        if (!settings.isConfigured) return
        val namespace = namespaceOf(settings) ?: return
        // 扫描起点序号：扫描期间同步流程新发布的状态（刚推完的 UP_TO_DATE / 进行中）
        // 比这份磁盘快照新，不能被 seed 覆盖回去。
        val startRev = synchronized(guard) { stateSeq.get() }
        scope.launch {
            val meta = metaFor(namespace)
            val seeded = mutableMapOf<String, RecordSyncUi>()
            for (book in books) {
                if (namespaceOf() != namespace) return@launch
                if (!isSyncable(book)) continue
                val key = keyFor(book) ?: continue
                if (runCatching { meta.readPending(key) }.getOrNull() != null) {
                    seeded[book.id] = RecordSyncUi(BookSyncState.PENDING, reason = "上次同步失败，记录已暂存在本机")
                    continue
                }
                val mirror = readMirror(namespace, key)
                    ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
                    ?: continue
                if (!hasBody(mirror)) continue
                if (mirrorDiffersFromBaseline(namespace, book, key, meta)) {
                    seeded[book.id] = RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未同步的进度")
                }
            }
            // 以磁盘上的命名空间为准重建状态：切换服务器/目录后旧书不再残留图标。
            // 只允许覆盖比扫描起点旧的条目：扫描期间刚同步完并发布的状态优先。
            val liveIds = books.mapTo(HashSet()) { it.id }
            val activeWorkers = synchronized(guard) { workers.keys.toSet() }
            _ui.update { current ->
                val keepNewer = current.filterKeys { id ->
                    id in liveIds && (
                        (stateRevs[id] ?: 0L) > startRev ||
                            (id in activeWorkers && current[id]?.state == BookSyncState.IN_PROGRESS)
                        )
                }
                seeded + keepNewer
            }
            stateRevs.keys.retainAll(liveIds)
        }
    }

    // ----------------------------------------------------------- execution

    /** 返回「本次使用的命名空间（未配置为 null）」与结果；调用方据此把镜像写回同一空间。 */
    private suspend fun perform(
        book: Book,
        localInput: BookRecord,
        choice: ConflictChoice?,
        fromQueue: Boolean = false,
    ): Pair<String?, SyncOutcome> {
        val bookKey = mirrorKey(book)
            ?: return null to SyncOutcome.NotSyncable("这本书不在服务器上，记录只保存在本机")
        val prepared = cleanRecord(
            localInput.copy(
                bookKey = bookKey,
                relativePath = book.remotePath.orEmpty(),
                title = book.title.ifEmpty { localInput.title },
            ),
        )
        val snapshot = runtime.currentSettings()
        val identity = identityFor(book, snapshot)
        // 命名空间跟随「书所属的服务器」，而不是写入瞬间的当前配置：切 profile 后
        // 旧服务器的书仍落旧命名空间，不会把进度串到新服务器/新 profile。
        val namespace = namespaceFor(book, snapshot)
        // 队列里的记录是用户刚写的真实改动；盘上的镜像则要按「镜像文件是否晚于
        // baseline 文件」判断，避免跨设备时钟偏差让旧镜像看起来更新（P0-1 残留）。
        // 必须在 saveMirror 之前算：perform 会先把 localInput 写回镜像并刷新 mtime。
        //
        // P0-1 第二修：pending 同样是「本机有尚未确认的改动」的强证据。P0-2 的保留
        // 镜像分支、退出 flush、断网暂存都会先落 pending；即使镜像 mtime 因进程被杀 /
        // touch 失败没晚于 baseline，也必须信 pending，否则本次同步会把这份真实进度
        // 当旧镜像收敛掉并清掉 pending（静默丢数据）。
        val localTrusted = if (namespace == null) {
            true
        } else if (choice != null || fromQueue) {
            true
        } else {
            withContext(Dispatchers.IO) {
                runCatching { metaFor(namespace).readPending(bookKey) }.getOrNull() != null
            } || mirrorModifiedAtOrAfterBaseline(namespace, bookKey)
        }
        // 先写本机镜像：即使随后断网、被杀进程，这一份也在。
        saveMirror(book, prepared, namespace, bookKey)

        if (namespace == null) {
            val reason = "服务器未配置，阅读记录暂存在本机"
            publish(book.id, RecordSyncUi(BookSyncState.NOT_SYNCABLE, reason = reason))
            return null to SyncOutcome.NotSyncable(reason)
        }
        val activeIdentity = snapshot.takeIf { it.isConfigured }?.let { serverIdentity(it) }
        if (identity != null && identity != activeIdentity) {
            val reason = if (profileForIdentity(identity) == null) {
                "这本书所属的服务器配置已删除，进度保存在本机副本"
            } else {
                "这本书属于其他服务器，进度已保存在它的本机副本；切回后同步"
            }
            publish(book.id, RecordSyncUi(BookSyncState.NOT_SYNCED, reason = reason))
            return namespace to SyncOutcome.NotSyncable(reason)
        }
        val remote = ServerScopedRemote(
            runtime.remoteFor(snapshot, runtime.passwordFor(snapshot)),
            isSameServer = { runtime.currentSettings().isConfigured && namespaceOf() == namespace },
            changedMessage = "服务器配置已切换，本次未写入",
        )
        val meta = metaFor(namespace)
        val syncer = BookRecordSyncer(
            remote,
            meta,
            logW = { message, error -> runtime.logW(message, error) },
        )

        var local = prepared
        // P1-2：与 pullRecords 同一口径 —— 进 bookLock 之后、**SMB 往返之前**取写入代次。
        // 同步窗口内若有更新的内容落盘（典型：SMB 走了 60s，用户又翻了一页，enqueueSave
        // 立刻写镜像），本次结果就不许再回写镜像：那份快照的 updatedAt 是「推送时刻」，
        // 比用户翻页时的记录更新，`mirrorSupersedes` 的时间戳守卫拦不住它 —— 会把刚读到
        // 的那一页抹回上一页，而队列已 remove、非 flush 路径没有 pending，进程被杀后
        // 无从恢复。代次变了就放弃回写，交给下一轮（pending / mirror-differs-baseline）。
        val gen0 = generationOf(namespace, bookKey)
        var outcome = attempt(syncer, bookKey, local, choice, localTrusted)
        if (outcome is SyncOutcome.Stale && outcome.record != null) {
            // P1-3：另一台设备在「读远端 → 写远端」这个窗口内也写了同一本书。
            // 不能整份换成远端：重试时 local == remote，planner 判 UpToDate →
            // commitSynced(远端) 清掉 pending，镜像与 baseline 都变成对方的进度，
            // 本机这一轮推进的进度被静默丢弃（用户只看到「同步成功，进度退了一页」）。
            // 集合取并集（对方的新书签/笔记不丢），标量保留本机这一份后重试。
            val merged = BookRecordSyncPlanner.withScalars(
                mergeRecords(outcome.record, local),
                local,
            )
            local = merged
            outcome = attempt(syncer, bookKey, local, choice, localTrusted = true)
        }
        // P1-2：镜像写回统一留在 perform（与上面「读镜像 → 定内容 → 写远端」同一把
        // bookLock + 同一条代次判决），handle 只负责发布状态 / 回写书架。
        if (outcome is SyncOutcome.Synchronized) {
            val wrote = writeMirror(namespace, bookKey, outcome.record, expectGen = gen0)
            // 代次变了 = 期间有更新的内容落盘，放弃回写是设计意图，不算写失败；
            // 只有「代次没变却写不进去」（磁盘满 / 权限）才置失败位提示用户。
            if (!wrote && generationOf(namespace, bookKey) == gen0) markFailure(book.id)
        }
        return namespace to outcome
    }

    /**
     * 镜像文件是否在 baseline 文件之后（含同刻）写过。
     *
     * 这是同一台设备上的本地 mtime 比较，不受跨设备时钟偏差影响：
     * - pull 的顺序是「先写 mirror、再写 baseline」→ 开书时 mirror 早于 baseline，
     *   内容本来就是刚拉的，planner 会收敛为 UpToDate，不会误推；
     * - 用户翻页写入 mirror → mirror 比 baseline 新，是真实本机改动；
     * - 旧版本留下的 mirror 即使 `updatedAt` 因时钟偏差看起来更新，也判为不可信。
     */
    private fun mirrorModifiedAtOrAfterBaseline(namespace: String, bookKey: String): Boolean {
        val mirror = mirrorFile(namespace, bookKey)
        val baseline = baselineFile(namespace, bookKey)
        // P1-1：镜像缺失不能当作「可信」。首同步（连 baseline 都没有）没有任何 mtime
        // 证据也没有历史，取真；但 baseline 已存在说明这台设备曾经同步成功过，此时
        // 镜像不在盘上只可能是被外部删掉 / 上次写失败 —— 调用方这时给出的往往是从
        // 书架进度造的 stubRecord（page/locator 为空、updatedAt=1970），信它会把远端
        // 的 page/locator 清空。返回 false 让 planner 按基线收敛。
        if (!mirror.isFile) return !baseline.isFile
        if (!baseline.isFile) return true
        return mirror.lastModified() >= baseline.lastModified()
    }

    /**
     * P1-2：回读确认 —— 盘上的记录与本次写入的期望内容一致。
     * 只判「非空」会把早已存在的旧文件当成本次写入成功（baseline/pending 都可能有旧副本），
     * 于是写失败也能通过确认。比对 updatedAt + 标量 + 集合，忽略 deviceName 等元数据。
     */
    private fun sameSyncContent(actual: BookRecord, expected: BookRecord): Boolean =
        actual.updatedAt == expected.updatedAt &&
            !BookRecordSyncPlanner.scalarDiffers(actual, expected) &&
            BookRecordSyncPlanner.collectionsEqual(actual, expected)

    private suspend fun attempt(
        syncer: BookRecordSyncer,
        bookKey: String,
        local: BookRecord,
        choice: ConflictChoice?,
        localTrusted: Boolean,
    ): SyncOutcome = try {
        if (choice != null) syncer.resolveConflict(bookKey, local, choice)
        else syncer.sync(bookKey, local, localTrusted)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncOutcome.Failed(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun handle(
        book: Book,
        namespace: String?,
        outcome: SyncOutcome,
        automatic: Boolean = false,
    ) {
        when (outcome) {
            is SyncOutcome.Synchronized -> {
                // P1-2：镜像写回已由 [perform] 在 bookLock + 写入代次内完成。这里不再写：
                // 锁外重写会把「SMB 往返期间用户又翻到的那一页」覆盖成过期快照。
                //
                // 回写书架回调不允许把状态机带崩：旧实现直接调用，回调抛错会让 drain
                // worker 死在 IN_PROGRESS（且 workers 表残留已结束 Job → 再也不重试）。
                // 失败时如实落 FAILED 终态并打失败标记，不谎报 UP_TO_DATE。
                val applied = runCatching { onApplied(book.id, outcome.record) }
                if (applied.isFailure) {
                    val error = applied.exceptionOrNull()
                    val reason = error?.message ?: error?.javaClass?.simpleName ?: "未知错误"
                    runtime.logW("同步成功但回写书架失败：$reason", error)
                    runCatching { markFailure(book.id) }
                    publish(
                        book.id,
                        RecordSyncUi(
                            BookSyncState.FAILED,
                            reason = "同步成功但回写书架失败：$reason",
                        ),
                    )
                } else {
                    clearFailure(book.id)
                    publish(book.id, RecordSyncUi(BookSyncState.UP_TO_DATE))
                }
            }
            is SyncOutcome.Conflict -> {
                // 自动路径（阅读器保存 / 重试 / 前台同步）不能弹面板：把本机这一份
                // 落成 pending，卡片图标显示冲突；用户下次手动点「同步阅读记录」
                // 才会看到两份并选择保留哪一份。与 iOS handle(trigger:) 同口径。
                if (automatic) {
                    val key = mirrorKey(book)
                    val targetNamespace = namespace ?: namespaceFor(book)
                    if (key != null && targetNamespace != null) {
                        val stagedAt = iso8601Now()
                        runCatching {
                            metaFor(targetNamespace).writePending(
                                key,
                                PendingEdit(
                                    // 保留内容自身的 updatedAt（与 stagePending 同口径）：
                                    // 用 stagedAt 会让「暂存时刻」冒充「读到这一页的时刻」，
                                    // 之后每次同步都把这份（往往更旧的）进度当成最新改动推回
                                    // 服务器 —— 用户看到的是「同步成功了，进度却退回旧页」。
                                    record = outcome.local,
                                    reason = "两端进度冲突，等待选择",
                                    stagedAt = stagedAt,
                                ),
                            )
                        }.onFailure {
                            runtime.logW("冲突记录暂存失败：${it.message}", it)
                        }
                        markFailure(book.id)
                    }
                }
                publish(
                    book.id,
                    RecordSyncUi(
                        BookSyncState.CONFLICT,
                        conflict = SyncConflict(outcome.local, outcome.remote),
                        reason = if (automatic) {
                            "两端进度冲突，已保留本机版本；点卡片「同步阅读记录」可选择"
                        } else {
                            "两端都更新了阅读进度，请选择保留哪一份"
                        },
                    ),
                )
            }
            is SyncOutcome.Pending -> {
                if (outcome.suppressed && outcome.reason == TOMBSTONE_SUPPRESSED_REASON) {
                    // 墓碑抑制：服务器上这份记录已被删除，本机内容保留但不会再推送。
                    // 这不是网络失败——不打失败标记（否则阅读器会提示「同步失败/稍后重试」），
                    // 只如实显示「本机有内容未同步」，且后续每轮后台同步仍是 0 次远端写。
                    publish(
                        book.id,
                        RecordSyncUi(BookSyncState.NOT_SYNCED, reason = outcome.reason),
                    )
                } else {
                    markFailure(book.id)
                    publish(
                        book.id,
                        RecordSyncUi(
                            BookSyncState.PENDING,
                            reason = "未能写入服务器，记录已暂存在本机：${outcome.reason}",
                        ),
                    )
                }
            }
            is SyncOutcome.Stale -> publish(
                book.id,
                RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "另一台设备刚更新，稍后再同步"),
            )
            is SyncOutcome.Failed -> publish(
                book.id,
                RecordSyncUi(BookSyncState.FAILED, reason = outcome.reason),
            )
            is SyncOutcome.NotSyncable -> publish(
                book.id,
                RecordSyncUi(BookSyncState.NOT_SYNCABLE, reason = outcome.reason),
            )
        }
    }

    // -------------------------------------------------------------- helpers

    private fun mirrorFile(namespace: String, bookKey: String): File =
        File(File(runtime.filesDir, "$META_ROOT/$namespace/mirror"), FileSyncMetaStore.fileName(bookKey) + ".json")

    private fun baselineFile(namespace: String, bookKey: String): File =
        File(File(runtime.filesDir, "$META_ROOT/$namespace/base"), FileSyncMetaStore.fileName(bookKey) + ".json")

    // ------------------------------------------------ 服务器文件指纹（AND-P1-07）

    /**
     * 服务器端记录文件指纹，对齐 iOS `RemoteFileStamp(modifiedAt, byteCount)`。
     *
     * 判断「服务器上的记录变没变」只能比**同一台服务器前后两次目录枚举**得到的
     * `(modified, size)`。旧实现拿 NAS 的 mtime 去比记录内容里的 `updatedAt`
     * （那是写记录的设备时钟写出的 ISO 串）：两台设备时钟差几秒、或本机时钟慢，
     * 就会把「服务器确实变了」误判成「没变」而整轮跳过拉取。
     */
    private fun stampFile(namespace: String): File =
        File(File(runtime.filesDir, "$META_ROOT/$namespace"), "stamps.json")

    /** 上一次枚举到的服务器指纹（按 bookKey）。读失败按「没有基线」处理，最多重拉一次。 */
    private fun readStamps(namespace: String): Map<String, RecordStamp> =
        runCatching {
            val file = stampFile(namespace)
            if (!file.isFile) return@runCatching emptyMap()
            val text = file.readText()
            if (text.isBlank()) emptyMap()
            else mirrorJson.decodeFromString<RecordStampFile>(text).stamps
        }.getOrElse { emptyMap() }

    private fun writeStamp(namespace: String, bookKey: String, stamp: RecordStamp?) {
        runCatching {
            val stamps = readStamps(namespace).toMutableMap()
            if (stamp == null) stamps.remove(bookKey) else stamps[bookKey] = stamp
            val file = stampFile(namespace)
            file.parentFile?.mkdirs()
            AtomicJsonFile.write(file, mirrorJson.encodeToString(RecordStampFile(stamps = stamps)))
        }
    }

    // ------------------------------------------------- 记录文件锁与写入代次（P0-1）

    /**
     * 每份记录（namespace + bookKey）一把 **JVM 监视器锁**，刻意不用 `kotlinx Mutex`：
     * 退出 flush 在 `onDispose` / `ON_STOP` 里执行，是普通（非 suspend）调用点，
     * 而 `Mutex` 只能从 suspend 上下文获取 —— 这正是旧实现在主线程 `runBlocking` 的根因。
     *
     * 纪律：临界区内**只允许普通代码**（JSON 编解码 + 文件写，KB 级）。任何 suspend 调用
     * 都会让这把锁被协程长时间持有，把「主线程 2ms」变成「主线程 N 秒」。
     */
    private val recordLocks = ConcurrentHashMap<String, Any>()

    /**
     * 写入代次：每次成功写入 +1。写入方在**慢操作（SMB 读）之前取号**，写回前比对；
     * 号变了说明期间有更新的内容落盘（典型：用户退出 → flush 写了更新的那一页），
     * 此时宁可放弃本轮写入（那份内容 + 它的 pending 会在下一轮被推送），
     * 也不能用过期快照覆盖它。
     */
    private val recordGens = ConcurrentHashMap<String, Long>()

    private fun recordKey(namespace: String, key: String): String = "$namespace\u0000$key"

    internal fun generationOf(namespace: String, key: String): Long =
        recordGens[recordKey(namespace, key)] ?: 0L

    /** 在记录锁内执行 [block]，写成功后推进代次；[expectGen] 非 null 时先比对代次。 */
    private fun <T> withRecordLock(
        namespace: String,
        key: String,
        expectGen: Long? = null,
        block: () -> T,
    ): T? {
        val k = recordKey(namespace, key)
        val lock = recordLocks.computeIfAbsent(k) { Any() }
        return synchronized(lock) {
            if (expectGen != null && generationOf(namespace, key) != expectGen) {
                null
            } else {
                val result = block()
                if ((result as Any?) == true) recordGens.merge(k, 1L, Long::plus)
                result
            }
        }
    }

    /** 锁内版本：调用方必须已持有 [withRecordLock]。 */
    private fun readMirrorInLock(namespace: String, bookKey: String): BookRecord? {
        val file = mirrorFile(namespace, bookKey)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) null else mirrorJson.decodeFromString<BookRecord>(text)
        }.getOrNull()
    }

    /** 锁内版本：不自行推进代次，由外层 [withRecordLock] 统一推进。 */
    private fun writeMirrorInLock(namespace: String, bookKey: String, record: BookRecord): Boolean =
        runCatching {
            AtomicJsonFile.write(
                mirrorFile(namespace, bookKey),
                mirrorJson.encodeToString(record.copy(bookKey = bookKey)),
            )
        }.onFailure { e -> runtime.logE("本机镜像写入失败：${e.message}", e) }.isSuccess

    /**
     * 盘上 [current] 是否「不旧于」[incoming]。
     *
     * 这里刻意用 `updatedAt` 而不是镜像 mtime：同一台设备连续写入，本机时钟单调，是可靠判据；
     * 跨设备时钟偏差不在这个函数里（那是 planner / pull 的判断）。解析失败不阻止新内容落盘。
     */
    internal fun mirrorSupersedes(current: BookRecord?, incoming: BookRecord): Boolean {
        if (current == null) return false
        val c = iso8601Parse(current.updatedAt)
        val i = iso8601Parse(incoming.updatedAt)
        return c != null && i != null && c.isAfter(i)
    }

    private fun readMirror(namespace: String, bookKey: String): BookRecord? =
        withRecordLock(namespace, bookKey) { readMirrorInLock(namespace, bookKey) }

    /** 非 suspend：可在主线程（退出 flush）调用。锁内只读一次盘 + 一次原子替换。 */
    private fun writeMirrorNow(
        namespace: String,
        bookKey: String,
        record: BookRecord,
        expectGen: Long? = null,
    ): Boolean = withRecordLock(namespace, bookKey, expectGen) {
        writeMirrorInLock(namespace, bookKey, record)
    } ?: false

    /** 供 suspend 调用方（pull / perform / handle）使用：切到 IO，其余同上。 */
    private suspend fun writeMirror(
        namespace: String,
        bookKey: String,
        record: BookRecord,
        expectGen: Long? = null,
    ): Boolean = withContext(Dispatchers.IO) { writeMirrorNow(namespace, bookKey, record, expectGen) }

    /** 删除本机镜像（与 [writeMirrorNow] 共用同一条记录锁，避免与在途写入交叉）。 */
    private suspend fun deleteMirror(namespace: String, bookKey: String): Boolean =
        withContext(Dispatchers.IO) {
            withRecordLock(namespace, bookKey) {
                val file = mirrorFile(namespace, bookKey)
                runCatching { !file.exists() || file.delete() }.getOrDefault(false)
            } ?: false
        }

    /**
     * 落盘一份「本机输入的记录」。P0-1：盘上已有**更新的**记录时不覆盖
     * （典型：perform 拿到锁后 SMB 走了 60s，期间用户退出写了更新的一页；
     * 这次推送的旧内容若回写镜像，就把那一页抹掉了 —— 与 P1-2 同一个坑）。
     * @return true = 「盘上现在有一份不旧于本次的内容」（写入成功，或已被更新内容占位）。
     */
    private fun saveMirrorNow(
        book: Book,
        record: BookRecord,
        namespace: String?,
        key: String? = mirrorKey(book),
    ): Boolean {
        if (key == null || namespace == null) {
            // 服务器未配置 / 没有 remotePath：沿用 RecordRouter 的本机回退布局，离线仍能读到。
            val ok = runCatching { runtime.saveLocal(record.copy(bookKey = book.id)) }.getOrDefault(false)
            if (!ok) markFailure(book.id)
            return ok
        }
        val written = withRecordLock(namespace, key) {
            // 读-判-写必须在同一把锁内，否则守卫本身有竞态：
            val current = readMirrorInLock(namespace, key)
            if (current != null && mirrorSupersedes(current, record)) true
            else writeMirrorInLock(namespace, key, record)
        } ?: false
        // 本机镜像写失败不能静默：置提示位，下次开书时告知用户进度可能未保存。
        if (!written) markFailure(book.id)
        return written
    }

    private suspend fun saveMirror(
        book: Book,
        record: BookRecord,
        namespace: String?,
        key: String? = mirrorKey(book),
    ): Boolean = withContext(Dispatchers.IO) { saveMirrorNow(book, record, namespace, key) }

    private fun hasBody(record: BookRecord?): Boolean {
        if (record == null) return false
        // 取消事实独立于进度标量：取消后进度可能为 0，也必须能推出 / 拉取。
        return record.isCancelFact ||
            record.progress > 0.0 ||
            record.page != null ||
            record.locator != null ||
            record.bookmarks.isNotEmpty() ||
            record.notes.isNotEmpty() ||
            record.highlights.isNotEmpty() ||
            record.pdfMarks.isNotEmpty()
    }

    /**
     * 本机镜像与基线是否有内容差异（与 [seed] 的「尚未同步」判定同一口径）。
     * 用于 [pushAllPending] 扫描「退出时只落了镜像、远端未确认」的进度：这类改动
     * 没有 pending 文件，旧逻辑会让 3 分钟轮询 / 手动同步都漏掉它（P1-1）。
     */
    private fun mirrorDiffersFromBaseline(
        namespace: String,
        book: Book,
        key: String,
        meta: FileSyncMetaStore,
    ): Boolean {
        val mirror = readMirror(namespace, key)
            ?: runCatching { runtime.loadLocal(book.id) }.getOrNull()
        val base = runCatching { meta.readBaseline(key) }.getOrNull()
        return mirrorNeedsPush(mirror, base, key)
    }

    private fun bookLock(bookId: String): Mutex =
        synchronized(guard) { bookLocks.getOrPut(bookId) { Mutex() } }

    private fun markDirty(bookId: String) {
        _ui.update { current ->
            if (current[bookId]?.state == BookSyncState.IN_PROGRESS) current
            else current + (bookId to RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未同步的进度"))
        }
    }

    private fun publish(bookId: String, ui: RecordSyncUi) {
        // 序号先于 `_ui` 写入分配：seed 在 update lambda 里读到更大的序号时，条目必然
        // 已在 `current` 里，不会被这份旧快照覆盖。
        stateRevs[bookId] = stateSeq.incrementAndGet()
        _ui.update { it + (bookId to ui) }
    }

    private fun markFailure(bookId: String) {
        prefs.edit().putBoolean("$FAIL_FLAG_PREFIX$bookId", true).apply()
    }

    private fun clearFailure(bookId: String) {
        runCatching { prefs.edit().remove("$FAIL_FLAG_PREFIX$bookId").apply() }
    }
}

/**
 * 本机镜像是否需要作为「远端未确认的遗漏改动」补推（P1-1 的扫描口径）：
 * 镜像是唯一副本时没有 pending，[RecordSyncCoordinator.pushAllPending] 必须靠
 * mirror != baseline 才能发现它。空记录（没有任何阅读内容）不算改动；缺基线视为
 * 需要推（首次同步）。忽略 updatedAt / deviceName，只比「内容」。
 */
internal fun mirrorNeedsPush(mirror: BookRecord?, base: BookRecord?, key: String = ""): Boolean {
    if (mirror == null) return false
    val hasBody = mirror.isCancelFact || mirror.progress > 0.0 || mirror.page != null || mirror.locator != null ||
        mirror.bookmarks.isNotEmpty() || mirror.notes.isNotEmpty() || mirror.highlights.isNotEmpty() ||
        mirror.pdfMarks.isNotEmpty()
    if (!hasBody) return false
    if (base == null) return true
    fun rebind(record: BookRecord): BookRecord =
        if (key.isEmpty()) record else cleanRecord(record.copy(bookKey = key))
    return BookRecordSyncPlanner.bodyDiffers(rebind(mirror), rebind(base))
}

/**
 * 基线记录与书架显示的进度是否明显不一致（[RecordSyncCoordinator.pullRecords] 在
 * 「服务器文件指纹未变」时也要回写书架的判据）。
 *
 * 只认 `record.progress > 0` 的记录：progress 为空/0 的记录（墓碑空文件、只有页码的
 * 污染记录）不能被当成「服务器进度 0%」把书架上的真实进度清零。
 * 0.05% 以下的差异不处理——书架百分比四舍五入后看不出区别，也避免每轮同步抖动。
 */
internal fun recordProgressDriftsFromBook(record: BookRecord?, bookProgress: Double): Boolean {
    if (record == null || !(record.progress > 0.0)) return false
    val recordProgress = if (record.progress.isFinite()) record.progress.coerceIn(0.0, 1.0) else 0.0
    val shelfProgress = if (bookProgress.isFinite()) bookProgress.coerceIn(0.0, 1.0) else 0.0
    return kotlin.math.abs(recordProgress - shelfProgress) > 0.0005
}

/**
 * 打开书时采用的进度来源（`OpenRecord` 的语义标签）。
 *
 * `SERVER` 是本次修复的默认：服务器上存在该书记录时，progress/page/locator 一律取服务器，
 * 本机只贡献书签/笔记/标注（并集，只加不减）。
 */
internal enum class OpenRecordSource {
    SERVER,
    LOCAL,
    NONE,
}

/** 打开书时选中的记录 + 进度来源。 */
internal data class OpenRecord(val record: BookRecord?, val source: OpenRecordSource)

/**
 * 打开书时的记录决策（纯函数，可 JVM 单测）。
 *
 * 规则：
 *  - 服务器有记录（且这次读取成功）→ **标量取服务器**，本机集合并集进来（以服务器为底）。
 *    刻意不比较 `updatedAt`：跨设备时钟偏差会让本机旧进度看起来更新，而开书是
 *    「回到最后一次阅读位置」，应以共享服务器为准。用户仍可通过卡片「同步阅读记录」
 *    的冲突弹窗主动选择保留本机（见 `RecordSyncCoordinator.syncNow` + `ConflictChoice`）。
 *  - 例外（P1-2）：本机刚写下的「取消已读完」是取消事实，服务器还停在 100% 时本机
 *    标量优先，见 [openingRecordForPending] / [preferCanceledPending]（对齐 iOS
 *    `SidecarStore.preferCanceledPending`）。否则开书会在本次读取结果里抹掉取消。
 *  - 服务器没有记录 → 本机是唯一副本，用本机。
 *  - 两边都没有 → null。
 *
 * `mergeRecords(local, remote)` 以 `remote` 为底：progress/page/locator/updatedAt/deviceName
 * 都来自服务器（取消事实成立时改由 [BookRecordSyncPlanner.withScalars] 取本机），
 * `bookmarks/notes/highlights`（含删除墓碑）按 id 并集。
 */
internal fun chooseRecordOnOpen(remote: BookRecord?, local: BookRecord?): OpenRecord = when {
    remote == null && local == null -> OpenRecord(null, OpenRecordSource.NONE)
    remote == null -> OpenRecord(local, OpenRecordSource.LOCAL)
    local == null -> OpenRecord(remote, OpenRecordSource.SERVER)
    else -> OpenRecord(openingRecordForPending(remote, local), OpenRecordSource.SERVER)
}

/**
 * 本机可用于「集合合并」的记录：镜像与 pending 都在时取并集（任何一边新加的书签/笔记/
 * 标注都不能丢），标量以 pending 那份为准（它代表最后一次没能写进服务器的本机改动）。
 */
internal fun localRecordsForOpen(pending: BookRecord?, mirror: BookRecord?): BookRecord? = when {
    pending == null -> mirror
    mirror == null -> pending
    else -> mergeRecords(mirror, pending)
}

/**
 * 服务器身份的纯函数版本：与 iOS `ReaderSyncCoordinator.identity(for:)` 逐字一致，
 * `smb://<host 小写>:<port>/<share><归一化目录>`；未配置返回空串。
 */
internal fun serverIdentityFor(settings: ServerSettings): String {
    if (!settings.isConfigured) return ""
    val host = settings.host.trim().lowercase(java.util.Locale.ROOT)
    val share = settings.share.trim()
    val port = if (settings.port == 0) 445 else settings.port
    // 必须用 SMB 路径归一化（反斜杠、`.`/`..`、重复斜杠），而不是
    // `normalizedFolderPath()`（只裁首尾斜杠）——两者在脏目录名上会算出不同身份。
    val folder = SmbClient.normalizePath(settings.folderPath)
    return "smb://$host:$port/$share$folder"
}

/**
 * 1.0.1 之前的 Android 服务器身份格式：`serverURLText|normalizedFolderPath`
 * （`smb://NAS.local/Books|/library`）。只用于升级时反查老书的归属 profile，
 * 新代码一律使用 [serverIdentityFor]。
 */
internal fun legacyServerIdentity(settings: ServerSettings): String =
    "${settings.serverURLText}|${settings.normalizedFolderPath()}"

/**
 * 旧版 Android 服务器书 id 只按路径派生：`stableRemoteID(path)`（迁移前 path 可能
 * 没有前导 `/`）。新公式是 `stableRemoteID(identity + "\u0000" + path)`，与 iOS 一致。
 * 用于升级迁移时判断「这个 id 需要重算」，避免把三种公式的 id 混在同一书架里。
 */
internal fun isLegacyPathDerivedServerID(id: String, path: String): Boolean =
    id == Book.stableRemoteID(path) || id == Book.stableRemoteID(path.removePrefix("/"))

/**
 * 同步元数据命名空间：`服务器地址|目录` 的 SHA-256 前 16 hex。两台服务器（或两个
 * 目录）上同路径同名书因此各有独立镜像/base/pending，不会互相串记录。纯函数，可单测。
 *
 * 注意：这个「旧格式」只用于本机 home 镜像文件名，保持既有文件名不变；
 * 新的服务器身份见 [serverIdentityFor]。
 */
internal fun syncNamespaceKey(serverURLText: String, folderPath: String): String =
    namespaceKeyForIdentity("$serverURLText|$folderPath")

/** 直接用 [RecordSyncCoordinator.serverIdentity]（`服务器地址|目录`）算命名空间。 */
internal fun namespaceKeyForIdentity(identity: String): String =
    Hashing.sha256Hex(identity).take(16)

/**
 * 服务器身份闸门：任何远端读写前都核对设置是否仍是发起同步时的那台服务器 + 目录。
 * 不匹配直接抛错，`BookRecordSyncer` 会把本次记录当作网络失败暂存本机——不会写到
 * 用户切过去的另一台服务器。
 */
internal class ServerScopedRemote(
    private val store: SidecarRemote,
    private val isSameServer: () -> Boolean,
    private val changedMessage: String,
) : SidecarRemote {
    override suspend fun loadRecord(bookKey: String): BookRecord? {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        return store.loadRecord(bookKey)
    }

    override suspend fun saveRecord(input: BookRecord) {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        store.saveRecord(input)
    }

    /** 显式推送同样要过「配置没被切走」这道闸门，并保持「只并集合」的语义。 */
    override suspend fun saveRecordPreferScalars(input: BookRecord) {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        store.saveRecordPreferScalars(input)
    }

    /** 墓碑判定也要过同一道闸门：切了服务器就不该读旧服务器目录的存在性。 */
    override suspend fun isTombstone(bookKey: String): Boolean {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        return store.isTombstone(bookKey)
    }

    /** 墓碑 mtime（一次性压制判据）同样只能读发起同步时那台服务器。 */
    override suspend fun tombstoneModifiedAt(bookKey: String): Long? {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        return store.tombstoneModifiedAt(bookKey)
    }

    /** 删除墓碑写入同样要过闸门：配置切走后不能把旧服务器删掉。 */
    override suspend fun deleteRecord(bookKey: String): Boolean {
        if (!isSameServer()) throw IllegalStateException(changedMessage)
        return store.deleteRecord(bookKey)
    }
}

// ---------------------------------- AND-P1-07：服务器端记录文件指纹（跨端口径）

/**
 * 服务器端记录文件指纹，对齐 iOS `RemoteFileStamp(modifiedAt, byteCount)`。
 *
 * 判断「服务器上的记录变没变」只能比**同一台服务器前后两次目录枚举**得到的
 * `(modified, size)`：NAS 的 mtime 属于服务器自己的时钟，与设备时钟无关。
 */
@kotlinx.serialization.Serializable
internal data class RecordStamp(val modified: Long, val size: Long)

@kotlinx.serialization.Serializable
internal data class RecordStampFile(val version: Int = 1, val stamps: Map<String, RecordStamp> = emptyMap())

/**
 * 这份记录需不需要从服务器拉取。
 *
 * 只比两次目录枚举的指纹：没有上一轮指纹、`modified` 变了、`size` 变了都要拉。
 * [baselineUpdatedAtMillis] 是**故意保留但不参与判定**的参数——旧实现拿它和服务器
 * mtime 比（`modified <= baseline + 2s` 就跳过），设备时钟比 NAS 快几秒就会把
 * 服务器上真实发生的变化整轮跳过。留这个参数是为了让回归用例能锁住「它不参与判定」。
 */
@Suppress("UNUSED_PARAMETER")
internal fun recordNeedsPull(
    serverStamp: RecordStamp,
    knownStamp: RecordStamp?,
    baselineUpdatedAtMillis: Long? = null,
): Boolean {
    if (knownStamp == null) return true
    return serverStamp.modified != knownStamp.modified || serverStamp.size != knownStamp.size
}
