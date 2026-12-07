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
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.leo.bookself.data.LibraryFilter
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.ui.components.BookCover
import com.leo.bookself.ui.components.BookOverflowMenu
import com.leo.bookself.ui.components.EmptyShelf
import com.leo.bookself.ui.components.HeaderCircleButton
import com.leo.bookself.ui.components.ScreenTitleRow
import com.leo.bookself.ui.components.SheetCloseButton
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.launch
import kotlin.math.floor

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
    var showImportMenu by remember { mutableStateOf(false) }
    var importNotice by remember { mutableStateOf<ImportNotice?>(null) }
    var isImporting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty() && !isImporting) {
            isImporting = true
            scope.launch {
                try {
                    val result = library.importer.importUris(uris)
                    library.upsertImported(result.imported)
                    val title = when {
                        result.failures.isEmpty() -> "导入完成"
                        result.imported.isNotEmpty() -> "已导入 ${result.imported.size} 本，部分文件失败"
                        else -> "导入失败"
                    }
                    importNotice = ImportNotice(
                        title = title,
                        message = buildString {
                            if (result.imported.isNotEmpty()) {
                                append("成功导入 ${result.imported.size} 本。")
                            }
                            if (result.failures.isNotEmpty()) {
                                if (isNotEmpty()) append("\n\n")
                                append("失败 ${result.failures.size} 本：\n")
                                append(result.failures.joinToString("\n"))
                            }
                        },
                    )
                } finally {
                    isImporting = false
                }
            }
        }
    }

    val visibleBooks = remember(uiState.books, uiState.filter) {
        library.filtered(uiState.books, uiState.filter)
    }
    val failure = (uiState.remote as? RemoteState.Failed)?.message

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
                                                if (isImporting) "正在导入…" else "从「文件」导入",
                                                fontSize = 15.sp,
                                            )
                                        },
                                        enabled = !isImporting,
                                        onClick = {
                                            showImportMenu = false
                                            importLauncher.launch(
                                                arrayOf("application/epub+zip", "application/pdf")
                                            )
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("从服务器刷新书库", fontSize = 15.sp) },
                                        enabled = library.settingsStore.settings.isConfigured &&
                                            uiState.remote !is RemoteState.Loading,
                                        onClick = {
                                            showImportMenu = false
                                            scope.launch { library.refreshRemoteLibrary() }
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            LibraryFilter.ALL,
                            LibraryFilter.LOCAL,
                            LibraryFilter.SERVER,
                            LibraryFilter.PDF,
                        ).forEach { filter ->
                            FilterChip(
                                selected = uiState.filter == filter,
                                onClick = { library.setFilter(filter) },
                                label = { Text(filter.label, fontSize = 13.sp) },
                            )
                        }
                    }
                    if (uiState.filter in listOf(LibraryFilter.UNREAD, LibraryFilter.READING, LibraryFilter.FINISHED)) {
                        Spacer(Modifier.height(16.dp))
                        ActiveFilterChip(
                            label = uiState.filter.label,
                            onClear = { library.setFilter(LibraryFilter.ALL) },
                        )
                    }
                    if (isList) {
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }

            if (visibleBooks.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    EmptyShelf(
                        title = if (failure == null) "这里还没有图书" else "无法载入服务器书库",
                        message = failure
                            ?: "从「藏书」中选择其他分组，或导入新的图书。",
                        extraMessage = if (failure != null) {
                            "到「设置」检查服务器与图书文件夹，然后点「从服务器刷新书库」。"
                        } else {
                            null
                        },
                        icon = if (failure != null) Icons.Filled.Warning else Icons.Filled.Book,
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
                    if (isList) {
                        Column {
                            LibraryListRow(
                                book = book,
                                onOpen = { onOpenBook(book) },
                                onToggleFinished = { library.toggleFinished(it) },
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
                    readingCount = visibleCount(library, uiState.books, LibraryFilter.UNREAD),
                    finishedCount = visibleCount(library, uiState.books, LibraryFilter.FINISHED),
                    bookCount = uiState.books.size,
                    pdfCount = visibleCount(library, uiState.books, LibraryFilter.PDF),
                    onSelect = { filter ->
                        library.setFilter(filter)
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
}

private fun visibleCount(
    library: LibraryRepository,
    books: List<Book>,
    filter: LibraryFilter,
): Int = library.filtered(books, filter).size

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

// MARK: - Grid cell

@Composable
private fun LibraryGridCell(
    book: Book,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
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
            BookOverflowMenu(
                book = book,
                onToggleFinished = onToggleFinished,
                iconSize = 13.dp,
                touchWidth = 24.dp,
                touchHeight = 20.dp,
            )
        }
    }
}

// MARK: - List row

@Composable
private fun LibraryListRow(
    book: Book,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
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
                    text = book.authorText,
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
        BookOverflowMenu(
            book = book,
            onToggleFinished = onToggleFinished,
            modifier = Modifier.padding(start = 4.dp),
            iconSize = 13.dp,
            touchWidth = 28.dp,
            touchHeight = 32.dp,
        )
    }
}

// MARK: - Collections sheet

@Composable
private fun CollectionsSheet(
    readingCount: Int,
    finishedCount: Int,
    bookCount: Int,
    pdfCount: Int,
    onSelect: (LibraryFilter) -> Unit,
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

        CollectionsRow(
            icon = Icons.Filled.BookmarkBorder,
            title = "想读",
            count = readingCount,
            onClick = { onSelect(LibraryFilter.UNREAD) },
        )
        CollectionsRow(
            icon = Icons.Filled.CheckCircle,
            title = "已读完",
            count = finishedCount,
            onClick = { onSelect(LibraryFilter.FINISHED) },
        )
        CollectionsRow(
            icon = Icons.Filled.Book,
            title = "图书",
            count = bookCount,
            onClick = { onSelect(LibraryFilter.ALL) },
        )
        CollectionsRow(
            icon = Icons.Filled.PictureAsPdf,
            title = "PDF",
            count = pdfCount,
            onClick = { onSelect(LibraryFilter.PDF) },
        )

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
        )

        Text(
            text = "我的合集",
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        CollectionsRow(
            icon = Icons.Filled.BookmarkBorder,
            title = "2026 未读",
            count = readingCount,
            onClick = { onSelect(LibraryFilter.UNREAD) },
        )
        CollectionsRow(
            icon = Icons.Filled.Book,
            title = "我的图书",
            count = bookCount,
            onClick = { onSelect(LibraryFilter.ALL) },
        )
    }
}

@Composable
private fun CollectionsRow(
    icon: ImageVector,
    title: String,
    count: Int,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = title,
            fontSize = 17.sp,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = count.toString(),
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}
