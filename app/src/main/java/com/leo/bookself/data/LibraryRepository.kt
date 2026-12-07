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
import com.leo.bookself.services.CoverStore
import com.leo.bookself.services.ImportService
import com.leo.bookself.services.RecordRouter
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.RemoteLibrary
import com.leo.bookself.services.SearchText
import com.leo.bookself.services.SmbClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    val readingPlan = ReadingPlan(context)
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

    private val _state = MutableStateFlow(LibraryUiState())
    val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private var loaded = false

    init {
        load()
        persistSortOrder()
        _state.value = _state.value.copy(books = sorted(_state.value.books))
        scope.launch { ensureCovers() }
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
        return _state.value.books.filter { book ->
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

    fun bookById(id: String): Book? = _state.value.books.firstOrNull { it.id == id }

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
            } catch (e: Exception) {
                Log.e("Bookself", "刷新服务器书库失败", e)
                _state.value = _state.value.copy(
                    remote = RemoteState.Failed("连不上服务器：${e.message ?: e.javaClass.simpleName}")
                )
                return@withLock
            }

            val previousServer = _state.value.books.filter { it.originResolved == BookOrigin.server }
            // iOS 用 Dictionary(uniquingKeysWith: first) 建索引：重复 remotePath 保留先出现
            // 的一条。Kotlin 里 firstOrNull 不会抛，但统一成同一规则可避免重复 key 条目。
            val previousByPath = indexServerBooksByPath(previousServer)
            if (entries.isEmpty() && prefs.getString(KEY_LAST_REMOTE_FOLDER, null) != folder) {
                _state.value = _state.value.copy(
                    remote = RemoteState.Failed("「${settings.folderDisplay}」里没有找到 EPUB/PDF 文件，书架保持上次的内容")
                )
                return@withLock
            }

            val localBooks = _state.value.books.filter { it.originResolved == BookOrigin.local }
            val serverBooks = entries.map { entry ->
                val id = Book.stableRemoteID(entry.path)
                val old = previousByPath[entry.path]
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
                )
            }

            prefs.edit().putString(KEY_LAST_REMOTE_FOLDER, folder).apply()
            prefs.edit().putBoolean(KEY_SAMPLES_SEEDED, true).apply()
            _state.value = _state.value.copy(
                books = sorted(localBooks + serverBooks),
                remote = RemoteState.Loaded(serverBooks.size),
            )
            save()
            scope.launch { ensureCovers() }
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
     * Fire-and-forget save on the repository's long-lived scope. The reader's
     * composition scope dies with `onDispose`, so using it there silently drops
     * server progress; this one survives (P0 parity bug).
     */
    fun saveRecordAsync(book: Book, record: BookRecord) {
        scope.launch {
            recordSaveMutex.withLock {
                val ok = runCatching { records.save(book, record) }.getOrDefault(false)
                if (!ok && records.isServerBook(book)) {
                    prefs.edit()
                        .putBoolean("bookself.reader.syncFailed.${book.id}", true)
                        .apply()
                }
            }
        }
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
