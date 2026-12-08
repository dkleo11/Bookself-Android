package com.leo.bookself.data

import android.content.Context
import android.util.Log
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReadingPlan
import com.leo.bookself.model.SampleBooks
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.services.BookCache
import com.leo.bookself.services.BookFileParser
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.CoverStore
import com.leo.bookself.services.ImportService
import com.leo.bookself.services.RecordRouter
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.RemoteLibrary
import com.leo.bookself.services.SearchText
import com.leo.bookself.services.SmbClient
import com.leo.bookself.services.SyncOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.text.Collator
import java.time.LocalDate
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
)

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()
    private val recordSaveMutex = Mutex()

    /**
     * 阅读记录同步接线：服务器书的日常保存走长期队列（先落本机镜像，再串行/防抖
     * 同步到 SMB），并在成功/拉取后把标量回写到书架。本机书不参与。
     */
    val syncQueue = RecordSyncCoordinator(context, settingsStore, smb, scope) { bookId, record ->
        applyRecordToShelf(bookId, record)
    }

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private var loaded = false

    init {
        load()
        val settings = settingsStore.settings
        if (settings.isConfigured && !prefs.contains(KEY_LAST_REMOTE_ENDPOINT) &&
            prefs.getString(KEY_LAST_REMOTE_FOLDER, null) == settings.normalizedFolderPath()
        ) {
            prefs.edit().putString(KEY_LAST_REMOTE_ENDPOINT, settings.serverURLText).apply()
        }
        persistSortOrder()
        _state.value = _state.value.copy(books = sorted(_state.value.books))
        scope.launch { ensureCovers() }
        syncQueue.seed(_state.value.books)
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
        shelf = shelf.map { book ->
            val path = book.remotePath
            if (book.originResolved == BookOrigin.server && path != null && !path.startsWith("/")) {
                val normalized = SmbClient.normalizePath(path)
                book.copy(remotePath = normalized, id = Book.stableRemoteID(normalized))
            } else book
        }
        if (shelf.isEmpty() && !prefs.getBoolean(KEY_SAMPLES_SEEDED, false)) {
            shelf = SampleBooks
            prefs.edit().putBoolean(KEY_SAMPLES_SEEDED, true).apply()
        }
        _state.value = _state.value.copy(books = shelf)
        if (books.isEmpty() && shelf.isNotEmpty()) save()
    }

    private fun save() {
        try {
            val temp = File(context.filesDir, "library.json.tmp")
            temp.writeText(json.encodeToString(listSerializer, _state.value.books))
            val target = libraryFile.toPath()
            runCatching {
                java.nio.file.Files.move(
                    temp.toPath(), target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.onFailure {
                // ATOMIC_MOVE 不被文件系统支持时退回普通替换，绝不先删目标。
                java.nio.file.Files.move(
                    temp.toPath(), target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: Exception) {
            Log.e("Bookself", "library.json 写入失败", e)
        }
    }

    private fun isoStamp(): String =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss").format(java.time.LocalDateTime.now())

    private fun persistSortOrder() {
        val stored = prefs.getString(KEY_SORT_ORDER, BookSortOrder.RECENT.key)
        val order = BookSortOrder.entries.firstOrNull { it.key == stored } ?: BookSortOrder.RECENT
        _state.value = _state.value.copy(sortOrder = order)
    }

    // MARK: - Queries

    fun setSortOrder(order: BookSortOrder) {
        prefs.edit().putString(KEY_SORT_ORDER, order.key).apply()
        _state.value = _state.value.copy(sortOrder = order, books = sorted(_state.value.books, order))
    }

    fun setFilter(filter: LibraryFilter) {
        _state.value = _state.value.copy(filter = filter)
    }

    fun sorted(books: List<Book> = _state.value.books, order: BookSortOrder = _state.value.sortOrder): List<Book> {
        val collator = Collator.getInstance(Locale.CHINA)
        val textComparator = Comparator<String> { a, b -> collator.compare(a, b) }
        return when (order) {
            BookSortOrder.RECENT -> books.sortedWith(
                compareByDescending<Book> { it.lastOpened ?: Double.NEGATIVE_INFINITY }.thenBy { it.id }
            )
            BookSortOrder.TITLE -> books.sortedWith(
                compareBy<Book, String>(textComparator) { it.title }.thenBy { it.id }
            )
            BookSortOrder.AUTHOR -> books.sortedWith(
                compareBy<Book, String>(textComparator) { it.author }.thenBy { it.dateAdded }.thenBy { it.id }
            )
            BookSortOrder.ADDED -> books.sortedWith(
                compareByDescending<Book> { it.dateAdded }.thenBy { it.id }
            )
        }
    }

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
            LibraryFilter.UNREAD -> books.filter { !it.isFinished && it.progress <= 0.0 }
            LibraryFilter.READING -> books.filter { !it.isFinished && it.progress > 0.0 }
            LibraryFilter.FINISHED -> books.filter { it.isFinished }
            LibraryFilter.LOCAL -> books.filter { it.originResolved == BookOrigin.local }
            LibraryFilter.SERVER -> books.filter { it.originResolved == BookOrigin.server }
            LibraryFilter.PDF -> books.filter { it.format == BookFormat.pdf }
        }

    fun accessibleBooks(books: List<Book> = _state.value.books): List<Book> =
        books.filter { it.originResolved == BookOrigin.local } + booksForCurrentServer(books)

    fun bookById(id: String): Book? = accessibleBooks().firstOrNull { it.id == id }

    // MARK: - Mutations

    fun update(book: Book) {
        val current = _state.value.books
        val index = current.indexOfFirst { it.id == book.id }
        if (index < 0) {
            // A book removed by a server refresh must not be resurrected by
            // markOpened/toggleFinished from a stale detail page (iOS parity).
            android.util.Log.w("Bookself", "忽略对已不在书库中的书的更新：${book.title}")
            return
        }
        val next = current.toMutableList().also { it[index] = book }
        _state.value = _state.value.copy(books = sorted(next))
        save()
    }

    fun markOpened(book: Book, progress: Double? = null) {
        val existing = bookById(book.id) ?: book
        var updated = existing.copy(lastOpened = RefDate.now())
        if (progress != null && progress.isFinite()) {
            updated = updated.copy(progress = progress.coerceIn(0.0, 1.0))
        }
        update(updated)
    }

    fun toggleFinished(book: Book) {
        val existing = bookById(book.id) ?: book
        val updated = if (existing.isFinished) {
            existing.copy(
                isFinished = false,
                progress = existing.progressBeforeFinish ?: 0.99,
                progressBeforeFinish = null,
            )
        } else {
            existing.copy(
                isFinished = true,
                progressBeforeFinish = existing.progress,
                progress = 1.0,
            )
        }
        update(updated)
    }

    fun upsertImported(imported: List<Book>) {
        val current = _state.value.books.toMutableList()
        for (book in imported) {
            val index = current.indexOfFirst { it.id == book.id }
            if (index >= 0) {
                val old = current[index]
                current[index] = book.copy(
                    progress = old.progress,
                    pageCount = old.pageCount,
                    currentPage = old.currentPage,
                    lastOpened = old.lastOpened,
                    isFinished = old.isFinished,
                    progressBeforeFinish = old.progressBeforeFinish,
                    collection = old.collection,
                    coverName = old.coverName ?: book.coverName,
                    blurb = old.blurb.ifEmpty { book.blurb },
                )
            } else {
                current.add(book)
            }
        }
        _state.value = _state.value.copy(books = sorted(current))
        save()
    }

    fun booksForCurrentServer(books: List<Book>): List<Book> {
        val settings = settingsStore.settings
        if (!settings.isConfigured || prefs.getString(KEY_LAST_REMOTE_ENDPOINT, null) != settings.serverURLText ||
            prefs.getString(KEY_LAST_REMOTE_FOLDER, null) != settings.normalizedFolderPath()
        ) return emptyList()
        return books.filter { it.originResolved == BookOrigin.server }
    }

    /** Merge-not-replace: only the server group is rebuilt; local books stay. */
    suspend fun refreshRemoteLibrary() {
        if (!settingsStore.settings.isConfigured) {
            _state.value = _state.value.copy(remote = RemoteState.Idle)
            return
        }
        refreshMutex.withLock {
            _state.value = _state.value.copy(remote = RemoteState.Loading)
            val settings = settingsStore.settings
            val folder = settings.normalizedFolderPath()
            val library = RemoteLibrary(smb, settings, settingsStore.password, folder)
            val entries = try {
                library.listBooks()
            } catch (e: CancellationException) {
                _state.update { it.copy(remote = RemoteState.Idle) }
                throw e
            } catch (e: Exception) {
                if (settings != settingsStore.settings) {
                    _state.update { it.copy(remote = RemoteState.Idle) }
                    return@withLock
                }
                Log.e("Bookself", "刷新服务器书库失败", e)
                _state.value = _state.value.copy(
                    remote = RemoteState.Failed("连不上服务器：${e.message ?: e.javaClass.simpleName}")
                )
                return@withLock
            }

            if (settings != settingsStore.settings) {
                _state.update { it.copy(remote = RemoteState.Idle) }
                return@withLock
            }
            val previousByPath = indexServerBooksByPath(booksForCurrentServer(_state.value.books))
            val serverBooks = entries.map { entry ->
                val old = previousByPath[entry.path]
                val shelfIdentity = syncQueue.serverIdentity(settings)
                val id = old?.id ?: Book.stableRemoteID("$shelfIdentity\u0000${entry.path}")
                Book(
                    id = id,
                    title = old?.title ?: entry.name.substringBeforeLast('.'),
                    author = old?.author ?: "家庭服务器",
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
                    collection = old?.collection,
                    blurb = old?.blurb ?: "",
                    language = old?.language ?: "zh",
                    progressBeforeFinish = old?.progressBeforeFinish,
                    origin = BookOrigin.server,
                    remoteShelfIdentity = shelfIdentity,
                )
            }

            prefs.edit()
                .putString(KEY_LAST_REMOTE_FOLDER, folder)
                .putString(KEY_LAST_REMOTE_ENDPOINT, settings.serverURLText)
                .putBoolean(KEY_SAMPLES_SEEDED, true)
                .apply()
            _state.update { current ->
                current.copy(
                    books = sorted(current.books.filter { it.originResolved == BookOrigin.local } + serverBooks),
                    remote = RemoteState.Loaded(serverBooks.size),
                )
            }
            save()
            scope.launch { ensureCovers() }
            // 刷新成功说明网络已恢复：播种状态并重放断网时暂存的记录。
            syncQueue.seed(_state.value.books)
            syncQueue.retryPending(_state.value.books)
        }
    }

    /** Download a server book into the offline cache; returns the cached file. */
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
            update(book.copy(coverName = cover ?: book.coverName))
            Result.success(file)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureCovers() {
        var changed = false
        for (book in _state.value.books) {
            if (book.coverName != null && CoverStore.coverFileExists(context, book.coverName)) continue
            val name = CoverStore.makeCover(context, book, parser) ?: continue
            val index = _state.value.books.indexOfFirst { it.id == book.id }
            if (index >= 0) {
                val next = _state.value.books.toMutableList()
                next[index] = next[index].copy(coverName = name)
                _state.value = _state.value.copy(books = next)
                changed = true
            }
        }
        if (changed) save()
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
        if (book.remoteShelfIdentity?.let { it != syncQueue.serverIdentity() } == true) return
        if (syncQueue.isSyncable(book)) {
            syncQueue.enqueueSave(book, record, flush)
            return
        }
        scope.launch {
            recordSaveMutex.withLock {
                runCatching { records.save(book, record) }
            }
        }
    }

    // MARK: - Record sync (long-lived queue / manual)

    val recordSync: StateFlow<Map<String, RecordSyncUi>> get() = syncQueue.ui

    fun syncStateOf(bookId: String): RecordSyncUi? = syncQueue.stateOf(bookId)

    /** 卡片菜单「同步阅读记录」：不阻塞调用方线程，结果同时写回 `recordSync`。 */
    suspend fun syncRecordNow(book: Book): SyncOutcome = syncQueue.syncNow(book)

    /** 冲突弹窗里选定保留本机或服务器进度；集合（书签/笔记/标注）始终并集。 */
    suspend fun resolveRecordConflict(book: Book, choice: ConflictChoice): SyncOutcome =
        syncQueue.syncNow(book, choice)

    /** 打开服务器书前：仅当有未同步改动或暂存记录时才打一次同步。 */
    suspend fun prepareRecordOnOpen(book: Book): SyncOutcome? = syncQueue.prepareOnOpen(book)

    fun localRecordMirror(book: Book): BookRecord? = syncQueue.localMirror(book)

    /** 同步得到较新的标量（进度/页码）后回写书架，列表不再落后于侧车。 */
    private fun applyRecordToShelf(bookId: String, record: BookRecord) {
        val current = _state.value.books
        val index = current.indexOfFirst { it.id == bookId }
        if (index < 0) return
        val book = current[index]
        val nextProgress = record.progress.coerceIn(0.0, 1.0)
        val nextPage = record.page?.coerceAtLeast(0) ?: book.currentPage
        if (kotlin.math.abs(book.progress - nextProgress) < 1e-9 && book.currentPage == nextPage) return
        val next = current.toMutableList()
        next[index] = book.copy(progress = nextProgress, currentPage = nextPage)
        _state.value = _state.value.copy(books = next)
        save()
    }

    fun consumeSyncFailedFlag(bookId: String): Boolean {
        val key = "bookself.reader.syncFailed.$bookId"
        val failed = prefs.getBoolean(key, false)
        if (failed) prefs.edit().putBoolean(key, false).apply()
        return failed
    }

    companion object {
        private const val KEY_SAMPLES_SEEDED = "bookself.samplesSeeded"
        private const val KEY_LAST_REMOTE_FOLDER = "bookself.lastRemoteFolderPath"
        private const val KEY_LAST_REMOTE_ENDPOINT = "bookself.lastRemoteEndpoint"
        private const val KEY_SORT_ORDER = "bookself.sortOrder"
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
