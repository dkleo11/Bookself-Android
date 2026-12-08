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
import android.text.style.ClickableSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileDownload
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
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleEventObserver
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.BookHighlight
import com.leo.bookself.model.BookNote
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.services.BookPaginator
import com.leo.bookself.services.PageLink
import com.leo.bookself.services.ReaderFontOption
import com.leo.bookself.services.ReaderFonts
import com.leo.bookself.services.ReaderPage
import com.leo.bookself.services.ReaderTypefaces
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SyncOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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

/** 选区快照：必须记住所在页号——横屏双页时右页 idx ≠ 外层 pageIndex。
 *  `locator` 是选区生成的新定位串（章节 key + 章内偏移），换字号后另一端仍能落在原句。 */
private data class SelectionMark(
    val pageIndex: Int,
    val start: Int,
    val end: Int,
    val quote: String,
    val locator: String,
)

/**
 * 页面触摸几何（屏幕坐标）。点击三分区、横滑方向都按「页面」算：
 * 转场（AnimatedContent 横滑）时 view 被平移，只有屏幕坐标稳定，用 view 内坐标会把
 * 右 1/6 的连点算成中间区（开关工具栏），表现为快速连点漏翻页。
 */
private data class PageTouchBox(val leftPx: Int, val widthPx: Int)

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
    // 全新状态（prefs 里没有这个键）必须是 20sp：默认值只在这里定义一次（ReaderFonts）。
    var fontSize by remember { mutableStateOf(ReaderFonts.fontSize(prefs.getFloat(ReaderFonts.FONT_SIZE_PREF_KEY, ReaderFonts.DEFAULT_FONT_SIZE))) }
    var lineMultiplier by remember { mutableStateOf(prefs.getFloat("bookself.reader.lineHeight", 2f).coerceIn(1f, 3f)) }
    var charSpacing by remember { mutableStateOf(prefs.getFloat("bookself.reader.charSpacing", 0f).coerceIn(0f, 10f)) }
    var pageMargin by remember { mutableStateOf(prefs.getFloat("bookself.reader.pageMargin", 0.02f).coerceIn(0f, 0.10f)) }
    var customBold by remember { mutableStateOf(prefs.getBoolean("bookself.reader.bold", false)) }
    var customFont by remember { mutableStateOf(prefs.getString(ReaderFonts.PREF_KEY, ReaderFonts.DEFAULT_ID) ?: ReaderFonts.DEFAULT_ID) }
    var customAlignment by remember { mutableStateOf(prefs.getString("bookself.reader.customAlignment", "left") ?: "left") }
    var allowJustify by remember { mutableStateOf(prefs.getInt("bookself.reader.allowJustify", 1) == 1) }
    var pageTurn by remember { mutableStateOf(prefs.getString("bookself.reader.pageTurn", "slide") ?: "slide") }
    var readerAppearance by remember { mutableStateOf(prefs.getString("bookself.reader.appearance", "system") ?: "system") }
    /** 导入字体后 +1，让字体解析、分页与预览一起刷新。 */
    var fontVersion by remember { mutableIntStateOf(0) }
    var pendingImportFont by remember { mutableStateOf<ReaderFontOption?>(null) }
    var fontNotice by remember { mutableStateOf<String?>(null) }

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
    var initialPageNumber by remember { mutableStateOf<Int?>(null) }
    var initialProgress by remember { mutableStateOf(0.0) }
    /** 打开时记录里的跨排版定位串：优先按章节字符偏移恢复，失败才回退页号/进度。 */
    var initialLocator by remember { mutableStateOf<String?>(null) }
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
    var colorDialog by remember { mutableStateOf<SelectionMark?>(null) }
    var noteDialog by remember { mutableStateOf<SelectionMark?>(null) }
    var noteDraft by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf<String?>(null) }
    var jumpBackStack by remember { mutableStateOf<List<Int>>(emptyList()) }
    val recordMutex = remember { Mutex() }

    // 小回跳：10 秒滚动窗口内用户自己翻过 > 10 页才出现（见 RewindTracker）。
    val rewindTracker = remember { RewindTracker() }
    var rewindOffered by remember { mutableStateOf(false) }
    var rewindCause by remember { mutableStateOf<RewindCause?>(null) }
    var rewindTarget by remember { mutableStateOf<ReaderAnchor?>(null) }

    // 可打断的横向翻页：turnOffset 是唯一渲染源（0 = 当前页，±1 = 邻页就位）。
    var turnOffset by remember { mutableFloatStateOf(0f) }
    var turnActive by remember { mutableStateOf(false) }
    var turnInFlight by remember { mutableStateOf(false) }
    var queuedTurns by remember { mutableIntStateOf(0) }
    var dragBaseOffset by remember { mutableFloatStateOf(0f) }
    var turnDragging by remember { mutableStateOf(false) }
    /** 动画代号：新横拖 / 新点击会 +1，旧动画的帧写入立即作废。 */
    var turnGen by remember { mutableIntStateOf(0) }
    val turnAnim = remember { Animatable(0f) }
    val turnScope = rememberCoroutineScope()

    val serverBook = repo.records.isServerBook(book)

    fun showToast(text: String) {
        toast = text
    }

    // 跨排版定位接线：页锚点 / 页首 locator / 记录与书签的落页解析都在 ReaderSession 的纯函数里。
    fun pageAnchorsFor(list: List<ReaderPage>): List<ReaderLocator.PageAnchor> = pageAnchorsOf(list)
    fun pageLocator(index: Int): String? = pageStartLocator(pages.getOrNull(index))
    fun bookmarkPage(bookmark: com.leo.bookself.model.BookBookmark): Int? =
        bookmarkPageIndex(bookmark, chapters.orEmpty(), pageAnchorsFor(pages), pages.size)
    fun pageIsBookmarked(index: Int): Boolean =
        isPageBookmarked(record?.bookmarks.orEmpty(), index, chapters.orEmpty(), pageAnchorsFor(pages), pages.size)
    fun restoredPageFor(targetPages: List<ReaderPage>): Int? =
        pageForRecordLocator(initialLocator, chapters.orEmpty(), pageAnchorsOf(targetPages))

    // 同一段文字的既有标注：先按新 locator 命中，再按「本页页内区间相同」命中旧 page: 标注，
    // 命中后升级 locator，避免同一句话出现新旧两条重复标注。
    fun existingHighlightFor(mark: SelectionMark): BookHighlight? {
        val current = record ?: return null
        val page = pages.getOrNull(mark.pageIndex) ?: return current.highlights.firstOrNull { it.locator == mark.locator }
        return current.highlights.firstOrNull { highlight ->
            if (highlight.locator == mark.locator) return@firstOrNull true
            val local = ReaderLocator.localRange(
                highlight.locator, mark.pageIndex, page.chapterKey, page.chapterStartOffset, page.text.length,
            ) ?: return@firstOrNull false
            local.start == mark.start && local.length == mark.end - mark.start
        }
    }

    fun existingNoteFor(mark: SelectionMark): BookNote? {
        val current = record ?: return null
        val page = pages.getOrNull(mark.pageIndex) ?: return current.notes.firstOrNull { it.locator == mark.locator }
        return current.notes.firstOrNull { note ->
            if (note.locator == mark.locator) return@firstOrNull true
            val local = ReaderLocator.localRange(
                note.locator, mark.pageIndex, page.chapterKey, page.chapterStartOffset, page.text.length,
            ) ?: return@firstOrNull false
            local.start == mark.start && local.length == mark.end - mark.start
        }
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
        // 刚打开书时页码/进度与已加载记录一致：只更新「最近阅读」，不必多写一次侧车。
        if (current.page == index + 1 && abs(current.progress - progress) < 1e-9) {
            return
        }
        val updated = current.copy(
            page = index + 1,
            progress = progress,
            // 位置写「章节 key + 章内字符偏移 + 可校验片段」：另一台设备换字号后仍落回原句。
            // 拿不到章节 key（示例文本）时保留旧页码口径。
            locator = pageLocator(index) ?: "page:${index + 1}",
            updatedAt = iso8601Now(),
        )
        record = updated
        // 本机书每页直写；服务器书进长期同步队列（先落本机镜像，再防抖合并成一次
        // SMB 写），退出/后台再 flush，避免每翻一页一次网络往返。
        repo.saveRecordAsync(book, updated)
    }

    /** 页 → 跨排版锚点：小回跳、进度条回退都按「章节 key + 章内偏移」记，不按页号。 */
    fun anchorForPage(index: Int): ReaderAnchor? {
        val p = pages.getOrNull(index) ?: return null
        return ReaderAnchor(index, p.chapterKey, p.chapterStartOffset, pageLocator(index))
    }

    fun syncRewind() {
        rewindOffered = rewindTracker.offered
        rewindCause = rewindTracker.cause
        rewindTarget = rewindTracker.offeredTarget
    }

    fun goToReadingPage(
        target: Int,
        origin: PageChangeOrigin = PageChangeOrigin.Programmatic,
    ) {
        val next = readingPageChange(pageIndex, target, pages.size) ?: return
        if (origin == PageChangeOrigin.UserTurn) {
            // 只有用户自己翻的页才计入「快速翻页」窗口；程序化落页、目录/进度/链接
            // 跳转都不走这里，所以不会把小回跳按钮误触发出来。
            anchorForPage(pageIndex)?.let { before ->
                rewindTracker.onUserTurn(System.currentTimeMillis(), before, next)
                syncRewind()
            }
        }
        pageIndex = next
        persistProgress(next)
    }

    fun persistRecordNow() {
        record?.let { repo.saveRecordAsync(book, it, flush = true) }
    }

    /**
     * 内部链接跳转（P2-28）：目标页在分页阶段已按 anchor 解析好；
     * 跳转前记下来路，支持「返回上一处」。目标缺失时明确提示，不静默。
     */
    fun openInternalLink(targetPage: Int, anchorOffset: Int?, spread: Boolean) {
        if (pages.isEmpty()) return
        if (targetPage !in pages.indices) {
            showToast("找不到链接目标，链接可能指向本书之外")
            return
        }
        // 同屏可见（双页模式下右页也算当前屏）就不算跳转：不压返回栈、不挪进度。
        if (isPageVisibleOnScreen(pageIndex, targetPage, pages.size, spread)) return
        if (jumpBackStack.lastOrNull() != pageIndex) jumpBackStack = jumpBackStack + pageIndex
        goToReadingPage(targetPage)
    }

    fun jumpBack() {
        val previous = jumpBackStack.lastOrNull() ?: return
        jumpBackStack = jumpBackStack.dropLast(1)
        goToReadingPage(previous.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
    }

    // Load record then parse/paginate content.
    LaunchedEffect(book.id) {
        if (repo.consumeSyncFailedFlag(book.id)) {
            showToast("上次的阅读进度未能同步到服务器，已保存在本机")
        }
        // 服务器书：有未同步改动/暂存记录时先同步一次；无改动不打网络。
        val syncOutcome = if (serverBook) {
            try {
                repo.prepareRecordOnOpen(book)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }
        if (syncOutcome is SyncOutcome.Conflict) {
            showToast("发现阅读进度冲突，请到书库卡片「更多」里选择保留哪一份")
        }
        // 同步结果里带着「本机最新那一份」（Synchronized / Pending / Conflict.local）时
        // 直接用它；否则才读服务器/本机记录，并在两份里取较新的那份。
        val syncedRecord = recordFromSyncOutcome(syncOutcome)
        val loadAttempt = if (syncedRecord != null) {
            null
        } else {
            try {
                repo.records.load(book)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        val loadedRecord = syncedRecord
            ?: preferFreshestRecord(loadAttempt?.record, repo.localRecordMirror(book))
        val usedFallback = syncedRecord == null &&
            (loadAttempt?.usedLocalFallback == true || loadAttempt == null)
        if (usedFallback && serverBook && !fallbackNotified) {
            fallbackNotified = true
            showToast(
                if (!repo.settingsStore.settings.isConfigured) "服务器未配置，阅读记录暂存在本机"
                else "连不上服务器，显示本机保存的阅读进度"
            )
        }
        record = loadedRecord ?: BookRecord(
            bookKey = if (serverBook) SidecarStore.bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        initialPageNumber = record?.page
        initialProgress = record?.progress ?: 0.0
        initialLocator = record?.locator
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

    // Reading session + brightness restore. 与 iOS 一致按秒累计：
    // 退到后台（ON_STOP）先结算再停表，回前台（ON_START）重新起表，避免后台虚增时长。
    var readingStartedAt by remember { mutableStateOf<Long?>(System.currentTimeMillis()) }
    val activity = remember(context) { context.findActivity() }
    val activityLifecycle = remember(activity) { activity as? androidx.lifecycle.LifecycleOwner }
    val originalBrightness = remember { activity?.window?.attributes?.screenBrightness ?: -1f }

    fun settleReadingTime() {
        val started = readingStartedAt ?: return
        val seconds = (System.currentTimeMillis() - started) / 1000
        if (seconds > 0) repo.readingPlan.addSeconds(seconds)
        readingStartedAt = null
    }

    DisposableEffect(Unit) {
        val observer = LifecycleEventObserver { _, event ->
            // 事件 → 动作的映射放在 ReaderSession.readerLifecycleActions，便于单测：
            // 退后台要结算时长、立刻 flush 进度，回前台只重新起表。
            for (action in readerLifecycleActions(event.name)) {
                when (action) {
                    ReaderLifecycleAction.SettleReadingTime -> settleReadingTime()
                    ReaderLifecycleAction.FlushRecord -> persistRecordNow()
                    ReaderLifecycleAction.StartReadingClock -> if (readingStartedAt == null) {
                        readingStartedAt = System.currentTimeMillis()
                    }
                }
            }
        }
        activityLifecycle?.lifecycle?.addObserver(observer)
        onDispose {
            activityLifecycle?.lifecycle?.removeObserver(observer)
            settleReadingTime()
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
                // 双页每一栏的宽度（与下面 Row 的 weight + spacedBy(56.dp) 一致）：
                // 点击三分区必须按「栏宽」算，不能按整屏宽。
                val spreadColumnPx = ((constraints.maxWidth - sidePadPx * 2 - gutterPx) / 2).coerceAtLeast(1)
                // 双页只在「平板 + 横屏」出现（iOS 是 regular size class）：
                // Pixel 6 横屏宽 914dp 也会命中旧的 840dp 阈值，导致手机上双页。
                val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
                val spread = isTablet && constraints.maxWidth > constraints.maxHeight * 1.2f
                val horizontalPad = if (spread) {
                    with(density) { 16.dp.roundToPx() }
                } else {
                    with(density) { (48.dp + marginAdjustmentPx.toDp()).roundToPx() }
                }
                // 页脚占用固定空间，正文视图及翻页手势在页脚前结束。
                val footerButtonSize = 48.dp
                val footerSidePadding = 18.dp
                val footerControlSpacing = 12.dp
                val footerVerticalPadding = 8.dp
                val footerLabelHeight = with(density) { 24.sp.toDp() }
                val footerSpacePx = with(density) {
                    footerButtonSize.roundToPx() + footerVerticalPadding.roundToPx() * 2 +
                        if (spread) 0 else footerLabelHeight.roundToPx()
                }
                val footerSpace = with(density) { footerSpacePx.toDp() }
                val topPadPx = with(density) { 52.dp.roundToPx() }
                val textWidthPx = if (spread) {
                    ((constraints.maxWidth - sidePadPx * 2 - gutterPx) / 2 - horizontalPad * 2)
                        .coerceAtLeast(1)
                } else {
                    (constraints.maxWidth - horizontalPad * 2).coerceAtLeast(1)
                }
                val textHeightPx = (constraints.maxHeight - topPadPx - footerSpacePx).coerceAtLeast(1)
                val fontPx = with(density) { fontSize.sp.toPx() }
                // 分页与正文 TextView 共用同一个 Typeface 实例（ReaderTypefaces 按 id+bold 缓存），
                // 这样 TextPaint 的字体度量完全相同，页底不会因为字体没对上而裁字。
                val loadedFont = remember(customFont, isBold, fontVersion) {
                    ReaderTypefaces.load(context, customFont, isBold)
                }
                val textStyle = BookPaginator.PageTextStyle(
                    textSizePx = fontPx,
                    typeface = loadedFont.typeface,
                    letterSpacingEm = charSpacing / fontSize,
                    lineSpacingMultiplier = lineMultiplier,
                    justify = allowJustify && customAlignment == "justified",
                )

                // 字体缺失（例如导入的仓耳文件被系统清理掉）必须看得见，不能悄悄换成系统字体。
                LaunchedEffect(loadedFont.plan.unavailableReason, fontVersion) {
                    loadedFont.plan.unavailableReason?.let { fontNotice = it }
                }

                LaunchedEffect(
                    chapters, textWidthPx, textHeightPx, fontSize, lineMultiplier,
                    charSpacing, customFont, isBold, allowJustify, customAlignment, fontVersion,
                ) {
                    val source = chapters ?: return@LaunchedEffect
                    // 分页高度在 paginate 内按 StaticLayout 实测行高再留 2 行，
                    // 与 TextView 同参（见 PageTextStyle），保证页底不裁字。
                    val result = withContext(Dispatchers.Default) {
                        BookPaginator.paginate(source, textWidthPx, textHeightPx, textStyle)
                    }
                    if (result.pages.isNotEmpty()) {
                        val old = pages
                        val oldPage = old.getOrNull(pageIndex)
                        // 重排是程序化落页：清掉进行中的转场动画，也不计入回跳窗口。
                        turnAnim.stop()
                        turnInFlight = false
                        turnDragging = false
                        queuedTurns = 0
                        turnActive = false
                        turnOffset = 0f
                        pages = result.pages
                        pageIndex = if (oldPage != null) {
                            // 改字号 / 旋转重排：按旧页的「章节 key + 章内起点」落到新排版的页，
                            // 比「章内页码 + 章号」精确（后者在页边界上会漂一页）。
                            ReaderLocator.pageIndex(
                                oldPage.chapterKey, oldPage.chapterStartOffset, pageAnchorsFor(result.pages),
                            ) ?: result.pages.indexOfFirst {
                                it.chapterIndex == oldPage.chapterIndex && it.pageInChapter == oldPage.pageInChapter
                            }.takeIf { it >= 0 } ?: pageIndex.coerceIn(0, result.pages.size - 1)
                        } else {
                            // 新记录优先按章节字符偏移恢复；旧记录 / 片段校验失败才按页码与进度。
                            restoredPageFor(result.pages)
                                ?: restoreReadingPage(initialPageNumber, initialProgress, result.pages.size)
                        }
                    }
                }

                val displayIndex = if (spread) pageIndex - pageIndex % 2 else pageIndex
                val page = pages.getOrNull(displayIndex)
                val pageStep = if (spread) 2 else 1
                val screenWidthPx = constraints.maxWidth
                // 「淡化」模式同样走可打断模型，只是把位移换成透明度。
                val fadeMode = pageTurn == "fade"

                // ------------------------------------------------------------------
                // 可打断的横向翻页：touch → turnOffset（0 当前页 / ±1 邻页就位）
                // ------------------------------------------------------------------

                /** 平滑落定：取消 → 回 0；未过阈值 → 回 0；都不提交、不写进度。 */
                fun settleTurn(from: Float, to: Float) {
                    val gen = turnGen + 1
                    turnGen = gen
                    turnScope.launch {
                        turnAnim.snapTo(from)
                        turnAnim.animateTo(
                            to,
                            spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow),
                        ) { if (turnGen == gen) turnOffset = value }
                        if (turnGen != gen) return@launch
                        turnOffset = to
                        turnActive = false
                        turnInFlight = false
                    }
                }

                /** 点击左 1/6 / 右 1/6：同向连点排队继续翻，反向点一下取消排队。 */
                var startTurn: (Int) -> Unit = { }

                /** 提交：动画滑到邻页就位，同一帧换页并归零，视觉连续、进度只写一次。 */
                fun commitTurn(target: Int, fromOffset: Float, direction: Int) {
                    val gen = turnGen + 1
                    turnGen = gen
                    turnActive = true
                    turnInFlight = true
                    turnScope.launch {
                        turnAnim.snapTo(fromOffset)
                        turnAnim.animateTo(
                            if (direction > 0) 1f else -1f,
                            tween(140, easing = FastOutSlowInEasing),
                        ) { if (turnGen == gen) turnOffset = value }
                        if (turnGen != gen) return@launch
                        Snapshot.withMutableSnapshot {
                            turnOffset = 0f
                            goToReadingPage(target, PageChangeOrigin.UserTurn)
                        }
                        turnActive = false
                        turnInFlight = false
                        val queued = queuedTurns
                        if (queued != 0) {
                            val next = if (queued > 0) 1 else -1
                            queuedTurns -= next
                            turnScope.launch { startTurn(next) }
                        }
                    }
                }

                startTurn = { direction ->
                    if (pages.isNotEmpty()) {
                        if (turnInFlight || turnDragging) {
                            queuedTurns = queuedTurnsAfterTap(queuedTurns, direction)
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d("BookselfTurn", "tap dir=$direction QUEUED=$queuedTurns page=$pageIndex")
                            }
                        } else {
                            val target = turnTarget(pageIndex, pages.size, direction, spread)
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d("BookselfTurn", "tap dir=$direction START page=$pageIndex target=$target queued=$queuedTurns")
                            }
                            if (target != pageIndex) commitTurn(target, 0f, direction)
                        }
                    }
                }

                /** 起飞：滑出动画期间再来横拖，从「当前可见位置」接管，不跳回整页。 */
                fun beginTurnDrag() {
                    if (pages.isEmpty()) return
                    val tookOver = turnInFlight
                    // +1 让还在跑的那段动画立刻失去写权限；随后 snapTo 把它取消掉。
                    turnGen += 1
                    turnScope.launch { turnAnim.snapTo(turnOffset) }
                    turnInFlight = false
                    queuedTurns = 0
                    turnDragging = true
                    turnActive = true
                    dragBaseOffset = turnOffset
                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                        android.util.Log.d(
                            "BookselfTurn",
                            "TAKEOVER=$tookOver base=$dragBaseOffset page=$pageIndex",
                        )
                    }
                }

                fun dragTurn(dxPx: Float, widthPx: Int) {
                    if (!turnDragging) return
                    turnOffset = turnOffsetAfterDrag(dxPx, widthPx, dragBaseOffset)
                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                        android.util.Log.d("BookselfTurn", "DRAG move offset=$turnOffset base=$dragBaseOffset active=$turnActive")
                    }
                }

                fun endTurnDrag(dxPx: Float, velocityX: Float, widthPx: Int) {
                    if (!turnDragging) return
                    turnDragging = false
                    val offset = turnOffsetAfterDrag(dxPx, widthPx, dragBaseOffset)
                    val target = when (turnSettleFor(offset, velocityX)) {
                        TurnSettle.SnapBack -> null
                        TurnSettle.Forward -> turnTarget(pageIndex, pages.size, 1, spread)
                        TurnSettle.Backward -> turnTarget(pageIndex, pages.size, -1, spread)
                    }
                    when {
                        target == null -> settleTurn(offset, 0f)
                        // 到头了（第一页/最后一页）：没有邻页可翻，平滑落回。
                        target == pageIndex -> settleTurn(offset, 0f)
                        else -> commitTurn(target, offset, if (target > pageIndex) 1 else -1)
                    }
                }

                fun cancelTurnDrag() {
                    if (!turnDragging) return
                    turnDragging = false
                    // 取消（系统收回手势 / 竖屏接管）：平滑落回，不提交、不写进度。
                    settleTurn(turnOffset, 0f)
                }

                /** 小回跳：回到「这一批操作之前」的正文锚点，按 ReaderLocator 在当前排版重解析。 */
                fun rewindToBatchStart() {
                    // take() 会清空 cause，提示文案要先用掉这一次的值再取锚点，
                    // 否则进度拖动触发也会被说成「快速翻页」。
                    val cause = rewindTracker.cause
                    val anchor = rewindTracker.take() ?: return
                    syncRewind()
                    val resolved = ReaderLocator.pageIndex(
                        anchor.chapterKey,
                        anchor.chapterStartOffset,
                        pageAnchorsFor(pages),
                    ) ?: anchor.pageIndex
                    // 回跳本身是程序化落页：不计数、不过动画、不会反过来再触发一次。
                    turnGen += 1
                    turnInFlight = false
                    queuedTurns = 0
                    turnDragging = false
                    turnActive = false
                    turnOffset = 0f
                    goToReadingPage(
                        resolved.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
                        PageChangeOrigin.Programmatic,
                    )
                    showToast(if (cause == RewindCause.ProgressJump) "已回到拖动前的位置" else "已回到快速翻页前")
                }

                val renderPage: @Composable (Int, Int, PageTouchBox) -> Unit =
                    { idx, hPad, touchBox ->
                        PageText(
                            page = pages.getOrNull(idx),
                            pageIndex = idx,
                            record = record,
                            style = textStyle,
                            color = textColor,
                            horizontalPadPx = hPad,
                            topPadPx = topPadPx,
                            pageLeftPx = touchBox.leftPx,
                            pageWidthPx = touchBox.widthPx,
                            onTapLeft = { startTurn(-1) },
                            onTapRight = { startTurn(+1) },
                            onTapCenter = { chromeVisible = !chromeVisible },
                            onTurnDragStart = { beginTurnDrag() },
                            onTurnDrag = { dx -> dragTurn(dx, screenWidthPx) },
                            onTurnDragEnd = { dx, velocity -> endTurnDrag(dx, velocity, screenWidthPx) },
                            onTurnDragCancel = { cancelTurnDrag() },
                            onOpenLink = { targetPage, anchorOffset -> openInternalLink(targetPage, anchorOffset, spread) },
                            onHighlight = { start, end, quote, locator ->
                                colorDialog = SelectionMark(idx, start, end, quote, locator)
                            },
                            onNote = { start, end, quote, locator ->
                                val mark = SelectionMark(idx, start, end, quote, locator)
                                noteDraft = existingNoteFor(mark)?.text.orEmpty()
                                noteDialog = mark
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

                // 一屏 = 单页或横屏双页；[fraction] 是这一屏相对视口的位移（单位：页宽）。
                val renderScreen: @Composable (Int, Float) -> Unit = { idx, fraction ->
                    val alpha = if (fadeMode) (1f - abs(fraction)).coerceIn(0f, 1f) else 1f
                    val shift = if (fadeMode) 0f else fraction
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { this.alpha = alpha }
                            .offset { IntOffset((shift * screenWidthPx).roundToInt(), 0) },
                    ) {
                        if (spread) {
                            Row(
                                modifier = Modifier.fillMaxSize().padding(horizontal = spreadSidePadding),
                                horizontalArrangement = Arrangement.spacedBy(56.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    renderPage(idx, horizontalPad, PageTouchBox(sidePadPx, spreadColumnPx))
                                }
                                Box(Modifier.weight(1f)) {
                                    if (idx + 1 < pages.size) {
                                        renderPage(
                                            idx + 1,
                                            horizontalPad,
                                            // 右栏起点 = 左边距 + 栏宽 + 栏间距
                                            PageTouchBox(sidePadPx + spreadColumnPx + gutterPx, spreadColumnPx),
                                        )
                                    } else {
                                        Spacer(Modifier.fillMaxSize())
                                    }
                                }
                            }
                        } else {
                            renderPage(idx, horizontalPad, PageTouchBox(0, screenWidthPx))
                        }
                    }
                }

                if (pages.isNotEmpty()) {
                    Box(Modifier.fillMaxSize().padding(bottom = footerSpace).clipToBounds()) {
                        // 当前屏：跟着手指/动画移动（turnOffset 是唯一渲染源）。
                        renderScreen(displayIndex, -turnOffset)
                        // 转场或跟手期间把相邻屏也组合好：新横拖要能「接管当前可见位置」，
                        // 邻页必须已经在正确位置，接管时才不会白屏或闪一帧旧页。
                        if (turnActive) {
                            val forwardIndex = displayIndex + pageStep
                            val backwardIndex = displayIndex - pageStep
                            if (forwardIndex < pages.size) renderScreen(forwardIndex, 1f - turnOffset)
                            if (backwardIndex >= 0) renderScreen(backwardIndex, -1f - turnOffset)
                        }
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
                        // 与 iOS `chromeCenterLabel` 同口径；横屏双页也用同一句，
                        // 页码信息全部由页眉承担（竖屏页脚另有 x / 总页数）。
                        text = "${page.chapterTitle} · ${page.pageInChapter + 1}/${page.pagesInChapter}",
                        fontSize = 13.sp,
                        color = textColor.copy(alpha = 0.55f),
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 22.dp),
                    )
                }

                if (pages.isNotEmpty()) {
                    var dragState by remember { mutableStateOf<ProgressDragState>(ProgressDragState.Idle) }
                    val previewPage = (dragState as? ProgressDragState.Dragging)?.previewPage
                    // 拖动加粗只缩放绘制层（graphicsLayer），不参与布局：命中区、坐标
                    // 与页码行位置都不变，正文和回跳钮不会被挤压；松手/取消平滑复原。
                    val progressBarScale by animateFloatAsState(
                        targetValue = if (dragState is ProgressDragState.Dragging) 1.8f else 1f,
                        animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing),
                        label = "progressBarThickness",
                    )
                    // 预览页所属章节：EPUB 有章节元数据才提示「第 N 章」，PDF 只留页码。
                    val previewChapterHint = previewPage?.let { index ->
                        pages.getOrNull(index)?.let { preview ->
                            scrubChapterHint(
                                chapterTitle = preview.chapterTitle,
                                chapterIndex = preview.chapterIndex,
                                hasChapterMetadata = book.format != com.leo.bookself.model.BookFormat.pdf,
                            )
                        }
                    }
                    val shownPage = previewPage ?: pageIndex
                    val shownProgress = (shownPage + 1).toFloat() / pages.size
                    val canScrub = chromeVisible && pages.size > 1
                    val showRewind = rewindOffered && !turnDragging
                    Column(
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .padding(horizontal = footerSidePadding, vertical = footerVerticalPadding),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(footerControlSpacing),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // 两侧槽位始终保留：显隐按钮时，轨道和拖动坐标保持原位。
                            Box(Modifier.size(footerButtonSize)) {
                                if (showRewind) {
                                    ReaderCircle(
                                        Icons.AutoMirrored.Filled.Undo,
                                        if (rewindCause == RewindCause.ProgressJump) {
                                            "回到拖动前的位置"
                                        } else {
                                            "回到快速翻页前"
                                        },
                                        background,
                                        textColor,
                                        onClick = ::rewindToBatchStart,
                                    )
                                }
                            }
                            if (spread) {
                                Spacer(Modifier.weight(1f))
                            } else {
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(footerButtonSize)
                                        .semantics {
                                            contentDescription = "阅读进度"
                                            progressBarRangeInfo = ProgressBarRangeInfo(shownProgress, 0f..1f)
                                        }
                                        .then(
                                            if (canScrub) {
                                                Modifier.pointerInput(pages.size, pageIndex, chromeVisible) {
                                                    detectHorizontalDragGestures(
                                                        onDragStart = { offset ->
                                                            // 只有横拖过阈值才会到这里：空点不跳。
                                                            val page = progressPageForX(
                                                                offset.x, size.width, pages.size,
                                                            )
                                                            dragState = ProgressDragState.Dragging(pageIndex, page)
                                                        },
                                                        onHorizontalDrag = { change, _ ->
                                                            change.consume()
                                                            val from = (dragState as? ProgressDragState.Dragging)?.fromPage
                                                                ?: pageIndex
                                                            val page = progressPageForX(
                                                                change.position.x, size.width, pages.size,
                                                            )
                                                            dragState = ProgressDragState.Dragging(from, page)
                                                        },
                                                        onDragEnd = {
                                                            val from = (dragState as? ProgressDragState.Dragging)?.fromPage
                                                                ?: pageIndex
                                                            // 松手只提交一次；提交后复用回跳钮回到拖动前。
                                                            val target = dragState.takeCommit()
                                                            dragState = ProgressDragState.Idle
                                                            if (target != null) {
                                                                anchorForPage(from)?.let { before ->
                                                                    rewindTracker.onJumpCommitted(System.currentTimeMillis(), before)
                                                                    syncRewind()
                                                                }
                                                                turnGen += 1
                                                                turnInFlight = false
                                                                queuedTurns = 0
                                                                turnDragging = false
                                                                turnActive = false
                                                                turnOffset = 0f
                                                                goToReadingPage(target, PageChangeOrigin.Programmatic)
                                                            }
                                                        },
                                                        onDragCancel = { dragState = ProgressDragState.Idle },
                                                    )
                                                }
                                            } else {
                                                Modifier
                                            },
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    LinearProgressIndicator(
                                        progress = { shownProgress },
                                        modifier = Modifier.fillMaxWidth().height(3.dp).clearAndSetSemantics {}
                                            .graphicsLayer { scaleY = progressBarScale },
                                        color = textColor.copy(alpha = if (chromeVisible) 0.75f else 0.55f),
                                        trackColor = textColor.copy(alpha = 0.16f),
                                    )
                                }
                            }
                            Box(Modifier.size(footerButtonSize)) {
                                androidx.compose.animation.AnimatedVisibility(visible = chromeVisible && page != null) {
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
                            }
                        }
                        if (!spread) {
                            // 长章节名只在中央截断，页码始终可见。标签带与触摸带垂直分开。
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = footerButtonSize + footerControlSpacing)
                                    .height(footerLabelHeight),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (previewChapterHint != null) {
                                    Text(
                                        text = "$previewChapterHint · ",
                                        modifier = Modifier.weight(1f, fill = false),
                                        fontSize = 12.sp,
                                        color = textColor.copy(alpha = 0.60f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = "${shownPage + 1} / ${pages.size}",
                                    fontSize = 12.sp,
                                    color = textColor.copy(alpha = 0.60f),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(visible = chromeVisible && page != null, modifier = Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ReaderCircle(Icons.Filled.Close, "关闭", background, textColor, onClick = onClose)
                            // 内部链接跳转后的来路入口（iOS arrow.uturn.backward 同位置）。
                            if (jumpBackStack.isNotEmpty()) {
                                Spacer(Modifier.width(8.dp))
                                ReaderCircle(Icons.AutoMirrored.Filled.ArrowBack, "返回上一处", background, textColor) {
                                    jumpBack()
                                }
                            }
                            Spacer(Modifier.weight(1f))
                            val bookmarked = pageIsBookmarked(pageIndex)
                            ReaderCircle(
                                icon = if (bookmarked) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder,
                                label = "书签",
                                background = background,
                                textColor = textColor,
                                // iOS：已加书签时 bookmark.fill + .red；未加时普通正文色。
                                tint = if (bookmarked) Color.Red else textColor,
                                onClick = {
                                    val current = record ?: return@ReaderCircle
                                    // 新书签锚在章节字符偏移；已有书签按当前排版解析到页，
                                    // 换字号后图标仍亮在同一句，不会重复添加同页书签。
                                    val toggle = toggleBookmark(
                                        current.bookmarks,
                                        pageIndex,
                                        locator = pageLocator(pageIndex),
                                        pageOf = { bookmarkPage(it) },
                                    )
                                    record = current.copy(bookmarks = toggle.bookmarks, updatedAt = iso8601Now())
                                    persistRecordNow()
                                    showToast(if (toggle.removed) "已移除书签" else "已添加书签")
                                },
                            )
                        }

                    }
                }

                // Only explicit reader actions persist page changes (see goToReadingPage).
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

        // 字体文件缺失（例如导入的授权文件被清理）：必须明确说出来，而不是静默换字体。
        fontNotice?.let { notice ->
            LaunchedEffect(notice) {
                showToast(notice)
                fontNotice = null
            }
        }
    }

    // Dialogs and panels live outside the page Box but inside the composable.
    // 设置面板直接展开到内容高度：默认半展开会把六色主题和「自订主题」压在屏幕底边以下。
    val settingsSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    if (showSettings) {
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = settingsSheetState,
        ) {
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

    // 字体导入：系统文件选择器 → 校验 family 名 → 落盘 filesDir/fonts → 重新解析字体。
    // 选择器返回时对话框早已关闭，所以目标字体单独存在 importingFont 里（不能从对话框状态读）。
    var importingFont by remember { mutableStateOf<ReaderFontOption?>(null) }
    val fontImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val option = importingFont
        importingFont = null
        if (uri == null || option == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) { ReaderTypefaces.import(context, uri, option.id) }
            when (result) {
                is ReaderTypefaces.ImportResult.Success -> {
                    fontVersion += 1
                    customFont = option.id
                    prefs.edit().putString(ReaderFonts.PREF_KEY, option.id).apply()
                    fontNotice = null
                    android.util.Log.i("BookselfFonts", "import ok id=${option.id} family=${result.familyName}")
                    showToast("已导入${option.label}（${result.familyName}）")
                }
                is ReaderTypefaces.ImportResult.WrongFont -> {
                    android.util.Log.w("BookselfFonts", "import rejected id=${option.id} family=${result.familyName}")
                    showToast("这个文件是「${result.familyName}」，不是${option.faceName}")
                }
                is ReaderTypefaces.ImportResult.Failed -> {
                    android.util.Log.w("BookselfFonts", "import failed id=${option.id} reason=${result.message}")
                    showToast(result.message)
                }
            }
        }
    }

    if (showCustomTheme) {
        val fontPlans = remember(fontVersion) { ReaderTypefaces.plans(context) }
        val appliedFont = remember(customFont, isBold, fontVersion) {
            ReaderTypefaces.load(context, customFont, isBold)
        }
        ModalBottomSheet(onDismissRequest = { showCustomTheme = false }, containerColor = MaterialTheme.colorScheme.surface) {
            CustomThemeSheet(
                previewText = pages.getOrNull(pageIndex)?.text.orEmpty().lineSequence()
                    .map(String::trim).firstOrNull(String::isNotEmpty).orEmpty(),
                fontSize = fontSize,
                lineMultiplier = lineMultiplier,
                charSpacing = charSpacing,
                pageMargin = pageMargin,
                bold = customBold,
                fontFamily = customFont,
                appliedFontLabel = "${appliedFont.faceName}（${appliedFont.sourceLabel}）",
                fontPlans = fontPlans,
                alignment = customAlignment,
                allowJustify = allowJustify,
                onFontSize = { fontSize = it; prefs.edit().putFloat(ReaderFonts.FONT_SIZE_PREF_KEY, it).apply() },
                onLine = { lineMultiplier = it; prefs.edit().putFloat("bookself.reader.lineHeight", it).apply() },
                onSpacing = { charSpacing = it; prefs.edit().putFloat("bookself.reader.charSpacing", it).apply() },
                onMargin = { pageMargin = it; prefs.edit().putFloat("bookself.reader.pageMargin", it).apply() },
                onBold = { customBold = it; prefs.edit().putBoolean("bookself.reader.bold", it).apply() },
                onFont = { customFont = it; prefs.edit().putString(ReaderFonts.PREF_KEY, it).apply() },
                onFontUnavailable = { option -> pendingImportFont = option },
                onAlignment = { customAlignment = it; prefs.edit().putString("bookself.reader.customAlignment", it).apply() },
                onJustify = { allowJustify = it; prefs.edit().putInt("bookself.reader.allowJustify", if (it) 1 else 0).apply() },
                onReset = {
                    fontSize = ReaderFonts.DEFAULT_FONT_SIZE
                    lineMultiplier = 2f
                    charSpacing = 0f
                    pageMargin = 0.02f
                    customBold = false
                    prefs.edit()
                        .putFloat(ReaderFonts.FONT_SIZE_PREF_KEY, ReaderFonts.DEFAULT_FONT_SIZE)
                        .putFloat("bookself.reader.lineHeight", 2f)
                        .putFloat("bookself.reader.charSpacing", 0f)
                        .putFloat("bookself.reader.pageMargin", 0.02f)
                        .putBoolean("bookself.reader.bold", false)
                        .apply()
                },
            )
        }
    }

    // 未内置字体（仓耳今楷04）：说明许可、给导入入口，绝不悄悄换成系统字体。
    pendingImportFont?.let { option ->
        AlertDialog(
            onDismissRequest = { pendingImportFont = null },
            title = { Text("导入${option.label}", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(option.licenseNote, fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    Text("字体名：${option.faceName}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("许可：${option.licenseName}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "导入时会读取文件里的字体名核对，名字对不上会被拒绝。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = option
                    pendingImportFont = null
                    if (target.importedFileName != null) {
                        importingFont = target
                        // 只接受字体文件；系统选择器给的 MIME 未必准确，所以放开 */* 后按 name 表核对。
                        runCatching { fontImportLauncher.launch(arrayOf("*/*")) }
                    }
                }) { Text("选择字体文件") }
            },
            dismissButton = { TextButton(onClick = { pendingImportFont = null }) { Text("取消") } },
        )
    }

    if (showContents) {
        AlertDialog(
            onDismissRequest = { showContents = false },
            title = { Text("目录", fontWeight = FontWeight.Bold) },
            text = {
                LazyColumn(Modifier.height(420.dp)) {
                    val chapterList = chapters.orEmpty()
                    // P2-11：用下标定位，标题+正文相同的重复短章不会跳错。
                    itemsIndexed(chapterList) { chapterIndex, chapter ->
                        val start = pages.indexOfFirst { it.chapterIndex == chapterIndex }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp)
                                .clickable { if (start >= 0) { goToReadingPage(start); showContents = false } },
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
                    // 用下标配对而不是 pages.indexOf(hit)：ReaderPage 是 data class，
                    // 两页正文恰好相同（空白章节/版权页）时 indexOf 会跳到第一处。
                    val hits: List<Pair<Int, ReaderPage>> = if (query.isBlank()) {
                        emptyList()
                    } else {
                        pages.mapIndexedNotNull { index, page ->
                            if (page.text.contains(query, true)) index to page else null
                        }
                    }
                    Text("${hits.size} 处结果", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    LazyColumn(Modifier.height(260.dp)) {
                        items(hits.size.coerceAtMost(50)) { i ->
                            val (globalIndex, hit) = hits[i]
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        goToReadingPage(globalIndex)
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

    colorDialog?.let { mark ->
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
                                    // 页号取选区所在页，不能取外层 pageIndex：横屏双页时右页 idx ≠ pageIndex。
                                    // 定位串用的是选区生成时的章节 key + 章内偏移（跨排版）。
                                    val locator = mark.locator
                                    val existing = existingHighlightFor(mark)
                                    val highlights = if (existing != null) {
                                        // 保留 id（并集合并按 id 去重），把旧 page: 标注升级成新定位串。
                                        current.highlights.map {
                                            if (it.id == existing.id) it.copy(locator = locator, colorHex = hex) else it
                                        }
                                    } else {
                                        current.highlights + BookHighlight(locator = locator, text = mark.quote, colorHex = hex)
                                    }
                                    record = current.copy(highlights = highlights, updatedAt = iso8601Now())
                                    persistRecordNow()
                                    colorDialog = null
                                    showToast("已标示")
                                },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { colorDialog = null }) { Text("取消") } },
        )
    }

    noteDialog?.let { mark ->
        AlertDialog(
            onDismissRequest = { noteDialog = null },
            title = { Text("加入笔记") },
            text = {
                Column {
                    Text(mark.quote.take(120), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            val locator = mark.locator
                            val existing = existingNoteFor(mark)
                            val notes = if (existing != null) {
                                current.notes.map {
                                    if (it.id == existing.id) it.copy(
                                        locator = locator,
                                        text = trimmed,
                                        quote = mark.quote,
                                        updatedAt = iso8601Now(),
                                    ) else it
                                }
                            } else {
                                current.notes + BookNote(locator = locator, text = trimmed, quote = mark.quote)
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
    // 允许单独调图标色（书签激活态红色，与 iOS tint 一致）；默认跟正文色。
    tint: Color = textColor,
    onClick: () -> Unit,
) {
    Surface(
        shape = CircleShape,
        color = textColor.copy(alpha = 0.08f),
        modifier = Modifier.size(48.dp),
    ) {
        IconButton(onClick = onClick) {
            Icon(icon, contentDescription = label, tint = tint)
        }
    }
}

@Composable
private fun PageText(
    page: ReaderPage?,
    pageIndex: Int,
    record: BookRecord?,
    style: BookPaginator.PageTextStyle,
    color: Color,
    horizontalPadPx: Int,
    topPadPx: Int,
    pageLeftPx: Int,
    pageWidthPx: Int,
    onTapLeft: () -> Unit,
    onTapRight: () -> Unit,
    onTapCenter: () -> Unit,
    onTurnDragStart: () -> Unit,
    onTurnDrag: (Float) -> Unit,
    onTurnDragEnd: (Float, Float) -> Unit,
    onTurnDragCancel: () -> Unit,
    onOpenLink: (Int, Int?) -> Unit,
    onHighlight: (Int, Int, String, String) -> Unit,
    onNote: (Int, Int, String, String) -> Unit,
    onRemoveHighlights: (BookRecord) -> Unit,
    onSearchInBook: (String) -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val pageText = page?.text.orEmpty()
    val pageLinks = page?.links.orEmpty()
    val chapterKey = page?.chapterKey.orEmpty()
    val chapterStartOffset = page?.chapterStartOffset ?: 0
    // 与 iOS 对齐：正文内部链接固定 systemBlue，不跟主题 accent 走。
    val linkColor = Color(0xFF007AFF)

    val spannable = remember(
        pageText, record?.highlights, record?.notes, pageIndex, pageLinks, linkColor,
        chapterKey, chapterStartOffset,
    ) {
        buildSpannable(
            pageText, record, pageIndex, chapterKey, chapterStartOffset,
            pageLinks, linkColor.toArgb(), onOpenLink,
        )
    }
    // 手势起点放在 remember 里：update 会随每次重组重跑；状态若声明在 update 内，
    // 手指按下到抬起之间的一次重组就会清掉 downAt，那一下既不算点击也不算滑动。
    val tapTracker = remember { PageTapTracker() }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx -> TextView(ctx).apply { setTextIsSelectable(true) } },
        update = { view ->
            // 正文容器已经为页脚留位，页眉及左右内边距与分页使用同一组 px。
            view.setPadding(horizontalPadPx, topPadPx, horizontalPadPx, 0)
            view.setTextColor(color.toArgb())
            view.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            // textSize / typeface / letterSpacing / 行距 / includeFontPadding /
            // breakStrategy / hyphenation / justificationMode 与分页逐项同参。
            style.applyTo(view)
            view.setText(spannable, TextView.BufferType.SPANNABLE)

            // 分页与渲染同参的运行时读数（`adb shell setprop log.tag.BookselfPager DEBUG` 打开）：
            // 逐页记录「StaticLayout 行数 vs TextView 实际行数、Typeface 是否同一实例、
            // 末行墨迹底边是否落在可视区内」，用来发现字体/字距只改一边导致的页底裁字。
            if (android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                // 视图槽会在翻页/转场时复用：post 回调必须确认「现在装的还是这一页的这段文本」，
                // 否则量到的是另一页的行数，读数不可信。
                val measuredText = pageText
                view.post {
                    if (view.text?.toString() != measuredText) return@post
                    val textWidth = (view.width - horizontalPadPx * 2).coerceAtLeast(1)
                    val paginatedLayout = style.buildLayout(measuredText, textWidth)
                    val paginated = paginatedLayout.lineCount
                    val rendered = view.layout
                    if (paginated != (rendered?.lineCount ?: 0) && android.util.Log.isLoggable("BookselfPager", android.util.Log.DEBUG)) {
                        val staticEnds = (0 until paginated).joinToString(",") { paginatedLayout.getLineEnd(it).toString() }
                        val viewEnds = rendered?.let { l -> (0 until l.lineCount).joinToString(",") { l.getLineEnd(it).toString() } } ?: "-"
                        android.util.Log.d(
                            "BookselfPager",
                            "LINE-MISMATCH page=$pageIndex len=${measuredText.length} " +
                                "static=[$staticEnds] view=[$viewEnds] " +
                                "staticWidth=${paginatedLayout.width} viewWidth=${rendered?.width ?: -1} " +
                                "viewTextSize=${view.textSize} letterSpacing=${view.letterSpacing} " +
                                "scaleX=${view.paint.textScaleX} " +
                                "paintSize=${view.paint.textSize} " +
                                "staticMeasure=${paginatedLayout.paint.measureText(measuredText)} " +
                                "viewMeasure=${view.paint.measureText(measuredText)} " +
                                "staticTypeface=${paginatedLayout.paint.typeface} " +
                                "text=${measuredText.replace("\n", "\\n").take(40)} " +
                                "endsWithNewline=${measuredText.endsWith('\n')}",
                        )
                    }
                    val renderedLines = rendered?.lineCount ?: 0
                    val lastBottom = rendered?.let { it.getLineBottom(it.lineCount - 1) } ?: -1
                    val viewport = (view.height - topPadPx).coerceAtLeast(1)
                    android.util.Log.d(
                        "BookselfPager",
                        "page=$pageIndex font=${style.typeface} px=${style.textSizePx} " +
                            "paginatedLines=$paginated renderedLines=$renderedLines " +
                            "viewWidth=${view.width} pad=$horizontalPadPx textWidth=$textWidth " +
                            "layoutWidth=${rendered?.width ?: -1} " +
                            "lastLineBottom=$lastBottom viewport=$viewport " +
                            "fits=${lastBottom in 0..viewport} " +
                            "sameTypeface=${view.typeface === style.typeface}",
                    )
                }
            }

            val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            val swipeThresholdPx = with(density) { 60.dp.toPx() }
            view.setOnTouchListener { _, event ->
                val now = android.os.SystemClock.uptimeMillis()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        tapTracker.downRawX = event.rawX
                        tapTracker.downRawY = event.rawY
                        tapTracker.downAt = now
                        tapTracker.lastRawX = event.rawX
                        tapTracker.lastAtMs = now
                        tapTracker.velocityX = 0f
                        tapTracker.dragging = false
                        tapTracker.verticalLocked = false
                        if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                            android.util.Log.d("BookselfTurn", "DOWN page=$pageIndex x=${event.rawX} t=$now")
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // 选区在场时一律不接管：否则拖选区手柄会变成翻页。
                        if (view.selectionStart != view.selectionEnd) return@setOnTouchListener false
                        val dx = event.rawX - tapTracker.downRawX
                        val dy = event.rawY - tapTracker.downRawY
                        val dt = (now - tapTracker.lastAtMs).coerceAtLeast(1L)
                        tapTracker.velocityX =
                            (event.rawX - tapTracker.lastRawX) / dt.toFloat() * 1000f
                        tapTracker.lastRawX = event.rawX
                        tapTracker.lastAtMs = now
                        when (classifyProgressDrag(dx, dy, touchSlop.toFloat())) {
                            DragVerdict.Vertical -> {
                                // 竖滑：吃掉事件，正文既不能滚也不能翻页；长按立刻取消。
                                if (!tapTracker.verticalLocked) {
                                    tapTracker.verticalLocked = true
                                    view.cancelLongPress()
                                }
                                return@setOnTouchListener true
                            }
                            DragVerdict.Horizontal -> {
                                if (!tapTracker.dragging) {
                                    tapTracker.dragging = true
                                    view.cancelLongPress()
                                    view.parent?.requestDisallowInterceptTouchEvent(true)
                                    onTurnDragStart()
                                    if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                        android.util.Log.d("BookselfTurn", "DRAG start page=$pageIndex dx=$dx")
                                    }
                                }
                                onTurnDrag(dx)
                                return@setOnTouchListener true
                            }
                            DragVerdict.Idle -> Unit
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        // 转场期间页面被横向平移，event.x 是 view 内坐标会跟着位移：
                        // 连点右 1/6 会被算成中间区。判定一律用 rawX/rawY（屏幕坐标）。
                        val dx = event.rawX - tapTracker.downRawX
                        val dy = event.rawY - tapTracker.downRawY
                        val holdMs = now - tapTracker.downAt
                        val hasSelection = view.selectionStart != view.selectionEnd
                        if (tapTracker.dragging) {
                            tapTracker.dragging = false
                            view.parent?.requestDisallowInterceptTouchEvent(false)
                            // 跟手结算：过阈值/有速度才提交，一次手势只提交一次。
                            if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                android.util.Log.d(
                                    "BookselfTurn",
                                    "DRAG release page=$pageIndex dx=$dx v=${tapTracker.velocityX} offset=${turnOffsetAfterDrag(dx, pageWidthPx.takeIf { it > 0 } ?: view.width, 0f)}",
                                )
                            }
                            onTurnDragEnd(dx, tapTracker.velocityX)
                            return@setOnTouchListener true
                        }
                        if (tapTracker.verticalLocked) {
                            tapTracker.verticalLocked = false
                            return@setOnTouchListener true
                        }
                        if (hasSelection) return@setOnTouchListener false
                        when (val gesture = classifyPageGesture(dx, dy, holdMs, touchSlop.toFloat(), swipeThresholdPx)) {
                            PageGesture.Tap -> {
                                // 链接优先于 1/6 翻页区；链接命中仍用 view 内坐标（与文字排版同坐标系）。
                                val span = linkAt(view, event.x, event.y)
                                if (span != null) {
                                    span.onClick(view)
                                    return@setOnTouchListener true
                                }
                                val width = pageWidthPx.takeIf { it > 0 } ?: view.width
                                val zone = tapZoneFor(event.rawX - pageLeftPx, width)
                                if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                                    android.util.Log.d("BookselfTurn", "touch tap page=$pageIndex zone=$zone rawX=${event.rawX}")
                                }
                                when (zone) {
                                    ReaderTapZone.Previous -> onTapLeft()
                                    ReaderTapZone.Next -> onTapRight()
                                    ReaderTapZone.Chrome -> onTapCenter()
                                }
                                return@setOnTouchListener true
                            }
                            // 极快的轻扫可能只有 DOWN/UP 两个事件（没有 MOVE），
                            // 这时还没进入跟手流程：按方向直接翻一页，别让「轻扫」失效。
                            is PageGesture.Swipe -> {
                                if (gesture.direction > 0) onTapRight() else onTapLeft()
                                return@setOnTouchListener true
                            }
                            PageGesture.None -> Unit
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (android.util.Log.isLoggable("BookselfTurn", android.util.Log.DEBUG)) {
                            android.util.Log.d("BookselfTurn", "CANCEL page=$pageIndex dragging=${tapTracker.dragging}")
                        }
                        if (tapTracker.dragging) {
                            tapTracker.dragging = false
                            onTurnDragCancel()
                        }
                        tapTracker.verticalLocked = false
                    }
                }
                false
            }

            view.customSelectionActionModeCallback = object : ActionMode.Callback {
                fun localSpan(locator: String): Pair<Int, Int>? =
                    ReaderLocator.localRange(
                        locator, pageIndex, chapterKey, chapterStartOffset, pageText.length,
                    )?.let { it.start to it.start + it.length }

                override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
                    menu?.clear()
                    menu?.add(0, 1, 1, "重点标示")
                    menu?.add(0, 2, 2, "加入笔记")
                    val start = minOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val end = maxOf(view.selectionStart, view.selectionEnd).coerceAtLeast(0)
                    val overlapping = record?.highlights?.any { highlight ->
                        val span = localSpan(highlight.locator) ?: return@any false
                        span.first < end && span.second > start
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
                    // 选区定位串在选区生成时就算好：章节 key + 章内偏移，另一台设备换字号后仍落在原句。
                    val locator = selectionLocator(page, pageIndex, start, end, quote)
                    when (item?.itemId) {
                        1 -> onHighlight(start, end, quote, locator)
                        2 -> onNote(start, end, quote, locator)
                        6 -> {
                            val current = record ?: return false
                            val locatorsToRemove = current.highlights.filter { highlight ->
                                val span = localSpan(highlight.locator) ?: return@filter false
                                span.first < end && span.second > start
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

private fun buildSpannable(
    text: String,
    record: BookRecord?,
    pageIndex: Int,
    chapterKey: String,
    chapterStartOffset: Int,
    links: List<PageLink>,
    linkColor: Int,
    onOpenLink: (Int, Int?) -> Unit,
): SpannableString {
    val spannable = SpannableString(text)
    // 内部链接：iOS 的 systemBlue（#007AFF），无下划线。
    for (link in links) {
        val start = link.start.coerceIn(0, text.length)
        val end = (link.start + link.length).coerceIn(0, text.length)
        if (start >= end) continue
        spannable.setSpan(
            ReaderLinkSpan(link.targetPage, link.anchorOffsetInPage, linkColor, onOpenLink),
            start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    record ?: return spannable
    for (highlight in record.highlights) {
        // 新/旧 locator 统一换算：`ep:` 按章节偏移映射到本页，存量 `page:` 仍按原页渲染。
        val local = ReaderLocator.localRange(
            highlight.locator, pageIndex, chapterKey, chapterStartOffset, text.length,
        ) ?: continue
        spannable.setSpan(
            BackgroundColorSpan(parseHex(highlight.colorHex).copy(alpha = 0.55f).toArgb()),
            local.start, local.start + local.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    for (note in record.notes) {
        val local = ReaderLocator.localRange(
            note.locator, pageIndex, chapterKey, chapterStartOffset, text.length,
        ) ?: continue
        spannable.setSpan(UnderlineSpan(), local.start, local.start + local.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return spannable
}

/** 正文内部链接：点击后跳到分页阶段解析好的目标页（targetPage = -1 时由上层提示）。 */
private class ReaderLinkSpan(
    private val targetPage: Int,
    private val anchorOffset: Int?,
    private val linkColor: Int,
    private val onOpen: (Int, Int?) -> Unit,
) : ClickableSpan() {
    override fun updateDrawState(ds: TextPaint) {
        super.updateDrawState(ds)
        ds.color = linkColor
        // iOS 的 linkTextAttributes 只有 systemBlue，没有下划线。
        ds.isUnderlineText = false
    }

    override fun onClick(widget: View) {
        onOpen(targetPage, anchorOffset)
    }
}

/**
 * TextView 开着 setTextIsSelectable(true) 时用的是 ArrowKeyMovementMethod，
 * ClickableSpan 不会自动收到点击，所以在 OnTouchListener 里手动命中检测。
 * 返回 null 时不消费事件，长按选区不受影响。
 */
private fun linkAt(view: TextView, x: Float, y: Float): ClickableSpan? {
    val text = view.text as? Spannable ?: return null
    if (text.isEmpty()) return null
    val offset = view.getOffsetForPosition(x, y).coerceIn(0, text.length - 1)
    for (span in text.getSpans(offset, offset, ClickableSpan::class.java)) {
        val start = text.getSpanStart(span)
        val end = text.getSpanEnd(span)
        if (offset in start until end) return span
    }
    return null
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
    Column(
        Modifier
            .fillMaxWidth()
            // 内容整体可滚动，底部再让出系统手势条，避免六色主题与「自订主题」被面板底边切掉。
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "关闭") }
            Text("主题与设定", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { onFontSize((fontSize + 1).coerceAtMost(32f)) }) { Text("大", fontSize = 18.sp) }
        }
        Text("字号 ${fontSize.toInt()} sp", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun FontChip(
    option: ReaderFontOption,
    selectedId: String,
    plan: com.leo.bookself.services.ReaderFontPlan?,
    onFont: (String) -> Unit,
    onFontUnavailable: (ReaderFontOption) -> Unit,
) {
    val available = plan != null && !plan.isFallback && plan.effectiveId == option.id
    val selected = available && ReaderFonts.normalizeId(selectedId) == option.id
    Surface(
        color = when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            available -> MaterialTheme.colorScheme.surfaceVariant
            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        },
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clickable { if (available) onFont(option.id) else onFontUnavailable(option) },
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(option.label, fontSize = 12.sp)
            if (!available) {
                Text("未内置", fontSize = 10.sp, color = MaterialTheme.colorScheme.error)
            }
        }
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
    previewText: String,
    fontSize: Float,
    lineMultiplier: Float,
    charSpacing: Float,
    pageMargin: Float,
    bold: Boolean,
    fontFamily: String,
    appliedFontLabel: String,
    fontPlans: Map<String, com.leo.bookself.services.ReaderFontPlan>,
    alignment: String,
    allowJustify: Boolean,
    onFontSize: (Float) -> Unit,
    onLine: (Float) -> Unit,
    onSpacing: (Float) -> Unit,
    onMargin: (Float) -> Unit,
    onBold: (Boolean) -> Unit,
    onFont: (String) -> Unit,
    onFontUnavailable: (ReaderFontOption) -> Unit,
    onAlignment: (String) -> Unit,
    onJustify: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp),
    ) {
        Text("自订主题", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            val previewColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
            AndroidView(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                factory = { TextView(it) },
                update = { view ->
                    view.text = previewText
                    view.maxLines = 3
                    view.ellipsize = android.text.TextUtils.TruncateAt.END
                    view.setTextColor(previewColor)
                    view.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize)
                    view.setLineSpacing(0f, lineMultiplier)
                    view.letterSpacing = charSpacing / fontSize
                    view.typeface = Typeface.create(
                        BookPaginator.typefaceFor(fontFamily),
                        if (bold) Typeface.BOLD else Typeface.NORMAL,
                    )
                },
            )
        }
        Text("字号 ${fontSize.toInt()} sp", fontSize = 12.sp)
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
        Text("字体", fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        Text(
            "当前：$appliedFontLabel",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 字体来源必须看得见：内置 / 已导入 / 系统族；缺文件时标「未内置」，点开是许可说明与导入。
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            ReaderFonts.options.take(3).forEach { option ->
                FontChip(option, fontFamily, fontPlans[option.id], onFont, onFontUnavailable)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            ReaderFonts.options.drop(3).forEach { option ->
                FontChip(option, fontFamily, fontPlans[option.id], onFont, onFontUnavailable)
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
