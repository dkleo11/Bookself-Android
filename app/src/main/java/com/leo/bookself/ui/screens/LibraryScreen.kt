package com.leo.bookself.ui.screens

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.data.BookSortOrder
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookFormat
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.model.authorLine
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.ShelfCollection
import com.leo.bookself.services.ShelfCollectionStore
import com.leo.bookself.services.SyncConflict
import com.leo.bookself.services.SyncOutcome
import com.leo.bookself.ui.components.BookCover
import com.leo.bookself.ui.components.BookOverflowMenu
import com.leo.bookself.ui.components.EmptyShelf
import com.leo.bookself.ui.components.HeaderCircleButton
import com.leo.bookself.ui.components.ScreenTitleRow
import com.leo.bookself.ui.components.SheetCloseButton
import com.leo.bookself.ui.components.SyncConflictDialog
import com.leo.bookself.ui.components.SyncFailureDialog
import com.leo.bookself.ui.components.SyncStatusBadge
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.floor

/** 书库筛选：完成状态一律读归一化后的 [Book.isFinishedResolved]，与 progressText 同口径（P1-2）。 */
internal enum class ShelfFilter(val label: String) {
    ALL("全部"), FINISHED("已读完"), UNFINISHED("未读完"), PDF("PDF"), EPUB("EPUB");

    fun matches(book: Book): Boolean = when (this) {
        ALL -> true
        FINISHED -> book.isFinishedResolved
        UNFINISHED -> !book.isFinishedResolved
        PDF -> book.format == BookFormat.pdf
        EPUB -> book.format == BookFormat.epub
    }
}

private const val LIST_MODE_KEY = "bookself.library.listMode"

/** 导入结束后按成功 / 失败数拼出的结果对话框内容（标题与正文都与 iOS 对齐）。 */
private data class ImportNotice(val title: String, val message: String)

/**
 * 书库 — large title, two 48dp header buttons (视图/排序 menu + 藏书 sheet),
 * an adaptive 2…6 column cover grid or a list mode.
 *
 * Column count uses the measured width and the Apple Books target cover widths:
 * 157dp on phones (fixed 2 columns), 167.5dp on tablets, floor formula, max 6.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    library: LibraryRepository,
    onOpenBook: (Book) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by library.state.collectAsState()
    val isWide = isWideLayout()
    val padding = BooksTheme.padding(isWide)
    val prefs = remember(context) {
        context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    }
    var isList by remember {
        mutableStateOf(prefs.getBoolean(LIST_MODE_KEY, false))
    }
    var showCollections by remember { mutableStateOf(false) }
    var showSources by remember { mutableStateOf(false) }
    // 来源存在 LibraryRepository（持久化）：以前是 `remember { false }`，页面一重建就回「本机」。
    val source = uiState.source
    // 筛选/收藏夹选中态放到 saveable：切 Tab 或旋转后不再静默回到「全部」。
    var filter by rememberSaveable { mutableStateOf(ShelfFilter.ALL) }
    val settings = library.settingsStore.settings
    // 选择器与次级说明都先显示用户起的服务器名，未命名才回退地址。
    val serverLabel = "${settings.selectorTitle} · ${settings.folderDisplay}"
    val usingServer = source == com.leo.bookself.data.LibrarySource.SERVER && settings.isConfigured
    var showImportMenu by remember { mutableStateOf(false) }
    var importNotice by remember { mutableStateOf<ImportNotice?>(null) }
    // 导入状态放在仓库（长生命周期）：切页/旋转不会取消，也不会留下孤儿书。
    val importRunning by library.importRunning.collectAsState()
    val importResult by library.importResult.collectAsState()
    val scope = rememberCoroutineScope()

    // 阅读记录同步：状态图标 / 手动同步 / 失败与冲突弹窗。
    val syncUi by library.recordSync.collectAsState()
    val syncStatus by library.syncStatus.collectAsState()
    var conflictPrompt by remember { mutableStateOf<Pair<Book, SyncConflict>?>(null) }
    var failurePrompt by remember { mutableStateOf<Triple<Book, String, Boolean>?>(null) }
    var conflictBusy by remember { mutableStateOf(false) }

    // 收藏夹：切换书库时重新 load；旧来源的结果不得更新当前 UI。
    var collections by remember { mutableStateOf<List<ShelfCollection>>(emptyList()) }
    var collectionBusy by remember { mutableStateOf(false) }
    var collectionError by remember { mutableStateOf<String?>(null) }
    var showCreateCollection by remember { mutableStateOf(false) }
    var createCollectionFor by remember { mutableStateOf<Book?>(null) }
    var newCollectionName by remember { mutableStateOf("") }
    var renameCollectionTarget by remember { mutableStateOf<ShelfCollection?>(null) }
    var renameCollectionName by remember { mutableStateOf("") }
    var renameCollectionError by remember { mutableStateOf<String?>(null) }
    var deleteCollectionTarget by remember { mutableStateOf<ShelfCollection?>(null) }
    // 收藏夹读写由仓库的长生命周期串行队列执行，页面只观察结果。
    val collectionRepoState by library.collectionState.collectAsState()

    fun settingsNow() = library.settingsStore.settings

    fun sourceTag(): String {
        val now = settingsNow()
        return if (usingServer) "server|${now.serverURLText}|${now.normalizedFolderPath()}" else "local"
    }

    // 当前选中收藏夹由仓库持有（删除选中项时仓库统一置空，回到「全部」）。
    val activeCollectionState = collectionRepoState?.takeIf { it.tag == sourceTag() }
    val selectedCollectionId = activeCollectionState?.selectedCollectionId

    fun bookKeyOf(book: Book): String? {
        val now = settingsNow()
        val folder = if (book.originResolved == BookOrigin.server && now.isConfigured) {
            now.normalizedFolderPath()
        } else {
            null
        }
        if (book.originResolved == BookOrigin.server && folder == null) return null
        return ShelfCollection.bookKey(book.id, book.remotePath, folder)
    }

    fun useServerFor(book: Book?): Boolean {
        val now = settingsNow()
        val wantsServer = book?.let { it.originResolved == BookOrigin.server } ?: usingServer
        return wantsServer && now.isConfigured
    }

    fun surfaceOutcome(book: Book, outcome: SyncOutcome) {
        when (outcome) {
            is SyncOutcome.Conflict ->
                conflictPrompt = book to SyncConflict(outcome.local, outcome.remote)
            is SyncOutcome.Pending -> failurePrompt = Triple(book, outcome.reason, true)
            is SyncOutcome.Failed -> failurePrompt = Triple(book, outcome.reason, false)
            is SyncOutcome.NotSyncable -> failurePrompt = Triple(book, outcome.reason, false)
            else -> Unit
        }
    }

    fun startSync(book: Book) {
        val existing = syncUi[book.id]
        if (existing?.state == BookSyncState.CONFLICT && existing.conflict != null) {
            conflictPrompt = book to existing.conflict
            return
        }
        scope.launch {
            try {
                surfaceOutcome(book, library.syncRecordNow(book))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failurePrompt = Triple(book, e.message ?: "同步失败", true)
            }
        }
    }

    fun resolveConflict(book: Book, choice: ConflictChoice) {
        if (conflictBusy) return
        conflictBusy = true
        scope.launch {
            try {
                surfaceOutcome(book, library.resolveRecordConflict(book, choice))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failurePrompt = Triple(book, e.message ?: "同步失败", true)
            } finally {
                conflictBusy = false
                conflictPrompt = null
            }
        }
    }

    fun toggleCollection(book: Book, collection: ShelfCollection) {
        if (collectionBusy) return
        val key = bookKeyOf(book)
        if (key == null) {
            collectionError = "服务器未配置，无法读写收藏夹"
            return
        }
        if (book.originResolved == BookOrigin.server && !settingsNow().isConfigured) {
            collectionError = "服务器未配置，无法读写收藏夹"
            return
        }
        // 服务器写操作交给仓库的长生命周期串行队列：页面离开/旋转不会取消，
        // 结果经 collectionState 回传；sourceTag 防止切书库后把旧结果写进新列表。
        collectionBusy = true
        val now = settingsNow()
        val useServer = useServerFor(book)
        library.toggleCollection(
            tag = sourceTag(),
            useServer = useServer,
            settings = now,
            password = if (useServer) library.settingsStore.passwordFor(now) else "",
            bookKey = key,
            collectionId = collection.id,
        )
    }

    fun createCollection(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || collectionBusy) return
        val pendingBook = createCollectionFor
        if (pendingBook != null && pendingBook.originResolved == BookOrigin.server && !settingsNow().isConfigured) {
            collectionError = "服务器未配置，无法读写收藏夹"
            return
        }
        collectionBusy = true
        val now = settingsNow()
        val useServer = useServerFor(pendingBook)
        library.createCollection(
            tag = sourceTag(),
            useServer = useServer,
            settings = now,
            password = if (useServer) library.settingsStore.passwordFor(now) else "",
            name = trimmed,
            bookKey = pendingBook?.let { bookKeyOf(it) },
        )
    }

    fun renameCollection(target: ShelfCollection, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || collectionBusy) return
        // 没改名就当作取消，不发一次无意义的服务器读改写。
        if (trimmed == target.name) {
            renameCollectionTarget = null
            renameCollectionName = ""
            renameCollectionError = null
            return
        }
        collectionBusy = true
        renameCollectionError = null
        collectionError = null
        val now = settingsNow()
        val useServer = useServerFor(null)
        library.renameCollection(
            tag = sourceTag(),
            useServer = useServer,
            settings = now,
            password = if (useServer) library.settingsStore.passwordFor(now) else "",
            collectionId = target.id,
            name = trimmed,
        )
    }

    fun deleteCollection(target: ShelfCollection) {
        if (collectionBusy) return
        collectionBusy = true
        collectionError = null
        val now = settingsNow()
        val useServer = useServerFor(null)
        library.deleteCollection(
            tag = sourceTag(),
            useServer = useServer,
            settings = now,
            password = if (useServer) library.settingsStore.passwordFor(now) else "",
            collectionId = target.id,
        )
    }

    // 切换书库（本机 ↔ 服务器，或换服务器/目录）时重载收藏夹；旧请求结果丢弃。
    LaunchedEffect(
        source,
        settings.serverURLText,
        settings.normalizedFolderPath(),
        settings.isConfigured,
    ) {
        val requested = sourceTag()
        collections = emptyList()
        // 选中项随书库标签切换由仓库 load 重置（见 loadCollections）。
        collectionError = null
        collectionBusy = false
        if (source == com.leo.bookself.data.LibrarySource.SERVER && !settings.isConfigured) {
            return@LaunchedEffect
        }
        val now = settingsNow()
        library.loadCollections(
            tag = requested,
            useServer = usingServer,
            settings = now,
            password = if (usingServer) library.settingsStore.passwordFor(now) else "",
        )
    }

    // 仓库回传的收藏夹结果：只接受当前书库标签，切库/离线切换后旧结果不会污染新列表。
    LaunchedEffect(collectionRepoState, sourceTag()) {
        val state = collectionRepoState ?: return@LaunchedEffect
        if (state.tag != sourceTag()) return@LaunchedEffect
        collectionBusy = state.busy
        if (state.loaded) {
            collections = state.collections
        }
        if (state.error != null) {
            collectionError = state.error
            if (renameCollectionTarget != null) renameCollectionError = state.error
        }
        if (state.created && !state.busy) {
            showCreateCollection = false
            createCollectionFor = null
            newCollectionName = ""
            collectionError = null
        }
        if (state.renamedId != null && !state.busy) {
            renameCollectionTarget = null
            renameCollectionName = ""
            renameCollectionError = null
            collectionError = null
        }
        if (state.deletedId != null && !state.busy) {
            deleteCollectionTarget = null
            collectionError = null
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty() && !importRunning) {
            library.startImport(uris)
        }
    }

    // 导入结果由仓库返回（可能在页面已经离开之后）：回来时补弹一次结果。
    LaunchedEffect(importResult) {
        val result = importResult ?: return@LaunchedEffect
        val title = when {
            result.failures.isEmpty() -> "导入完成"
            result.importedCount > 0 &&
                (result.serverLabel != null || result.uploadedCount > 0) ->
                "已导入 ${result.importedCount} 本，部分未完成"
            result.importedCount > 0 -> "已导入 ${result.importedCount} 本，部分文件失败"
            else -> "导入失败"
        }
        importNotice = ImportNotice(
            title = title,
            message = buildString {
                if (result.uploadedCount > 0) {
                    append("已上传 ${result.uploadedCount} 本到「${result.serverLabel ?: "服务器"}」。")
                }
                if (result.importedCount > 0) {
                    if (isNotEmpty()) append("\n")
                    append("成功导入 ${result.importedCount} 本。")
                }
                if (result.failures.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    val serverPath = result.serverLabel != null || result.uploadedCount > 0
                    append(if (serverPath) "失败 ${result.failures.size} 项：\n"
                    else "失败 ${result.failures.size} 本：\n")
                    append(result.failures.joinToString("\n"))
                }
            },
        )
        library.clearImportResult()
    }

    val sourceBooks = if (usingServer) library.booksForCurrentServer(uiState.books)
        else uiState.books.filter { it.originResolved == BookOrigin.local }
    val selectedCollection = collections.firstOrNull { it.id == selectedCollectionId }
    // AND-P2-07：排序结果按输入 remember，避免每次滚动/筛选重组都重建中文 Collator 并重排整库。
    val visibleBooks = remember(
        sourceBooks,
        filter,
        uiState.sortOrder,
        selectedCollectionId,
        collections,
    ) {
        library.sorted(
            sourceBooks.filter(filter::matches).filter { book ->
                val collection = selectedCollection ?: return@filter true
                val key = bookKeyOf(book) ?: return@filter false
                key in collection.bookKeys
            },
            uiState.sortOrder,
        ).distinctBy { it.id }
    }
    // 下载状态只用来触发「未下载」角标的重算（WS-C 清掉陈旧 DONE 后磁盘命中会变）；
    // 不再作为是否下载的判据。cacheGeneration 在清缓存/LRU 淘汰后 +1，同样要触发重算。
    val downloadStates by library.downloadStates.collectAsState()
    val cacheGeneration by library.cache.generation.collectAsState()
    val failure = if (usingServer) (uiState.remote as? RemoteState.Failed)?.message else null


    // 来源恢复成服务器但这次启动还没刷新过（书架可能是空的）→ 自动拉一次。
    LaunchedEffect(usingServer) {
        if (usingServer && library.booksForCurrentServer(uiState.books).isEmpty() &&
            uiState.remote is RemoteState.Idle
        ) {
            library.startRefreshRemoteLibrary()
        }
    }

    fun setListMode(value: Boolean) {
        isList = value
        prefs.edit().putBoolean(LIST_MODE_KEY, value).apply()
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val available = maxWidth - padding * 2
        val target = if (isWide) 167.5.dp else 157.dp
        val computedColumns = floor(
            ((available + BooksTheme.gridSpacing) / (target + BooksTheme.gridSpacing)).toDouble()
        ).toInt().coerceIn(2, 6)
        val gridColumns = if (isWide) computedColumns else 2
        val columnCount = if (isList) 1 else gridColumns

        LazyVerticalGrid(
            columns = GridCells.Fixed(columnCount),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = padding,
                end = padding,
                top = 8.dp,
                bottom = 24.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(
                if (isList) 0.dp else BooksTheme.gridSpacing
            ),
            verticalArrangement = Arrangement.spacedBy(
                if (isList) 0.dp else BooksTheme.gridSpacing
            ),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    ScreenTitleRow(
                        title = "书库",
                        isWide = isWide,
                        applyHorizontalPadding = false,
                        titleContent = {
                            Row(
                                modifier = Modifier.clickable { showSources = true },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("书库", fontSize = BooksTheme.largeTitle, fontWeight = FontWeight.Bold, maxLines = 1)
                                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "选择书库位置")
                            }
                            DropdownMenu(expanded = showSources, onDismissRequest = { showSources = false }) {
                                DropdownMenuItem(text = { Text("本机") }, onClick = {
                                    library.setSource(com.leo.bookself.data.LibrarySource.LOCAL)
                                    filter = ShelfFilter.ALL
                                    showSources = false
                                })
                                if (settings.isConfigured) {
                                    DropdownMenuItem(text = { Text(serverLabel) }, onClick = {
                                        library.setSource(com.leo.bookself.data.LibrarySource.SERVER)
                                        filter = ShelfFilter.ALL
                                        showSources = false
                                    })
                                }
                                // 口径说明：这里只筛选「书库」列表；首页三个分区始终跟随
                                // 设置里当前激活的服务器（docs/PARITY.md）。
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "只筛选书库；首页跟随当前服务器",
                                            fontSize = 11.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    enabled = false,
                                    onClick = {},
                                )
                            }
                        },
                        actions = {
                            Box {
                                HeaderCircleButton(
                                    icon = Icons.Filled.Add,
                                    contentDescription = "导入图书",
                                    onClick = { showImportMenu = true },
                                )
                                DropdownMenu(expanded = showImportMenu, onDismissRequest = { showImportMenu = false }) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (importRunning) "正在导入…" else "从「文件」导入",
                                                fontSize = 15.sp,
                                            )
                                        },
                                        enabled = !importRunning,
                                        onClick = {
                                            showImportMenu = false
                                            importLauncher.launch(
                                                // 选择器不按 MIME 硬过滤：不少 DocumentProvider 把
                                                // EPUB 报成 application/octet-stream 或空 MIME；
                                                // 真正的类型校验在 ImportService 内按扩展名/文件头做。
                                                arrayOf("*/*")
                                            )
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("从服务器刷新书库", fontSize = 15.sp) },
                                        enabled = library.settingsStore.settings.isConfigured &&
                                            uiState.remote !is RemoteState.Loading &&
                                            !syncStatus.running,
                                        onClick = {
                                            showImportMenu = false
                                            // 与设置页同名入口一致：走仓库级全量同步，
                                            // 并跑在仓库长生命周期 scope（P1-3 / P1-1）。
                                            library.startFullSync()
                                        },
                                    )
                                    if (!library.settingsStore.settings.isConfigured) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    "先在「设置」里配置服务器",
                                                    fontSize = 12.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            },
                                            enabled = false,
                                            onClick = {},
                                        )
                                    }
                                }
                            }
                            SortViewMenu(
                                isList = isList,
                                sortOrder = uiState.sortOrder,
                                onListModeChange = ::setListMode,
                                onSortOrderChange = { library.setSortOrder(it) },
                            )
                            HeaderCircleButton(
                                icon = Icons.Filled.MoreHoriz,
                                contentDescription = "藏书",
                                onClick = { showCollections = true },
                            )
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        if (usingServer) serverLabel else "本机",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (filter != ShelfFilter.ALL) {
                        Spacer(Modifier.height(8.dp))
                        ActiveFilterChip(label = filter.label, onClear = { filter = ShelfFilter.ALL })
                    }
                    if (selectedCollection != null) {
                        Spacer(Modifier.height(8.dp))
                        ActiveFilterChip(
                            label = "收藏夹：${selectedCollection.name}",
                            onClear = { library.selectCollection(sourceTag(), null) },
                        )
                    }
                    collectionError?.let { message ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            message,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (isList) {
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }

            // 服务器书库刷新中 / 本机书库还在读盘时，不要显示「这里还没有图书」：
            // 用户会以为书被删/导入失败。
            val loadingLibrary = !uiState.ready
            val loadingServer = usingServer && uiState.remote is RemoteState.Loading
            if (visibleBooks.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyShelf(
                        title = when {
                            loadingLibrary -> "正在载入书库…"
                            loadingServer -> "正在载入服务器书库…"
                            failure == null -> "这里还没有图书"
                            else -> "无法载入服务器书库"
                        },
                        message = when {
                            loadingLibrary -> "正在读取本机书库，请稍候。"
                            loadingServer -> "正在从服务器读取图书列表，请稍候。"
                            failure != null -> failure
                            else -> "从「藏书」中选择其他分组，或导入新的图书。"
                        },
                        extraMessage = if (failure != null) {
                            "到「设置」检查服务器与图书文件夹，然后点「从服务器刷新书库」。"
                        } else {
                            null
                        },
                        icon = when {
                            loadingServer -> Icons.Filled.Book
                            failure != null -> Icons.Filled.Warning
                            else -> Icons.Filled.Book
                        },
                        modifier = Modifier.padding(top = 64.dp),
                    )
                }
            } else {
                if (failure != null) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        ServerFailureBanner(message = failure)
                    }
                }

                itemsIndexed(
                    items = visibleBooks,
                    key = { _, book -> book.id },
                ) { index, book ->
                    // 真实封面按需拉取：格子被组合（真正滚到眼前）才去 SMB 取，刷新整库时不抓全库。
                    LaunchedEffect(book.id) { library.requestRemoteCovers(listOf(book)) }
                    var needsDownload by remember(book.id) { mutableStateOf(false) }
                    val bookDownloadState = downloadStates[book.id]
                    // key 里带上 coverName：详情页「下载到本机」成功后会把封面写回书架，
                    // 只监听 id/path 时这个 cell 不会重查，icloud 角标会一直残留。
                    // AND-P1-10：角标只认磁盘命中（cachedFile == null）；下载状态变化
                    // （下完 / WS-C 清掉陈旧 DONE）也要重查，缓存被清后角标能自己回来。
                    // cacheGeneration 在清缓存/LRU 淘汰后 +1，同样进 key 触发重查。
                    LaunchedEffect(
                        book.id,
                        book.remotePath,
                        book.coverName,
                        bookDownloadState,
                        cacheGeneration,
                    ) {
                        if (book.originResolved == BookOrigin.server) {
                            // touch = false：列表渲染只是探测，不能刷新缓存 LRU。
                            needsDownload = withContext(Dispatchers.IO) {
                                library.parser.cachedFile(book, touch = false) == null
                            }
                        }
                    }
                    val syncState = syncUi[book.id]?.state
                    val canSync = book.originResolved == BookOrigin.server
                    if (isList) {
                        Column {
                            LibraryListRow(
                                book = book,
                                authorText = authorLine(book.author, library.settingsStore.sourceNameFor(book)),
                                onOpen = { onOpenBook(book) },
                                onToggleFinished = { library.toggleFinished(it) },
                                needsDownload = needsDownload,
                                syncState = syncState,
                                onSync = if (canSync) ({ startSync(book) }) else null,
                                menuExtra = { target, closeMenu ->
                                    ShelfCollectionsMenu(
                                        collections = collections,
                                        bookKey = bookKeyOf(target),
                                        busy = collectionBusy,
                                        onToggle = { toggleCollection(target, it) },
                                        onCreate = {
                                            createCollectionFor = target
                                            newCollectionName = ""
                                            showCreateCollection = true
                                        },
                                        closeMenu = closeMenu,
                                    )
                                },
                            )
                            if (index != visibleBooks.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 66.dp),
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                                )
                            }
                        }
                    } else {
                        LibraryGridCell(
                            book = book,
                            onOpen = { onOpenBook(book) },
                            onToggleFinished = { library.toggleFinished(it) },
                            needsDownload = needsDownload,
                            syncState = syncState,
                            onSync = if (canSync) ({ startSync(book) }) else null,
                            menuExtra = { target, closeMenu ->
                                ShelfCollectionsMenu(
                                    collections = collections,
                                    bookKey = bookKeyOf(target),
                                    busy = collectionBusy,
                                    onToggle = { toggleCollection(target, it) },
                                    onCreate = {
                                        createCollectionFor = target
                                        newCollectionName = ""
                                        showCreateCollection = true
                                    },
                                    closeMenu = closeMenu,
                                )
                            },
                        )
                    }
                }
            }
        }

        if (showCollections) {
            ModalBottomSheet(
                onDismissRequest = { showCollections = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = MaterialTheme.colorScheme.background,
            ) {
                CollectionsSheet(
                    books = sourceBooks,
                    collections = collections,
                    selectedCollectionId = selectedCollectionId,
                    collectionBusy = collectionBusy,
                    countFor = { collection ->
                        sourceBooks.count { book ->
                            val key = bookKeyOf(book)
                            key != null && key in collection.bookKeys
                        }
                    },
                    onSelect = { selected ->
                        filter = selected
                        library.selectCollection(sourceTag(), null)
                        showCollections = false
                    },
                    onSelectCollection = { collection ->
                        library.selectCollection(sourceTag(), collection.id)
                        showCollections = false
                    },
                    onRename = { collection ->
                        renameCollectionTarget = collection
                        renameCollectionName = collection.name
                        renameCollectionError = null
                        collectionError = null
                        showCollections = false
                    },
                    onDelete = { collection ->
                        deleteCollectionTarget = collection
                        collectionError = null
                        showCollections = false
                    },
                    onCreate = {
                        createCollectionFor = null
                        newCollectionName = ""
                        collectionError = null
                        showCreateCollection = true
                        showCollections = false
                    },
                    onDismiss = { showCollections = false },
                )
            }
        }
    }

    importNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = { importNotice = null },
            title = { Text(notice.title) },
            text = { Text(notice.message) },
            confirmButton = {
                TextButton(onClick = { importNotice = null }) { Text("好") }
            },
        )
    }

    conflictPrompt?.let { (book, conflict) ->
        SyncConflictDialog(
            book = book,
            conflict = conflict,
            onChoose = { resolveConflict(book, it) },
            onDismiss = { if (!conflictBusy) conflictPrompt = null },
            busy = conflictBusy,
        )
    }

    failurePrompt?.let { (book, message, canRetry) ->
        SyncFailureDialog(
            book = book,
            message = message,
            canRetry = canRetry,
            onRetry = {
                failurePrompt = null
                startSync(book)
            },
            onDismiss = { failurePrompt = null },
        )
    }

    if (showCreateCollection) {
        AlertDialog(
            onDismissRequest = {
                if (!collectionBusy) {
                    showCreateCollection = false
                    createCollectionFor = null
                }
            },
            title = { Text("新建收藏夹", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(
                        value = newCollectionName,
                        onValueChange = { newCollectionName = it },
                        placeholder = { Text("收藏夹名称") },
                        singleLine = true,
                    )
                    createCollectionFor?.let { book ->
                        Text(
                            "创建后会把《${book.title}》加入这个收藏夹。",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    // 失败原因就地显示在对话框内：对话框不关，用户知道为什么失败。
                    collectionError?.let { message ->
                        Text(
                            message,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !collectionBusy && newCollectionName.trim().isNotEmpty(),
                    onClick = { createCollection(newCollectionName) },
                ) { Text(if (collectionBusy) "正在保存…" else "创建") }
            },
            dismissButton = {
                TextButton(
                    enabled = !collectionBusy,
                    onClick = {
                        showCreateCollection = false
                        createCollectionFor = null
                    },
                ) { Text("取消") }
            },
        )
    }

    renameCollectionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = {
                if (!collectionBusy) {
                    renameCollectionTarget = null
                    renameCollectionError = null
                }
            },
            title = { Text("重命名收藏夹", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(
                        value = renameCollectionName,
                        onValueChange = { renameCollectionName = it },
                        placeholder = { Text("收藏夹名称") },
                        singleLine = true,
                        isError = renameCollectionError != null,
                    )
                    Text(
                        "名称需为 1 至 80 个字符，且不能与其它收藏夹重名。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    Text(
                        "原名称：《${target.name}》",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    // 校验失败（空名 / 超长 / 重名）就地提示，对话框不关。
                    renameCollectionError?.let { message ->
                        Text(
                            message,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !collectionBusy && renameCollectionName.trim().isNotEmpty(),
                    onClick = { renameCollection(target, renameCollectionName) },
                ) { Text(if (collectionBusy) "正在保存…" else "重命名") }
            },
            dismissButton = {
                TextButton(
                    enabled = !collectionBusy,
                    onClick = {
                        renameCollectionTarget = null
                        renameCollectionError = null
                    },
                ) { Text("取消") }
            },
        )
    }

    deleteCollectionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!collectionBusy) deleteCollectionTarget = null },
            title = { Text("删除收藏夹？", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("将删除收藏夹「${target.name}」。收藏夹里的书不会从书库删除，只是不再属于这个收藏夹。")
                    collectionError?.let { message ->
                        Text(
                            message,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !collectionBusy,
                    onClick = { deleteCollection(target) },
                ) {
                    Text(
                        if (collectionBusy) "正在删除…" else "删除",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !collectionBusy,
                    onClick = { deleteCollectionTarget = null },
                ) { Text("取消") }
            },
        )
    }
}

// MARK: - Header menu

@Composable
private fun SortViewMenu(
    isList: Boolean,
    sortOrder: BookSortOrder,
    onListModeChange: (Boolean) -> Unit,
    onSortOrderChange: (BookSortOrder) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        HeaderCircleButton(
            icon = Icons.Filled.Menu,
            contentDescription = "排序方式与显示方式",
            onClick = { expanded = true },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            MenuLabel("显示方式")
            DropdownMenuItem(
                text = { Text("网格", fontSize = 15.sp) },
                onClick = {
                    onListModeChange(false)
                    expanded = false
                },
                trailingIcon = {
                    if (!isList) MenuCheck()
                },
            )
            DropdownMenuItem(
                text = { Text("列表", fontSize = 15.sp) },
                onClick = {
                    onListModeChange(true)
                    expanded = false
                },
                trailingIcon = {
                    if (isList) MenuCheck()
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
            MenuLabel("排序方式")
            BookSortOrder.entries.forEach { order ->
                DropdownMenuItem(
                    text = { Text(order.label, fontSize = 15.sp) },
                    onClick = {
                        onSortOrderChange(order)
                        expanded = false
                    },
                    trailingIcon = {
                        if (sortOrder == order) MenuCheck()
                    },
                )
            }
        }
    }
}

@Composable
private fun MenuLabel(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun MenuCheck() {
    Icon(
        imageVector = Icons.Filled.Check,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(18.dp),
    )
}

// MARK: - Active filter chip

@Composable
private fun ActiveFilterChip(
    label: String,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(start = 12.dp, end = 2.dp)
            .height(32.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .clickable(onClickLabel = "清除筛选", onClick = onClear),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

// MARK: - Server failure banner

@Composable
private fun ServerFailureBanner(message: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Warning,
            contentDescription = null,
            tint = BooksTheme.accent,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = "服务器书库刷新失败：$message",
            fontSize = 13.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RemoteCloudIcon() {
    Icon(Icons.Filled.CloudQueue, contentDescription = "尚未下载到本机",
        tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
}

// MARK: - Grid cell

@Composable
private fun LibraryGridCell(
    book: Book,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
    needsDownload: Boolean,
    syncState: BookSyncState?,
    onSync: (() -> Unit)?,
    menuExtra: (@Composable (Book, () -> Unit) -> Unit)?,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        BookCover(
            book = book,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f / BooksTheme.coverAspect)
                .clickable(onClick = onOpen),
        )
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = book.progressText,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            SyncStatusBadge(syncState, modifier = Modifier.padding(end = 5.dp), size = 14.dp)
            if (needsDownload) RemoteCloudIcon()
            BookOverflowMenu(
                book = book,
                onToggleFinished = onToggleFinished,
                iconSize = 13.dp,
                touchWidth = 24.dp,
                touchHeight = 20.dp,
                syncState = syncState,
                onSync = onSync,
                extraMenu = if (menuExtra != null) {
                    { closeMenu -> menuExtra(book, closeMenu) }
                } else {
                    null
                },
            )
        }
    }
}

// MARK: - List row

@Composable
private fun LibraryListRow(
    book: Book,
    authorText: String,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
    needsDownload: Boolean,
    syncState: BookSyncState?,
    onSync: (() -> Unit)?,
    menuExtra: (@Composable (Book, () -> Unit) -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BookCover(
                book = book,
                modifier = Modifier.size(width = 52.dp, height = 78.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = book.title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = authorText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = book.progressText,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
        SyncStatusBadge(syncState, modifier = Modifier.padding(start = 5.dp), size = 14.dp)
        if (needsDownload) RemoteCloudIcon()
        BookOverflowMenu(
            book = book,
            onToggleFinished = onToggleFinished,
            modifier = Modifier.padding(start = 4.dp),
            iconSize = 13.dp,
            touchWidth = 28.dp,
            touchHeight = 32.dp,
            syncState = syncState,
            onSync = onSync,
            extraMenu = if (menuExtra != null) {
                { closeMenu -> menuExtra(book, closeMenu) }
            } else {
                null
            },
        )
    }
}

// MARK: - Collections sheet

@Composable
private fun CollectionsSheet(
    books: List<Book>,
    collections: List<ShelfCollection>,
    selectedCollectionId: String?,
    collectionBusy: Boolean,
    countFor: (ShelfCollection) -> Int,
    onSelect: (ShelfFilter) -> Unit,
    onSelectCollection: (ShelfCollection) -> Unit,
    onRename: (ShelfCollection) -> Unit,
    onDelete: (ShelfCollection) -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(top = 18.dp, bottom = 10.dp),
        ) {
            Text(
                text = "藏书",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.align(Alignment.Center),
            )
            SheetCloseButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }

        listOf(ShelfFilter.FINISHED to Icons.Filled.CheckCircle, ShelfFilter.UNFINISHED to Icons.Filled.BookmarkBorder)
            .forEach { (filter, icon) ->
                CollectionsRow(icon, filter.label, books.count(filter::matches)) { onSelect(filter) }
            }
        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
        listOf(ShelfFilter.PDF to Icons.Filled.PictureAsPdf, ShelfFilter.EPUB to Icons.Filled.Book)
            .forEach { (filter, icon) ->
                CollectionsRow(icon, filter.label, books.count(filter::matches)) { onSelect(filter) }
            }

        HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
        Text(
            text = "收藏夹",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        )
        CollectionsRow(Icons.Filled.CreateNewFolder, "新建收藏夹", 0, enabled = !collectionBusy) {
            onCreate()
        }
        collections.forEach { collection ->
            CollectionsRow(
                icon = Icons.Filled.Folder,
                title = collection.name,
                count = countFor(collection),
                selected = collection.id == selectedCollectionId,
                enabled = !collectionBusy,
                onClick = { onSelectCollection(collection) },
                trailing = {
                    CollectionRowMenu(
                        name = collection.name,
                        enabled = !collectionBusy,
                        onRename = { onRename(collection) },
                        onDelete = { onDelete(collection) },
                    )
                },
            )
        }
    }
}

/** 收藏夹行尾菜单：重命名 / 删除（与书籍「更多」菜单同样用 DropdownMenu）。 */
@Composable
private fun CollectionRowMenu(
    name: String,
    enabled: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Icon(
            imageVector = Icons.Filled.MoreHoriz,
            contentDescription = "管理收藏夹「$name」",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled) { expanded = true }
                .padding(6.dp),
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("重命名", fontSize = 14.sp) },
                onClick = {
                    expanded = false
                    onRename()
                },
            )
            DropdownMenuItem(
                text = { Text("删除", fontSize = 14.sp, color = MaterialTheme.colorScheme.error) },
                onClick = {
                    expanded = false
                    onDelete()
                },
            )
        }
    }
}

/** 书籍「更多」菜单里的收藏夹段落：加入/移出 + 新建（新建时可顺手把本书放进去）。 */
@Composable
private fun ShelfCollectionsMenu(
    collections: List<ShelfCollection>,
    bookKey: String?,
    busy: Boolean,
    onToggle: (ShelfCollection) -> Unit,
    onCreate: () -> Unit,
    closeMenu: () -> Unit,
) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
    Text(
        text = "收藏夹",
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    if (bookKey == null) {
        DropdownMenuItem(
            text = { Text("服务器未配置，无法读写收藏夹", fontSize = 13.sp) },
            enabled = false,
            onClick = {},
        )
        return
    }
    collections.forEach { collection ->
        val inCollection = bookKey in collection.bookKeys
        DropdownMenuItem(
            text = {
                Text(
                    if (inCollection) "移出「${collection.name}」" else "加入「${collection.name}」",
                    fontSize = 14.sp,
                )
            },
            trailingIcon = {
                if (inCollection) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            },
            enabled = !busy,
            onClick = {
                closeMenu()
                onToggle(collection)
            },
        )
    }
    DropdownMenuItem(
        text = { Text("新建收藏夹…", fontSize = 14.sp) },
        enabled = !busy,
        onClick = {
            closeMenu()
            onCreate()
        },
    )
}

@Composable
private fun CollectionsRow(
    icon: ImageVector,
    title: String,
    count: Int,
    selected: Boolean = false,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = title,
            fontSize = 17.sp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = count.toString(),
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (trailing != null) {
            trailing()
        } else {
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
