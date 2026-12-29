package com.leo.bookself.data

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReadingPlan
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.model.normalizedFinished
import com.leo.bookself.model.needsRealAuthor
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.services.BookCache
import com.leo.bookself.services.BookFileParser
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.CoverStore
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.ImportService
import com.leo.bookself.services.RecordRouter
import com.leo.bookself.services.RemoteCoverExtractor
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.RemoteLibrary
import com.leo.bookself.services.SearchText
import com.leo.bookself.services.ShelfCollection
import com.leo.bookself.services.ShelfCollectionStore
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SmbByteRangeSource
import com.leo.bookself.services.SmbClient
import com.leo.bookself.services.SmbFileExistsError
import com.leo.bookself.services.SyncOutcome
import com.leo.bookself.services.bookAfterServerUpload
import com.leo.bookself.services.initialServerRecord
import com.leo.bookself.services.mergeImportedServerBook
import com.leo.bookself.services.rethrowCancellation
import com.leo.bookself.services.serverPathForImportedBook
import com.leo.bookself.services.shouldUploadImportToServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.CollationKey
import java.text.Collator
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

enum class BookSortOrder(val key: String, val label: String) {
    RECENT("recent", "最近阅读"),
    TITLE("title", "书名"),
    AUTHOR("author", "作者"),
    ADDED("added", "添加日期"),
}

/** 藏书分组的真实口径（对齐 iOS）：想读=一本没开始；阅读中=读过但没读完。 */
enum class LibraryFilter(val label: String) {
    ALL("全部"),
    UNREAD("想读"),
    READING("阅读中"),
    FINISHED("已读完"),
    LOCAL("本机"),
    SERVER("服务器"),
    PDF("PDF"),
}

/**
 * 刷新服务器书时沿用的作者：旧版写死的占位「家庭服务器」视为空，等后台
 * OPF 补全替换；新书也一律先空——绝不把来源名当作者写进数据。
 */
internal fun serverBookAuthorForRefresh(old: Book?): String =
    old?.author?.takeUnless { needsRealAuthor(it) } ?: ""

/**
 * 书库来源：用户上一次在「书库」标题旁选的「本机 / 某台服务器」。
 * 持久化在 SharedPreferences（`bookself.library.source`），页面跳转、重启 App 都保持不变。
 */
enum class LibrarySource(val key: String) {
    LOCAL("local"),
    SERVER("server");

    companion object {
        fun fromKey(raw: String?): LibrarySource = entries.firstOrNull { it.key == raw } ?: LOCAL
    }
}

sealed interface RemoteState {
    data object Idle : RemoteState
    data object Loading : RemoteState
    data class Loaded(val count: Int) : RemoteState
    data class Failed(val message: String) : RemoteState
}

data class LibraryUiState(
    val books: List<Book> = emptyList(),
    val sortOrder: BookSortOrder = BookSortOrder.RECENT,
    val filter: LibraryFilter = LibraryFilter.ALL,
    val remote: RemoteState = RemoteState.Idle,
    /** 上一次选的来源（持久化）；页面跳转不会回退到「本机」。 */
    val source: LibrarySource = LibrarySource.LOCAL,
    /** 当前选中的服务器 profile。切换 profile 时变化，首页据此重组。 */
    val activeServerID: String = "",
    /**
     * 当前激活服务器的首页内容记录：服务器 `<图书文件夹>/.bookself/home.json`
     * 与本机离线镜像 `filesDir/Records/Home/<namespace>.json` 的合并结果。
     * 首页三个分区只由它派生；切换服务器后整组替换，不会残留上一台的内容。
     * null 表示这台服务器还没有可用的记录文件（首页按书架快照回退）。
     */
    val homeIndex: HomeIndex? = null,
    /** 当前激活服务器的首页记录是否已至少载入过一次（离线镜像/书架快照都算）。 */
    val homeIndexReady: Boolean = false,
    /**
     * 冷启动时 `library.json` 的读取/解码/迁移在 IO 协程上完成；完成前 UI 显示
     * 「正在载入书库…」而不是「书库还没有图书」，也不再阻塞 Application.onCreate。
     */
    val ready: Boolean = false,
)

/**
 * 全量同步被取消时写进 [SyncStatus.lastSummary] 的摘要（P1-1）。
 * 明确告诉用户这次没有完成，而不是把半成品计数冒充成功摘要。
 */
internal const val SYNC_CANCELLED_SUMMARY = "同步已取消"

/**
 * 「立即同步」收尾后的同步状态（P1-1）：
 *  - 正常完成 / 普通异常：记录本次完成时间与摘要；
 *  - 被取消：保留上次成功时间（不更新 lastSyncAt），摘要写「同步已取消」。
 */
internal fun fullSyncStatusAfter(
    current: SyncStatus,
    report: FullSyncReport,
    cancelled: Boolean,
    finishedAt: Long,
): SyncStatus = if (cancelled) {
    current.copy(running = false, lastSummary = SYNC_CANCELLED_SUMMARY)
} else {
    current.copy(
        running = false,
        lastSyncAt = finishedAt,
        lastSummary = report.summary,
    )
}

/**
 * 「立即同步」收尾要写入 SharedPreferences 的 (lastSyncAt, lastSummary)（P1-1）。
 * 取消时返回 null 时间表示不覆盖上次成功时间，只持久化取消摘要。
 */
internal fun fullSyncPrefsAfter(
    cancelled: Boolean,
    report: FullSyncReport,
    finishedAt: Long,
): Pair<Long?, String> =
    if (cancelled) null to SYNC_CANCELLED_SUMMARY else finishedAt to report.summary

/**
 * Single source of truth for the shelf. Owns all services so the UI layer only
 * talks to this class (and to ServerSettingsStore/BookCache/ReadingPlan).
 */
class LibraryRepository(val context: Context) {
    val settingsStore = ServerSettingsStore(context)
    val readingPlan = ReadingPlan(context) { settingsStore.settings }
    val cache = BookCache(context)
    val smb = SmbClient()
    val parser = BookFileParser(context, cache)
    val importer = ImportService(context, parser, cache)
    val records = RecordRouter(context, settingsStore, smb, cache)

    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val libraryFile = File(context.filesDir, "library.json")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }
    private val listSerializer = ListSerializer(Book.serializer())
    private val isoFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
        .withZone(ZoneOffset.UTC)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    /** 页面触发的刷新去重：已有一次排队/进行中时直接忽略新的请求。 */
    private val remoteRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val recordSaveMutex = Mutex()
    private val homeSyncMutex = Mutex()
    private var homeSyncJob: Job? = null
    /** 正在拉封面 / 已经拉过的书：避免列表每帧重复触发同一本的 SMB 往返。 */
    private val coverRequestsInFlight = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** 作者补全一次只跑一条：启动、刷新、详情页可能同时触发，别打多份 SMB 流量。 */
    private val authorFillRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 阅读记录同步接线：服务器书的日常保存走长期队列（先落本机镜像，再串行/防抖
     * 同步到 SMB），并在成功/拉取后把标量回写到书架。本机书不参与。
     */
    val syncQueue = RecordSyncCoordinator(context, settingsStore, smb, scope) { bookId, record ->
        applyRecordToShelf(bookId, record)
    }

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    /**
     * 设置页同步区状态：是否在跑「立即同步」、上次完成时间与结果摘要。
     * 时间与摘要同时持久化在 SharedPreferences，重启 App 后仍显示。
     */
    private val _syncStatus = MutableStateFlow(
        SyncStatus(
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC_AT, 0L).takeIf { it > 0L },
            lastSummary = prefs.getString(KEY_LAST_SYNC_SUMMARY, "").orEmpty(),
        ),
    )
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    /** 全量同步与前台被动同步共用一把闸门，避免两条 home.json「读→合并→写」交错。 */
    private val syncRunMutex = Mutex()
    private val passiveRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private var passiveLoop: Job? = null
    @Volatile private var foregroundActive = false
    /**
     * 「本机保存后立即拉一次」的唤醒信号：CONFLATED，同一节流窗口内的多次保存
     * 只留一个待跑标记，循环醒来后一次性消费，不会排队跑多轮。
     */
    private val passiveWake = Channel<Unit>(Channel.CONFLATED)
    /** 保存唤醒与 30 秒定时轮共用：窗口内最多一次提前唤醒。 */
    private val passiveWakeThrottle = PassiveWakeThrottle(PASSIVE_WAKE_THROTTLE_MS)
    private var planSyncJob: Job? = null

    private var loaded = false

    /**
     * library.json 的串行、防抖写入：翻页只更新内存状态并合并成一次 IO 落盘，
     * 主线程不再编码/写整份书架。结构变化（导入、刷新、迁移）用 immediate 立即排一次。
     */
    private val librarySaver = DebouncedFileSaver(libraryFile, scope, LIBRARY_SAVE_DEBOUNCE_MS) {
        json.encodeToString(listSerializer, _state.value.books)
    }

    init {
        // 主线程不再读整份 library.json：文件读取、JSON 解码、身份/目录迁移与离线
        // 首页镜像统一在仓库的 IO scope 上执行。冷启动先给 UI 一个 ready=false 的
        // 加载态，几百本书 / 首次 EncryptedSharedPreferences 解密不再卡 Application.onCreate。
        scope.launch { initialize() }
    }

    private suspend fun initialize() {
        load()
        val settings = settingsStore.settings
        if (settings.isConfigured && !prefs.contains(KEY_LAST_REMOTE_ENDPOINT) &&
            prefs.getString(KEY_LAST_REMOTE_FOLDER, null) == settings.normalizedFolderPath()
        ) {
            prefs.edit().putString(KEY_LAST_REMOTE_ENDPOINT, settings.serverURLText).apply()
        }
        persistSortOrder()
        // 书库来源也要在冷启动时恢复：以前它是 LibraryScreen 里的 remember，页面一跳就回「本机」。
        val savedSource = LibrarySource.fromKey(prefs.getString(KEY_LIBRARY_SOURCE, null))
        _state.update { current ->
            current.copy(
                source = savedSource,
                books = sorted(dedupeBooksById(current.books), current.sortOrder),
            )
        }
        migrateLegacyServerIdentities()
        migrateLegacySyncNamespaces()
        adoptLegacyServerIdentity()
        _state.update {
            it.copy(
                activeServerID = settingsStore.activeProfileID,
                ready = true,
            )
        }
        applyOfflineHomeIndex()
        scope.launch { ensureCovers() }
        scope.launch { ensureRemoteAuthors() }
        syncQueue.seed(_state.value.books)
    }

    /**
     * 统一升级服务器书的身份与 id：
     *
     * 1. 1.0.1 之前身份是 `serverURLText|normalizedFolderPath`，之后与 iOS 统一为
     *    `smb://host:port/share/folder`。旧身份会过不了 `isSyncable` 的
     *    `== serverIdentity()` 闸门（记录永远不同步），必须按 profile 反查升级。
     * 2. 旧版 id 只按路径派生（`stableRemoteID(path)`），新公式带服务器身份。
     *    这一步不依赖「当前服务器」：每本书用自己的 `remoteShelfIdentity` 重算，
     *    否则非当前 profile 的老书会永远停在旧公式，端内两套 id 并存。
     * 3. 完全没有身份的老书，只有「它确实是当前服务器上一次成功列出的那组」
     *    （prefs 的 endpoint/folder 与当前配置一致）才补身份，避免误认。
     */
    private fun migrateLegacyServerIdentities() {
        val profiles = settingsStore.profiles
        if (profiles.isEmpty()) return
        val settings = settingsStore.settings
        val currentShelfConfirmed = settings.isConfigured &&
            prefs.getString(KEY_LAST_REMOTE_ENDPOINT, null) == settings.serverURLText &&
            prefs.getString(KEY_LAST_REMOTE_FOLDER, null) == settings.normalizedFolderPath()
        val currentIdentity = if (currentShelfConfirmed) serverIdentityFor(settings) else null

        var changed = false
        _state.update { current ->
            var localChanged = false
            val next = current.books.map { book ->
                if (book.originResolved != BookOrigin.server) return@map book
                val path = book.remotePath ?: return@map book
                val stored = book.remoteShelfIdentity
                val ownIdentity: String = when {
                    stored != null && profiles.any { serverIdentityFor(it) == stored } -> stored
                    stored != null -> profiles.firstOrNull { legacyServerIdentity(it) == stored }
                        ?.let { serverIdentityFor(it) } ?: return@map book
                    else -> currentIdentity ?: return@map book
                }
                // 旧版只按路径派生的 id → 按「身份 + 路径」重算；已是新公式的不动。
                val legacyID = isLegacyPathDerivedServerID(book.id, path)
                val newID = if (legacyID) Book.stableRemoteID("$ownIdentity\u0000$path") else book.id
                if (book.remoteShelfIdentity == ownIdentity && book.id == newID) return@map book
                localChanged = true
                book.copy(remoteShelfIdentity = ownIdentity, id = newID)
            }
            if (!localChanged) {
                current
            } else {
                changed = true
                current.copy(books = sorted(dedupeBooksById(next), current.sortOrder))
            }
        }
        if (changed) {
            save(immediate = true)
        }
    }

    /**
     * 旧身份 hash 名的同步目录 → 新身份 hash 名。升级后如果直接换公式，
     * 断网时留下的待重试记录会留在旧目录、再也没有人重放。一次性迁移（幂等）：
     * 旧目录存在且新目录不存在时才 rename，迁移失败只记录日志，不阻塞启动。
     */
    private fun migrateLegacySyncNamespaces() {
        val root = File(context.filesDir, "Records/SyncMeta")
        for (profile in settingsStore.profiles) {
            val oldKey = namespaceKeyForIdentity(legacyServerIdentity(profile))
            val newKey = namespaceKeyForIdentity(serverIdentityFor(profile))
            if (oldKey == newKey) continue
            val oldDir = File(root, oldKey)
            val newDir = File(root, newKey)
            if (!oldDir.isDirectory || newDir.exists()) continue
            val moved = runCatching {
                root.mkdirs()
                oldDir.renameTo(newDir)
            }.getOrDefault(false)
            if (!moved) Log.e("Bookself", "旧同步目录迁移失败：$oldKey → $newKey")
        }
    }

    /**
     * 升级到多服务器之前写入的服务器书没有 [Book.remoteShelfIdentity]。只在
     * 「它确实是当前服务器上一次成功列出的那组」时补上身份，避免误认。
     */
    private fun adoptLegacyServerIdentity() {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return
        val folder = settings.normalizedFolderPath()
        if (prefs.getString(KEY_LAST_REMOTE_ENDPOINT, null) != settings.serverURLText ||
            prefs.getString(KEY_LAST_REMOTE_FOLDER, null) != folder
        ) return
        val identity = syncQueue.serverIdentity(settings)
        var changed = false
        _state.update { current ->
            var localChanged = false
            val next = current.books.map { book ->
                if (book.originResolved != BookOrigin.server) return@map book
                val ownIdentity = book.remoteShelfIdentity ?: identity
                val path = book.remotePath ?: return@map book
                // 旧版 id 只按路径派生（`stableRemoteID(path)`）；刷新新书用
                // `stableRemoteID(identity + "\0" + path)`（与 iOS 一致）。确认这本书
                // 属于当前服务器后，把旧公式的 id 一并修正，否则同一端内两套 id 并存，
                // 按 book.id 存的页码缓存 / 封面会与刷新后的书对不上。
                val legacyID = isLegacyPathDerivedServerID(book.id, path)
                val newID = if (legacyID) Book.stableRemoteID("$ownIdentity\u0000$path") else book.id
                if (book.remoteShelfIdentity != ownIdentity || book.id != newID) {
                    localChanged = true
                    book.copy(remoteShelfIdentity = ownIdentity, id = newID)
                } else book
            }
            if (!localChanged) {
                current
            } else {
                changed = true
                current.copy(books = sorted(dedupeBooksById(next), current.sortOrder))
            }
        }
        if (changed) {
            save(immediate = true)
        }
    }

    // MARK: - Persistence

    private fun load() {
        if (loaded) return
        loaded = true
        val books = try {
            if (libraryFile.isFile) {
                json.decodeFromString(listSerializer, libraryFile.readText())
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            Log.e("Bookself", "library.json 解析失败，已归档", e)
            runCatching {
                libraryFile.renameTo(File(context.filesDir, "library.json.broken-${isoStamp()}"))
            }
            emptyList()
        }

        var shelf = books
        // Migrate pre-normalization server paths: `/书.epub` vs `书.epub`
        // produced different cross-device bookKeys.
        // id 同时按「服务器身份 + 路径」重算（与刷新新书、iOS 同一公式）。
        // 只按路径派生会让旧书的 id 与刷新后生成的新 id 不同，本机按 id
        // 存的页码缓存 / 封面会失配。
        val migrationSettings = settingsStore.settings
        val fallbackIdentity = if (migrationSettings.isConfigured) {
            syncQueue.serverIdentity(migrationSettings)
        } else null
        shelf = shelf.map { book ->
            val path = book.remotePath
            if (book.originResolved == BookOrigin.server && path != null) {
                val normalized = SmbClient.normalizePath(path)
                if (normalized != path || !path.startsWith("/")) {
                    val identity = book.remoteShelfIdentity ?: fallbackIdentity
                    val newID = identity
                        ?.let { Book.stableRemoteID("$it\u0000$normalized") }
                        ?: book.id
                    book.copy(remotePath = normalized, id = newID)
                } else book
            } else book
        }
        // 旧版本可能给同一个文件写过两条记录（`x.epub` 与 `/x.epub`）。路径归一化后
        // 它们会得到同一个 id，LazyColumn 的 key 重复会直接崩在书库页；先归并。
        shelf = dedupeServerBooks(shelf, fallbackIdentity)
        // 100% 一律已读完：旧数据里大量 progress=1.0 但 isFinished=false 的书
        // （真实书库 186 本，pageCount 全是 0）在载入时统一归一，避免书库/详情
        // 显示「100%」而首页又把它当未读完；唯一排除 0 页且从未打开的纯占位。
        shelf = dedupeBooksById(normalizeShelfFinished(shelf))
        _state.update { it.copy(books = shelf) }
        // 迁移/归并改变过任何一条就落盘（原来的条件 `books.isEmpty() && shelf.isNotEmpty()`
        // 对「非空但被迁移」永远为假，等于没保存）。
        if (shelf != books) save(immediate = true)
    }

    /**
     * 只把「要写」告诉 IO 侧的串行写入器，调用线程（包括主线程）立即返回。
     * 连续翻页用 debounce 合并；导入/刷新/迁移用 immediate 保证结构变化尽快落盘。
     */
    private fun save(immediate: Boolean = false) {
        librarySaver.requestSave(immediate)
    }

    private fun isoStamp(): String =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(java.time.LocalDateTime.now())

    private fun persistSortOrder() {
        val stored = prefs.getString(KEY_SORT_ORDER, BookSortOrder.RECENT.key)
        val order = BookSortOrder.entries.firstOrNull { it.key == stored } ?: BookSortOrder.RECENT
        _state.update { it.copy(sortOrder = order) }
    }

    // MARK: - Queries

    fun setSortOrder(order: BookSortOrder) {
        prefs.edit().putString(KEY_SORT_ORDER, order.key).apply()
        _state.update { current ->
            current.copy(
                sortOrder = order,
                books = sorted(dedupeBooksById(current.books), order),
            )
        }
    }

    fun setFilter(filter: LibraryFilter) {
        _state.update { it.copy(filter = filter) }
    }

    /** 切换书库来源（本机 / 服务器）并持久化：跳页、重启都保持用户上一次的选择。 */
    fun setSource(source: LibrarySource) {
        if (_state.value.source == source) return
        prefs.edit().putString(KEY_LIBRARY_SOURCE, source.key).apply()
        _state.update { it.copy(source = source) }
    }

    fun sorted(books: List<Book> = _state.value.books, order: BookSortOrder = _state.value.sortOrder): List<Book> =
        sortBooks(books, order)

    fun search(query: String): List<Book> {
        val raw = query.trim()
        if (raw.isEmpty()) return emptyList()
        val folded = SearchText.fold(raw)
        return accessibleBooks().filter { book ->
            val title = SearchText.fold(book.title)
            val author = SearchText.fold(book.author)
            title.contains(folded) || author.contains(folded) ||
                book.title.contains(raw, ignoreCase = true) || book.author.contains(raw, ignoreCase = true)
        }.sortedBy { it.title }
    }

    fun filtered(books: List<Book> = _state.value.books, filter: LibraryFilter = _state.value.filter): List<Book> =
        when (filter) {
            LibraryFilter.ALL -> books
            // AND-P2-01：已读完的判定必须和列表其它地方一致（progress=1.0 但 isFinished=false 的
            // 旧数据由 isFinishedResolved 归一），否则「已读完」分区和「在读」分区同时漏掉这本书。
            LibraryFilter.UNREAD -> books.filter { !it.isFinishedResolved && it.progress <= 0.0 }
            LibraryFilter.READING -> books.filter { !it.isFinishedResolved && it.progress > 0.0 }
            LibraryFilter.FINISHED -> books.filter { it.isFinishedResolved }
            LibraryFilter.LOCAL -> books.filter { it.originResolved == BookOrigin.local }
            LibraryFilter.SERVER -> books.filter { it.originResolved == BookOrigin.server }
            LibraryFilter.PDF -> books.filter { it.format == BookFormat.pdf }
        }

    fun accessibleBooks(books: List<Book> = _state.value.books): List<Book> =
        books.filter { it.originResolved == BookOrigin.local } + booksForCurrentServer(books)

    fun bookById(id: String): Book? = accessibleBooks().firstOrNull { it.id == id }

    // MARK: - Mutations

    fun update(book: Book, immediate: Boolean = false) {
        var found = false
        // 「查找 + 替换 + 排序」放进 StateFlow 的 CAS 循环：同步回写（IO 线程）
        // 与用户操作（主线程）可能同时更新书架，非原子读改写会丢其中一方的改动。
        _state.update { current ->
            val index = current.books.indexOfFirst { it.id == book.id }
            if (index < 0) {
                current
            } else {
                found = true
                val next = current.books.toMutableList().also { it[index] = book }
                current.copy(books = sorted(next, current.sortOrder))
            }
        }
        if (!found) {
            // A book removed by a server refresh must not be resurrected by
            // markOpened/toggleFinished from a stale detail page (iOS parity).
            android.util.Log.w("Bookself", "忽略对已不在书库中的书的更新：${book.title}")
            return
        }
        save(immediate)
    }

    /**
     * 只定向改封面字段（按 id）。下载 / 远端封面抽取在 IO 线程执行，期间
     * `applyRecordToShelf` / `applyHomeIndex` 可能刚把进度刷新了；把调用方的
     * 旧 [Book] 快照整条写回会覆盖新进度（P1-4）。CAS 循环里只动 coverName。
     */
    private fun updateCoverName(bookId: String, coverName: String?) {
        if (coverName.isNullOrBlank()) return
        var changed = false
        _state.update { current ->
            val index = current.books.indexOfFirst { it.id == bookId }
            if (index < 0) {
                current
            } else {
                val book = current.books[index]
                if (book.coverName == coverName) {
                    current
                } else {
                    changed = true
                    val next = current.books.toMutableList()
                    next[index] = book.copy(coverName = coverName)
                    current.copy(books = sorted(next, current.sortOrder))
                }
            }
        }
        if (changed) save(immediate = true)
    }

    /**
     * 打开书 / 阅读页写进度。
     *
     * [resumeIfFinished] = true 表示这次写入来自用户真实阅读（翻页 / 拖进度条）。
     * 已读完的书一旦写入 <1 的进度，自动回到未读完：`isFinished=false`、
     * `progressBeforeFinish=null`，书库 / 详情立即显示新百分比，home.json 也按
     * 未读完写回服务器（[clearedFinished] 时立即同步，不等 3 秒翻页防抖）。
     * 程序化落页（恢复位置 / 重排）不应传进度，打开书本身不算重新阅读。
     */
    fun markOpened(book: Book, progress: Double? = null, resumeIfFinished: Boolean = true) {
        val existing = bookById(book.id) ?: book
        val opened = openedBookState(existing, progress, RefDate.now(), resumeIfFinished)
        val updated = opened.book
        update(updated)
        if (updated.originResolved == BookOrigin.server) {
            // 首页分区由 home.json 派生：先本地合并一次并发布，不等 SMB 往返。
            publishLocalHomeIndexChange()
            // 取消已读完要尽快写回 home.json（isFinished=false），和标记完成一样
            // 不走 3 秒翻页防抖；普通翻页仍合并成一次写入。
            scheduleHomeSync(if (opened.clearedFinished) 0 else 3_000)
        }
    }

    /**
     * 设置里切换当前服务器后调用：清掉上一台的加载状态并触发首页重组。
     * 书不删：每台服务器的书架都留在 library.json，离线切换也能立刻显示。
     * 首页内容记录同步换组：先用内存书架快照立刻派生新服务器的三个分区
     * （纯计算、不读盘），再由 IO 协程用这台服务器的 home.json / 离线镜像补齐。
     */
    fun activeServerChanged() {
        _state.update {
            it.copy(
                remote = RemoteState.Idle,
                activeServerID = settingsStore.activeProfileID,
                books = sorted(it.books, it.sortOrder),
            )
        }
        val settings = settingsStore.settings
        val identity = syncQueue.serverIdentity(settings)
        // 在 CAS 循环外算好快照：update 可能重试，不能每次重算并带上新的 updatedAt。
        val snapshot = if (settings.isConfigured) homeIndexFromBooks(identity) else null
        _state.update {
            it.copy(homeIndex = snapshot, homeIndexReady = true)
        }
        scope.launch {
            // 这台服务器的离线镜像：断网 / 首次启动时也能给出完整的首页分区。
            applyOfflineHomeIndex()
            ensureCovers()
            syncQueue.seed(_state.value.books)
            syncHomeIndex(settingsStore.settings)
        }
    }

    fun toggleFinished(book: Book) {
        val existing = bookById(book.id) ?: book
        val stamp = RefDate.now()
        // 与 UI 文案同口径：progress=1.0 且 isFinished=false 的旧数据按已读完处理，
        // 点「标记为未读 / 重新阅读」必须立刻走取消分支，不能先执行一次「标记已读完」。
        val updated = toggledFinishedBookState(existing, stamp)
        update(updated, immediate = true)
        // 取消必须成为**记录**里的持久事实，不能只改 library.json：记录里残留的
        // progress=1.0 会在打开书 / 记录同步时被 applyRecordToShelf 重新应用成已读完。
        if (!updated.isFinished) {
            persistCanceledRecord(updated, stamp)
        }
        // 服务器书：用户按下按钮后立刻写 home.json（不走 3 秒翻页防抖），
        // 让另一台设备尽快看到完成状态；本机书状态仍只留本机。
        if (updated.originResolved == BookOrigin.server) {
            // 首页「已读完/继续阅读」由 home.json 派生：先本地合并一次，点击即生效。
            publishLocalHomeIndexChange()
            scheduleHomeSync(0)
        }
    }

    /**
     * 把「取消已读完」落成阅读记录里的持久事实：进度改成恢复后的 <1 位置、清掉
     * locator（旧 locator 指向读完时的末页）、写取消事件时间与 `cancelled` 标记。
     *
     * 只改 library.json 不够：记录里残留的 progress=1.0 会在打开书 / 拉取 / retry
     * 时被 [applyRecordToShelf] 重新应用成已读完；取消标记独立于进度标量，
     * 即使恢复位置是 0 也不会被「空记录」判定清掉。
     *
     * 服务器书走既有长期同步队列（先同步落镜像 + pending，再防抖推送）；本机书
     * 直接写本机记录。失败只记日志——library.json 里的 isFinished=false +
     * [Book.finishedUpdatedAt] 仍是取消事实的持久证据，[shelfBookAfterRecord]
     * 会继续挡住取消前的旧 100% 记录。
     */
    private fun persistCanceledRecord(book: Book, stamp: Double) {
        val changedAt = refDateIso(stamp)
        val page = recordPageForProgress(book, book.progress)
        val remotePath = book.remotePath
        if (book.originResolved == BookOrigin.server && !remotePath.isNullOrBlank()) {
            val base = syncQueue.localMirror(book)
                ?: BookRecord(
                    bookKey = SidecarStore.bookKeyForRelativePath(remotePath),
                    relativePath = remotePath,
                    title = book.title,
                    progress = book.progress,
                )
            val record = cancelRecordFrom(base, restoredProgress = book.progress, page = page, changedAt = changedAt)
            // flush：镜像与 pending 都在返回前落盘，进程被杀 / 下次启动 / retry 都不会丢取消。
            syncQueue.enqueueSave(book, record, flush = true)
            return
        }
        scope.launch {
            val base = try {
                records.load(book).record
            } catch (e: Exception) {
                rethrowCancellation(e)
                null
            } ?: BookRecord(bookKey = book.id, title = book.title, progress = book.progress)
            try {
                records.save(
                    book,
                    cancelRecordFrom(base, restoredProgress = book.progress, page = page, changedAt = changedAt)
                        .copy(bookKey = book.id, relativePath = ""),
                )
            } catch (e: Exception) {
                rethrowCancellation(e)
                Log.w("Bookself", "取消已读完：本机记录写入失败：${e.message}", e)
            }
        }
    }

    /**
     * 幂等的「标记为已读完」：阅读页读到 100% 自动调用，详情页按钮也可以直接调。
     *
     * 已读完直接返回，不重复写状态、不重复触发 home.json 同步；否则复用
     * [toggleFinished] 的已读完分支（进度置 1.0、记录 progressBeforeFinish、
     * 写完成时间并立即落盘）。与手动勾选共用 [finishedBookState]，两端行为一致。
     *
     * @param previousProgress 末页自动完成前「上一页」的真实进度。阅读器先写
     *   `markOpened(progress = 1.0)` 再调用本方法，若不显式传入，快照会读成 1.0
     *   被 [finishedBookState] 丢弃，取消已读完只能落回第 1 页（兜底 0，iOS 同口径）。
     */
    fun markFinished(book: Book, previousProgress: Double? = null) {
        val existing = bookById(book.id) ?: book
        // 显式 previousProgress 来自阅读器末页自动完成（先 markOpened(1.0) 再调用），
        // 此时 resolved 已为 true 仍要继续写完成状态与快照。
        if (existing.isFinished ||
            (previousProgress == null && existing.isFinishedResolved)
        ) {
            return
        }
        val updated = finishedBookState(existing, RefDate.now(), previousProgress)
        update(updated, immediate = true)
        if (updated.originResolved == BookOrigin.server) {
            publishLocalHomeIndexChange()
            scheduleHomeSync(0)
        }
    }

    // MARK: - 导入（跨页面存活）

    data class ImportBatchResult(
        val importedCount: Int,
        val failures: List<String>,
        /** 成功上传到服务器的本机书数量（本机/全部位置导入时为 0）。 */
        val uploadedCount: Int = 0,
        /** 导入时选中的服务器名（未选服务器 / 未配置为 null），供结果提示使用。 */
        val serverLabel: String? = null,
    )

    private val _importRunning = MutableStateFlow(false)
    val importRunning: StateFlow<Boolean> = _importRunning.asStateFlow()
    private val _importResult = MutableStateFlow<ImportBatchResult?>(null)
    val importResult: StateFlow<ImportBatchResult?> = _importResult.asStateFlow()

    /**
     * 导入走仓库的长生命周期 scope（IO），「复制文件 + 落库」在同一个 IO 块内完成。
     *
     * 页面级 `rememberCoroutineScope` 会在切页 / 旋转时取消：最坏情况是文件已经
     * `Files.move` 到 `filesDir/Books`、`upsertImported` 却没执行——用户看到
     * 「导入失败 / 书丢了」，磁盘上却留着一条不在 library.json 里的孤儿书。
     *
     * 书库位置选中某台服务器（且配置完整）时，导入完成后自动把每本新书上传到
     * 该服务器的图书目录，并写一条初始阅读记录（`.bookself/records/<bookKey>.json`），
     * 随后刷新服务器书库让卡片以服务器书身份出现。任何一本上传失败/同名冲突都只
     * 保留对应本机书并汇总到 [ImportBatchResult.failures]，不会静默丢弃、也不会
     * 影响同一批其它书。本机位置（含未配置服务器）保持原行为。
     */
    fun startImport(uris: List<android.net.Uri>) {
        if (!_importRunning.compareAndSet(false, true)) return
        _importResult.value = null
        scope.launch {
            var result: ImportBatchResult? = null
            var importedCount = 0
            val failures = mutableListOf<String>()
            try {
                val outcome = try {
                    importer.importUris(uris)
                } catch (error: Exception) {
                    rethrowCancellation(error)
                    ImportService.ImportResult(
                        imported = emptyList(),
                        failures = listOf("导入失败：${error.message ?: error.javaClass.simpleName}"),
                    )
                }
                importedCount = outcome.imported.size
                failures += outcome.failures
                val settings = settingsStore.settings
                val source = _state.value.source
                val wantsServer = source == LibrarySource.SERVER
                var converted: Map<String, Book> = emptyMap()
                // 只要用户选的是服务器位置就带上名字（即使配置在中途被删），结果提示里
                // 才能把「未配置/上传失败」与本地导入区分开。
                val serverLabel = if (wantsServer) settings.displayName else null

                if (outcome.imported.isNotEmpty()) {
                    if (shouldUploadImportToServer(source, settings)) {
                        // 先把本机书落库：即使上传途中进程被杀 / 页面被销毁，导入的文件
                        // 也已经是书架里的一条书，不会变成不在 library.json 的孤儿。
                        upsertImported(outcome.imported)
                        converted = uploadImportedToServer(outcome.imported, settings, failures)
                        if (converted.isNotEmpty()) {
                            // 上传成功后再把本机条目替换成服务器书（稳定 id / fileName=nil）。
                            upsertImported(outcome.imported, converted)
                            // 刷新服务器书库：把刚上传的文件合并成服务器书，并同步
                            // home.json 本机镜像；即使这次列表失败，上一步的本地状态
                            // 已经能让卡片出现。
                            try {
                                refreshRemoteLibrary()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // 上传本身已成功，不能因刷新失败把整次导入判成失败。
                                failures += "已上传，但刷新服务器书库失败：${e.message ?: e.javaClass.simpleName}"
                            }
                        }
                    } else {
                        upsertImported(outcome.imported)
                        if (wantsServer) failures += "服务器未配置，新书已保留在本机书库"
                    }
                }

                result = ImportBatchResult(
                    importedCount = importedCount,
                    failures = failures,
                    uploadedCount = converted.size,
                    serverLabel = serverLabel,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 导入/上传已经完成的部分（importedCount、failures）如实保留，
                // 只把这次未预期异常追加到失败清单，不能谎报「0 本导入」。
                failures += "导入未完成：${e.message ?: e.javaClass.simpleName}"
                result = ImportBatchResult(
                    importedCount = importedCount,
                    failures = failures,
                )
            } finally {
                // 任何异常都不能让「正在导入…」永久卡住：下一次导入要能重新开始。
                _importResult.value = result
                _importRunning.value = false
            }
        }
    }

    /**
     * 逐本上传本次导入的新书，并写服务器初始阅读记录。
     *
     * @return 上传成功并改写为服务器书的记录（id → Book）；失败的书不在 map 里，
     * 调用方会用本机版 upsert，因此不会丢书。失败原因追加到 [failures]。
     */
    private suspend fun uploadImportedToServer(
        imported: List<Book>,
        settings: ServerSettings,
        failures: MutableList<String>,
    ): Map<String, Book> {
        val password = settingsStore.passwordFor(settings)
        val identity = syncQueue.serverIdentity(settings)
        val deviceName = SidecarStore.deviceName()
        val converted = LinkedHashMap<String, Book>()

        for (book in imported) {
            // 上传途中用户切了服务器/目录：只传到开始时选中的那台，剩余留本机，绝不串库。
            val current = settingsStore.settings
            if (!current.isConfigured || syncQueue.serverIdentity(current) != identity) {
                failures += "服务器配置已变更，剩余新书已保留在本机书库"
                break
            }

            val fileName = book.fileName
            if (fileName.isNullOrBlank()) {
                failures += "「${book.title}」缺少本机文件，未上传（已保留在本机书库）"
                continue
            }
            val localFile = File(context.filesDir, "Books/$fileName")
            if (!localFile.isFile) {
                failures += "「${book.title}」本机文件已不存在，未上传（已保留在本机书库）"
                continue
            }

            val remotePath = serverPathForImportedBook(settings, book)
            // 重新导入一本本机已有进度时沿用书架上的进度：服务器记录是开书权威，
            // 写成 0 会把用户读到一半的位置重置。
            val existingLocal = _state.value.books.firstOrNull { it.id == book.id }
            val existingServer = _state.value.books.firstOrNull { candidate ->
                candidate.originResolved == BookOrigin.server &&
                    candidate.remoteShelfIdentity == identity &&
                    candidate.remotePath == remotePath
            }
            try {
                // FILE_CREATE：服务器上已有同名文件时抛出 SmbFileExistsError，绝不覆盖。
                val remoteSize = smb.uploadNewFile(settings, password, remotePath, localFile)
                // 记录创建失败不回收已上传的书：文件已在服务器上，另一台设备能看到；
                // 打开书时正常同步会补写记录。这里只把原因告知用户。
                try {
                    SidecarStore(smb, settings, password).saveRecord(
                        initialServerRecord(
                            book = book,
                            remotePath = remotePath,
                            deviceName = deviceName,
                            updatedAt = iso8601Now(),
                            progress = existingServer?.progress ?: existingLocal?.progress ?: 0.0,
                            page = existingServer?.currentPage ?: existingLocal?.currentPage ?: 0,
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += "「${book.title}」已上传，但阅读记录创建失败：" +
                        "${e.message ?: e.javaClass.simpleName}（打开书时会自动重试）"
                }
                // 上传内容立即进 BookCache：服务器书的 fileName 置空，卡片/详情页
                // 不用先下载就能打开（与 iOS ServerImportService 同口径）。
                runCatching { cache.storeFile(localFile, remotePath, book.format.name) }
                    .onFailure {
                        Log.w("Bookself", "导入上传后写缓存失败，打开时会重新下载：${it.message}", it)
                    }
                // 内容已在服务器与缓存，本机导入副本不再需要；删除失败只是多占空间。
                val deleted = runCatching { localFile.delete() }.getOrDefault(false)
                if (!deleted) {
                    Log.w("Bookself", "上传成功后删除本机导入副本失败：${localFile.absolutePath}", null)
                }
                converted[book.id] = bookAfterServerUpload(book, remotePath, remoteSize, identity)
            } catch (e: SmbFileExistsError) {
                failures += "「${book.title}」服务器上已有同名文件，已保留在本机书库：${e.path}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "「${book.title}」上传失败，已保留在本机书库：" +
                    (e.message ?: e.javaClass.simpleName)
            }
        }
        return converted
    }

    /** 提示弹过一次就清掉，避免重组时重复弹窗。 */
    fun clearImportResult() {
        _importResult.value = null
    }

    /**
     * 把本次导入的书并入书架。
     *
     * [converted] 是「已上传到服务器」的那部分（上传前 id → 改写后的服务器书）。
     * 服务器书的 id 由「服务器身份 + remotePath」稳定派生（与刷新书库一致），
     * 所以会移除对应的本机导入条目，并把它的阅读状态/封面带到服务器书；
     * 若并发刷新已经建过同路径服务器书，则并到那一条。
     */
    fun upsertImported(imported: List<Book>, converted: Map<String, Book> = emptyMap()) {
        _state.update { current ->
            val merged = mergeImportedBooks(current.books, imported, converted)
            current.copy(books = sorted(merged, current.sortOrder))
        }
        save(immediate = true)
    }

    fun booksForCurrentServer(books: List<Book>): List<Book> {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return emptyList()
        // 每台服务器（host/port/share/folder）一组：切换 profile 只换当前这组。
        val identity = syncQueue.serverIdentity(settings)
        return books.filter { it.originResolved == BookOrigin.server && it.remoteShelfIdentity == identity }
    }

    // MARK: - 收藏夹（仓库级串行队列）

    /**
     * 收藏夹是服务器上的共享文件：创建 / 加入 / 移出都是「读-改-写」。
     * 以前调用方是 `rememberCoroutineScope()`，离开书库页就取消，服务器可能已写、
     * 界面却没收到结果。现在全部交给仓库的长生命周期 scope + 单一 Mutex 串行，
     * 页面只观察 [collectionState]；切页/旋转不会再留下「服务器写了但界面不知道」。
     */
    data class CollectionUiState(
        val tag: String,
        val collections: List<ShelfCollection> = emptyList(),
        val loaded: Boolean = false,
        val busy: Boolean = false,
        val error: String? = null,
        /** 仅 create 成功时为 true，页面据此关闭「新建收藏夹」对话框。 */
        val created: Boolean = false,
        /** 当前作为书库筛选条件的收藏夹；删除选中项后自动置空（回到「全部」）。 */
        val selectedCollectionId: String? = null,
        /** 仅 rename 成功时携带目标 id，页面据此关闭重命名对话框。 */
        val renamedId: String? = null,
        /** 仅 delete 成功时携带被删 id，页面据此关闭确认对话框。 */
        val deletedId: String? = null,
    )

    private val _collectionState = MutableStateFlow<CollectionUiState?>(null)
    val collectionState: StateFlow<CollectionUiState?> = _collectionState.asStateFlow()
    private val collectionMutex = Mutex()

    private fun collectionStore(
        useServer: Boolean,
        settings: ServerSettings,
        password: String,
    ): ShelfCollectionStore = ShelfCollectionStore(
        context,
        smb,
        if (useServer) settings else null,
        if (useServer) password else "",
    )

    fun loadCollections(tag: String, useServer: Boolean, settings: ServerSettings, password: String) {
        scope.launch {
            collectionMutex.withLock {
                _collectionState.value = CollectionUiState(tag = tag, busy = true)
                try {
                    val list = collectionStore(useServer, settings, password).load()
                    _collectionState.value = CollectionUiState(tag, list, loaded = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _collectionState.value = CollectionUiState(
                        tag,
                        loaded = false,
                        error = "收藏夹读取失败：${e.message ?: e.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun toggleCollection(
        tag: String,
        useServer: Boolean,
        settings: ServerSettings,
        password: String,
        bookKey: String,
        collectionId: String,
    ) {
        scope.launch {
            collectionMutex.withLock {
                // AND-P1-14：基线必须在锁内取。锁外读到的可能是上一个操作尚未回写的旧快照，
                // 忙态拦截 / 失败回滚时会把 _collectionState 整体倒退成过期状态。
                val previousState = _collectionState.value?.takeIf { it.tag == tag }
                val previous = previousState?.collections.orEmpty()
                val selected = previousState?.selectedCollectionId
                _collectionState.value = CollectionUiState(
                    tag, previous, loaded = true, busy = true, selectedCollectionId = selected,
                )
                try {
                    val updated = collectionStore(useServer, settings, password).toggle(bookKey, collectionId)
                    _collectionState.value = CollectionUiState(
                        tag, updated, loaded = true,
                        selectedCollectionId = selected?.takeIf { id -> updated.any { it.id == id } },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _collectionState.value = CollectionUiState(
                        tag, previous, loaded = true,
                        error = "收藏夹保存失败：${e.message ?: e.javaClass.simpleName}",
                        selectedCollectionId = selected,
                    )
                }
            }
        }
    }

    fun createCollection(
        tag: String,
        useServer: Boolean,
        settings: ServerSettings,
        password: String,
        name: String,
        bookKey: String?,
    ) {
        scope.launch {
            collectionMutex.withLock {
                // AND-P1-14：基线必须在锁内取。锁外读到的可能是上一个操作尚未回写的旧快照，
                // 忙态拦截 / 失败回滚时会把 _collectionState 整体倒退成过期状态。
                val previousState = _collectionState.value?.takeIf { it.tag == tag }
                val previous = previousState?.collections.orEmpty()
                val selected = previousState?.selectedCollectionId
                _collectionState.value = CollectionUiState(
                    tag, previous, loaded = true, busy = true, selectedCollectionId = selected,
                )
                try {
                    val updated = collectionStore(useServer, settings, password).create(name, bookKey)
                    _collectionState.value = CollectionUiState(
                        tag, updated, loaded = true, created = true, selectedCollectionId = selected,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _collectionState.value = CollectionUiState(
                        tag, previous, loaded = true,
                        error = e.message ?: "收藏夹创建失败",
                        selectedCollectionId = selected,
                    )
                }
            }
        }
    }

    /**
     * 页面选中 / 取消选中一个收藏夹作为筛选条件。
     *
     * 只是内存状态（不读写服务器），但仍然放在仓库里：删除收藏夹时由仓库统一
     * 判断「删的是不是当前选中项」，UI 不需要各自记一份选择状态。
     */
    fun selectCollection(tag: String, collectionId: String?) {
        _collectionState.update { current ->
            if (current == null || current.tag != tag) return@update current
            if (collectionId != null && current.collections.none { it.id == collectionId }) {
                return@update current
            }
            // 一次新的选择开启新一轮 UI 交互：清掉上一次操作的成功信号。
            current.copy(
                selectedCollectionId = collectionId,
                created = false,
                renamedId = null,
                deletedId = null,
            )
        }
    }

    /** 删除收藏夹：走与 create/toggle 相同的串行队列；选中项被删时回到「全部」。 */
    fun deleteCollection(
        tag: String,
        useServer: Boolean,
        settings: ServerSettings,
        password: String,
        collectionId: String,
    ) {
        scope.launch {
            collectionMutex.withLock {
                // AND-P1-14：基线必须在锁内取。锁外读到的可能是上一个操作尚未回写的旧快照，
                // 忙态拦截 / 失败回滚时会把 _collectionState 整体倒退成过期状态。
                val previousState = _collectionState.value?.takeIf { it.tag == tag }
                val previous = previousState?.collections.orEmpty()
                val selected = previousState?.selectedCollectionId
                _collectionState.value = CollectionUiState(
                    tag, previous, loaded = true, busy = true, selectedCollectionId = selected,
                )
                try {
                    val updated = collectionStore(useServer, settings, password).delete(collectionId)
                    _collectionState.value = collectionStateAfterDelete(
                        CollectionUiState(
                            tag, previous, loaded = true, selectedCollectionId = selected,
                        ),
                        remaining = updated,
                        deletedId = collectionId,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _collectionState.value = CollectionUiState(
                        tag, previous, loaded = true,
                        error = "收藏夹删除失败：${e.message ?: e.javaClass.simpleName}",
                        selectedCollectionId = selected,
                    )
                }
            }
        }
    }

    /** 重命名收藏夹：校验（非空 / ≤80 码点 / 不重名）在 Store 内统一做，失败留在对话框里。 */
    fun renameCollection(
        tag: String,
        useServer: Boolean,
        settings: ServerSettings,
        password: String,
        collectionId: String,
        name: String,
    ) {
        scope.launch {
            collectionMutex.withLock {
                // AND-P1-14：基线必须在锁内取。锁外读到的可能是上一个操作尚未回写的旧快照，
                // 忙态拦截 / 失败回滚时会把 _collectionState 整体倒退成过期状态。
                val previousState = _collectionState.value?.takeIf { it.tag == tag }
                val previous = previousState?.collections.orEmpty()
                val selected = previousState?.selectedCollectionId
                _collectionState.value = CollectionUiState(
                    tag, previous, loaded = true, busy = true, selectedCollectionId = selected,
                )
                try {
                    val updated = collectionStore(useServer, settings, password).rename(collectionId, name)
                    _collectionState.value = collectionStateAfterRename(
                        CollectionUiState(
                            tag, previous, loaded = true, selectedCollectionId = selected,
                        ),
                        remaining = updated,
                        renamedId = collectionId,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _collectionState.value = CollectionUiState(
                        tag, previous, loaded = true,
                        error = e.message ?: "收藏夹重命名失败",
                        selectedCollectionId = selected,
                    )
                }
            }
        }
    }

    /**
     * 页面触发的服务器书库刷新：跑在仓库的长生命周期 scope 上，
     * 切 Tab / 旋转 / 离开设置页都不会取消（P2-5）。
     * [ensureContainerFor] 非空时先尽力确保服务器上的 `.bookself` 容器存在，再刷新列表。
     */
    fun startRefreshRemoteLibrary(ensureContainerFor: Pair<ServerSettings, String>? = null) {
        // 去重：配置切换 / 页面自动刷新叠加时只保留第一次请求，避免排队多次 listBooks()。
        if (!remoteRefreshInFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                ensureContainerFor?.let { (settings, password) ->
                    if (settings.isConfigured) {
                        try {
                            SidecarStore(smb, settings, password).ensureContainer()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
                refreshRemoteLibrary()
            } finally {
                remoteRefreshInFlight.set(false)
            }
        }
    }

    /** Merge-not-replace: only the server group is rebuilt; local books stay. */
    suspend fun refreshRemoteLibrary() {
        if (!settingsStore.settings.isConfigured) {
            _state.update { it.copy(remote = RemoteState.Idle) }
            return
        }
        refreshMutex.withLock {
            _state.update { it.copy(remote = RemoteState.Loading) }
            val settings = settingsStore.settings
            val folder = settings.normalizedFolderPath()
            val library = RemoteLibrary(smb, settings, settingsStore.password, folder)
            val entries = try {
                library.listBooks()
            } catch (e: CancellationException) {
                _state.update { it.copy(remote = RemoteState.Idle) }
                throw e
            } catch (e: Exception) {
                // AND-P2-02：只按「服务器身份」判断配置是否变了。旧实现比整个 ServerSettings，
                // 改个 cacheLimitBytes / name 也会让这次刷新结果被丢弃。
                if (serverIdentityFor(settings) != serverIdentityFor(settingsStore.settings)) {
                    _state.update { it.copy(remote = RemoteState.Idle) }
                    return@withLock
                }
                Log.e("Bookself", "刷新服务器书库失败", e)
                _state.update {
                    it.copy(remote = RemoteState.Failed("连不上服务器：${e.message ?: e.javaClass.simpleName}"))
                }
                return@withLock
            }

            // AND-P2-02：同上，只按服务器身份判定；设置里的非连接字段变化不应作废这次刷新。
            if (serverIdentityFor(settings) != serverIdentityFor(settingsStore.settings)) {
                _state.update { it.copy(remote = RemoteState.Idle) }
                return@withLock
            }
            val shelfIdentity = syncQueue.serverIdentity(settings)
            val uniqueEntries = entries.distinctBy { it.path }

            prefs.edit()
                .putString(KEY_LAST_REMOTE_FOLDER, folder)
                .putString(KEY_LAST_REMOTE_ENDPOINT, settings.serverURLText)
                .apply()
            _state.update { current ->
                val previousByPath = indexServerBooksByPath(
                    current.books.filter { it.originResolved == BookOrigin.server && it.remoteShelfIdentity == shelfIdentity }
                )
                // 只替换「当前这台服务器」的组；本机书和其它服务器的书原样保留。
                val retained = current.books.filter { book ->
                    book.originResolved == BookOrigin.local || book.remoteShelfIdentity != shelfIdentity
                }
                val serverBooks = uniqueEntries.map { entry ->
                    val old = previousByPath[entry.path]
                    val id = old?.id ?: Book.stableRemoteID("$shelfIdentity\u0000${entry.path}")
                    Book(
                        id = id,
                        title = old?.title ?: entry.name.substringBeforeLast('.'),
                        author = serverBookAuthorForRefresh(old),
                        format = if (entry.fileExtension == "pdf") BookFormat.pdf else BookFormat.epub,
                        fileName = old?.fileName,
                        remotePath = entry.path,
                        remoteSize = entry.size,
                        coverName = old?.coverName,
                        progress = old?.progress ?: 0.0,
                        pageCount = old?.pageCount ?: 0,
                        currentPage = old?.currentPage ?: 0,
                        lastOpened = old?.lastOpened,
                        // P2-20：新书用服务器文件的最后写入时间，已有书保留原 dateAdded。
                        dateAdded = serverDateAdded(old, entry.modified),
                        isFinished = old?.isFinished ?: false,
                        finishedUpdatedAt = old?.finishedUpdatedAt,
                        collection = old?.collection,
                        blurb = old?.blurb ?: "",
                        language = old?.language ?: "zh",
                        progressBeforeFinish = old?.progressBeforeFinish,
                        origin = BookOrigin.server,
                        remoteShelfIdentity = shelfIdentity,
                    )
                }
                current.copy(
                    books = sorted(dedupeBooksById(retained + serverBooks), current.sortOrder),
                    remote = RemoteState.Loaded(serverBooks.size),
                )
            }
            save(immediate = true)
            scope.launch { ensureCovers() }
            scope.launch { ensureRemoteAuthors() }
            // 刷新成功说明网络已恢复：播种状态并重放断网时暂存的记录。
            syncQueue.seed(_state.value.books)
            syncQueue.retryPending(_state.value.books)
            // 首页内容记录：拉服务器上的最近阅读并按 lastOpened 合并。
            syncHomeIndex(settings)
        }
    }

    /**
     * 前台被动同步：启动即跑一次，之后每 [PASSIVE_INTERVAL_MS]（30 秒）一轮；
     * 本机在阅读器里保存进度后可用 [requestImmediatePassiveSync] 提前插入一轮。
     *
     * 顺序是硬要求：先推本机未同步改动（含断网 pending），再拉阅读计划 / home.json /
     * 服务器记录。自动路径不弹冲突面板：失败落 pending + 卡片图标，下一轮再试。
     */
    fun setForegroundActive(active: Boolean) {
        foregroundActive = active
        if (active) startPassiveLoop() else stopPassiveLoop()
    }

    private fun startPassiveLoop() {
        if (!foregroundActive) return
        if (passiveLoop?.isActive == true) return
        passiveLoop = scope.launch {
            // 冷启动时 library.json 还在 IO 线程解码：先等 ready，保证第一次被动
            // 同步拿到完整书单（启动即一次，不因空书架跳过记录拉取）。
            while (!_state.value.ready) delay(200)
            if (!foregroundActive) return@launch
            // 启动前的保存唤醒由下面第一轮一并覆盖；清掉待跑标记，避免紧接着重复跑一轮。
            passiveWake.tryReceive()
            while (foregroundActive) {
                runPassiveSync()
                // 下一轮由「30 秒定时」或「本机保存后的唤醒」先到者触发。
                // CONFLATED 通道保证同一节流窗口内多次保存只合并成一次待跑；
                // 超时后回到循环顶部再跑一轮，等价于原来的固定间隔。
                withTimeoutOrNull(PASSIVE_INTERVAL_MS) { passiveWake.receive() }
            }
        }
    }

    /**
     * 本机保存阅读进度（翻页 / 退出阅读器）后调用：立即插一轮被动同步，
     * 把本机改动推上去并顺带拉回对方设备的新进度。
     *
     * 只在 App 前台生效（后台没有被动循环，唤醒无人消费）；[PASSIVE_WAKE_THROTTLE_MS]
     * 节流：同一窗口内连续翻页只跑一轮，刚跑过一轮也不会为一页再开一次 SMB。
     * 手动「立即同步」/刷新书库不走这里，不受节流影响。
     */
    fun requestImmediatePassiveSync() {
        if (!foregroundActive) return
        if (!settingsStore.settings.isConfigured) return
        if (!passiveWakeThrottle.tryTrigger(SystemClock.elapsedRealtime())) return
        passiveWake.trySend(Unit)
    }

    private fun stopPassiveLoop() {
        passiveLoop?.cancel()
        passiveLoop = null
    }

    private suspend fun runPassiveSync() {
        if (!settingsStore.settings.isConfigured) return
        if (!passiveRunning.compareAndSet(false, true)) return
        // 与手动全量同步共用同一把闸门：拿不到说明全量正在跑，本轮让出，下一轮再试。
        if (!syncRunMutex.tryLock()) {
            passiveRunning.set(false)
            return
        }
        try {
            // 本轮开跑即算节流窗口起点：刚同步完的保存不必立即再来一轮。
            passiveWakeThrottle.markRan(SystemClock.elapsedRealtime())
            _syncStatus.update { it.copy(passiveRunning = true) }
            // 候选必须用「home 应用之前」的书快照比较，否则 lastOpened 已被服务器值覆盖。
            val booksBefore = accessibleBooks()
            syncQueue.pushAllPending(booksBefore)
            syncQueue.syncReadingPlanNow(force = true)
            val home = syncHomeIndexNow()
            val candidates = passivePullCandidates(booksBefore, home.server, PASSIVE_PULL_LIMIT)
            if (candidates.isNotEmpty()) {
                syncQueue.pullRecords(candidates) { bookId, record ->
                    applyRecordToShelf(bookId, record)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Bookself", "前台被动同步失败（下一轮重试）：${e.message}", e)
        } finally {
            try {
                _syncStatus.update { it.copy(passiveRunning = false) }
            } finally {
                passiveRunning.set(false)
                syncRunMutex.unlock()
            }
        }
    }

    /** 设置页修改阅读目标后调用：0.8 秒防抖，连续点 Stepper 只发最后一次。 */
    fun requestReadingPlanSync(force: Boolean = true, delayMs: Long = 800L) {
        planSyncJob?.cancel()
        planSyncJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            syncQueue.syncReadingPlanNow(force)
        }
    }

    /**
     * 页面触发的「立即同步」：由仓库长生命周期 scope 启动（P1-1），
     * 设置页切 Tab / 旋转只取消组合，不会取消正在跑的全量同步。
     */
    fun startFullSync() {
        scope.launch { fullSync() }
    }

    /**
     * 「立即同步」：刷新服务器书库 → 推本机待重试记录 → 阅读计划 → home.json →
     * 拉服务器记录（全量）→ 读取收藏夹。任何一步失败都不阻断后面的步骤，
     * 结果写进 [syncStatus] 供设置页显示。
     *
     * 同一时刻只允许一次；重复点击立即返回「正在同步，请稍候」，不排队。
     * 被取消时（例如仓库 scope 随进程销毁）摘要写「同步已取消」且不更新
     * lastSyncAt，半成品不得冒充一次成功同步。
     */
    suspend fun fullSync(): FullSyncReport {
        val report = FullSyncReport()
        if (!syncRunMutex.tryLock()) {
            report.libraryError = "正在同步，请稍候"
            report.finishedAt = System.currentTimeMillis()
            return report
        }
        // 解锁放在最外层 finally：即使状态更新 / prefs 落盘抛异常，也不会永久占用闸门。
        try {
            runFullSyncLocked(report)
        } finally {
            syncRunMutex.unlock()
        }
        return report
    }

    private suspend fun runFullSyncLocked(report: FullSyncReport) {
        var cancelled = false
        try {
            _syncStatus.update { it.copy(running = true) }
            performFullSync(report)
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (e: Exception) {
            if (report.libraryError == null) {
                report.libraryError = e.message ?: e.javaClass.simpleName
            }
        } finally {
            report.finishedAt = System.currentTimeMillis()
            _syncStatus.update { current ->
                fullSyncStatusAfter(current, report, cancelled, report.finishedAt)
            }
            val (lastSyncAt, lastSummary) =
                fullSyncPrefsAfter(cancelled, report, report.finishedAt)
            val editor = prefs.edit().putString(KEY_LAST_SYNC_SUMMARY, lastSummary)
            if (lastSyncAt != null) editor.putLong(KEY_LAST_SYNC_AT, lastSyncAt)
            editor.apply()
        }
    }

    private suspend fun performFullSync(report: FullSyncReport) {
        val settings = settingsStore.settings
        if (!settings.isConfigured) {
            report.libraryError = "还没有配置服务器"
            report.planMessage = "还没有配置服务器"
            return
        }
        // 1) 服务器书库刷新（同时会重置当前来源的列表状态）。
        refreshRemoteLibrary()
        when (val remote = _state.value.remote) {
            is RemoteState.Loaded -> report.libraryCount = remote.count
            is RemoteState.Failed -> {
                // 离线：书库列表都读不到，不要再逐本读 547 份记录（每份都等超时）。
                report.libraryError = remote.message
                report.planMessage = "离线，未同步"
                return
            }
            else -> {
                report.libraryError = "服务器书库没有完成刷新"
                return
            }
        }

        val books = accessibleBooks()
        // 2) 本机待重试先推：失败保留 pending，自动路径不弹面板。
        val push = syncQueue.pushAllPending(books)
        report.recordsPushed = push.pushed
        report.recordConflicts = push.conflicts
        report.recordsRemainingPending = push.remaining

        // 3) 阅读计划：目标 LWW + 每天每设备 max，失败落 plan/pending。
        val plan = syncQueue.syncReadingPlanNow(force = true)
        report.planSynced = plan.success
        report.planMessage = plan.message

        // 4) home.json：本机快照先写离线镜像，再读服务器合并。
        report.homeSynced = syncHomeIndexNow().completed

        // 5) 阅读记录：全量读服务器（本机有 pending 的书跳过，避免覆盖本机改动）。
        val pull = syncQueue.pullRecords(books) { bookId, record ->
            applyRecordToShelf(bookId, record)
        }
        report.recordsPulled = pull.pulled
        report.recordFailures += pull.failed

        // 6) 收藏夹：整份读取服务器最新列表，失败只影响这一项。
        try {
            report.collectionsCount = ShelfCollectionStore(
                context, smb, settings, settingsStore.passwordFor(settings),
            ).load().size
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report.collectionsError = e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * 最近阅读跨端同步：把「打开时间 + 当时进度」写进服务器
     * `<图书文件夹>/.bookself/home.json`，并在本机 `filesDir/Records/Home/`
     * 留离线镜像。阅读器每翻页都会 markOpened，这里 3 秒防抖合并成一次写入。
     */
    private fun scheduleHomeSync(delayMs: Long = 3_000) {
        homeSyncJob?.cancel()
        val settings = settingsStore.settings
        if (!settings.isConfigured) return
        homeSyncJob = scope.launch {
            delay(delayMs)
            // 再起一个独立协程：下一次翻页只取消计时，不打断正在进行的 SMB 写。
            scope.launch { syncHomeIndex(settings) }
        }
    }

    /**
     * 全量 / 前台被动同步用：取消 3 秒防抖，立即做一次 home.json 推送 + 拉取合并。
     * 返回服务器上读到的原始 home（供「哪些书被另一台设备更新过」筛记录候选）
     * 以及是否完成（离线 / 配置改变时为 false）。
     */
    suspend fun syncHomeIndexNow(): HomeSyncResult {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return HomeSyncResult(null, false)
        return syncHomeIndex(settings)
    }

    private suspend fun syncHomeIndex(settings: ServerSettings): HomeSyncResult = homeSyncMutex.withLock {
        val identity = syncQueue.serverIdentity(settings)
        // 发起后切换了服务器：这份结果作废，绝不写到新服务器。
        if (!settingsStore.settings.isConfigured ||
            syncQueue.serverIdentity(settingsStore.settings) != identity
        ) return@withLock HomeSyncResult(null, false)

        val folder = settings.normalizedFolderPath()
        val password = settingsStore.passwordFor(settings)
        val local = HomeIndex.merged(normalizedHomeIndex(localHomeIndex(settings)), homeIndexFromBooks(identity))
        // 先应用本机镜像：断网 / 服务器慢时首页顺序也不等网络。
        applyHomeIndex(local, identity)
        writeLocalHomeIndex(local, settings)
        // 发布给 UI：这一台的三个分区立刻按本机镜像 + 书架快照成立。
        publishHomeIndex(settings, local)
        val remote: HomeIndex?
        try {
            remote = normalizedHomeIndex(SidecarStore(smb, settings, password).loadHomeIndex())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 离线：只更新本机镜像，下次联网再合并。
            writeLocalHomeIndex(local, settings)
            return@withLock HomeSyncResult(null, false)
        }
        val merged = HomeIndex.merged(local, remote)
        applyHomeIndex(merged, identity)
        writeLocalHomeIndex(merged, settings)
        // 服务器 home.json 才是首页应有内容的记录文件：拉到后整组刷新首页。
        publishHomeIndex(settings, merged)
        if (syncQueue.serverIdentity(settingsStore.settings) != identity) {
            return@withLock HomeSyncResult(remote, false)
        }
        if (remote == null || remote.books != merged.books) {
            try {
                SidecarStore(smb, settings, password).saveHomeIndex(merged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Bookself", "首页记录写入服务器失败，已保留本机镜像", e)
            }
        }
        HomeSyncResult(remote, true)
    }

    /**
     * 旧版 home.json 条目可能用未归一化路径 / 旧 bookKey（只 trim、不补前导 `/`）。
     * 读入后统一按 SMB 归一化路径重算 bookKey：同一本书在两端/新旧版本写出的条目
     * 才会合并成一条，而不是在首页「最近阅读」留下两个永不合并的孤儿。
     */
    private fun normalizedHomeIndex(index: HomeIndex?): HomeIndex? {
        if (index == null) return null
        val books = index.books.map { entry ->
            if (entry.relativePath.isBlank()) return@map entry
            val path = SmbClient.normalizePath(entry.relativePath)
            entry.copy(
                relativePath = path,
                bookKey = SidecarStore.bookKeyForRelativePath(path),
            )
        }
        return index.copy(books = books)
    }

    /** 本机书库里当前服务器的最近阅读快照。 */
    private fun homeIndexFromBooks(identity: String): HomeIndex =
        HomeIndex(1, homeIndexEntriesFromBooks(_state.value.books, identity), isoNow())

    /**
     * 把合并后的首页记录写回当前书架。
     *
     * 阅读位置只接受「比本机更晚打开」的条目，本机刚读过的书不会被另一台设备的
     * 旧记录盖回去；已读完状态独立决胜，只接受「比本机已知状态修改时间更新」的
     * 条目，所以取消已读也能跨端生效，且普通翻页不会把远端更新的完成状态冲掉。
     */
    private fun applyHomeIndex(index: HomeIndex, identity: String) {
        var changed = false
        _state.update { state ->
            val next = state.books.toMutableList()
            var localChanged = false
            for (entry in index.books) {
                val entryPath = entry.relativePath.let {
                    if (it.isBlank()) it else SmbClient.normalizePath(it)
                }
                val at = next.indexOfFirst {
                    it.originResolved == BookOrigin.server &&
                        it.remoteShelfIdentity == identity &&
                        it.remotePath == entryPath
                }
                if (at < 0) continue
                val book = next[at]
                val updated = homeIndexBookAfter(book, entry)
                if (updated != book) {
                    next[at] = updated
                    localChanged = true
                }
            }
            if (!localChanged) {
                state
            } else {
                changed = true
                state.copy(books = sorted(dedupeBooksById(next), state.sortOrder))
            }
        }
        if (changed) {
            save(immediate = true)
        }
    }

    /**
     * 首次加载 / 离线回退：当前激活服务器的首页记录 = 本机离线镜像 + 书架快照合并。
     * 没有镜像、甚至没有 home.json 时也给出书架快照这一份，绝不因为记录文件缺失
     * 就把首页显示成空态。结果同时发布给 UI。
     */
    private fun applyOfflineHomeIndex() {
        val settings = settingsStore.settings
        if (!settings.isConfigured) {
            _state.update { it.copy(homeIndex = null, homeIndexReady = true) }
            return
        }
        val identity = syncQueue.serverIdentity(settings)
        val local = HomeIndex.merged(normalizedHomeIndex(localHomeIndex(settings)), homeIndexFromBooks(identity))
        applyHomeIndex(local, identity)
        publishHomeIndex(settings, local)
    }

    /**
     * 把「当前激活服务器的首页记录」发布给首页。
     * 发起同步后用户又切换了服务器：这份结果直接丢弃，绝不写进新服务器的首页。
     */
    private fun publishHomeIndex(settings: ServerSettings, index: HomeIndex?) {
        if (!settings.isConfigured) {
            _state.update { it.copy(homeIndex = null, homeIndexReady = true) }
            return
        }
        val identity = syncQueue.serverIdentity(settings)
        if (syncQueue.serverIdentity(settingsStore.settings) != identity) return
        _state.update { it.copy(homeIndex = index, homeIndexReady = true) }
    }

    /**
     * 本机书架上的阅读状态刚变了（翻页 / 标记已读完 / 同步回写）：
     * 立刻并进当前服务器的首页记录并发布，首页分区点击即变，不等 3 秒防抖 + SMB 往返。
     * 真正写服务器仍由 [scheduleHomeSync] 负责。
     *
     * 当 [authoritativeBook] 非空（来自 `records/<key>.json` 侧车权威回写）时，
     * 合并后额外覆盖该书在 home 索引里的进度与完成状态，避免 `lastOpened` 相同时
     * `HomeIndex.combine` 按 `progress >` 把权威的 13% 回退成旧的 99%。
     */
    private fun publishLocalHomeIndexChange(authoritativeBook: Book? = null) {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return
        val identity = syncQueue.serverIdentity(settings)
        val merged = HomeIndex.merged(_state.value.homeIndex, homeIndexFromBooks(identity))
        val effective = if (authoritativeBook != null) {
            overlayAuthoritativeHomeProgress(merged, authoritativeBook, identity) ?: merged
        } else {
            merged
        }
        publishHomeIndex(settings, effective)
        if (authoritativeBook != null) {
            writeLocalHomeIndex(effective, settings)
        }
    }

    /**
     * AND-P2-03：首页记录的离线镜像文件名必须和协调器（`Records/SyncMeta/<namespace>`）
     * 用同一套身份：`namespaceKeyForIdentity(serverIdentityFor(settings))`。
     * 旧实现用 `syncNamespaceKey(serverURLText, normalizedFolderPath)`，host 大小写不同 /
     * 目录含 `./..` 时算出的哈希与协调器不一致，离线镜像会落到另一个文件里读不回来。
     */
    private fun localHomeFile(settings: ServerSettings): File =
        File(
            context.filesDir,
            "Records/Home/${namespaceKeyForIdentity(serverIdentityFor(settings))}.json",
        )

    /** 迁移用：旧版（`serverURLText|normalizedFolderPath` 哈希）文件名，只读不写。 */
    private fun legacyLocalHomeFile(settings: ServerSettings): File =
        File(
            context.filesDir,
            "Records/Home/${syncNamespaceKey(settings.serverURLText, settings.normalizedFolderPath())}.json",
        )

    private fun localHomeIndex(settings: ServerSettings): HomeIndex? {
        val file = localHomeFile(settings)
        val legacy = legacyLocalHomeFile(settings)
        // 兼容升级：新文件名还没有内容时读旧文件（同一台服务器，只是身份口径变了）。
        val source = when {
            file.isFile -> file
            legacy.isFile -> legacy
            else -> return null
        }
        return runCatching {
            val text = source.readText()
            if (text.isBlank()) null else json.decodeFromString(HomeIndex.serializer(), text)
        }.getOrNull()
    }

    private fun writeLocalHomeIndex(index: HomeIndex, settings: ServerSettings) {
        runCatching {
            val file = localHomeFile(settings)
            file.parentFile?.mkdirs()
            // 唯一临时名 + 原子替换（固定 `.tmp` 并发写会互相截断）。
            AtomicJsonFile.write(file, json.encodeToString(HomeIndex.serializer(), index))
            // AND-P2-03：新文件写入成功后清掉旧口径文件，避免下次启动读到过期镜像。
            val legacy = legacyLocalHomeFile(settings)
            if (legacy != file && legacy.isFile) runCatching { legacy.delete() }
        }.onFailure { e ->
            Log.e("Bookself", "首页记录离线镜像写入失败：${e.message}", e)
        }
    }

    private fun isoNow(): String = isoFormatter.format(Instant.now())

    /** 「下载到本机」的跨页面状态：离开详情页不取消，重进页面也能看到进度。 */
    enum class DownloadState { IDLE, RUNNING, DONE, FAILED }

    private val _downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, DownloadState>> = _downloadStates.asStateFlow()
    /** 同一本书只允许一个下载任务（连点、重进页面都不会起第二个）。 */
    private val downloadsInFlight = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 用户明确发起的下载：走仓库的长生命周期 scope（Dispatchers.IO），
     * 页面销毁不会取消；结果通过 [downloadStates] 回传，详情页只观察状态。
     * `downloadBook` 里的缓存写入也在 IO 上（不再卡主线程）。
     */
    fun startDownload(book: Book) {
        if (downloadsInFlight.putIfAbsent(book.id, true) != null) return
        _downloadStates.update { it + (book.id to DownloadState.RUNNING) }
        scope.launch {
            // AND-P1-17：取消（进程收尾 / 仓库 scope 关闭）不能被 runCatching 记成下载失败。
            val result = try {
                downloadBook(book)
            } catch (e: Exception) {
                rethrowCancellation(e)
                Result.failure(e)
            }
            downloadsInFlight.remove(book.id)
            val state = if (result.isSuccess) DownloadState.DONE else DownloadState.FAILED
            _downloadStates.update { it + (book.id to state) }
        }
    }

    fun downloadStateOf(bookId: String): DownloadState =
        _downloadStates.value[bookId] ?: DownloadState.IDLE

    /**
     * AND-P1-10（Repo 侧契约）：清空本机图书缓存。
     *
     * - `cache.clear()` 之后磁盘上的书文件已经不存在，
     * - 所以 `_downloadStates` 里所有 `DONE` 必须一起退回 `IDLE`，否则详情页仍显示
     *   「已下载到本机」，用户点开才发现文件没了（只能靠下载失败才发现）。
     * - 进行中的 `RUNNING` 不动：它们的任务还在跑，结束时会自己写回 DONE/FAILED。
     *
     * 只使用 BookCache 现有 API（不依赖 WS-A 新增的 `BookCache.generation`）。
     */
    fun clearBookCache() {
        scope.launch { clearBookCacheNow() }
    }

    /**
     * 与 [clearBookCache] 相同，但由调用方等待清空完成 —— 设置页需要在删完之后
     * 立刻刷新「已用空间」，否则读到的是清除前的用量。
     */
    suspend fun clearBookCacheNow() {
        try {
            withContext(Dispatchers.IO) { cache.clear() }
        } catch (e: Exception) {
            rethrowCancellation(e)
            Log.e("Bookself", "清空图书缓存失败", e)
            return
        }
        // 磁盘文件已删除：DONE（含旧缓存命中）一律清掉，RUNNING 保持原状。
        _downloadStates.update { states ->
            states.mapValues { (_, state) ->
                if (state == DownloadState.DONE) DownloadState.IDLE else state
            }.filterValues { it != DownloadState.IDLE }
        }
    }

    suspend fun downloadBook(book: Book): Result<File> {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return Result.failure(IllegalStateException("服务器未配置"))
        val remotePath = book.remotePath ?: return Result.failure(IllegalStateException("这本书不在服务器上"))
        return try {
            val library = RemoteLibrary(smb, settings, settingsStore.password, settings.normalizedFolderPath())
            val entry = RemoteEntry(
                name = remotePath.substringAfterLast('/'),
                path = remotePath,
                isDirectory = false,
                size = book.remoteSize ?: 0,
            )
            val file = library.download(entry, cache)
            parser.invalidate(book)
            val cover = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                CoverStore.makeCover(context, book, parser)
            }
            // 只改封面字段：下载/抽封面期间 applyRecordToShelf / applyHomeIndex 可能
            // 已经把这本书的进度刷新了，用调用方的旧快照整条 update 会把刚同步到的
            // 进度（progress/currentPage/lastOpened/isFinished）覆盖回去。
            updateCoverName(book.id, cover)
            Result.success(file)
        } catch (e: CancellationException) {
            // 取消（仓库 scope/页面随进程收尾）不是下载失败：保持取消语义，
            // 不把「已取消」记成一次失败让人以为网络坏了。
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureCovers() {
        for (book in _state.value.books) {
            val coverExists = book.coverName != null && CoverStore.coverFileExists(context, book.coverName)
            val hasLocalFile = parser.fileFor(book, touch = false) != null
            if (!CoverStore.needsCoverExtraction(book.coverName, coverExists, hasLocalFile)) continue
            val name = CoverStore.makeCover(context, book, parser) ?: continue
            updateCoverName(book.id, name)
        }
    }

    // MARK: - 服务器书的真实封面（按需拉取）

    /**
     * 列表/详情把「当前可见的服务器书」交给它：缺封面的按需拉取，成功后写回书架。
     * 只对可见项调用（而不是书库一刷新就抓 279 本），一本约 3 次 range 读。
     */
    fun requestRemoteCovers(books: List<Book>, limit: Int = 24) {
        val settings = settingsStore.settings
        if (!settings.isConfigured) return
        var started = 0
        for (book in books) {
            if (started >= limit) break
            if (book.originResolved != BookOrigin.server) continue
            if (book.remotePath.isNullOrBlank()) continue
            if (book.coverName != null && CoverStore.coverFileExists(context, book.coverName)) continue
            if (coverRequestsInFlight.putIfAbsent(book.id, true) != null) continue
            started += 1
            scope.launch {
                try {
                    val name = fetchRemoteCover(book, settings)
                    if (name != null) updateCoverName(book.id, name)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 断网 / 权限 / 坏 EPUB：保持生成封面，不打断列表。
                    Log.w("Bookself", "拉取服务器封面失败：${book.title}", e)
                } finally {
                    coverRequestsInFlight.remove(book.id)
                }
            }
        }
    }

    /**
     * 服务器书作者补全：旧版从 SMB 目录建书时把作者写死成「家庭服务器」，这里只
     * range 读远端 EPUB 的 OPF（不下载整本）解析 dc:creator。断网 / 坏文件 / 未配置
     * 一律静默跳过，下次刷新或启动再试；成功结果凑成一批，只保存一次。
     * PDF 不补（需要整本，和封面同一条规则）。
     */
    private suspend fun ensureRemoteAuthors() {
        if (!authorFillRunning.compareAndSet(false, true)) return
        try {
            val candidates = _state.value.books.filter { book ->
                book.originResolved == BookOrigin.server &&
                    book.format == BookFormat.epub &&
                    !book.remotePath.isNullOrBlank() &&
                    needsRealAuthor(book.author)
            }
            if (candidates.isEmpty()) return
            val found = LinkedHashMap<String, String>()
            var consecutiveErrors = 0
            for (book in candidates) {
                val author = try {
                    fetchRemoteAuthor(book)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Bookself", "补全服务器书作者失败：${book.title}", e)
                    consecutiveErrors += 1
                    // 连续失败多半是断网 / 服务器没开机：立刻收手，别逐本等超时。
                    if (consecutiveErrors >= 3) break
                    continue
                }
                consecutiveErrors = 0
                // OPF 里写的是「家庭服务器」也只当占位，不写回。
                if (author != null && !needsRealAuthor(author)) found[book.id] = author
            }
            if (found.isEmpty()) return
            var changed = false
            _state.update { current ->
                val next = current.books.map { book ->
                    val author = found[book.id] ?: return@map book
                    if (book.author == author) return@map book
                    changed = true
                    book.copy(author = author)
                }
                if (!changed) current else current.copy(books = sorted(next, current.sortOrder))
            }
            if (changed) save(immediate = true)
        } finally {
            authorFillRunning.set(false)
        }
    }

    /** 书所属服务器的配置：身份匹配 profile；旧数据没有身份才回退当前配置。 */
    private fun settingsForShelfAuthor(book: Book): ServerSettings? {
        val identity = book.remoteShelfIdentity
        if (identity.isNullOrBlank()) {
            return settingsStore.settings.takeIf { it.isConfigured }
        }
        return settingsStore.profiles.firstOrNull { serverIdentityFor(it) == identity }
    }

    /** 单本服务器 EPUB 的作者：只 range 读 OPF；未配置 / 身份失配时返回 null。 */
    private suspend fun fetchRemoteAuthor(book: Book): String? {
        val path = book.remotePath ?: return null
        val settings = settingsForShelfAuthor(book) ?: return null
        if (!settings.isConfigured) return null
        val password = settingsStore.passwordFor(settings)
        return RemoteCoverExtractor.authorOf(SmbByteRangeSource(smb, settings, password, path))
    }

    /**
     * 远端封面：
     * 1. 先看 `BookCache/Covers`（key = 相对路径、由 BookCache 自动带上服务端身份
     *    `smb://host:port/share/folder`，与书体缓存同一套 LRU）；
     * 2. 没有就用 range 读从 SMB 上的 EPUB 抽封面（不下载整本），压成 JPEG 后写回
     *    BookCache 与 `filesDir/Covers/<bookID>.jpg`（界面读它）。
     */
    private suspend fun fetchRemoteCover(book: Book, settings: ServerSettings): String? {
        val remotePath = book.remotePath?.takeIf { it.isNotBlank() } ?: return null
        // AND-P1-11：密码必须按「这本书所属的 profile」取，不能用当前激活配置的密码——
        // 切 profile 期间排队中的封面请求会把新服务器密码发到旧服务器。
        val password = settingsStore.passwordFor(settings)
        // 请求前校验：这份 settings 仍对应一个真实 profile（或当前配置），否则放弃。
        if (serverIdentityFor(settings) != serverIdentityFor(settingsStore.settings) &&
            settingsStore.profiles.none { serverIdentityFor(it) == serverIdentityFor(settings) }
        ) {
            return null
        }
        val cached = runCatching { cache.cachedFile(remotePath, "jpg") }.getOrNull()
        val bytes = cached?.let { runCatching { it.readBytes() }.getOrNull() } ?: run {
            // PDF 需要整本解析（与 iOS 一致：只在 BookCache 命中后由 CoverStore 渲染首页）。
            if (book.format != BookFormat.epub) return null
            val source = SmbByteRangeSource(smb, settings, password, remotePath)
            val raw = RemoteCoverExtractor.coverBytes(source) ?: return null
            val jpeg = normalizeCoverJpeg(raw) ?: return null
            runCatching { cache.store(jpeg, remotePath, "jpg") }
            jpeg
        }
        return CoverStore.saveCoverBytes(context, book.id, bytes)
    }

    /** 封面统一缩到最长边 1400px、JPEG 0.86（iOS `normalizedForCover` 同参数）。 */
    private fun normalizeCoverJpeg(raw: ByteArray): ByteArray? {
        val bitmap = runCatching {
            android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }.getOrNull() ?: return null
        val maxPixel = 1400
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest > maxPixel) {
            val ratio = maxPixel.toFloat() / longest
            runCatching {
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * ratio).toInt().coerceAtLeast(1),
                    (bitmap.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            }.getOrNull() ?: bitmap
        } else {
            bitmap
        }
        val out = java.io.ByteArrayOutputStream()
        val ok = runCatching {
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, out)
        }.getOrDefault(false)
        if (scaled !== bitmap) scaled.recycle()
        bitmap.recycle()
        return if (ok && out.size() > 0) out.toByteArray() else null
    }

    /** Load/save a book's record through the router (server vs local). */
    suspend fun loadRecord(book: Book): BookRecord? = records.load(book).record

    suspend fun saveRecord(book: Book, record: BookRecord): Boolean = records.save(book, record)

    /**
     * 阅读器日常保存。服务器书不再直写 SMB，而是进入协调器的长期队列：先落本机
     * 镜像（组合销毁/被杀进程都不丢），再按书串行、防抖合并成远端写入；断网失败
     * 由 `BookRecordSyncer` 落 `PendingEdit`，恢复后重试。
     * `flush` 用于退出/退到后台——立即同步，不等防抖。
     */
    fun saveRecordAsync(book: Book, record: BookRecord, flush: Boolean = false) {
        // 服务器书一律进协调器：它按「书所属 profile」的命名空间落本机镜像；
        // 当前 server 不是这本书的 profile 时只写镜像并标记未同步，绝不再静默丢弃。
        if (book.originResolved == BookOrigin.server && !book.remotePath.isNullOrBlank()) {
            syncQueue.enqueueSave(book, record, flush)
            return
        }
        if (flush) {
            // 退出 / 退后台的最后一次保存。
            // AND-P1-12：不再 `runBlocking` 阻塞主线程——IO 互斥锁被别的写占用时，
            // onStop 会直接卡住 UI 乃至 ANR。改用进程级 NonCancellable 任务顺序落盘：
            // 记录很小，仓库 scope 是进程级（不会随页面销毁取消），取消也不会中断这次写。
            scope.launch(NonCancellable) {
                recordSaveMutex.withLock {
                    val written = try {
                        records.save(book, record)
                    } catch (e: Exception) {
                        rethrowCancellation(e)
                        false
                    }
                    if (!written) markLocalWriteFailed(book.id)
                }
            }
            return
        }
        scope.launch {
            recordSaveMutex.withLock {
                val written = try {
                    records.save(book, record)
                } catch (e: Exception) {
                    rethrowCancellation(e)
                    false
                }
                if (!written) markLocalWriteFailed(book.id)
            }
        }
    }

    /** 本机记录写入失败不能只落 logcat：置与同步失败同一枚提示位，开书时可见。 */
    private fun markLocalWriteFailed(bookId: String) {
        prefs.edit().putBoolean("bookself.reader.syncFailed.$bookId", true).apply()
    }

    // MARK: - Record sync (long-lived queue / manual)

    val recordSync: StateFlow<Map<String, RecordSyncUi>> get() = syncQueue.ui

    fun syncStateOf(bookId: String): RecordSyncUi? = syncQueue.stateOf(bookId)

    /** 卡片菜单「同步阅读记录」：不阻塞调用方线程，结果同时写回 `recordSync`。 */
    suspend fun syncRecordNow(book: Book): SyncOutcome = syncQueue.syncNow(book)

    /** 冲突弹窗里选定保留本机或服务器进度；集合（书签/笔记/标注）始终并集。 */
    suspend fun resolveRecordConflict(book: Book, choice: ConflictChoice): SyncOutcome =
        syncQueue.syncNow(book, choice)

    /**
     * 打开服务器书前：读一次服务器记录并决定本次阅读的起点。
     *
     * 服务器有记录 → 以服务器进度为准（本机集合并集，**不写远端 `records/<key>.json`**；
     * 但书架进度变化仍可能经 `scheduleHomeSync` 在 3 秒后写远端 `home.json`）；
     * 服务器没有记录 → 本机是唯一副本，沿用原同步路径把它推上去；
     * 连不上 → 本机记录兜底。服务器记录是墓碑空文件时不首推复活。
     *
     * P1-1：整个「读服务器记录」被 [OPEN_RECORD_DEADLINE_MS] 限时。NAS 睡眠 / 断网 /
     * 路由换网段时，smbj 的阻塞读最多能拖满 30s 连接 + 60s 读超时，期间阅读器一直停在
     * 「加载中」——兜底代码只写在 `catch` 里，而这类等待根本不会抛异常。超时/失败后直接
     * 拿本机镜像开书并返回 [SyncOutcome.Pending]（阅读器据此提示「连不上服务器，显示本机
     * 保存的阅读进度」），不再让网络质量决定能不能读书。
     *
     * 超时后协程仍在 [scope] 上跑完（见 [runWithinDeadline]），它会照常采纳服务器记录、
     * 写镜像/基线；那次结果不参与本次开书显示，但下一次开书就是服务器进度。
     */
    suspend fun prepareRecordOnOpen(book: Book): SyncOutcome? {
        val outcome = runWithinDeadline(scope, OPEN_RECORD_DEADLINE_MS) {
            syncQueue.prepareOnOpen(book)
        }
        return when (outcome) {
            is DeadlineOutcome.Done -> outcome.value
            is DeadlineOutcome.Failed -> {
                logOpenRecordFailure(book, outcome.error)
                localRecordForOpen(book, "连不上服务器，显示本机保存的阅读进度")
            }
            DeadlineOutcome.TimedOut -> {
                logOpenRecordFailure(book, null)
                localRecordForOpen(book, "连接服务器超时，显示本机保存的阅读进度")
            }
        }
    }

    /**
     * 开书兜底分支（`prepareRecordOnOpen` 返回 null 时）也要限时：ReaderScreen 会再走一次
     * `records.load(book)`，那同样是 SMB 读。超时返回 null，调用方据此退回本机镜像并提示。
     */
    suspend fun loadRecordForOpen(book: Book): RecordRouter.LoadResult? =
        when (val outcome = runWithinDeadline(scope, OPEN_RECORD_DEADLINE_MS) { records.load(book) }) {
            is DeadlineOutcome.Done -> outcome.value
            else -> null
        }

    /** 超时/失败只留日志：开书要的是「快」，不是把错误抛到 UI。 */
    private fun logOpenRecordFailure(book: Book, error: Throwable?) {
        android.util.Log.w(
            "Bookself",
            "开书读取服务器记录超过 ${OPEN_RECORD_DEADLINE_MS}ms，改用本机记录：${book.title}" +
                (error?.let { "（${it.message}）" } ?: ""),
            error,
        )
    }

    /**
     * 无网络情况下的开书记录：本机镜像（含升级前写在 Records 的回退记录）。
     *
     * 用 [SyncOutcome.Pending] 而不是 null：null 会让阅读器再走一次 `records.load`（又一次
     * SMB 等待），`Pending` 的语义正好是「这份进度只在本机」，阅读器据此弹一次离线提示。
     */
    private fun localRecordForOpen(book: Book, reason: String): SyncOutcome? {
        val local = runCatching { syncQueue.localMirror(book) }.getOrNull() ?: return null
        if (!hasRecordBody(local)) return null
        return SyncOutcome.Pending(local, reason)
    }

    /** 本机记录是否有可供展示的内容（与协调器 `hasBody` 同口径：全是空集合 + 0% 不算）。 */
    private fun hasRecordBody(record: BookRecord): Boolean =
        record.progress > 0.0 ||
            record.page != null ||
            record.locator != null ||
            record.bookmarks.isNotEmpty() ||
            record.notes.isNotEmpty() ||
            record.highlights.isNotEmpty() ||
            record.pdfMarks.isNotEmpty()

    fun localRecordMirror(book: Book): BookRecord? = syncQueue.localMirror(book)

    /**
     * 同步得到较新的标量（进度/页码）后回写书架，列表不再落后于侧车。
     * 与用户操作并发：整个「查找 + 比较 + 替换」在 StateFlow 的 CAS 循环里完成。
     */
    private fun applyRecordToShelf(bookId: String, record: BookRecord) {
        var changed = false
        var updatedBook: Book? = null
        _state.update { current ->
            val index = current.books.indexOfFirst { it.id == bookId }
            if (index < 0) return@update current
            val book = current.books[index]
            val updated = shelfBookAfterRecord(book, record)
            if (updated == book) return@update current
            changed = true
            updatedBook = updated
            val next = current.books.toMutableList()
            next[index] = updated
            current.copy(books = sorted(next, current.sortOrder))
        }
        if (!changed) return
        save()
        // 跨端拉到更新的进度后，首页记录也要跟进：用侧车权威进度覆盖同 lastOpened 的旧条目，
        // 避免 HomeIndex.combine 在同刻 lastOpened 下按 progress > 把 13% 回退成 99%。
        publishLocalHomeIndexChange(authoritativeBook = updatedBook)
        scheduleHomeSync()
    }

    fun consumeSyncFailedFlag(bookId: String): Boolean {
        val key = "bookself.reader.syncFailed.$bookId"
        val failed = prefs.getBoolean(key, false)
        if (failed) prefs.edit().putBoolean(key, false).apply()
        return failed
    }

    companion object {
        private const val KEY_LAST_REMOTE_FOLDER = "bookself.lastRemoteFolderPath"
        private const val KEY_LAST_REMOTE_ENDPOINT = "bookself.lastRemoteEndpoint"
        private const val KEY_SORT_ORDER = "bookself.sortOrder"
        private const val KEY_LIBRARY_SOURCE = "bookself.library.source"
        private const val KEY_LAST_SYNC_AT = "bookself.sync.lastFullSyncAt"
        private const val KEY_LAST_SYNC_SUMMARY = "bookself.sync.lastFullSyncSummary"
        /** 前台被动同步间隔：30 秒（需求：原 180 秒被动刷新太慢）。 */
        internal const val PASSIVE_INTERVAL_MS = 30_000L
        /** 保存后立即唤醒的最小间隔：同一窗口内多次翻页只插一轮。 */
        internal const val PASSIVE_WAKE_THROTTLE_MS = 15_000L
        /** 被动拉取一轮最多读多少本记录，避免后台 SMB 一直忙。 */
        private const val PASSIVE_PULL_LIMIT = 10
    }
}

/**
 * 收藏夹删除后的 UI 状态迁移（纯逻辑，仓库与 JVM 单测共用）：
 * 列表替换为剩余收藏夹；若被删的是当前选中项，选择置空——界面自然回到「全部」。
 */
internal fun collectionStateAfterDelete(
    state: LibraryRepository.CollectionUiState,
    remaining: List<ShelfCollection>,
    deletedId: String,
): LibraryRepository.CollectionUiState = state.copy(
    collections = remaining,
    busy = false,
    error = null,
    created = false,
    selectedCollectionId = state.selectedCollectionId?.takeIf { selected ->
        remaining.any { it.id == selected }
    },
    renamedId = null,
    deletedId = deletedId,
)

/**
 * 收藏夹重命名后的 UI 状态迁移：列表即时换成新名称，选中项保持
 * （收藏夹 id 与成员不变，筛选结果不受影响）。
 */
internal fun collectionStateAfterRename(
    state: LibraryRepository.CollectionUiState,
    remaining: List<ShelfCollection>,
    renamedId: String,
): LibraryRepository.CollectionUiState = state.copy(
    collections = remaining,
    busy = false,
    error = null,
    created = false,
    selectedCollectionId = state.selectedCollectionId?.takeIf { selected ->
        remaining.any { it.id == selected }
    },
    renamedId = renamedId,
    deletedId = null,
)

/**
 * 「本机保存阅读进度后立即插一轮被动同步」的节流闸门（纯逻辑，时间由调用方传入）。
 *
 * 翻页会连续保存：同一窗口内只放行一次唤醒，避免每一页都跑一轮 SMB 往返。
 * 被动循环自己的定时轮也用 [markRan] 记窗口起点——刚同步过就不必为一页再来一轮。
 */
internal class PassiveWakeThrottle(private val windowMs: Long) {
    private var lastAtMs: Long? = null

    /** 请求一次唤醒；窗口内（含连续多次保存）返回 false，调用方丢弃即可。 */
    @Synchronized
    fun tryTrigger(nowMs: Long): Boolean {
        val last = lastAtMs
        // 时钟回拨（nowMs < last；elapsedRealtime 正常不会发生）视为窗口外并重新起算，
        // 避免一次时间异常后永久不再唤醒。
        if (last != null && nowMs >= last && nowMs - last < windowMs) return false
        lastAtMs = nowMs
        return true
    }

    /** 被动循环每轮实际开跑时记一次，作为节流窗口起点。 */
    @Synchronized
    fun markRan(nowMs: Long) {
        lastAtMs = nowMs
    }
}

/**
 * 服务器书架按 `remotePath` 建索引，重复路径保留**先出现**的一条，对齐 iOS
 * `Dictionary(_:uniquingKeysWith:)`。Kotlin 的 firstOrNull 本来不会崩，但统一成
 * 同一规则后，重复路径不会在刷新结果里产生两条同 id 的服务器书。
 */
internal fun indexServerBooksByPath(books: List<Book>): Map<String, Book> {
    val byPath = LinkedHashMap<String, Book>()
    for (book in books) {
        val path = book.remotePath ?: continue
        if (!byPath.containsKey(path)) byPath[path] = book
    }
    return byPath
}

/**
 * P2-20：把 SMB 服务器文件的最后写入时间（epoch 毫秒）转换成 iOS 的 RefDate
 * 编码（2001-01-01 起的秒数）。偏移量从 [RefDate.toMillis] 取，不硬编码常量。
 * `modified` 为 null（服务器没返回时间）时回退到当前时间，不崩。
 */
internal fun refDateFromServerModified(
    modifiedEpochMillis: Long?,
    nowRefSeconds: Double = RefDate.now(),
): Double {
    if (modifiedEpochMillis == null) return nowRefSeconds
    val offsetSeconds = RefDate.toMillis(0.0) / 1000.0
    return modifiedEpochMillis / 1000.0 - offsetSeconds
}

/**
 * 服务器书 dateAdded 的口径（对齐 iOS `LibraryStore`）：只有**新书**且 mtime
 * 非 nil 时才用文件时间；已有书一律保留旧 dateAdded，避免每次刷新把
 * 「加入日期」改成文件修改时间。
 */
internal fun serverDateAdded(previous: Book?, modifiedEpochMillis: Long?): Double =
    previous?.dateAdded ?: refDateFromServerModified(modifiedEpochMillis)

/** 翻页落盘合并窗口：内存状态即时更新，磁盘最多约每 300ms 一次。 */
private const val LIBRARY_SAVE_DEBOUNCE_MS = 300L

/**
 * 单文件原子写：同一路径的并发调用在进程内串行，每次写都用**唯一**临时文件，
 * 写完直接 rename 覆盖目标；绝不先删目标。写失败只清理临时文件，旧文件保持完整。
 *
 * 固定临时名（`xxx.tmp`）在并发写时会互相截断，rename 后可能把半份 JSON 变成
 * `library.json` / 镜像文件——这是数据损坏的根因，故临时名必须每次唯一。
 */
internal object AtomicJsonFile {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun write(file: File, text: String) {
        val lock = locks.computeIfAbsent(file.absolutePath) { Any() }
        synchronized(lock) {
            file.parentFile?.mkdirs()
            val temp = File.createTempFile(file.name + ".", ".tmp", file.parentFile)
            try {
                temp.writeText(text)
                try {
                    Files.move(
                        temp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    // 文件系统不支持原子移动（或个别实现抛 UnsupportedOperation）时
                    // 退回普通替换；仍然不删除目标，旧文件在失败时保持完整。
                    Files.move(
                        temp.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }
}

/**
 * 在 IO 协程里合并/串行落盘。`requestSave` 只投递信号并立即返回（主线程安全），
 * 真正的 encode + 写文件在构造时给定的 scope（LibraryRepository 的 Dispatchers.IO）上执行。
 * 连续翻页的多个请求在 debounce 窗口内只产生一次写；结构变化用 `immediate=true`
 * 跳过等待，但仍与正在进行的写串行（同一个单消费者协程）。
 */
internal class DebouncedFileSaver(
    private val file: File,
    private val scope: CoroutineScope,
    private val debounceMs: Long,
    private val encode: () -> String,
) {
    private val signal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var immediate = false

    init {
        scope.launch { drain() }
    }

    fun requestSave(immediate: Boolean = false) {
        if (immediate) this.immediate = true
        signal.trySend(Unit)
    }

    private suspend fun drain() {
        for (ignored in signal) {
            if (!immediate) delay(debounceMs)
            immediate = false
            // 等待期间到达的请求已经合并；这里再清空一次，避免紧接着重复写。
            while (signal.tryReceive().isSuccess) Unit
            val text = try {
                encode()
            } catch (e: Exception) {
                Log.e("Bookself", "书库序列化失败，保留磁盘上的旧版本", e)
                continue
            }
            try {
                AtomicJsonFile.write(file, text)
            } catch (e: Exception) {
                Log.e("Bookself", "library.json 写入失败", e)
            }
        }
    }
}

/**
 * 按 (服务器身份, remotePath) 归并重复的服务器书。
 *
 * 旧版本给同一个文件可能写过两条记录（未归一化的 `x.epub` + refresh 写出的
 * `/x.epub`）。路径归一化后两条会得到同一个 id：`LazyColumn` 的 key 重复直接崩在
 * 书库页，`update(book)` 也只会改到第一条。归并保留 lastOpened 较新的一条，
 * 标量取较新、集合/封面/收藏取非空。
 */
internal fun dedupeServerBooks(books: List<Book>, fallbackIdentity: String?): List<Book> {
    val out = LinkedHashMap<String, Book>()
    for (book in books) {
        if (book.originResolved != BookOrigin.server) {
            out["local:${book.id}"] = book
            continue
        }
        val identity = book.remoteShelfIdentity ?: fallbackIdentity ?: ""
        val key = "$identity\u0000${book.remotePath.orEmpty()}"
        val prev = out[key]
        out[key] = if (prev == null) book else richerOf(prev, book)
    }
    return out.values.toList()
}

/**
 * 书架全局按 `book.id` 去重：任何路径（加载、迁移、导入、刷新）产出的列表都必须
 * 保证 `book.id` 唯一，避免 Compose `LazyVerticalGrid` / `LazyColumn` / `LazyRow`
 * 因重复 `key` 直接抛出 `IllegalArgumentException: Key ... was already used` 闪退。
 * 冲突时通过 [richerOf] 保留进度/封面/元数据更完整的一条。
 */
internal fun dedupeBooksById(books: List<Book>): List<Book> {
    if (books.size <= 1) return books
    val out = LinkedHashMap<String, Book>(books.size)
    for (book in books) {
        val prev = out[book.id]
        out[book.id] = if (prev == null) book else richerOf(prev, book)
    }
    return out.values.toList()
}

private fun finiteOrderKey(value: Double?): Double =
    value?.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY

/**
 * 书架纯排序函数：
 * - `RECENT` / `ADDED`：过滤 `Double.NaN` / `±Infinity`，避免违反 TimSort 严格弱序契约；
 * - `TITLE` / `AUTHOR`：按需获取 `Collator(Locale.CHINA)` 并预先为每本书生成 [CollationKey]，
 *   一方面将 `O(N log N)` 次 ICU 比较降为 `O(N)` 次 key 构建 + 字节比较，另一方面彻底规避
 *   某些 ROM / ICU 版本下 `Collator.compare` 在特殊 Unicode 字符上偶发非传递导致的
 *   `IllegalArgumentException: Comparison method violates its general contract!` 闪退；
 *   若 `Collator` 不可用则降级为大小写不敏感字典序。
 */
internal fun sortBooks(books: List<Book>, order: BookSortOrder): List<Book> {
    if (books.size <= 1) return books
    return when (order) {
        BookSortOrder.RECENT -> books.sortedWith(
            compareByDescending<Book> { finiteOrderKey(it.lastOpened) }.thenBy { it.id }
        )
        BookSortOrder.ADDED -> books.sortedWith(
            compareByDescending<Book> { finiteOrderKey(it.dateAdded) }.thenBy { it.id }
        )
        BookSortOrder.TITLE -> sortByLocalizedText(
            books = books,
            selector = { it.title },
            tieBreaker = compareBy { it.id },
        )
        BookSortOrder.AUTHOR -> sortByLocalizedText(
            books = books,
            selector = { it.author },
            tieBreaker = compareBy<Book> { finiteOrderKey(it.dateAdded) }.thenBy { it.id },
        )
    }
}

private fun sortByLocalizedText(
    books: List<Book>,
    selector: (Book) -> String,
    tieBreaker: Comparator<Book>,
): List<Book> {
    val collator = runCatching { Collator.getInstance(Locale.CHINA) }.getOrNull()
    if (collator != null) {
        val keyed = runCatching {
            books.map { book -> book to collator.getCollationKey(selector(book)) }
        }.getOrNull()
        if (keyed != null) {
            return keyed.sortedWith(
                Comparator<Pair<Book, CollationKey>> { a, b ->
                    val cmp = a.second.compareTo(b.second)
                    if (cmp != 0) cmp else tieBreaker.compare(a.first, b.first)
                }
            ).map { it.first }
        }
    }
    return books.sortedWith(
        compareBy<Book, String>(String.CASE_INSENSITIVE_ORDER) { selector(it) }
            .then(tieBreaker)
    )
}

/**
 * 纯函数版的导入归并：将新导入的本机书（及可选的已上传服务器转换表）并入现有书架，
 * 最后再做一次 [dedupeBooksById]，保证批量导入重复文件或与并发刷新交错时永不产生重复 id。
 */
internal fun mergeImportedBooks(
    existing: List<Book>,
    imported: List<Book>,
    converted: Map<String, Book> = emptyMap(),
): List<Book> {
    val current = existing.toMutableList()
    for (source in imported) {
        val server = converted[source.id]
        if (server == null) {
            upsertLocalImportedBook(current, source)
        } else {
            upsertConvertedImportedBook(current, source, server)
        }
    }
    return dedupeBooksById(current)
}

private fun upsertLocalImportedBook(current: MutableList<Book>, incoming: Book) {
    val index = current.indexOfFirst { it.id == incoming.id }
    if (index < 0) {
        current.add(incoming)
        return
    }
    val old = current[index]
    current[index] = incoming.copy(
        fileName = old.fileName ?: incoming.fileName,
        progress = old.progress,
        pageCount = old.pageCount,
        currentPage = old.currentPage,
        lastOpened = old.lastOpened,
        isFinished = old.isFinished,
        progressBeforeFinish = old.progressBeforeFinish,
        finishedUpdatedAt = old.finishedUpdatedAt,
        collection = old.collection,
        coverName = old.coverName ?: incoming.coverName,
        blurb = old.blurb.ifEmpty { incoming.blurb },
    )
}

private fun upsertConvertedImportedBook(
    current: MutableList<Book>,
    localImported: Book,
    server: Book,
) {
    val localOld = current.firstOrNull { it.id == localImported.id }
    if (localOld != null && localOld.id != server.id) {
        current.removeAll { it.id == localImported.id }
    }
    var index = current.indexOfFirst { it.id == server.id }
    if (index < 0) {
        index = current.indexOfFirst { candidate ->
            candidate.originResolved == BookOrigin.server &&
                candidate.remoteShelfIdentity == server.remoteShelfIdentity &&
                candidate.remotePath == server.remotePath
        }
    }
    val existing = if (index >= 0) current[index] else null
    val merged = mergeImportedServerBook(server, existing, localOld)
    if (index >= 0) current[index] = merged else current.add(merged)
}

/**
 * 「标记已读完」的纯状态迁移，[LibraryRepository.markFinished] 与
 * [LibraryRepository.toggleFinished] 共用：
 *  - 已读完：原样返回（同一对象），保证重复调用幂等、不覆盖完成时间与旧进度；
 *  - 未读完：记住完成前的真实进度、进度置 1.0、写完成时间。
 *
 * [previousProgress] 是末页自动完成前「上一页」的进度：阅读器先写
 * `markOpened(progress = 1.0)` 再自动完成，只读当前 `book.progress` 会拿到 1.0。
 * 快照只接受 `0..<1`：1.0 作为「完成前位置」没有意义，恢复它等于取消后仍显示 100%。
 */
internal fun finishedBookState(book: Book, stamp: Double, previousProgress: Double? = null): Book {
    // 只按裸标志幂等；旧数据 100% + false 由 UI/取消口径处理（toggleFinished 走取消分支）。
    // 显式 previousProgress 是末页自动完成的信号：此时 progress 已先写成 1.0，仍要落快照。
    if (book.isFinished || (previousProgress == null && book.isFinishedResolved)) return book
    val snapshot = previousProgress ?: book.progress
    return book.copy(
        isFinished = true,
        progressBeforeFinish = snapshot.takeIf { it.isFinite() && it >= 0.0 && it < 1.0 },
        progress = 1.0,
        finishedUpdatedAt = stamp,
    )
}

/**
 * 取消已读完时恢复的阅读进度（与 iOS `LibraryStore.restoredProgress` 同口径）：
 *  - 远端取消条目自带的真实 <1 位置优先（`remoteProgress`，另一端「标记为未读」时
 *    写下的位置就是它；先看它才不会被本机的旧快照 / 旧进度盖掉）；
 *  - 完成前快照只接受 `0..<1`，1.0（在末页自动完成留下的无效快照）一律不用；
 *  - 否则退回取消前的进度（本机自己的 <1 进度）；
 *  - 再不行退回 **0**（iOS 已明确废弃 99% 兜底：点「标记为未读」反而比直接打开更
 *    接近书末，而且 0.99 会被发布进 home.json 反向污染对端）。
 */
internal fun restoredProgressAfterCancel(
    snapshot: Double?,
    fallback: Double,
    remoteProgress: Double? = null,
): Double {
    if (remoteProgress != null && remoteProgress.isFinite() &&
        remoteProgress >= 0.0 && remoteProgress < 1.0
    ) {
        return remoteProgress
    }
    if (snapshot != null && snapshot.isFinite() && snapshot >= 0.0 && snapshot < 1.0) return snapshot
    if (fallback.isFinite() && fallback >= 0.0 && fallback < 1.0) return fallback
    return 0.0
}

/**
 * 点击「标记已读完 / 标记为未读」的状态迁移：分支只看与 UI 同口径的
 * [Book.isFinishedResolved]，`progress = 1.0 && isFinished = false` 的旧数据也会
 * 一次点击就走取消分支，不会先执行无效的「标记已读完」并清掉恢复快照。
 */
internal fun toggledFinishedBookState(book: Book, stamp: Double): Book =
    if (book.isFinishedResolved) cancelFinishedBookState(book, stamp)
    else finishedBookState(book, stamp)

/** 「取消已读完」的书架状态迁移：取消时间戳独立落盘，不依赖恢复出来的进度标量。 */
internal fun cancelFinishedBookState(book: Book, stamp: Double): Book = book.copy(
    isFinished = false,
    progress = restoredProgressAfterCancel(book.progressBeforeFinish, book.progress),
    progressBeforeFinish = null,
    finishedUpdatedAt = stamp,
)

/**
 * 载入书架时的 100% 归一（`progress >= 1` 一律已读完，唯一排除 0 页且从未打开）。
 *
 * 同时清掉无效的 1.0 完成前快照，避免它在取消时被当成可恢复位置。
 */
internal fun normalizeShelfFinished(books: List<Book>): List<Book> = books.map { book ->
    if (!book.isFinished && normalizedFinished(false, book.progress, book.pageCount, book.lastOpened)) {
        book.copy(
            isFinished = true,
            progressBeforeFinish = book.progressBeforeFinish
                ?.takeIf { it.isFinite() && it >= 0.0 && it < 1.0 },
        )
    } else book
}

/**
 * `homeIndexFromBooks` 的纯函数核心：把书架快照转成 home.json 条目。
 *
 * `updatedAt` 是「完成状态修改时间」，只能来自 [Book.finishedUpdatedAt]：
 *  - 有状态时间 → 用它；
 *  - 从没改过状态、但旧数据已读完 → 退回 lastOpened（旧格式写出的状态时间就是它）；
 *  - 未读完且没有状态时间 → 空串。**绝不**拿 lastOpened 冒充状态时间，否则普通
 *    翻页会显得比另一台设备真实写下的「已读完」更新，把它冲掉。
 */
internal fun homeIndexEntriesFromBooks(books: List<Book>, identity: String): List<HomeIndexEntry> =
    books.mapNotNull { book ->
        val path = book.remotePath ?: return@mapNotNull null
        if (book.originResolved != BookOrigin.server || book.remoteShelfIdentity != identity) {
            return@mapNotNull null
        }
        // 进过首页的书：读过（有 lastOpened），或被标记过已读完/未读完（有状态时间）。
        // 后者也必须在记录里留一条，否则「已读完」分区在 home.json 里没有任何依据。
        val opened = book.lastOpened
        val finished = normalizedFinished(book.isFinished, book.progress, book.pageCount, opened)
        if (opened == null && book.finishedUpdatedAt == null && !finished) {
            return@mapNotNull null
        }
        val openedStamp = opened?.let(::refDateIso).orEmpty()
        val stateStamp = book.finishedUpdatedAt?.let(::refDateIso)
            ?: if (finished) openedStamp else ""
        HomeIndexEntry(
            bookKey = SidecarStore.bookKeyForRelativePath(path),
            relativePath = path,
            title = book.title,
            lastOpened = openedStamp,
            progress = if (book.progress.isFinite()) book.progress.coerceIn(0.0, 1.0) else 0.0,
            updatedAt = stateStamp,
            deviceName = SidecarStore.deviceName(),
            isFinished = finished,
        )
    }

/**
 * 把一条 home 条目合并进一本书（`applyHomeIndex` 的纯函数核心）。
 *
 * 位置与完成状态独立决胜：
 *  - 位置只接受比本机更晚打开的条目；
 *  - 状态只接受比本机已知状态时间更新的条目（`updatedAt`，缺失时已读完条目退回
 *    lastOpened，未读完条目不接受 lastOpened 冒充状态时间）；
 *  - 100% 条目按 [normalizedFinished] 归为已读完；
 *  - 取消已读完按 [restoredProgressAfterCancel] 恢复，1.0 快照 / 1.0 取消前进度
 *    都不会把卡片留在 100%。
 */
/**
 * 用来自侧车阅读记录（`records/<key>.json`）的权威书架进度覆盖 [base] 里同一本书的
 * 进度与完成状态。
 *
 * 根因：在 `applyRecordToShelf` 更新 `book.progress`（如 99% → 13%）时，`book.lastOpened`
 * 不变；若 `home.json` 或本机镜像已有同刻 `lastOpened` 的旧条目（99%），直接走
 * `HomeIndex.merged` 会在 `isNewerPosition` 的并列分支 `a.progress > b.progress` 里把
 * 13% 回退成 99%。本函数只覆盖该书的权威进度与完成状态，保留原有 `lastOpened`。
 */
internal fun overlayAuthoritativeHomeProgress(
    base: HomeIndex?,
    book: Book,
    identity: String,
): HomeIndex? {
    if (base == null) return null
    val rawPath = book.remotePath?.takeIf { it.isNotBlank() } ?: return base
    if (book.originResolved != BookOrigin.server || book.remoteShelfIdentity != identity) {
        return base
    }
    if (!book.progress.isFinite()) return base
    val path = SmbClient.normalizePath(rawPath)
    val key = SidecarStore.bookKeyForRelativePath(path)
    val progress = book.progress.coerceIn(0.0, 1.0)
    val finished = normalizedFinished(book.isFinished, progress, book.pageCount, book.lastOpened)
    var changed = false
    val books = base.books.map { entry ->
        if (entry.bookKey != key) return@map entry
        val nextUpdatedAt = book.finishedUpdatedAt?.let(::refDateIso)
            ?: if (finished) entry.updatedAt else ""
        val nextLastOpened = run {
            val bookOpened = book.lastOpened
            val entryOpened = refSecondsFromIsoOrNull(entry.lastOpened)
            if (bookOpened != null && (entryOpened == null || bookOpened > entryOpened)) {
                refDateIso(bookOpened)
            } else {
                entry.lastOpened
            }
        }
        val updated = entry.copy(
            progress = progress,
            isFinished = finished,
            updatedAt = nextUpdatedAt,
            lastOpened = nextLastOpened,
        )
        if (updated != entry) changed = true
        updated
    }
    return if (changed) base.copy(books = books) else base
}

internal fun homeIndexBookAfter(book: Book, entry: HomeIndexEntry): Book {
    var updated = book
    val incomingProgress = if (entry.progress.isFinite()) entry.progress.coerceIn(0.0, 1.0) else null
    val opened = refSecondsFromIsoOrNull(entry.lastOpened)
    val entryFinished = normalizedFinished(
        isFinished = entry.isFinished,
        progress = incomingProgress ?: 0.0,
        pageCount = book.pageCount,
        lastOpened = opened ?: book.lastOpened,
    )
    val explicitState = refSecondsFromIsoOrNull(entry.updatedAt)
    // 空 updatedAt（本机不再拿 lastOpened 冒充状态时间）时：已读完条目退回 lastOpened
    // （旧格式写出的状态时间就是它），未读完条目没有状态变更证据，一律不采纳。
    val stateStamp = explicitState ?: if (entryFinished) opened else null
    val knownState = book.finishedUpdatedAt
        ?: book.lastOpened?.takeIf { book.isFinished }
        ?: Double.NEGATIVE_INFINITY
    // P2-A（对齐 iOS `applyHomeIndex` 的 `entryHasNewerState`）：时间戳是整秒。取消
    // （未读完条目）按整秒「不早于即赢」——同一秒内先写下已读完、随后取消，取消不能
    // 被严格 `>` 判成「不更新」；完成条目仍要求整秒严格更晚，否则同一份旧完成条目
    // 每轮合并都会重新反杀取消（同一事件重复到达永不尽头）。
    val entryHasNewerState = stateStamp != null && if (entryFinished) {
        finishBeatsCancel(stateStamp, knownState)
    } else {
        cancelNotStale(stateStamp, knownState)
    }
    // 1) 阅读位置：只接受比本机更晚打开的时间；进度只增不退（对齐 iOS `applyHomeIndex`）。
    //    服务器记录（sidecar）才是进度的权威；home 镜像是各设备上报的合并结果，可能带着
    //    旧进度——另一台设备刚读到的 66% 不能被旧的 2%（或仅打开过的 0%）打回，否则
    //    每次 home 合并都会让卡片进度倒退，形成「同步后进度显示不对」的翻转。
    //    例外：本机已读完、这条是「更晚的远端取消」且带着真实 <1 进度——取消的进度
    //    必须落下来，不能被本机 100% 的权威挡掉。
    if (opened != null && opened > (book.lastOpened ?: Double.NEGATIVE_INFINITY)) {
        updated = updated.copy(lastOpened = opened)
        // P1-1（参照 iOS `applyReadingRecord` 的 `staleHundredRecord` 模式并补齐 home
        // 通道；iOS 1.1.2 的 `applyHomeIndex` 本身没有这条守卫）：陈旧完成条目（完成事件
        // 不晚于本机已知状态、且本机已有状态时间）可以推进 lastOpened，但绝不能拿它的
        // incomingProgress 覆盖本机进度——本机取消后（isFinished=false, progress=0/0.42）
        // 同秒旧 100% 条目 lastOpened 更晚时，位置块曾先把 progress 写成 1.0，状态块
        // 又因条目陈旧跳过，卡片经 normalizedFinished 重新显示「已读完」。
        val staleFinishedEntry = entryFinished && !entryHasNewerState &&
            knownState != Double.NEGATIVE_INFINITY
        if (incomingProgress != null && !staleFinishedEntry) {
            val cancelsLocalFinish = updated.isFinished &&
                !entryFinished && entryHasNewerState && incomingProgress < 1.0
            val hasAuthority = book.progress.isFinite() && book.progress > 0.0 && !cancelsLocalFinish
            if (!hasAuthority || incomingProgress >= book.progress - 1e-9) {
                updated = updated.copy(progress = incomingProgress)
            }
        }
    }
    // 本机正在重新阅读（未读完、读到一半，且最后一次打开不早于这条记录）：另一台
    // 设备更早写下的「已读完」不能把本机打回 100%。与 iOS `keepsLocalResumeState`
    // 同口径，把本机状态时间抬到这条记录之后，真正更晚的远端完成状态仍能覆盖。
    val localOpened = book.lastOpened
    val localResuming = !book.isFinished &&
        book.progress.isFinite() && book.progress > 0.0 && book.progress < 1.0 &&
        entryFinished && localOpened != null && opened != null &&
        localOpened >= opened
    if (stateStamp != null && entryHasNewerState) {
        if (localResuming) {
            updated = updated.copy(finishedUpdatedAt = stateStamp + 1.0)
        } else if (updated.isFinished != entryFinished) {
            updated = if (entryFinished) {
                updated.copy(
                    isFinished = true,
                    progressBeforeFinish = updated.progress
                        .takeIf { it.isFinite() && it >= 0.0 && it < 1.0 }
                        ?: updated.progressBeforeFinish,
                    progress = 1.0,
                    finishedUpdatedAt = stateStamp,
                )
            } else {
                updated.copy(
                    isFinished = false,
                    progress = restoredProgressAfterCancel(
                        snapshot = updated.progressBeforeFinish,
                        fallback = updated.progress,
                        // 远端取消条目自带的 <1 位置优先（iOS restoredProgress 的 remoteProgress）。
                        remoteProgress = incomingProgress,
                    ),
                    progressBeforeFinish = null,
                    finishedUpdatedAt = stateStamp,
                )
            }
        } else if (updated.finishedUpdatedAt != stateStamp) {
            updated = updated.copy(finishedUpdatedAt = stateStamp)
        }
    }
    return updated
}

/**
 * 把一条阅读记录里的位置写回书架（`applyRecordToShelf` 的纯函数核心）。
 *
 *  - 记录带 `cancelled=true`（跨设备取消经记录通道到达）：按取消事实落状态——
 *    `isFinished=false`、清掉完成前快照、状态时间取取消**事件**时间；只认记录明确
 *    携带的标记（0 进度本身不是取消证据），且取消事件不晚于本机已知状态时间时
 *    按陈旧整条丢弃（对齐 iOS `applyReadingRecord` 的 `recordCancelled` 段）；
 *  - 记录 progress >= 1 且书未读完：按不变量补 `isFinished`（真实书库 186 本
 *    记录 100% 但 home 没有完成标记，卡片一直停在「100%」）；
 *  - 迟到 100% 记录：本机已有完成/取消状态时间，而记录**不能证明**完成事件更晚
 *    → 整条丢弃，不写进度/页码（取消不被反杀）。「能证明」只认 `finishedChangedAt`：
 *    缺这个键的 1.0 记录一律按陈旧处理（与 iOS `LibraryStore.swift:669-680` 一致）。
 *    绝不能退回用 `updatedAt` 决胜——它是队列写入 / 延迟推送时刻，旧完成晚推送就会
 *    拿到晚于取消的写入时间，等于让旧完成反杀新取消（见 `BookRecord.finishedChangedAt` 注释）；
 *  - 完成状态时间用记录自己的事件时间；旧记录缺事件时间时（本机从没完成/取消过），
 *    状态时间退回 `updatedAt`（对齐 iOS `finishStateAt`），只用来落盘，不参与决胜。
 */
internal fun shelfBookAfterRecord(book: Book, record: BookRecord): Book {
    val clamped = if (record.progress.isFinite()) record.progress.coerceIn(0.0, 1.0) else book.progress
    // 决胜只认完成事件时间；写入时间只作为「没有已知状态时」的落盘时间戳。
    val eventAt = refSecondsFromIsoOrNull(record.finishedChangedAt)
    val writtenAt = refSecondsFromIsoOrNull(record.updatedAt)
    val knownState = book.finishedUpdatedAt

    // ── 取消事实（对齐 iOS `applyReadingRecord` 的 `recordCancelled` 段）────────────
    // 记录拉取（`pullRecords → applyRecordToShelf`）是卡片状态的独立、更频繁通道：
    // A 设备取消 → 服务器出现取消记录 → B 拉到后进度变了、徽标却还亮着（「已读完 42%」），
    // 要等 home.json 的取消条目才翻；home 写失败时这个错位是持久的。
    //
    // 只认记录**明确携带**的 `cancelled=true`：没有该键的 0 进度记录（历史空毒记录 /
    // 旧客户端的空侧车）不是取消证据，绝不能据此把徽标翻掉。
    //
    // 陈旧保护（与迟到 100% 记录同一条出路）：取消事件不晚于本机已知完成状态时间 → 这条是
    // 迟到 / 旧的取消（本机或另一台设备后来真的读完了），整条丢弃、状态一律不动；
    // 取消事件时间缺失时无法证明更新，同样按陈旧处理。本机从无状态时间（全新设备）直接采纳。
    var statusBook = book
    if (record.isCancelFact) {
        val stateEventAt = eventAt ?: writtenAt
        // P2-A：取消侧按整秒「不早于即赢」——同一秒内先完成、随后取消，不能拿取消的
        // 整秒时间（如 .000）去比本机带亚秒的状态时间（如 .750）而被判成陈旧。
        if (knownState != null && (stateEventAt == null || !cancelNotStale(stateEventAt, knownState))) {
            return book
        }
        statusBook = statusBook.copy(
            isFinished = false,
            progressBeforeFinish = null,
            // 取消成为持久事实：用取消**事件**时间记录状态时间，绝不用同步时刻伪造，
            // 否则另一台设备更晚的取消会被这条旧记录盖掉。只在取消事件整秒严格更晚时
            // 推进：同一事件重复到达（整秒取消时间 vs 本机亚秒状态时间同秒）不能把
            // 状态时间往回挪，那只会削弱后面旧 100% 记录的陈旧判定。
            finishedUpdatedAt = if (stateEventAt != null &&
                (knownState == null || finishBeatsCancel(stateEventAt, knownState))
            ) {
                stateEventAt
            } else {
                statusBook.finishedUpdatedAt
            },
        )
    }

    if (clamped >= 1.0 && !statusBook.isFinished && !record.isCancelFact && knownState != null &&
        (eventAt == null || !finishBeatsCancel(eventAt, knownState))
    ) {
        // 取消/完成之后才到达的旧 100%：此记录的进度与页码都是取消前的位置，丢弃。
        // 缺事件时间的 1.0 无法证明「比本机已知状态更新」，同样丢弃（P0）。
        // 完成侧必须是整秒**严格更晚**：同秒并列判陈旧，取消赢（P2-A）。
        return statusBook
    }
    // P1-7（对齐 iOS `applyReadingRecord`）：已读完 + 非取消的 <1 记录只可能是别处
    // 写下的**旧阅读位置**（另一台设备改了记录、Footnote/文案迁移刷新 mtime，都会让
    // 记录晚于本机的完成事件到达）。直接写回就得到「50% + 已读完」的自相矛盾状态，
    // 之后点「取消已读完」的恢复落点也基于这个错进度。完成状态只能由取消事实或 home
    // 条目翻掉：没有取消标记的 0 / 50% 记录既不改进度也不改页码。
    if (statusBook.isFinished && clamped < 1.0 && !record.isCancelFact) {
        return book
    }
    // P1（本轮审查）：取消事实 + 异常 progress=1.0 时，progress 本身也不能落成 1.0。
    // 单靠下面完成归一里的 `!record.isCancelFact` 只能保住裸 isFinished=false；Android
    // 的 isFinishedResolved / progressText 按「100% 即已读完」归一，下次载入
    // normalizeShelfFinished 仍会翻回 true。按取消恢复口径落一个 <1 的位置。
    val cancelFullProgress = record.isCancelFact && clamped >= 1.0
    val effectiveProgress = if (cancelFullProgress) {
        restoredProgressAfterCancel(
            snapshot = book.progressBeforeFinish,
            fallback = book.progress,
            remoteProgress = null,
        )
    } else {
        clamped
    }
    val page = if (cancelFullProgress) {
        recordPageForProgress(statusBook, effectiveProgress) ?: statusBook.currentPage
    } else {
        record.page?.coerceAtLeast(0) ?: statusBook.currentPage
    }
    var updated = statusBook.copy(progress = effectiveProgress, currentPage = page)
    // P2-1（对齐 iOS `LibraryStore.swift:805` 的 `!recordCancelled`）：取消事实 + 异常
    // 的 progress=1.0 输入不能被完成归一再翻回「已读完」。
    if (clamped >= 1.0 && !updated.isFinished && !record.isCancelFact &&
        (knownState == null || (eventAt != null && finishBeatsCancel(eventAt, knownState)))
    ) {
        updated = updated.copy(
            isFinished = true,
            progressBeforeFinish = book.progress
                .takeIf { it.isFinite() && it > 0.0 && it < 1.0 }
                ?: updated.progressBeforeFinish,
            progress = 1.0,
            finishedUpdatedAt = eventAt ?: writtenAt ?: updated.finishedUpdatedAt,
        )
    }
    // 进度噪声（浮点尾差）不算改动，保持原对象的引用语义，避免每轮同步白落盘。
    val effectivelySame = kotlin.math.abs(book.progress - updated.progress) < 1e-9 &&
        book.currentPage == updated.currentPage &&
        book.isFinished == updated.isFinished &&
        book.finishedUpdatedAt == updated.finishedUpdatedAt &&
        book.progressBeforeFinish == updated.progressBeforeFinish
    return if (effectivelySame) book else updated
}

/**
 * 取消已读完后写进记录的内容：恢复后的 <1 进度、按进度换算的页码、清掉指向末页的
 * locator，并把取消事件时间与 `cancelled` 标记写进去。
 */
internal fun cancelRecordFrom(
    base: BookRecord,
    restoredProgress: Double,
    page: Int?,
    changedAt: String,
): BookRecord = base.copy(
    progress = restoredProgress,
    page = page,
    locator = null,
    updatedAt = iso8601Now(),
    finishedChangedAt = changedAt,
    cancelled = true,
)

/**
 * 恢复后的进度 → 记录页码（对齐 iOS `LibraryStore.recordPage(for:)`）：
 *  - 总页数未知 → `null`（绝不沿用旧末页）；
 *  - 进度为 0 → `null`（没有可落的位置，页码从进度算不出来）；
 *  - 否则 `ceil(progress * pageCount)`，且 **progress < 1 时绝不落末页**：页码 ==
 *    总页数意味着「读到最后一页」，PDF 重开停在末页，做一次标注 / 跳页就会
 *    `progress=1.0` 自动重新完成，把刚取消的「已读完」又翻回去（P1-3）。
 */
internal fun recordPageForProgress(book: Book, progress: Double): Int? {
    if (book.pageCount <= 0 || !progress.isFinite()) return null
    val clamped = progress.coerceIn(0.0, 1.0)
    if (clamped <= 0.0) return null
    val page = kotlin.math.ceil(clamped * book.pageCount).toInt()
        .coerceIn(1, book.pageCount)
    if (clamped < 1.0 && page >= book.pageCount) {
        // 只剩一页时没有「非末页」可写 → 不写页码，让阅读器按 progress 落页。
        return (book.pageCount - 1).takeIf { it >= 1 }
    }
    return page
}

/** RefDate 秒数 → home.json 的 ISO-8601（无小数秒，与 iOS 线格式一致）。 */
internal fun refDateIso(refSeconds: Double): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
        .withZone(ZoneOffset.UTC)
        .format(Instant.ofEpochMilli(RefDate.toMillis(refSeconds)))

/** ISO-8601 → RefDate 秒数；坏值返回 null。 */
internal fun refSecondsFromIsoOrNull(value: String?): Double? {
    val instant = value?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    val offsetSeconds = RefDate.toMillis(0.0) / 1000.0
    return instant.epochSecond + instant.nano / 1_000_000_000.0 - offsetSeconds
}

/**
 * 「已读完 / 取消」状态事件时间比较（对齐 iOS `SidecarStore.stateEventOrder`，P2-A）。
 *
 * 侧车记录与 home.json 的时间戳是 ISO-8601 **整秒**（无小数秒）；本机
 * `finishedUpdatedAt` 是带亚秒的 `RefDate.now()`。比较前必须先压到同一精度，否则
 * 「同一秒内先读完、随后取消」会拿服务器 `.000` 去比本机 `.750`，取消被判成
 * 「不更新」而静默输掉。返回 -1（更早）/ 0（同一整秒）/ 1（更晚）。
 */
internal fun stateEventOrder(incoming: Double, known: Double): Int {
    val a = kotlin.math.floor(incoming)
    val b = kotlin.math.floor(known)
    return when {
        a < b -> -1
        a > b -> 1
        else -> 0
    }
}

/** 取消事件是否整秒**不早于**已知完成状态时间（同一秒并列算取消赢，取消幂等）。 */
internal fun cancelNotStale(cancelAt: Double, knownStateAt: Double): Boolean =
    stateEventOrder(cancelAt, knownStateAt) >= 0

/** 完成 / 取消事件是否整秒**严格更晚**于已知状态时间（完成侧同秒判陈旧，防止反复反杀）。 */
internal fun finishBeatsCancel(eventAt: Double, knownStateAt: Double): Boolean =
    stateEventOrder(eventAt, knownStateAt) > 0

/**
 * 「打开书 / 写进度」的纯状态迁移，[LibraryRepository.markOpened] 使用：
 *
 *  - [Book.lastOpened] 总是刷新；
 *  - [progress] 合法（有限）时按 0…1 写入；
 *  - 已读完的书写入 <1 的进度且 [resumeIfFinished] 为真 → 自动取消已读完：
 *    `isFinished=false`、`progressBeforeFinish=null`，并刷新 [Book.finishedUpdatedAt]。
 *    状态时间必须刷新：home.json 合并按 `updatedAt` 决胜，沿用旧时间会让另一份
 *    `isFinished=true` 的记录把这次取消盖回去。
 *  - 打开书（progress=null）不算重新阅读，不会动已读完状态。
 *
 * 返回迁移后的书与「本次是否取消了已读完」，调用方据此决定是否立即写 home.json。
 */
internal data class OpenedBookState(val book: Book, val clearedFinished: Boolean)

internal fun openedBookState(
    book: Book,
    progress: Double?,
    stamp: Double,
    resumeIfFinished: Boolean = true,
): OpenedBookState {
    var updated = book.copy(lastOpened = stamp)
    var clearedFinished = false
    if (progress != null && progress.isFinite()) {
        val clamped = progress.coerceIn(0.0, 1.0)
        updated = updated.copy(progress = clamped)
        if (resumeIfFinished && updated.isFinished && clamped < 1.0) {
            // 重新阅读已读完的书：翻页即取消已读完。完成前快照只服务于
            // 「取消已读完」按钮，这里已经用新进度接续阅读，必须清掉，
            // 否则下一次取消会跳回标记完成前的旧位置。
            updated = updated.copy(
                isFinished = false,
                progressBeforeFinish = null,
                finishedUpdatedAt = stamp,
            )
            clearedFinished = true
        }
    }
    return OpenedBookState(updated, clearedFinished)
}

/**
 * 阅读页保存进度时是否要自动完成：只有读到 100%（`(index + 1) / pages.size`
 * 的最后一页）且尚未标记已读完才触发。调用点仍受 `userMovedPage` 闸门保护，
 * 恢复落页 / 重排不会误触发。
 */
internal fun shouldAutoFinish(progress: Double, isFinished: Boolean): Boolean =
    !isFinished && progress.isFinite() && progress >= 1.0

/** 同一本书的两条旧记录合并：元数据取较新一条，缺口用另一条补齐。 */
internal fun richerOf(a: Book, b: Book): Book {
    val aStamp = a.lastOpened ?: a.dateAdded
    val bStamp = b.lastOpened ?: b.dateAdded
    val newer = if (aStamp >= bStamp) a else b
    val older = if (aStamp >= bStamp) b else a
    return newer.copy(
        // 较新一条如果还没开始读，就沿用另一条已有的进度。
        progress = if (newer.progress == 0.0 && older.progress > 0.0) older.progress else newer.progress,
        currentPage = if (newer.currentPage == 0 && older.currentPage > 0) older.currentPage else newer.currentPage,
        pageCount = if (newer.pageCount == 0) older.pageCount else newer.pageCount,
        // 已读完是「或」语义：任何一条标记过就不能退回去。
        isFinished = newer.isFinished || older.isFinished,
        finishedUpdatedAt = newer.finishedUpdatedAt ?: older.finishedUpdatedAt,
        progressBeforeFinish = newer.progressBeforeFinish ?: older.progressBeforeFinish,
        coverName = newer.coverName ?: older.coverName,
        collection = newer.collection ?: older.collection,
        blurb = if (newer.blurb.isBlank()) older.blurb else newer.blurb,
        fileName = newer.fileName ?: older.fileName,
    )
}
