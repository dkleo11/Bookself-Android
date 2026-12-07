package com.leo.bookself.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.widget.TextView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.BookHighlight
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.services.BookPaginator
import com.leo.bookself.services.ReaderPage
import com.leo.bookself.services.SidecarStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max

private data class ReaderThemeSpec(
    val key: String,
    val label: String,
    val lightBackground: Long,
    val darkBackground: Long,
    val lightText: Long,
    val darkText: Long,
    val swatch: Long,
    val bold: Boolean = false,
)

private val ReaderThemes = listOf(
    ReaderThemeSpec("original", "原始", 0xFFFFFFFF, 0xFF000000, 0xFF1A1A1A, 0xFFEDEDED, 0xFF000000),
    ReaderThemeSpec("quiet", "低调", 0xFFEDEDEF, 0xFF1C1C1F, 0xFF1A1A1A, 0xFFEDEDED, 0xFF1C1C1F),
    ReaderThemeSpec("paper", "纸张", 0xFFF7F0E0, 0xFF17171A, 0xFF1A1A1A, 0xFFEDEDED, 0xFF38352F),
    ReaderThemeSpec("bold", "粗体", 0xFFFFFFFF, 0xFF000000, 0xFF000000, 0xFFFFFFFF, 0xFF000000, bold = true),
    ReaderThemeSpec("calm", "平静", 0xFFEDEBDF, 0xFF21241C, 0xFF333328, 0xFFDEDBC9, 0xFF3F3D2E),
    ReaderThemeSpec("focus", "专注", 0xFFFAF5EE, 0xFF1A1412, 0xFF2E2824, 0xFFE8E0D3, 0xFF2E241C),
)

private val HighlightPalette = listOf(
    "#FFD54A" to "黄色",
    "#FF9EB5" to "粉色",
    "#9BC7FF" to "蓝色",
    "#A8E6A1" to "绿色",
    "#D5B8FF" to "紫色",
)

/** 与 iOS 一致的示例正文（历史样书没有真实文件时使用，页首标明示例）。 */
private val SAMPLE_READER_TEXT = """桃花源记

晋太元中，武陵人捕鱼为业。缘溪行，忘路之远近。忽逢桃花林，夹岸数百步，中无杂树，芳草鲜美，落英缤纷。渔人甚异之。复前行，欲穷其林。

林尽水源，便得一山，山有小口，仿佛若有光。便舍船，从口入。初极狭，才通人。复行数十步，豁然开朗。土地平旷，屋舍俨然，有良田、美池、桑竹之属。阡陌交通，鸡犬相闻。其中往来种作，男女衣着，悉如外人。黄发垂髫，并怡然自乐。

见渔人，乃大惊，问所从来。具答之。便要还家，设酒杀鸡作食。村中闻有此人，咸来问讯。自云先世避秦时乱，率妻子邑人来此绝境，不复出焉，遂与外人间隔。问今是何世，乃不知有汉，无论魏晋。此人一一为具言所闻，皆叹惋。余人各复延至其家，皆出酒食。停数日，辞去。此中人语云：「不足为外人道也。」

既出，得其船，便扶向路，处处志之。及郡下，诣太守，说如此。太守即遣人随其往，寻向所志，遂迷，不复得路。

南阳刘子骥，高尚士也，闻之，欣然规往。未果，寻病终。后遂无问津者。""".trimIndent()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    repo: LibraryRepository,
    bookId: String,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val book = remember(bookId) { repo.bookById(bookId) }
    if (book == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("找不到这本书") }
        return
    }

    val prefs = remember { context.getSharedPreferences("bookself", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val darkSystem = androidx.compose.foundation.isSystemInDarkTheme()

    var themeRaw by remember { mutableStateOf(prefs.getString("bookself.reader.theme", "original") ?: "original") }
    var fontSize by remember { mutableStateOf(prefs.getFloat("bookself.reader.fontSize", 20f).coerceIn(14f, 32f)) }
    var lineMultiplier by remember { mutableStateOf(prefs.getFloat("bookself.reader.lineHeight", 2f).coerceIn(1f, 3f)) }
    var charSpacing by remember { mutableStateOf(prefs.getFloat("bookself.reader.charSpacing", 0f).coerceIn(0f, 10f)) }
    var pageMargin by remember { mutableStateOf(prefs.getFloat("bookself.reader.pageMargin", 0.02f).coerceIn(0f, 0.10f)) }
    var customBold by remember { mutableStateOf(prefs.getBoolean("bookself.reader.bold", false)) }
    var customFont by remember { mutableStateOf(prefs.getString("bookself.reader.customFont", "system") ?: "system") }
    var customAlignment by remember { mutableStateOf(prefs.getString("bookself.reader.customAlignment", "left") ?: "left") }
    var allowJustify by remember { mutableStateOf(prefs.getInt("bookself.reader.allowJustify", 1) == 1) }
    var pageTurn by remember { mutableStateOf(prefs.getString("bookself.reader.pageTurn", "slide") ?: "slide") }
    var readerAppearance by remember { mutableStateOf(prefs.getString("bookself.reader.appearance", "system") ?: "system") }

    val dark = when (readerAppearance) {
        "dark" -> true
        "light" -> false
        else -> darkSystem
    }
    val theme = ReaderThemes.firstOrNull { it.key == themeRaw } ?: ReaderThemes.first()
    val background = Color(if (dark) theme.darkBackground else theme.lightBackground)
    val textColor = Color(if (dark) theme.darkText else theme.lightText)
    val isBold = theme.bold || customBold

    var chapters by remember { mutableStateOf<List<com.leo.bookself.services.ParsedChapter>?>(null) }
    var pages by remember { mutableStateOf<List<ReaderPage>>(emptyList()) }
    var pageIndex by remember { mutableStateOf(0) }
    var record by remember { mutableStateOf<BookRecord?>(null) }
    var preparing by remember { mutableStateOf(true) }
    var fallbackNotified by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf<String?>(null) }
    var chromeVisible by remember { mutableStateOf(true) }
    var showSettings by remember { mutableStateOf(false) }
    var showCustomTheme by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var showContents by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var searchDraft by remember { mutableStateOf("") }
    var colorDialog by remember { mutableStateOf<Triple<Int, Int, String>?>(null) }
    var noteDialog by remember { mutableStateOf<Triple<Int, Int, String>?>(null) }
    var noteDraft by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf<String?>(null) }
    val recordMutex = remember { Mutex() }

    val serverBook = repo.records.isServerBook(book)

    fun showToast(text: String) {
        toast = text
    }

    fun persistProgress(index: Int) {
        if (pages.isEmpty()) return
        val progress = (index + 1).toDouble() / pages.size
        repo.markOpened(book, progress)
        val current = record ?: BookRecord(
            bookKey = if (serverBook) SidecarStore.bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        val updated = current.copy(
            page = index + 1,
            progress = progress,
            locator = "page:${index + 1}",
            updatedAt = iso8601Now(),
        )
        record = updated
        // Local books persist every page (offline-safe); server books flush on
        // exit/background to avoid one SMB round-trip per page (iOS parity).
        if (!serverBook) {
            repo.saveRecordAsync(book, updated)
        }
    }

    fun persistRecordNow() {
        record?.let { repo.saveRecordAsync(book, it) }
    }

    // Load record then parse/paginate content.
    LaunchedEffect(book.id) {
        if (repo.consumeSyncFailedFlag(book.id)) {
            showToast("上次的阅读进度未能同步到服务器，已保存在本机")
        }
        val loadResult = repo.records.load(book)
        if (loadResult.usedLocalFallback && serverBook && !fallbackNotified) {
            fallbackNotified = true
            showToast("服务器未配置，阅读记录暂存在本机")
        }
        val loaded = loadResult.record
        record = loaded ?: BookRecord(
            bookKey = if (serverBook) SidecarStore.bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        val loadedIndex = (record?.page ?: 1) - 1
        pageIndex = loadedIndex.coerceAtLeast(0)
        val file = repo.parser.fileFor(book)
        if (file == null) {
            if (serverBook) {
                unavailable = "《${book.title}》的文件还没有下载到本机。回到详情页点「下载到本机」，保存离线副本后再打开。"
            } else {
                // 历史样书没有正文文件：回退示例文本，并明确提示（iOS 同款）。
                chapters = listOf(com.leo.bookself.services.ParsedChapter("示例内容", SAMPLE_READER_TEXT))
                showToast("这本书没有正文文件，当前显示的是示例内容")
            }
        } else {
            chapters = withContext(Dispatchers.IO) {
                runCatching { BookPaginator.chaptersFor(file, book.format) }.getOrNull()
            }
            if (chapters.isNullOrEmpty()) unavailable = "正文解析失败。"
        }
        preparing = false
    }

    // Repaginate is driven by the measured page box inside BoxWithConstraints below.

    // Reading session + brightness restore.
    var readingStartedAt by remember { mutableStateOf(System.currentTimeMillis()) }
    val activity = remember(context) { context.findActivity() }
    val originalBrightness = remember { activity?.window?.attributes?.screenBrightness ?: -1f }
    DisposableEffect(Unit) {
        readingStartedAt = System.currentTimeMillis()
        onDispose {
            val seconds = (System.currentTimeMillis() - readingStartedAt) / 1000
            if (seconds > 0) repo.readingPlan.addSeconds(seconds)
            persistRecordNow()
            activity?.window?.attributes?.screenBrightness = originalBrightness
            activity?.window?.attributes = activity?.window?.attributes
        }
    }

    Box(Modifier.fillMaxSize().background(background)) {
        if (preparing) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                androidx.compose.material3.CircularProgressIndicator()
                Spacer(Modifier.height(14.dp))
                Text("正在排版…", fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else if (unavailable != null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 44.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("尚未下载到本机", fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = textColor)
                Spacer(Modifier.height(8.dp))
                Text(unavailable!!, fontSize = 14.sp, color = textColor.copy(alpha = 0.6f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Spacer(Modifier.height(18.dp))
                Button(
                    onClick = onClose,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF9500)),
                    shape = CircleShape,
                ) { Text("返回", color = Color.White, fontWeight = FontWeight.SemiBold) }
            }
        } else {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val gutterPx = with(density) { 56.dp.roundToPx() }
                val marginAdjustmentPx = constraints.maxWidth * pageMargin
                val spreadSidePadding = with(density) { 28.dp + marginAdjustmentPx.toDp() }
                val sidePadPx = with(density) { spreadSidePadding.roundToPx() }
                val spread = constraints.maxWidth >= with(density) { 840.dp.toPx() } &&
                    constraints.maxWidth > constraints.maxHeight * 1.2f
                val horizontalPad = if (spread) {
                    with(density) { 16.dp.roundToPx() }
                } else {
                    with(density) { (48.dp + marginAdjustmentPx.toDp()).roundToPx() }
                }
                val topPad = with(density) { 52.dp.toPx() }
                val bottomPad = with(density) { 64.dp.toPx() }
                val textWidthPx = if (spread) {
                    ((constraints.maxWidth - sidePadPx * 2 - gutterPx) / 2 - horizontalPad * 2)
                        .coerceAtLeast(1)
                } else {
                    (constraints.maxWidth - horizontalPad * 2).coerceAtLeast(1)
                }
                val textHeightPx = (constraints.maxHeight - topPad - bottomPad).toInt().coerceAtLeast(1)
                val fontPx = with(density) { fontSize.sp.toPx() }

                LaunchedEffect(
                    chapters, textWidthPx, textHeightPx, fontSize, lineMultiplier,
                    charSpacing, customFont, isBold,
                ) {
                    val source = chapters ?: return@LaunchedEffect
                    val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        textSize = fontPx
                        letterSpacing = charSpacing / fontSize
                        typeface = Typeface.create(
                            BookPaginator.typefaceFor(customFont),
                            if (isBold) Typeface.BOLD else Typeface.NORMAL,
                        )
                    }
                    // iOS reserves one extra line height in the pagination height.
                    val paginateHeight = (textHeightPx - fontPx * lineMultiplier).toInt().coerceAtLeast(1)
                    val result = withContext(Dispatchers.Default) {
                        BookPaginator.paginate(source, textWidthPx, paginateHeight, paint, lineMultiplier)
                    }
                    if (result.pages.isNotEmpty()) {
                        val old = pages
                        val oldPage = old.getOrNull(pageIndex)
                        pages = result.pages
                        pageIndex = if (oldPage != null) {
                            result.pages.indexOfFirst {
                                it.chapterIndex == oldPage.chapterIndex && it.pageInChapter == oldPage.pageInChapter
                            }.takeIf { it >= 0 } ?: pageIndex.coerceIn(0, result.pages.size - 1)
                        } else {
                            pageIndex.coerceIn(0, result.pages.size - 1)
                        }
                    }
                }

                val displayIndex = if (spread) pageIndex - pageIndex % 2 else pageIndex
                val page = pages.getOrNull(displayIndex)

                val renderPage: @Composable (Int, Int, () -> Unit, () -> Unit) -> Unit =
                    { idx, hPad, onLeft, onRight ->
                        PageText(
                            page = pages.getOrNull(idx),
                            pageIndex = idx,
                            record = record,
                            fontSize = fontSize,
                            lineMultiplier = lineMultiplier,
                            charSpacing = charSpacing,
                            bold = isBold,
                            fontFamily = customFont,
                            alignment = customAlignment,
                            allowJustify = allowJustify,
                            color = textColor,
                            horizontalPadPx = hPad,
                            topPadPx = topPad,
                            bottomPadPx = bottomPad,
                            onTapLeft = onLeft,
                            onTapRight = onRight,
                            onTapCenter = { chromeVisible = !chromeVisible },
                            onHighlight = { start, end, quote -> colorDialog = Triple(start, end, quote) },
                            onNote = { start, end, quote ->
                                val locator = "page:$idx:$start:${end - start}"
                                noteDraft = record?.notes?.firstOrNull { it.locator == locator }?.text.orEmpty()
                                noteDialog = Triple(start, end, quote)
                            },
                            onRemoveHighlights = { updated ->
                                record = updated
                                persistRecordNow()
                            },
                            onSearchInBook = { text ->
                                searchDraft = text
                                showSearch = true
                            },
                        )
                    }

                if (spread) {
                    AnimatedContent(
                        targetState = displayIndex,
                        transitionSpec = {
                            val forward = targetState > initialState
                            if (pageTurn == "fade") {
                                fadeIn() togetherWith fadeOut()
                            } else {
                                val dir = if (forward) 1 else -1
                                (slideInHorizontally { it * dir } + fadeIn()) togetherWith
                                    (slideOutHorizontally { -it * dir } + fadeOut())
                            }
                        },
                        label = "spreadTurn",
                        modifier = Modifier.fillMaxSize(),
                    ) { left ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = spreadSidePadding),
                            horizontalArrangement = Arrangement.spacedBy(56.dp),
                        ) {
                            Box(Modifier.weight(1f)) {
                                renderPage(
                                    left,
                                    horizontalPad,
                                    { pageIndex = (left - 2).coerceAtLeast(0) },
                                    { pageIndex = (left + 2).coerceAtMost(pages.size - 1) },
                                )
                            }
                            Box(Modifier.weight(1f)) {
                                if (left + 1 < pages.size) {
                                    renderPage(
                                        left + 1,
                                        horizontalPad,
                                        { pageIndex = (left - 2).coerceAtLeast(0) },
                                        { pageIndex = (left + 2).coerceAtMost(pages.size - 1) },
                                    )
                                } else {
                                    Spacer(Modifier.fillMaxSize())
                                }
                            }
                        }
                    }
                } else {
                    AnimatedContent(
                        targetState = pageIndex,
                        transitionSpec = {
                            val forward = targetState > initialState
                            if (pageTurn == "fade") {
                                fadeIn() togetherWith fadeOut()
                            } else {
                                val dir = if (forward) 1 else -1
                                (slideInHorizontally { it * dir } + fadeIn()) togetherWith
                                    (slideOutHorizontally { -it * dir } + fadeOut())
                            }
                        },
                        label = "pageTurn",
                        modifier = Modifier.fillMaxSize(),
                    ) { index ->
                        renderPage(
                            index,
                            horizontalPad,
                            { if (index > 0) pageIndex = index - 1 },
                            { if (index < pages.size - 1) pageIndex = index + 1 },
                        )
                    }
                }

                if (pages.isEmpty() && unavailable == null) {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(color = textColor.copy(alpha = 0.6f))
                        Spacer(Modifier.height(14.dp))
                        Text("正在排版…", fontSize = 15.sp, color = textColor.copy(alpha = 0.6f))
                    }
                }

                if (page != null && chromeVisible) {
                    Text(
                        text = if (spread) book.title else "${page.chapterTitle} · ${page.pageInChapter + 1}/${page.pagesInChapter}",                        fontSize = 13.sp,
                        color = textColor.copy(alpha = 0.55f),
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 22.dp),
                    )
                }

                if (!chromeVisible && pages.isNotEmpty()) {
                    Text(
                        text = "${pageIndex + 1} / ${pages.size}",
                        fontSize = 12.sp,
                        color = textColor.copy(alpha = 0.55f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp),
                    )
                }

                androidx.compose.animation.AnimatedVisibility(visible = chromeVisible, modifier = Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ReaderCircle(Icons.Filled.Close, "关闭", background, textColor, onClose)
                            Spacer(Modifier.weight(1f))
                            ReaderCircle(
                                if (record?.bookmarks?.any { it.page == pageIndex + 1 } == true) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                "书签", background, textColor,
                            ) {
                                val current = record ?: return@ReaderCircle
                                val exists = current.bookmarks.any { it.page == pageIndex + 1 }
                                val bookmarks = if (exists) {
                                    current.bookmarks.filterNot { it.page == pageIndex + 1 }
                                } else {
                                    current.bookmarks + BookBookmark(
                                        locator = "page:${pageIndex + 1}",
                                        page = pageIndex + 1,
                                        label = "第 ${pageIndex + 1} 页",
                                    )
                                }
                                record = current.copy(bookmarks = bookmarks, updatedAt = iso8601Now())
                                persistRecordNow()
                                showToast(if (exists) "已移除书签" else "已添加书签")
                            }
                        }

                        Box(
                            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 12.dp),
                        ) {
                            ReaderCircle(Icons.Filled.MoreVert, "更多", background, textColor) { showMenu = true }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(text = { Text("目录") }, onClick = { showMenu = false; showContents = true })
                                DropdownMenuItem(text = { Text("搜索书籍") }, onClick = { showMenu = false; showSearch = true })
                                DropdownMenuItem(text = { Text("主题与设定") }, onClick = { showMenu = false; showSettings = true })
                                DropdownMenuItem(text = { Text("共享") }, onClick = {
                                    showMenu = false
                                    val shareText = pages.getOrNull(pageIndex)?.text.orEmpty()
                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, shareText)
                                    }
                                    context.startActivity(Intent.createChooser(intent, "共享"))
                                })
                            }
                        }

                        LinearProgressIndicator(
                            progress = { if (pages.isEmpty()) 0f else (pageIndex + 1f) / pages.size },
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp).width(210.dp).height(3.dp),
                            color = textColor.copy(alpha = 0.65f),
                            trackColor = textColor.copy(alpha = 0.12f),
                        )
                    }
                }

                // Auto-persist on each page change.
                LaunchedEffect(pageIndex, pages.size) {
                    if (pages.isNotEmpty()) {
                        persistProgress(pageIndex)
                    }
                }
            }
        }

        toast?.let { message ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = CircleShape,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
            ) {
                Text(message, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
            LaunchedEffect(message) {
                kotlinx.coroutines.delay(1400)
                if (toast == message) toast = null
            }
        }
    }

    // Dialogs and panels live outside the page Box but inside the composable.
    if (showSettings) {
        ModalBottomSheet(onDismissRequest = { showSettings = false }, containerColor = MaterialTheme.colorScheme.surface) {
            ReaderSettingsSheet(
                theme = theme,
                themes = ReaderThemes,
                fontSize = fontSize,
                dark = dark,
                pageTurn = pageTurn,
                appearance = readerAppearance,
                brightness = activity?.window?.attributes?.screenBrightness ?: -1f,
                onTheme = { themeRaw = it; prefs.edit().putString("bookself.reader.theme", it).apply() },
                onFontSize = { fontSize = it; prefs.edit().putFloat("bookself.reader.fontSize", it).apply() },
                onBrightness = { value ->
                    activity?.let { act ->
                        val attrs = act.window.attributes
                        attrs.screenBrightness = value.coerceIn(0.01f, 1f)
                        act.window.attributes = attrs
                    }
                },
                onPageTurn = { pageTurn = it; prefs.edit().putString("bookself.reader.pageTurn", it).apply() },
                onAppearance = {
                    readerAppearance = it
                    prefs.edit().putString("bookself.reader.appearance", it).apply()
                },
                onCustomize = { showSettings = false; showCustomTheme = true },
                onClose = { showSettings = false },
            )
        }
    }

    if (showCustomTheme) {
        ModalBottomSheet(onDismissRequest = { showCustomTheme = false }, containerColor = MaterialTheme.colorScheme.surface) {
            CustomThemeSheet(
                fontSize = fontSize,
                lineMultiplier = lineMultiplier,
                charSpacing = charSpacing,
                pageMargin = pageMargin,
                bold = customBold,
                fontFamily = customFont,
                alignment = customAlignment,
                allowJustify = allowJustify,
                onFontSize = { fontSize = it; prefs.edit().putFloat("bookself.reader.fontSize", it).apply() },
                onLine = { lineMultiplier = it; prefs.edit().putFloat("bookself.reader.lineHeight", it).apply() },
                onSpacing = { charSpacing = it; prefs.edit().putFloat("bookself.reader.charSpacing", it).apply() },
                onMargin = { pageMargin = it; prefs.edit().putFloat("bookself.reader.pageMargin", it).apply() },
                onBold = { customBold = it; prefs.edit().putBoolean("bookself.reader.bold", it).apply() },
                onFont = { customFont = it; prefs.edit().putString("bookself.reader.customFont", it).apply() },
                onAlignment = { customAlignment = it; prefs.edit().putString("bookself.reader.customAlignment", it).apply() },
                onJustify = { allowJustify = it; prefs.edit().putInt("bookself.reader.allowJustify", if (it) 1 else 0).apply() },
                onReset = {
                    fontSize = 20f
                    lineMultiplier = 2f
                    charSpacing = 0f
                    pageMargin = 0.02f
                    customBold = false
                    prefs.edit()
                        .putFloat("bookself.reader.fontSize", 20f)
                        .putFloat("bookself.reader.lineHeight", 2f)
                        .putFloat("bookself.reader.charSpacing", 0f)
                        .putFloat("bookself.reader.pageMargin", 0.02f)
                        .putBoolean("bookself.reader.bold", false)
                        .apply()
                },
            )
        }
    }

    if (showContents) {
        AlertDialog(
            onDismissRequest = { showContents = false },
            title = { Text("目录", fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(Modifier.height(420.dp)) {
                    val chapterList = chapters.orEmpty()
                    items(chapterList) { chapter ->
                        val chapterIndex = chapterList.indexOf(chapter)
                        val start = pages.indexOfFirst { it.chapterIndex == chapterIndex }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp)
                                .clickable { if (start >= 0) { pageIndex = start; showContents = false } },
                        ) {
                            Text(chapter.title, fontSize = 15.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showContents = false }) { Text("关闭") } },
        )
    }

    if (showSearch) {
        var query by remember { mutableStateOf(searchDraft) }
        AlertDialog(
            onDismissRequest = { showSearch = false },
            title = { Text("搜索书籍", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("书内搜索") }, singleLine = true)
                    val hits = if (query.isBlank()) emptyList() else pages.filter { it.text.contains(query, true) }
                    Text("${hits.size} 处结果", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    LazyColumn(Modifier.height(260.dp)) {
                        items(hits.size.coerceAtMost(50)) { i ->
                            val hit = hits[i]
                            val globalIndex = pages.indexOf(hit)
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        pageIndex = globalIndex
                                        showSearch = false
                                    }
                                    .padding(vertical = 8.dp),
                            ) {
                                Text(hit.chapterTitle, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                Text(hit.text.take(80).replace("\n", " "), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSearch = false }) { Text("关闭") } },
        )
    }

    colorDialog?.let { (start, end, quote) ->
        AlertDialog(
            onDismissRequest = { colorDialog = null },
            title = { Text("重点标示") },
            text = {
                Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
                    HighlightPalette.forEach { (hex, name) ->
                        Box(
                            Modifier
                                .size(36.dp)
                                .background(parseHex(hex), CircleShape)
                                .clickable {
                                    val current = record ?: return@clickable
                                    val locator = "page:$pageIndex:$start:${end - start}"
                                    val highlights = if (current.highlights.any { it.locator == locator }) {
                                        current.highlights.map { if (it.locator == locator) it.copy(colorHex = hex) else it }
                                    } else {
                                        current.highlights + BookHighlight(locator = locator, text = quote, colorHex = hex)
                                    }
                                    record = current.copy(highlights = highlights, updatedAt = iso8601Now())
                                    persistRecordNow()
                                    colorDialog = null
                                },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { colorDialog = null }) { Text("取消") } },
        )
    }

    noteDialog?.let { (start, end, quote) ->
        AlertDialog(
            onDismissRequest = { noteDialog = null },
            title = { Text("加入笔记") },
            text = {
                Column {
                    Text(quote.take(120), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = noteDraft, onValueChange = { noteDraft = it }, minLines = 4)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val trimmed = noteDraft.trim()
                    if (trimmed.isNotEmpty()) {
                        val current = record
                        if (current != null) {
                            val locator = "page:$pageIndex:$start:${end - start}"
                            val notes = if (current.notes.any { it.locator == locator }) {
                                current.notes.map {
                                    if (it.locator == locator) it.copy(text = trimmed, quote = quote, updatedAt = iso8601Now()) else it
                                }
                            } else {
                                current.notes + BookNote(locator = locator, text = trimmed, quote = quote)
                            }
                            record = current.copy(notes = notes, updatedAt = iso8601Now())
                            persistRecordNow()
                        }
                    }
                    noteDialog = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { noteDialog = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun ReaderCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    background: Color,
    textColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = textColor.copy(alpha = 0.08f),
        modifier = Modifier.size(48.dp),
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription = label, tint = textColor)
        }
    }
}

@Composable
private fun PageText(
    page: ReaderPage?,
    pageIndex: Int,
    record: BookRecord?,
    fontSize: Float,
    lineMultiplier: Float,
    charSpacing: Float,
    bold: Boolean,
    fontFamily: String,
    alignment: String,
    allowJustify: Boolean,
    color: Color,
    horizontalPadPx: Int,
    topPadPx: Float,
    bottomPadPx: Float,
    onTapLeft: () -> Unit,
    onTapRight: () -> Unit,
    onTapCenter: () -> Unit,
    onHighlight: (Int, Int, String) -> Unit,
    onNote: (Int, Int, String) -> Unit,
    onRemoveHighlights: (BookRecord) -> Unit,
    onSearchInBook: (String) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val pageText = page?.text.orEmpty()

    val spannable = remember(pageText, record?.highlights, record?.notes, pageIndex) {
        buildSpannable(pageText, record, pageIndex)
    }

    AndroidView(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = with(density) { topPadPx.toDp() }, bottom = with(density) { bottomPadPx.toDp() }),
        factory = { ctx -> TextView(ctx).apply { setTextIsSelectable(true) } },
        update = { view ->
            view.setPadding(horizontalPadPx, 0, horizontalPadPx, 0)
            view.setTextColor(color.toArgb())
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize)
            view.setLineSpacing(0f, lineMultiplier)
            view.letterSpacing = charSpacing / fontSize
            // Must match BookPaginator's StaticLayout exactly, or the last line
            // gets clipped: no extra font padding, same break strategy.
            view.includeFontPadding = false
            view.breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
            view.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            view.typeface = Typeface.create(
                BookPaginator.typefaceFor(fontFamily),
                if (bold) Typeface.BOLD else Typeface.NORMAL,
            )
            view.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            if (allowJustify && alignment == "justified") {
                view.justificationMode = android.text.Layout.JUSTIFICATION_MODE_INTER_WORD
            } else {
                view.justificationMode = android.text.Layout.JUSTIFICATION_MODE_NONE
            }
            view.setText(spannable, TextView.BufferType.SPANNABLE)

            val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            var downX = 0f
            var downY = 0f
            var downAt = 0L
            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        downAt = System.currentTimeMillis()
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        val hasSelection = view.selectionStart != view.selectionEnd
                        if (!hasSelection && abs(dx) > 60 * density.density && abs(dx) > abs(dy)) {
                            if (dx < 0) onTapRight() else onTapLeft()
                            return@setOnTouchListener true
                        }
                        if (!hasSelection && abs(dx) < touchSlop && abs(dy) < touchSlop &&
                            System.currentTimeMillis() - downAt < 300
                        ) {
                            val width = view.width.coerceAtLeast(1)
                            when {
                                event.x < width / 6f -> onTapLeft()
                                event.x > width * 5f / 6f -> onTapRight()
                                else -> onTapCenter()
                            }
                            return@setOnTouchListener true
                        }
                    }
                }
                false
            }

            view.customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    menu?.clear()
                    menu?.add(0, 1, 1, "重点标示")
                    menu?.add(0, 2, 2, "加入笔记")
                    val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val overlapping = record?.highlights?.any { highlight ->
                        val parts = highlight.locator.split(":")
                        if (parts.size < 4 || parts[0] != "page") return@any false
                        if ((parts[1].toIntOrNull() ?: -1) != pageIndex) return@any false
                        val hs = parts[2].toIntOrNull() ?: return@any false
                        val he = hs + (parts[3].toIntOrNull() ?: 0)
                        hs < end && he > start
                    } == true
                    if (overlapping) menu?.add(0, 6, 3, "移除重点标示")
                    menu?.add(0, 3, 4, "复制")
                    menu?.add(0, 4, 5, "搜索")
                    menu?.add(0, 5, 6, "共享…")
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?): Boolean = false

                override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?): Boolean {
                    val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val quote = pageText.substring(start.coerceIn(0, pageText.length), end.coerceIn(0, pageText.length))
                    when (item?.itemId) {
                        1 -> onHighlight(start, end, quote)
                        2 -> onNote(start, end, quote)
                        6 -> {
                            val current = record ?: return false
                            val locatorsToRemove = current.highlights.filter { highlight ->
                                val parts = highlight.locator.split(":")
                                if (parts.size < 4 || parts[0] != "page") return@filter false
                                if ((parts[1].toIntOrNull() ?: -1) != pageIndex) return@filter false
                                val hs = parts[2].toIntOrNull() ?: return@filter false
                                val he = hs + (parts[3].toIntOrNull() ?: 0)
                                hs < end && he > start
                            }.map { it.locator }.toSet()
                            if (locatorsToRemove.isNotEmpty()) {
                                val next = current.copy(
                                    highlights = current.highlights.filterNot { it.locator in locatorsToRemove },
                                    updatedAt = iso8601Now(),
                                )
                                onRemoveHighlights(next)
                            }
                            mode?.finish()
                        }
                        3 -> {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Bookself", quote))
                            mode?.finish()
                        }
                        4 -> {
                            onSearchInBook(quote.take(60))
                            mode?.finish()
                        }
                        5 -> {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, quote)
                            }
                            context.startActivity(Intent.createChooser(intent, "共享"))
                            mode?.finish()
                        }
                    }
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode?) {}
            }
        },
    )
}

private fun buildSpannable(text: String, record: BookRecord?, pageIndex: Int): SpannableString {
    val spannable = SpannableString(text)
    record ?: return spannable
    for (highlight in record.highlights) {
        val parts = highlight.locator.split(":")
        if (parts.size < 4 || parts[0] != "page") continue
        val page = parts[1].toIntOrNull() ?: continue
        if (page != pageIndex) continue
        val start = (parts[2].toIntOrNull() ?: continue).coerceIn(0, text.length)
        val length = (parts[3].toIntOrNull() ?: continue).coerceAtLeast(0)
        val end = (start + length).coerceIn(0, text.length)
        if (start >= end) continue
        spannable.setSpan(
            BackgroundColorSpan(parseHex(highlight.colorHex).copy(alpha = 0.55f).toArgb()),
            start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    for (note in record.notes) {
        val parts = note.locator.split(":")
        if (parts.size < 4 || parts[0] != "page") continue
        val page = parts[1].toIntOrNull() ?: continue
        if (page != pageIndex) continue
        val start = (parts[2].toIntOrNull() ?: continue).coerceIn(0, text.length)
        val end = (start + (parts[3].toIntOrNull() ?: continue)).coerceIn(0, text.length)
        if (start >= end) continue
        spannable.setSpan(UnderlineSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return spannable
}

private fun parseHex(hex: String): Color {
    val clean = hex.removePrefix("#")
    val value = clean.toLongOrNull(16) ?: 0xFFFFD54A
    return if (clean.length == 8) Color(value) else Color(0xFF000000 or value)
}

private fun Context.findActivity(): android.app.Activity? {
    var ctx = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is android.app.Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@Composable
private fun ReaderSettingsSheet(
    theme: ReaderThemeSpec,
    themes: List<ReaderThemeSpec>,
    fontSize: Float,
    dark: Boolean,
    pageTurn: String,
    appearance: String,
    brightness: Float,
    onTheme: (String) -> Unit,
    onFontSize: (Float) -> Unit,
    onBrightness: (Float) -> Unit,
    onPageTurn: (String) -> Unit,
    onAppearance: (String) -> Unit,
    onCustomize: () -> Unit,
    onClose: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "关闭") }
            Text("主题与设定", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { onFontSize((fontSize + 1).coerceAtMost(32f)) }) { Text("大", fontSize = 18.sp) }
        }
        Text("字号 ${fontSize.toInt()}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = fontSize, onValueChange = onFontSize, valueRange = 14f..32f, steps = 17)
        Text("亮度", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            value = if (brightness < 0f) 0.5f else brightness,
            onValueChange = onBrightness,
            valueRange = 0.05f..1f,
        )
        Text("深浅", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEach { (key, label) ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (appearance == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable { onAppearance(key) },
                ) { Text(label, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
            }
        }
        Text("翻页方式", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("slide" to "卡片滑动（轻扫）", "fade" to "快速淡化（渐变）").forEach { (key, label) ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (pageTurn == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.clickable { onPageTurn(key) },
                ) { Text(label, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text("主题", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
            themes.take(3).forEach { item ->
                ThemeTile(item, item.key == theme.key, dark, onTheme)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            themes.drop(3).forEach { item ->
                ThemeTile(item, item.key == theme.key, dark, onTheme)
            }
        }
        Spacer(Modifier.height(14.dp))
        TextButton(onClick = onCustomize) { Text("自订主题") }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ThemeTile(theme: ReaderThemeSpec, selected: Boolean, dark: Boolean, onTheme: (String) -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable { onTheme(theme.key) },
    ) {
        Box(
            Modifier
                .size(width = 64.dp, height = 84.dp)
                .background(Color(theme.swatch), RoundedCornerShape(10.dp))
                .then(if (selected) Modifier.padding(2.dp).background(Color.White, RoundedCornerShape(8.dp)) else Modifier),
        ) {
            Text(
                theme.label,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

@Composable
private fun CustomThemeSheet(
    fontSize: Float,
    lineMultiplier: Float,
    charSpacing: Float,
    pageMargin: Float,
    bold: Boolean,
    fontFamily: String,
    alignment: String,
    allowJustify: Boolean,
    onFontSize: (Float) -> Unit,
    onLine: (Float) -> Unit,
    onSpacing: (Float) -> Unit,
    onMargin: (Float) -> Unit,
    onBold: (Boolean) -> Unit,
    onFont: (String) -> Unit,
    onAlignment: (String) -> Unit,
    onJustify: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Text("自订主题", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Text("字号 ${fontSize.toInt()}", fontSize = 12.sp)
        Slider(value = fontSize, onValueChange = onFontSize, valueRange = 14f..32f, steps = 17)
        Text("行距 ${"%.2f".format(lineMultiplier)}", fontSize = 12.sp)
        Slider(value = lineMultiplier, onValueChange = onLine, valueRange = 1f..3f)
        Text("字符间距 ${"%.1f".format(charSpacing)}", fontSize = 12.sp)
        Slider(value = charSpacing, onValueChange = onSpacing, valueRange = 0f..10f)
        Text("左右页边距 ${"%.0f".format(pageMargin * 100)}%", fontSize = 12.sp)
        Slider(value = pageMargin, onValueChange = onMargin, valueRange = 0f..0.10f)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("粗体文字", fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = bold, onCheckedChange = onBold)
        }
        Text("字体", fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("system" to "系统", "songti" to "宋体", "pingfang" to "苹方", "yuanti" to "圆体").forEach { (key, label) ->
                Surface(
                    color = if (fontFamily == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onFont(key) },
                ) { Text(label, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) }
            }
        }
        Text("文字对齐", fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("left" to "左对齐", "justified" to "两端对齐").forEach { (key, label) ->
                Surface(
                    color = if (alignment == key) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.clickable { onAlignment(key) },
                ) { Text(label, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
            Text("允许两端对齐", fontSize = 14.sp, modifier = Modifier.weight(1f))
            Switch(checked = allowJustify, onCheckedChange = onJustify)
        }
        TextButton(onClick = onReset) { Text("重设主题", color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(24.dp))
    }
}
