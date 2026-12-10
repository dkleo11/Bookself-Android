package com.leo.bookself.data

import android.content.Context
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.model.cleanRecord
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.services.BookRecordSyncPlanner
import com.leo.bookself.services.BookRecordSyncer
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.FileSyncMetaStore
import com.leo.bookself.services.Hashing
import com.leo.bookself.services.LocalRecordStore
import com.leo.bookself.services.ReadingPlanRecord
import com.leo.bookself.services.ReadingTimeSync
import com.leo.bookself.services.SidecarRemote
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SmbClient
import com.leo.bookself.services.SyncConflict
import com.leo.bookself.services.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** 书库卡片要渲染的一条同步状态。`reason` 只用于失败/冲突的说明文案。 */
data class RecordSyncUi(
    val state: BookSyncState,
    val conflict: SyncConflict? = null,
    val reason: String? = null,
)

/**
 * 阅读记录同步的接线层（Android 专有，iOS 对应 `BookRecordSyncer` 的调用方）。
 *
 * 职责：
 *  1. **长期写入队列**：阅读器每页进度先落本机镜像（崩溃/杀进程不丢），再按书串行
 *     合并成一次 SMB 同步；翻页连发只会在最后一次触发远端写（防抖 + 合并）。
 *  2. **断网暂存可重试**：网络失败由 `BookRecordSyncer` 落 `PendingEdit`，恢复后
 *     打开书 / 刷新书库 / 手动同步都会重放。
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
class RecordSyncCoordinator(
    context: Context,
    private val settingsStore: ServerSettingsStore,
    private val smb: SmbClient,
    private val scope: CoroutineScope,
    /** 同步成功/拉到较新记录后，把标量回写到书架（进度、页码），让列表与侧车一致。 */
    private val onApplied: (bookId: String, record: BookRecord) -> Unit = { _, _ -> },
) {
    private val appContext = context.applicationContext
    /** 仅用于「服务器未配置」的历史本机回退；正常的服务器书镜像走命名空间目录。 */
    private val local = LocalRecordStore(appContext)
    private val prefs = appContext.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val mirrorJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private val _ui = MutableStateFlow<Map<String, RecordSyncUi>>(emptyMap())
    val ui: StateFlow<Map<String, RecordSyncUi>> = _ui.asStateFlow()

    // 队列与锁共用一把轻量锁；真正的 SMB 串行由每本书的 Mutex 负责。
    private val guard = Any()
    private val bookLocks = mutableMapOf<String, Mutex>()
    /** 同一镜像文件（namespace + bookKey）的写入串行锁；不同书仍可并行。 */
    private val mirrorLocks = mutableMapOf<String, Mutex>()
    private val queued = mutableMapOf<String, BookRecord>()
    private val workers = mutableMapOf<String, Job>()
    private val flushNow = mutableSetOf<String>()
    /** 阅读计划同步串行锁：同一时刻只允许一次「读远端 → 合并 → 写回 → 更新本机」。 */
    private val planLock = Mutex()
    private var lastPlanSyncAt = 0L

    companion object {
        /** 翻页防抖：连续翻页只在停下 1.2 秒后同步一次；退出/后台立即 flush。 */
        private const val DEBOUNCE_MS = 1200L
        private const val META_ROOT = "Records/SyncMeta"
        private const val FAIL_FLAG_PREFIX = "bookself.reader.syncFailed."
        /** 阅读计划同步最小间隔：回到书库 / 网络恢复很频繁，不能每次都敲服务器。 */
        private const val PLAN_SYNC_INTERVAL_MS = 60_000L
        private const val PLAN_META_DIR = "plan"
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
        val snapshot = settingsStore.settings
        if (!snapshot.isConfigured) return
        val namespace = namespaceOf(snapshot) ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastPlanSyncAt < PLAN_SYNC_INTERVAL_MS) return
        synchronized(guard) { lastPlanSyncAt = now }
        val password = settingsStore.password
        scope.launch { runPlanSync(snapshot, namespace, password) }
    }

    private suspend fun runPlanSync(
        snapshot: ServerSettings,
        namespace: String,
        password: String,
    ) {
        planLock.withLock {
            // 排队 / 执行期间换了服务器或目录：本次结果作废，不写新服务器。
            if (namespaceOf() != namespace) return
            val deviceID = planDeviceID()
            val planDir = File(appContext.filesDir, "$META_ROOT/$namespace/$PLAN_META_DIR")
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

            val merged = try {
                ReadingTimeSync.runPlan(smb, snapshot, password, staged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Bookself", "阅读计划同步失败（已暂存本机）：${e.message}", e)
                return
            }
            if (namespaceOf() != namespace) return
            applyPlan(merged, snapshot, deviceID)
            writePlanFile(planDir, "base.json", merged)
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
                android.util.Log.w("Bookself", "旧阅读时长快照写入失败（不影响计划同步）：${e.message}", e)
            }
        }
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
            android.util.Log.e("Bookself", "阅读计划同步元数据写入失败：${it.message}", it)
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
    fun serverIdentity(settings: ServerSettings = settingsStore.settings): String =
        serverIdentityFor(settings)

    /** 当前配置的命名空间目录名；服务器未配置时为 null（只走本机回退）。 */
    private fun namespaceOf(settings: ServerSettings = settingsStore.settings): String? =
        if (!settings.isConfigured) null
        else namespaceKeyForIdentity(serverIdentity(settings))

    /**
     * 书所属的服务器身份。老数据没有 [Book.remoteShelfIdentity] 时按当前配置算，
     * 这样升级前的书仍走原来的命名空间。
     */
    private fun identityFor(
        book: Book,
        settings: ServerSettings = settingsStore.settings,
    ): String? = book.remoteShelfIdentity
        ?: settings.takeIf { it.isConfigured }?.let { serverIdentity(it) }

    /** 书属于哪套 profile（按 host/share/folder 身份匹配，不按当前选择）。 */
    private fun profileForIdentity(identity: String?): ServerSettings? {
        if (identity.isNullOrBlank()) return null
        return settingsStore.profiles.firstOrNull { serverIdentity(it) == identity }
    }

    /** 服务器书的侧车 key：只看 remotePath，不受「当前哪台服务器」影响。 */
    private fun mirrorKey(book: Book): String? =
        book.remotePath?.takeIf { book.originResolved == BookOrigin.server && it.isNotBlank() }
            ?.let { SidecarStore.bookKeyForRelativePath(it) }

    /**
     * 这本书的记录该落在哪个命名空间：优先按书自己的服务器身份（= 所属 profile），
     * 老书/无身份才用当前配置。这样切 profile 后读旧服务器的书，进度也不会写进新服务器。
     */
    private fun namespaceFor(book: Book, settings: ServerSettings = settingsStore.settings): String? =
        identityFor(book, settings)?.let { namespaceKeyForIdentity(it) }
            ?: if (settings.isConfigured) namespaceKeyForIdentity(serverIdentity(settings)) else null

    private fun metaFor(namespace: String): FileSyncMetaStore =
        FileSyncMetaStore(File(appContext.filesDir, "$META_ROOT/$namespace"))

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
        val namespace = namespaceFor(book) ?: return runCatching { local.loadRecord(book.id) }.getOrNull()
        readMirror(namespace, key)?.let { return it }
        // 兼容升级前写在 Records/<book.id>.json 的回退记录（可能已经是唯一副本）。
        return runCatching { local.loadRecord(book.id) }.getOrNull()
    }

    // --------------------------------------------------------------- queue

    /**
     * 阅读器日常保存入口（服务器书）。立即返回：本机镜像与远端同步都在仓库的
     * 长生命周期 scope 上执行，组合销毁不会取消（P0 进度丢失问题）。
     */
    fun enqueueSave(book: Book, record: BookRecord, flush: Boolean = false) {
        val key = mirrorKey(book)
        val settings = settingsStore.settings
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
        // `flush = true` 是退出 / 退后台的最后一次保存：必须确认镜像真的落盘后才返回
        // （小文件一次 IO，切到 IO 线程执行），不能 fire-and-forget 后就被系统杀进程。
        if (flush) {
            runBlocking {
                withContext(Dispatchers.IO + NonCancellable) {
                    saveMirror(book, prepared, namespace, key)
                }
            }
        } else {
            scope.launch { saveMirror(book, prepared, namespace, key) }
        }
        if (key == null) return
        // 书属于另一套 profile：远端不可用（密码/配置都在那台名下），但本机镜像已经落在
        // 它自己的命名空间；切回那台后 seed/prepareOnOpen 会把这份进度同步上去。
        val activeIdentity = settings.takeIf { it.isConfigured }?.let { serverIdentity(it) }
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
            if (flush) flushNow += book.id
            if (workers[book.id] == null) {
                workers[book.id] = scope.launch { drain(book) }
            }
        }
        markDirty(book.id)
    }

    private suspend fun drain(book: Book) {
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
                        // worker 已退出：这把锁不会再被使用，及时移除，避免按书无限增长。
                        bookLocks.remove(book.id)
                        true
                    }
                }
                if (finished) return
                continue
            }
            if (!immediate) delay(DEBOUNCE_MS)
            val toSync = synchronized(guard) {
                val latest = queued.remove(book.id) ?: current
                flushNow.remove(book.id)
                latest
            } ?: continue
            publish(book.id, RecordSyncUi(BookSyncState.IN_PROGRESS))
            val (namespace, outcome) = bookLock(book.id).withLock { perform(book, toSync, null) }
            handle(book, namespace, outcome)
        }
    }

    // --------------------------------------------------------- manual sync

    /** 手动同步（卡片菜单）。结果同时写回 `ui`，调用方只负责弹窗。 */
    suspend fun syncNow(book: Book, choice: ConflictChoice? = null): SyncOutcome {
        val deferred = scope.async {
            bookLock(book.id).withLock {
                val pendingConflict = _ui.value[book.id]?.conflict
                val queuedLatest = synchronized(guard) { queued[book.id] }
                val localRecord = if (choice != null) {
                    pendingConflict?.local ?: queuedLatest ?: localMirror(book) ?: stubRecord(book)
                } else {
                    queuedLatest ?: localMirror(book) ?: pendingConflict?.local ?: stubRecord(book)
                }
                val (namespace, outcome) = perform(book, localRecord, choice)
                handle(book, namespace, outcome)
                outcome
            }
        }
        return deferred.await()
    }

    /** 打开服务器书时：有本机未同步改动 / 暂存记录才打一次同步，否则不打扰。 */
    suspend fun prepareOnOpen(book: Book): SyncOutcome? {
        // 开书是用户回到 app 后最稳定的触发点：顺带把阅读计划（目标 + 时长）并进侧车，
        // 内部有 60 秒节流，不会每次开书都敲服务器。
        syncReadingPlan()
        if (!isSyncable(book)) return null
        val settings = settingsStore.settings
        if (!settings.isConfigured) return null
        val namespace = namespaceOf(settings) ?: return null
        val key = keyFor(book) ?: return null
        val meta = metaFor(namespace)
        val pending = runCatching { meta.readPending(key) }.getOrNull()
        val mirror = readMirror(namespace, key) ?: runCatching { local.loadRecord(book.id) }.getOrNull()
        if (pending == null && !hasBody(mirror)) return null
        return syncNow(book)
    }

    /** 服务器刷新成功（网络恢复）后重放暂存记录。 */
    fun retryPending(books: List<Book>) {
        val settings = settingsStore.settings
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
                syncNow(book)
            }
        }
    }

    /** 冷启动播种状态：有暂存 → 待重试；本机镜像与基线不同 → 未同步。 */
    fun seed(books: List<Book>) {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return
        val namespace = namespaceOf(settings) ?: return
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
                    ?: runCatching { local.loadRecord(book.id) }.getOrNull()
                    ?: continue
                if (!hasBody(mirror)) continue
                val base = runCatching { meta.readBaseline(key) }.getOrNull()
                val differs = base == null ||
                    BookRecordSyncPlanner.bodyDiffers(
                        cleanRecord(mirror.copy(bookKey = key)),
                        cleanRecord(base.copy(bookKey = key)),
                    )
                if (differs) seeded[book.id] = RecordSyncUi(BookSyncState.NOT_SYNCED, reason = "有尚未同步的进度")
            }
            // 以磁盘上的命名空间为准重建状态：切换服务器/目录后旧书不再残留图标。
            _ui.update { seeded }
        }
    }

    // ----------------------------------------------------------- execution

    /** 返回「本次使用的命名空间（未配置为 null）」与结果；调用方据此把镜像写回同一空间。 */
    private suspend fun perform(
        book: Book,
        localInput: BookRecord,
        choice: ConflictChoice?,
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
        val snapshot = settingsStore.settings
        val identity = identityFor(book, snapshot)
        // 命名空间跟随「书所属的服务器」，而不是写入瞬间的当前配置：切 profile 后
        // 旧服务器的书仍落旧命名空间，不会把进度串到新服务器/新 profile。
        val namespace = namespaceFor(book, snapshot)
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
            SidecarStore(smb, snapshot, settingsStore.password),
            isSameServer = { settingsStore.settings.isConfigured && namespaceOf() == namespace },
            changedMessage = "服务器配置已切换，本次未写入",
        )
        val meta = metaFor(namespace)
        val syncer = BookRecordSyncer(remote, meta)

        var local = prepared
        var outcome = attempt(syncer, bookKey, local, choice)
        // 决策后远端被抢先写（Stale）：拿最新远端再跑一次，通常收敛为 Pull 或冲突。
        if (outcome is SyncOutcome.Stale && outcome.record != null) {
            local = outcome.record
            outcome = attempt(syncer, bookKey, local, choice)
        }
        return namespace to outcome
    }

    private suspend fun attempt(
        syncer: BookRecordSyncer,
        bookKey: String,
        local: BookRecord,
        choice: ConflictChoice?,
    ): SyncOutcome = try {
        if (choice != null) syncer.resolveConflict(bookKey, local, choice)
        else syncer.sync(bookKey, local)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncOutcome.Failed(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun handle(book: Book, namespace: String?, outcome: SyncOutcome) {
        when (outcome) {
            is SyncOutcome.Synchronized -> {
                saveMirror(book, outcome.record, namespace)
                onApplied(book.id, outcome.record)
                clearFailure(book.id)
                publish(book.id, RecordSyncUi(BookSyncState.UP_TO_DATE))
            }
            is SyncOutcome.Conflict -> {
                publish(
                    book.id,
                    RecordSyncUi(
                        BookSyncState.CONFLICT,
                        conflict = SyncConflict(outcome.local, outcome.remote),
                        reason = "两端都更新了阅读进度，请选择保留哪一份",
                    ),
                )
            }
            is SyncOutcome.Pending -> {
                markFailure(book.id)
                publish(
                    book.id,
                    RecordSyncUi(
                        BookSyncState.PENDING,
                        reason = "未能写入服务器，记录已暂存在本机：${outcome.reason}",
                    ),
                )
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
        File(File(appContext.filesDir, "$META_ROOT/$namespace/mirror"), FileSyncMetaStore.fileName(bookKey) + ".json")

    private fun readMirror(namespace: String, bookKey: String): BookRecord? {
        val file = mirrorFile(namespace, bookKey)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) null else mirrorJson.decodeFromString<BookRecord>(text)
        }.getOrNull()
    }

    private suspend fun writeMirror(namespace: String, bookKey: String, record: BookRecord): Boolean {
        val file = mirrorFile(namespace, bookKey)
        val lock = synchronized(guard) {
            // 按书路径累积的锁不能无限增长：超过上限时先清掉当前没人持有的，
            // 正在被持有的绝不删（删了同一文件会同时存在两把锁，串行写失效）。
            if (mirrorLocks.size > MAX_MIRROR_LOCKS) {
                mirrorLocks.entries.removeAll { !it.value.isLocked }
            }
            mirrorLocks.getOrPut(file.absolutePath) { Mutex() }
        }
        var written = false
        lock.withLock {
            withContext(Dispatchers.IO) {
                written = runCatching {
                    AtomicJsonFile.write(file, mirrorJson.encodeToString(record.copy(bookKey = bookKey)))
                }.onFailure { e ->
                    android.util.Log.e("Bookself", "本机镜像写入失败：${e.message}", e)
                }.isSuccess
            }
        }
        return written
    }

    private suspend fun saveMirror(
        book: Book,
        record: BookRecord,
        namespace: String?,
        key: String? = mirrorKey(book),
    ): Boolean {
        val written = if (key == null || namespace == null) {
            // 服务器未配置 / 没有 remotePath：沿用 RecordRouter 的本机回退布局，离线仍能读到。
            runCatching { local.saveRecord(record.copy(bookKey = book.id)) }.getOrDefault(false)
        } else {
            writeMirror(namespace, key, record)
        }
        // 本机镜像写失败不能静默：置提示位，下次开书时告知用户进度可能未保存。
        if (!written) markFailure(book.id)
        return written
    }

    private fun hasBody(record: BookRecord?): Boolean {
        if (record == null) return false
        return record.progress > 0.0 ||
            record.page != null ||
            record.locator != null ||
            record.bookmarks.isNotEmpty() ||
            record.notes.isNotEmpty() ||
            record.highlights.isNotEmpty()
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
}
