package com.leo.bookself.ui.screens

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.LibrarySource
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.authorLine
import com.leo.bookself.services.EInkMode
import com.leo.bookself.services.SearchText
import com.leo.bookself.ui.components.BookCover
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray

private const val RECENTS_KEY = "bookself.search.recents"
private const val RECENTS_LIMIT = 6

/** 输入防抖下限：连续击键间隔小于 300ms 不重算结果（E-Ink 上避免每键整表重组）。 */
internal const val SEARCH_DEBOUNCE_MS = 300L

/** 结果上限：只组合前 50 条；超出的部分不渲染，列表尾部明确提示。 */
internal const val SEARCH_RESULT_LIMIT = 50

/** 结果窗口：shownCount 是实际渲染条数，truncated 表示还有未显示的结果。 */
internal data class SearchResultWindow(val shownCount: Int, val truncated: Boolean)

internal fun searchResultWindow(total: Int): SearchResultWindow {
    val shown = total.coerceAtMost(SEARCH_RESULT_LIMIT)
    return SearchResultWindow(shownCount = shown, truncated = total > SEARCH_RESULT_LIMIT)
}

/** 折叠后的搜索结果索引：title/author 只在书库变化时计算一次（见 SearchScreen 注释）。 */
private data class SearchEntry(
    val book: Book,
    val title: String,
    val author: String,
)

/**
 * 搜索 — 按当前书库来源搜索（本机或选中的服务器）。40dp 圆角输入框，最近搜索
 * 持久化在 iOS 同键 SharedPreferences。
 *
 * 性能：折叠索引（ICU 拼音转写 Han-Latin）按「书库列表 + 当前服务器」在
 * Dispatchers.Default 上构建一次，输入时只折叠查询串并做 O(n) contains。
 * 结果列表用 LazyColumn，命中几百本也只组合首屏，不再一次性组合全部行。
 */
@Composable
fun SearchScreen(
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
    // E-Ink Mode 重启生效：Application 启动读一次 prefs，本会话只读快照。
    val eInk = EInkMode.isBootEnabled
    EnsureImeResize()
    val dismissIme = rememberImeDismiss()

    var query by rememberSaveable { mutableStateOf("") }
    var recents by remember { mutableStateOf(loadRecents(prefs)) }
    var fieldFocused by remember { mutableStateOf(false) }

    // 输入防抖（≥300ms）：连续击键只算最后一次；清空输入则立即收起结果。
    var debouncedQuery by remember { mutableStateOf("") }
    LaunchedEffect(query) {
        val next = query.trim()
        if (next.isEmpty()) {
            debouncedQuery = ""
        } else {
            delay(SEARCH_DEBOUNCE_MS)
            debouncedQuery = next
        }
    }

    val trimmed = query.trim()
    val pendingInput = trimmed.isNotEmpty() && trimmed != debouncedQuery
    // 搜索跟随书库来源：选「本机」只搜本机书；选服务器只搜当前那台服务器的书。
    // 以前无论来源一律 accessibleBooks（本机+当前服务器），与空态文案矛盾。
    val source = uiState.source
    val searchable = remember(uiState.books, source, uiState.activeServerID, library.settingsStore.settings) {
        if (source == LibrarySource.SERVER) {
            library.booksForCurrentServer(uiState.books)
        } else {
            uiState.books.filter { it.originResolved == BookOrigin.local }
        }
    }
    // 折叠索引在 Default 线程构建：279 本书 × 每字符一次 ICU 转写不能放在组合里。
    val foldedIndex by produceState(
        initialValue = emptyList<SearchEntry>(),
        searchable,
        uiState.activeServerID,
        source,
    ) {
        value = withContext(Dispatchers.Default) {
            searchable.map { book ->
                SearchEntry(
                    book = book,
                    title = SearchText.fold(book.title),
                    author = SearchText.fold(book.author),
                )
            }
        }
    }
    val foldedQuery = remember(debouncedQuery) {
        if (debouncedQuery.isEmpty()) "" else SearchText.fold(debouncedQuery)
    }
    val results = remember(debouncedQuery, foldedQuery, foldedIndex) {
        if (foldedQuery.isEmpty()) {
            emptyList()
        } else {
            foldedIndex
                .filter { entry ->
                    entry.title.contains(foldedQuery) ||
                        entry.author.contains(foldedQuery) ||
                        entry.book.title.contains(debouncedQuery, ignoreCase = true) ||
                        entry.book.author.contains(debouncedQuery, ignoreCase = true)
                }
                .map { it.book }
                .sortedBy { it.title }
        }
    }
    // 索引尚未建好（首次进入 / 刚切换书库）时给一个明确的加载态，而不是短暂的「没有找到」。
    val indexing = debouncedQuery.isNotEmpty() && searchable.isNotEmpty() && foldedIndex.size != searchable.size
    // 只渲染前 50 条；更多命中在列表尾部提示（避免一次组合几百行）。
    val uniqueResults = remember(results) { results.distinctBy { it.id } }
    val resultWindow = remember(uniqueResults) { searchResultWindow(uniqueResults.size) }
    val shownResults = remember(uniqueResults, resultWindow) { uniqueResults.take(resultWindow.shownCount) }
    // 搜索结果里的服务器书按需补真实封面：去抖 + 限流，逐键输入不再每帧发 SMB 请求。
    LaunchedEffect(results, eInk) {
        if (results.isEmpty() || eInk) return@LaunchedEffect
        delay(350)
        library.requestRemoteCovers(results.take(16))
    }

    fun commitSearch() {
        if (trimmed.isEmpty()) return
        fieldFocused = false
        dismissIme()
        val updated = (
            listOf(trimmed) + recents.filterNot { it.equals(trimmed, ignoreCase = true) }
        ).take(RECENTS_LIMIT)
        recents = updated
        persistRecents(prefs, updated)
    }

    fun clearRecents() {
        recents = emptyList()
        persistRecents(prefs, emptyList())
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .then(if (isWide) Modifier.widthIn(max = 760.dp) else Modifier)
                .fillMaxWidth()
                // 始终 imePadding：IME 不可见时 inset 为 0，避免每帧读 isImeVisible 触发整页重组。
                .imePadding(),
            contentPadding = PaddingValues(start = padding, end = padding, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item {
                Text(
                    text = "搜索",
                    fontSize = BooksTheme.largeTitle,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }

            item {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    onCommit = { commitSearch() },
                    onFocusChanged = { fieldFocused = it },
                )
            }

            if (trimmed.isEmpty()) {
                item {
                    RecentSearches(
                        recents = recents,
                        onSelect = { query = it },
                        onClear = { clearRecents() },
                    )
                }
            } else if (pendingInput || indexing) {
                item {
                    Text(
                        text = "正在搜索…",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            } else if (results.isEmpty()) {
                item {
                    Text(
                        text = "没有找到与「$trimmed」匹配的图书",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            } else {
                itemsIndexed(shownResults, key = { _, book -> book.id }) { index, book ->
                    SearchResultRow(
                        book = book,
                        authorText = authorLine(book.author, library.settingsStore.sourceNameFor(book)),
                        onClick = {
                            fieldFocused = false
                            dismissIme()
                            // 点结果也是「一次搜索」：与键盘提交同样写进最近搜索，
                            // 否则用户最常见的路径（点第一条结果）永远不记录。
                            commitSearch()
                            onOpenBook(book)
                        },
                    )
                    if (index != shownResults.lastIndex) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 64.dp),
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                        )
                    }
                }
                if (resultWindow.truncated) {
                    item {
                        Text(
                            text = "仅显示前 $SEARCH_RESULT_LIMIT 条",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

// MARK: - Search field

@Composable
private fun SearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onCommit: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.Search,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { state -> onFocusChanged(state.isFocused) }
                    .semantics { contentDescription = "搜索书库" },
                singleLine = true,
                textStyle = TextStyle(
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(BooksTheme.accent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Text,
                    capitalization = KeyboardCapitalization.None,
                    imeAction = ImeAction.Search,
                ),
                keyboardActions = KeyboardActions(onSearch = { onCommit() }),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = "你的书库",
                                fontSize = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (query.trim().isNotEmpty()) {
                Box(
                    modifier = Modifier
                        // 视觉仍 24dp，命中区扩到行高 40dp（Surface 高度上限），
                        // 低于 M3 建议的 48dp 时不至于只有 24×24。
                        .size(width = 40.dp, height = 40.dp)
                        .clip(CircleShape)
                        .clickable(onClickLabel = "清除搜索", onClick = { onQueryChange("") })
                        .semantics { contentDescription = "清除搜索" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

// MARK: - Recents

@Composable
private fun RecentSearches(
    recents: List<String>,
    onSelect: (String) -> Unit,
    onClear: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "最近搜索",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            if (recents.isNotEmpty()) {
                Text(
                    text = "清除",
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClickLabel = "清除最近搜索", onClick = onClear)
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        if (recents.isEmpty()) {
            Text(
                text = "搜索书名或作者，结果来自当前书库（本机或选中的服务器）。",
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 10.dp),
            )
        } else {
            recents.forEachIndexed { index, term ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = { onSelect(term) })
                        .padding(vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = term,
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (index != recents.lastIndex) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 24.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                    )
                }
            }
        }
    }
}

// MARK: - Results

@Composable
private fun SearchResultRow(
    book: Book,
    authorText: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BookCover(
            book = book,
            modifier = Modifier.size(width = 52.dp, height = 78.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = book.title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = authorText,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = book.progressText,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - Persistence

private fun loadRecents(prefs: SharedPreferences): List<String> {
    val raw = prefs.getString(RECENTS_KEY, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        val result = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val value = array.optString(index, "")
            if (value.isNotBlank()) result.add(value)
        }
        result.take(RECENTS_LIMIT)
    }.getOrDefault(emptyList())
}

private fun persistRecents(prefs: SharedPreferences, recents: List<String>) {
    prefs.edit().putString(RECENTS_KEY, JSONArray(recents).toString()).apply()
}
