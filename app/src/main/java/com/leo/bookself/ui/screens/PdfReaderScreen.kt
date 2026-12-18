package com.leo.bookself.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleEventObserver
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.chooseRecordOnOpen
import com.leo.bookself.data.refDateIso
import com.leo.bookself.data.shouldAutoFinish
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.PDFMark
import com.leo.bookself.model.PDFPoint
import com.leo.bookself.model.PDFRect
import com.leo.bookself.model.PdfChar
import com.leo.bookself.model.PdfMarkType
import com.leo.bookself.model.hitTestPdfMark
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.nearestPdfCharIndex
import com.leo.bookself.model.pdfPageIndexForRecord
import com.leo.bookself.model.pdfPageForTrackX
import com.leo.bookself.model.pdfProgressForPage
import com.leo.bookself.model.pdfSelectionRange
import com.leo.bookself.model.pdfSelectionRects
import com.leo.bookself.model.pdfSelectionText
import com.leo.bookself.model.pdfWordRangeAt
import com.leo.bookself.services.EinkMotion
import com.leo.bookself.services.PdfPageBitmapCache
import com.leo.bookself.services.PdfPageShape
import com.leo.bookself.services.PdfRenderService
import com.leo.bookself.services.PdfTextLayerLoader
import com.leo.bookself.services.SyncOutcome
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 真正的 PDF 阅读器（PdfRenderer 整页渲染，不做 EPUB 式文本重排）。
 *
 * - 两种阅读方式：单页翻页（HorizontalPager）与竖向连续（LazyColumn），菜单切换并记忆；
 * - 默认适合宽度，页面位图按屏宽渲染，LRU 缓存 + 宽限回收；
 * - 划线：有文本层时长按选词 / 拖动扩选高亮，扫描件手指自由手划；点按已有划线可删除；
 * - 进度与 pdfMarks 全部写入 [BookRecord]：服务器书走现有记录同步链路（跨端）。
 *
 * 坐标契约：所有标注坐标归一化到页面宽高 0..1，page 0 基，与 iOS 一致。
 */
@Composable
fun PdfReaderScreen(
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
    if (book.format != BookFormat.pdf) {
        // 防御：只有 EPUB 才走排版阅读器；路由已按 format 分流，这里兜底。
        ReaderScreen(repo = repo, bookId = bookId, onClose = onClose)
        return
    }

    val prefs = remember { context.getSharedPreferences("bookself", android.content.Context.MODE_PRIVATE) }
    // AND-P1-09：PDF 阅读器与 EPUB 共用外观偏好（bookself.reader.appearance = system/light/dark），
    // 不再固定跟随系统深色。
    val dark = pdfReaderDark(prefs)
    val serverBook = repo.records.isServerBook(book)

    var preparing by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var service by remember { mutableStateOf<PdfRenderService?>(null) }
    var cache by remember { mutableStateOf<PdfPageBitmapCache?>(null) }
    var initialRecord by remember { mutableStateOf<BookRecord?>(null) }
    var initialPage by remember { mutableIntStateOf(0) }
    var bookFile by remember { mutableStateOf<java.io.File?>(null) }

    LaunchedEffect(book.id) {
        preparing = true
        // 服务器书沿用现有「服务器记录优先」开书逻辑：进度/页码以服务器为准，
        // 本机只补集合（书签/笔记/标注/PDF 划线并集）。
        val syncOutcome = if (serverBook) {
            // AND-P1-17：CancellationException 必须继续抛出——离开/重组取消协程时
            // 不能把它当成「没同步到」吞掉，否则协程取消语义被破坏。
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
        val syncedRecord = when (val outcome = syncOutcome) {
            is SyncOutcome.Conflict -> chooseRecordOnOpen(outcome.remote, outcome.local).record
            else -> recordFromSyncOutcome(outcome)
        }
        val loadedRecord = if (syncedRecord != null) {
            syncedRecord
        } else {
            // P1-1：兜底分支的 SMB 读同样限时，超时按「读不到」退回本机镜像。
            // AND-P1-09：真正读到服务器时以服务器记录为进度权威（chooseRecordOnOpen）；
            // 退回本机副本时（usedLocalFallback）两份都是本机数据，按「较新一份」取，
            // 否则离线打开会被旧的本机镜像（或未同步的侧车）回退进度。
            val loadAttempt = repo.loadRecordForOpen(book)
            if (loadAttempt?.usedLocalFallback == true) {
                preferFreshestRecord(loadAttempt.record, repo.localRecordMirror(book))
            } else {
                chooseRecordOnOpen(loadAttempt?.record, repo.localRecordMirror(book)).record
            }
        }
        val record = loadedRecord ?: BookRecord(
            bookKey = if (serverBook) com.leo.bookself.services.SidecarStore
                .bookKeyForRelativePath(book.remotePath.orEmpty()) else book.id,
            relativePath = book.remotePath.orEmpty(),
            title = book.title,
        )
        initialRecord = record

        val file = repo.parser.fileFor(book)
        if (file == null) {
            errorText = if (serverBook) {
                "《${book.title}》的文件还没有下载到本机。回到详情页点「下载到本机」，保存离线副本后再打开。"
            } else {
                "找不到这本书的文件。"
            }
            preparing = false
            return@LaunchedEffect
        }
        bookFile = file
        val opened = try {
            PdfRenderService.open(file)
        } catch (e: Exception) {
            null
        }
        if (opened == null || opened.pageCount <= 0) {
            errorText = "无法打开这本 PDF：文件可能已损坏、加密或格式不受支持。"
            preparing = false
            return@LaunchedEffect
        }
        service = opened
        cache = PdfPageBitmapCache(opened)
        // PDF 页码以「页号 + 进度自洽」为准：新阅读器写出的 page/progress 严格对应，
        // 可以直接信 page；旧版 Android 把 PDF 当文本流排版，服务器记录里的 page
        // 是旧排版页号，跨版本时和真实 PDF 页数完全对不上（会出现 281/281 落在末页）。
        // 判据：page 越界或与 progress 相差 > 1.5 页 → 按 progress 兜底；
        // progress=0 且 page>1 视为污染，落第 1 页。
        //
        // 记录仍是 100% 但书已经取消已读完（书架进度 <1）：记录是取消前的旧副本，
        // 不能按它落末页；用书架的恢复进度算页。
        val currentBook = repo.bookById(book.id) ?: book
        val staleHundred = !currentBook.isFinished && record.progress.isFinite() && record.progress >= 1.0 &&
            currentBook.progress.isFinite() && currentBook.progress >= 0.0 && currentBook.progress < 1.0
        initialPage = if (staleHundred) {
            pdfPageIndexForRecord(recordPage = null, progress = currentBook.progress, pageCount = opened.pageCount)
        } else {
            pdfPageIndexForRecord(record.page, record.progress, opened.pageCount)
        }
        preparing = false
    }

    val openedService = service
    val openedCache = cache
    DisposableEffect(openedService, openedCache) {
        onDispose {
            openedCache?.clear()
            openedService?.close()
        }
    }

    val record = initialRecord
    when {
        preparing -> Box(
            Modifier.fillMaxSize().background(readerSurround(dark)),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.Gray)
                Spacer(Modifier.height(14.dp))
                Text("正在打开 PDF…", color = Color.Gray, fontSize = 14.sp)
            }
        }

        errorText != null || record == null || openedService == null || openedCache == null || bookFile == null -> {
            val message = errorText ?: "无法打开这本 PDF。"
            Box(
                Modifier.fillMaxSize().background(readerSurround(dark)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.padding(horizontal = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("打不开这本书", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.Gray)
                    Spacer(Modifier.height(10.dp))
                    Text(message, fontSize = 14.sp, color = Color.Gray)
                    Spacer(Modifier.height(22.dp))
                    TextButton(onClick = onClose) { Text("返回") }
                }
            }
        }

        else -> {
            PdfReaderBody(
                repo = repo,
                book = book,
                file = bookFile!!,
                service = openedService,
                cache = openedCache,
                initialRecord = record,
                initialPage = initialPage,
                prefs = prefs,
                onClose = onClose,
            )
        }
    }
}

private enum class PdfReaderMode { pager, vertical }

private enum class PdfTool { browse, highlight, ink }

private enum class TextLayerState { unknown, loading, ready, unavailable }

@Composable
private fun PdfReaderBody(
    repo: LibraryRepository,
    book: Book,
    file: java.io.File,
    service: PdfRenderService,
    cache: PdfPageBitmapCache,
    initialRecord: BookRecord,
    initialPage: Int,
    prefs: android.content.SharedPreferences,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val serverBook = repo.records.isServerBook(book)
    val pageCount = service.pageCount
    val pageShapes = service.pageShapes
    val dark = pdfReaderDark(prefs)
    val eInk = EinkMotion.enabled
    val surrounding = readerSurround(dark)
    val chromeText = if (dark) Color(0xFFEDEDED) else Color(0xFF1A1A1A)

    var mode by remember {
        mutableStateOf(
            if (prefs.getString(PREF_MODE, "pager") == "vertical") PdfReaderMode.vertical else PdfReaderMode.pager,
        )
    }
    var tool by remember { mutableStateOf(PdfTool.browse) }
    var highlightColor by remember {
        mutableStateOf(prefs.getString(PREF_HIGHLIGHT_COLOR, PDFMark.DEFAULT_HIGHLIGHT_COLOR) ?: PDFMark.DEFAULT_HIGHLIGHT_COLOR)
    }
    var inkColor by remember {
        mutableStateOf(prefs.getString(PREF_INK_COLOR, PDFMark.DEFAULT_INK_COLOR) ?: PDFMark.DEFAULT_INK_COLOR)
    }
    var chromeVisible by remember { mutableStateOf(true) }
    var showMenu by remember { mutableStateOf(false) }
    var currentPage by remember { mutableIntStateOf(initialPage.coerceIn(0, pageCount - 1)) }
    var record by remember { mutableStateOf(initialRecord) }
    // 本机删除墓碑：PDFMark schema 没有删除标记（避免旧端解码失败），服务器上的旧副本
    // 在下一次并集合并时会把这个 id 带回来。按 id 记住「本机已删除」，任何来源的
    // 记录读入/合并后都先过滤一遍，保证点按删除后本机不会再出现同一条划线。
    // 局限：删除本身不会同步到其他设备（需要双端都升级 schema 后才有跨端删除）；
    // 新增划线仍走 pdfMarks 并集，跨端可见。
    val markTombsKey = remember(initialRecord.bookKey, book.id) {
        "bookself.pdf.deletedMarks.${initialRecord.bookKey.ifBlank { book.id }}"
    }
    val deletedMarkIds = remember(markTombsKey) {
        // iOS `UUID` 写回时是大写，Android 侧统一按小写比较，避免同一条划线
        // 因大小写不同被当成两条（并集重复 / 删除后复活）。记录里的
        // `pdfMarkDeletions` 与旧版本机 prefs 墓碑都要遵守。
        val stored = prefs.getStringSet(markTombsKey, emptySet()).orEmpty()
        (stored + initialRecord.allPdfMarkDeletions).map { it.lowercase() }.toMutableSet()
    }
    var marks by remember {
        mutableStateOf(initialRecord.pdfMarks.filterNot { it.id.lowercase() in deletedMarkIds })
    }
    /** 只有用户真的翻页/划线/跳页后才置位：打开书和退出不得把旧记录改写成末页。 */
    var dirty by remember { mutableStateOf(false) }
    /** 程序化滚动（切模式、进度条跳页）期间不把中间页写成「用户读到」的进度。 */
    var suppressPageTracking by remember { mutableStateOf(false) }
    /** 切模式后等新容器先落到当前页，再恢复页码跟踪：否则它会先吐出旧容器
     *  的初始页（如 Pager 上次停留的 page），把 currentPage 打回切换前的值。 */
    var modeReady by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<PDFMark?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var textLoader by remember { mutableStateOf<PdfTextLayerLoader?>(null) }
    var textLayerState by remember { mutableStateOf(TextLayerState.unknown) }
    var dragPreviewPage by remember { mutableStateOf<Int?>(null) }

    val pagerState = rememberPagerState(initialPage = initialPage.coerceIn(0, pageCount - 1)) { pageCount }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialPage.coerceIn(0, pageCount - 1))
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = remember(activity) { activity as? androidx.lifecycle.LifecycleOwner }

    fun showHint(text: String) {
        hint = text
    }

    /**
     * 写回记录：页码/进度/pdfMarks 一次落库。服务器书进同步队列（先本机镜像后防抖远端），
     * 本机书直写；退出/后台时 [flush] 保证落盘。
     */
    fun persistCurrent(flush: Boolean = false, page: Int = currentPage, newMarks: List<PDFMark> = marks) {
        val index = page.coerceIn(0, pageCount - 1)
        val progress = pdfProgressForPage(index, pageCount)
        // 删除墓碑：记录里已有的 + 本次会话删掉的，一起写进 `pdfMarkDeletions`
        // （跨端字段名与 iOS 一致），否则另一端的并集合并会把删掉的划线带回来。
        val markDeletions = (record.allPdfMarkDeletions + deletedMarkIds)
            .map { it.lowercase() }
            .filter { it.isNotBlank() }
            .toSortedSet()
            .toList()
        val updated = record.copy(
            page = index + 1,
            progress = progress,
            locator = "pdf:${index + 1}",
            pdfMarks = newMarks.filterNot { it.id.lowercase() in markDeletions },
            pdfMarkDeletions = markDeletions.ifEmpty { null },
            updatedAt = iso8601Now(),
            // 用户已经产生新的阅读位置：取消事实不再代表当前状态，清掉标记
            // （finishedChangedAt 在下面按完成事件保留 / 刷新，继续挡住取消前的旧 1.0）。
            cancelled = null,
        )
        val unchanged = !flush && updated.page == record.page && updated.progress == record.progress &&
            updated.pdfMarks == record.pdfMarks && updated.pdfMarkDeletions == record.pdfMarkDeletions
        if (unchanged) return
        dirty = true
        record = updated
        // 自动完成前的真实进度必须先取：markOpened 会把 progress 写成 1.0。
        val previousProgress = repo.bookById(book.id)?.progress
        repo.markOpened(book, progress)
        val liveFinished = repo.bookById(book.id)?.isFinished ?: book.isFinished
        val autoFinished = shouldAutoFinish(progress, liveFinished)
        if (autoFinished) repo.markFinished(book, previousProgress = previousProgress)
        // 完成事件时间用仓库自动完成那一刻（不是这次队列写入时刻），跨端决胜才不会被
        // 延迟上传的写入时间反杀另一台设备的取消。
        val finishedEventAt = if (progress >= 1.0) {
            refDateIso(repo.bookById(book.id)?.finishedUpdatedAt ?: RefDate.now())
        } else {
            record.finishedChangedAt
        }
        val finalized = updated.copy(finishedChangedAt = finishedEventAt)
        record = finalized
        repo.saveRecordAsync(book, finalized, flush = flush)
        if (serverBook) repo.requestImmediatePassiveSync()
    }

    fun jumpToPage(target: Int) {
        val index = target.coerceIn(0, pageCount - 1)
        currentPage = index
        persistCurrent(page = index)
        scope.launch {
            suppressPageTracking = true
            try {
                if (mode == PdfReaderMode.pager) pagerState.scrollToPage(index)
                else listState.scrollToItem(index)
            } finally {
                suppressPageTracking = false
            }
        }
    }

    fun addMark(mark: PDFMark) {
        if (mark.type == PdfMarkType.highlight && mark.text.isNullOrBlank() && mark.rects.isEmpty()) return
        // 同一段文字只保留一条高亮：重复长按同一句不再叠加半透明色块。
        if (mark.type == PdfMarkType.highlight && !mark.text.isNullOrBlank() &&
            marks.any { it.page == mark.page && it.type == PdfMarkType.highlight && it.text == mark.text }
        ) {
            showHint("这段文字已经划过线了")
            return
        }
        val next = marks + mark
        marks = next
        persistCurrent(newMarks = next)
        showHint(if (mark.type == PdfMarkType.highlight) "已添加高亮" else "已添加手划")
    }

    fun deleteMark(mark: PDFMark) {
        val markId = mark.id.lowercase()
        val next = marks.filterNot { it.id.lowercase() == markId }
        marks = next
        deletedMarkIds.add(markId)
        // StringSet 必须在副本上改：直接改 getStringSet 返回的实例不会落盘。
        runCatching {
            prefs.edit()
                .putStringSet(markTombsKey, deletedMarkIds.toMutableSet())
                .apply()
        }
        persistCurrent(newMarks = next)
        showHint("已删除划线")
    }

    // 文本层按需加载：第一次切到「文本高亮」时才打开 PDDocument（扫描件不再白付成本）。
    LaunchedEffect(tool) {
        if (tool == PdfTool.highlight && textLoader == null && textLayerState != TextLayerState.loading) {
            textLayerState = TextLayerState.loading
            // AND-P1-17：runCatching 会把 CancellationException 一起吞成 null；
            // 取消离开时继续抛出，只有真正的打开失败才降级成「无文本层」。
            val loader = try {
                PdfTextLayerLoader.open(file)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (loader == null) {
                textLayerState = TextLayerState.unavailable
                showHint("文本层加载失败，可以改用「手划」划线")
            } else {
                textLoader = loader
                // 不按「前几页有没有文字」判整本：扫描书常夹着纯文字封面/目录页，
                // 也有整本 OCR 只有中段有文本层。按页判定，长按时该页没有字符再提示手划。
                textLayerState = TextLayerState.ready
            }
        }
    }
    DisposableEffect(textLoader) {
        // 必须捕获 key 当时的对象：onDispose 里读 textLoader 状态会读到「新 loader」，
        // 把刚创建的新实例关掉（旧实现正是这样导致每页文本层都返回空）。
        val current = textLoader
        onDispose { current?.close() }
    }

    // 阅读中定时回收已离屏超过宽限期的位图（LruCache 淘汰后仍给动画一帧缓冲）。
    LaunchedEffect(cache) {
        while (true) {
            delay(2_000)
            cache.purgeRetired()
        }
    }

    // 邻页预取：翻页落定后延迟一点开始，避免和当前页渲染抢同一把渲染锁。
    LaunchedEffect(currentPage, mode) {
        val width = cacheRenderWidth(context)
        delay(250)
        cache.prefetch(currentPage, width, pageCount)
    }

    // 单页模式：settledPage 变化 = 用户翻到新的一页（拖动中不写记录）。
    LaunchedEffect(pagerState, mode, modeReady) {
        if (mode != PdfReaderMode.pager || !modeReady) return@LaunchedEffect
        snapshotFlow { pagerState.settledPage }.collect { page ->
            if (suppressPageTracking) return@collect
            if (page != currentPage) {
                currentPage = page
                persistCurrent(page = page)
            }
        }
    }

    // 竖向模式：首个可见页变化即当前页。
    LaunchedEffect(listState, mode, modeReady) {
        if (mode != PdfReaderMode.vertical || !modeReady) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }.collect { page ->
            if (suppressPageTracking) return@collect
            if (page != currentPage) {
                currentPage = page
                persistCurrent(page = page)
            }
        }
    }

    // 切换模式后回到切换前的页（程序化滚动，不写进度）。
    LaunchedEffect(mode) {
        chromeVisible = true
        suppressPageTracking = true
        try {
            if (mode == PdfReaderMode.pager) {
                pagerState.scrollToPage(currentPage)
            } else {
                listState.scrollToItem(currentPage)
            }
        } finally {
            suppressPageTracking = false
            modeReady = true
        }
    }

    // AND-P1-09：阅读时长与 EPUB 阅读器同口径按秒累计（PdfReaderScreen 以前完全不计时）。
    // 进入起表、ON_STOP 结算停表、ON_START（回前台）重新起表、退出时结算。
    var readingStartedAt by remember { mutableStateOf<Long?>(System.currentTimeMillis()) }
    fun settleReadingTime() {
        val started = readingStartedAt ?: return
        val seconds = (System.currentTimeMillis() - started) / 1000
        if (seconds > 0) {
            repo.readingPlan.addSeconds(seconds)
            repo.requestReadingPlanSync(force = true, delayMs = 0L)
        }
        readingStartedAt = null
    }

    // 退出/退后台 flush（与 EPUB 阅读器的生命周期口径一致）：只有用户真的改动过才写，
    // 避免「打开即退出」把服务器上的旧进度改写成当前落页。
    DisposableEffect(lifecycleOwner, book.id) {
        val observer = LifecycleEventObserver { _, event ->
            for (action in readerLifecycleActions(event.name)) {
                when (action) {
                    ReaderLifecycleAction.SettleReadingTime -> settleReadingTime()
                    ReaderLifecycleAction.FlushRecord -> if (dirty) persistCurrent(flush = true)
                    ReaderLifecycleAction.StartReadingClock -> if (readingStartedAt == null) {
                        readingStartedAt = System.currentTimeMillis()
                    }
                }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose {
            lifecycleOwner?.lifecycle?.removeObserver(observer)
            // 返回书架时 onDispose 在**主线程**执行；flush=true 会在
            // RecordSyncCoordinator.enqueueSave 里 runBlocking 等 bookLock（后台同步
            // 正在 SMB 往返时可达数秒），实测触发过 Input dispatching timed out ANR。
            // 非 flush 保存仍进仓库长生命周期队列：先落本机镜像，最后一次翻页不会丢；
            // 真正退后台时由上面的 ON_STOP 分支做阻塞 flush。
            // AND-P1-09：退出时结算本次 PDF 阅读时长（与 EPUB 阅读器一致）。
            settleReadingTime()
            if (dirty) persistCurrent(flush = false)
        }
    }

    LaunchedEffect(hint) {
        val shown = hint ?: return@LaunchedEffect
        delay(2_200)
        if (hint == shown) hint = null
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(surrounding)) {
        val renderWidthPx = with(density) { maxWidth.toPx() }.toInt().coerceAtLeast(1)

        when (mode) {
            PdfReaderMode.pager -> {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    beyondViewportPageCount = 1,
                ) { pageIndex ->
                    // 适合宽度优先；页面比视口还高（横屏 / 超长页）时等比缩到适合高度，
                    // 避免在 HorizontalPager 里放 verticalScroll —— 那会抢掉翻页手势。
                    val shape = pageShapes.getOrNull(pageIndex)
                    val aspect = shape?.aspectRatio ?: 1.414f
                    val fitHeightWidth = maxHeight / aspect
                    val pageWidth = if (fitHeightWidth < maxWidth) fitHeightWidth else maxWidth
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        PdfPageItem(
                            pageIndex = pageIndex,
                            pageShape = pageShapes.getOrNull(pageIndex),
                            renderWidthPx = renderWidthPx,
                            cache = cache,
                            tool = tool,
                            highlightColor = highlightColor,
                            inkColor = inkColor,
                            marks = marks,
                            textLoader = textLoader,
                            textLayerState = textLayerState,
                            onAddMark = ::addMark,
                            onDeleteRequest = { pendingDelete = it },
                            onTapToggleChrome = { chromeVisible = !chromeVisible },
                            onHint = ::showHint,
                            modifier = Modifier.width(pageWidth),
                        )
                    }
                }
            }

            PdfReaderMode.vertical -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(count = pageCount, key = { it }) { pageIndex ->
                        PdfPageItem(
                            pageIndex = pageIndex,
                            pageShape = pageShapes.getOrNull(pageIndex),
                            renderWidthPx = renderWidthPx,
                            cache = cache,
                            tool = tool,
                            highlightColor = highlightColor,
                            inkColor = inkColor,
                            marks = marks,
                            textLoader = textLoader,
                            textLayerState = textLayerState,
                            onAddMark = ::addMark,
                            onDeleteRequest = { pendingDelete = it },
                            onTapToggleChrome = { chromeVisible = !chromeVisible },
                            onHint = ::showHint,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Box(Modifier.fillMaxWidth().height(6.dp).background(surrounding))
                    }
                }
            }
        }

        // ---------------------------------------------------------- top chrome
        AnimatedVisibility(
            visible = chromeVisible,
            // AND-P1-09：E-Ink 下顶栏直切，不做淡入淡出（整屏刷新才能显出来）。
            enter = if (eInk) EnterTransition.None else fadeIn(),
            exit = if (eInk) ExitTransition.None else fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f), shadowElevation = 2.dp) {
                Column(Modifier.statusBarsPadding()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onClose) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = chromeText)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = book.title,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = chromeText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${(dragPreviewPage ?: currentPage) + 1} / $pageCount",
                                fontSize = 12.sp,
                                color = chromeText.copy(alpha = 0.6f),
                            )
                        }
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "阅读器菜单", tint = chromeText)
                        }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            Text(
                                "阅读方式",
                                Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            DropdownMenuItem(
                                text = { Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("单页翻页", Modifier.weight(1f))
                                    if (mode == PdfReaderMode.pager) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary)
                                } },
                                onClick = {
                                    showMenu = false
                                    if (mode != PdfReaderMode.pager) {
                                        modeReady = false
                                        mode = PdfReaderMode.pager
                                    }
                                    prefs.edit().putString(PREF_MODE, "pager").apply()
                                },
                            )
                            DropdownMenuItem(
                                text = { Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("竖向连续", Modifier.weight(1f))
                                    if (mode == PdfReaderMode.vertical) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary)
                                } },
                                onClick = {
                                    showMenu = false
                                    if (mode != PdfReaderMode.vertical) {
                                        modeReady = false
                                        mode = PdfReaderMode.vertical
                                    }
                                    prefs.edit().putString(PREF_MODE, "vertical").apply()
                                },
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "划线工具",
                                Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            DropdownMenuItem(
                                text = { ToolMenuItem("浏览（点按划线可删除）", tool == PdfTool.browse) },
                                onClick = { showMenu = false; tool = PdfTool.browse; chromeVisible = true },
                            )
                            DropdownMenuItem(
                                text = { ToolMenuItem("文本高亮（长按选词，拖动扩选）", tool == PdfTool.highlight) },
                                onClick = { showMenu = false; tool = PdfTool.highlight; chromeVisible = true },
                            )
                            DropdownMenuItem(
                                text = { ToolMenuItem("手划（扫描件自由划线）", tool == PdfTool.ink) },
                                onClick = { showMenu = false; tool = PdfTool.ink; chromeVisible = true },
                            )
                        }
                    }
                    if (tool != PdfTool.browse) {
                        PdfColorBar(
                            tool = tool,
                            highlightColor = highlightColor,
                            inkColor = inkColor,
                            onHighlightColor = { color ->
                                highlightColor = color
                                prefs.edit().putString(PREF_HIGHLIGHT_COLOR, color).apply()
                            },
                            onInkColor = { color ->
                                inkColor = color
                                prefs.edit().putString(PREF_INK_COLOR, color).apply()
                            },
                        )
                    }
                }
            }
        }

        // ------------------------------------------------------- bottom progress
        AnimatedVisibility(
            visible = chromeVisible,
            // AND-P1-09：E-Ink 下底栏同样直切。
            enter = if (eInk) EnterTransition.None else fadeIn(),
            exit = if (eInk) ExitTransition.None else fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f), shadowElevation = 2.dp) {
                Column(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PdfProgressBar(
                        pageCount = pageCount,
                        currentPage = currentPage,
                        previewPage = dragPreviewPage,
                        onPreview = { dragPreviewPage = it },
                        onCommit = { page ->
                            dragPreviewPage = null
                            jumpToPage(page)
                        },
                        onCancel = { dragPreviewPage = null },
                        color = chromeText,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${(dragPreviewPage ?: currentPage) + 1} / $pageCount",
                            fontSize = 12.sp,
                            color = chromeText.copy(alpha = 0.75f),
                            modifier = Modifier.semantics { contentDescription = "PDF 阅读进度" },
                        )
                        Text(
                            text = when (tool) {
                                PdfTool.browse -> "点按页面显示/隐藏工具栏"
                                PdfTool.highlight -> "长按选词 · 拖动扩选 · 点按已有划线删除"
                                PdfTool.ink -> "单指手划 · 翻页请用进度条"
                            },
                            fontSize = 11.sp,
                            color = chromeText.copy(alpha = 0.55f),
                        )
                    }
                }
            }
        }

        // 划线模式提示条：避免用户在手划模式找不到翻页入口。
        if (tool == PdfTool.ink && chromeVisible) {
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 128.dp),
            ) {
                Text(
                    "手划模式：单指绘制，翻页请拖动底部进度条",
                    fontSize = 11.sp,
                    color = chromeText.copy(alpha = 0.8f),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        hint?.let { message ->
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 96.dp),
            ) {
                Text(
                    message,
                    fontSize = 13.sp,
                    color = chromeText,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }
        }

        pendingDelete?.let { mark ->
            AlertDialog(
                onDismissRequest = { pendingDelete = null },
                title = { Text(if (mark.type == PdfMarkType.highlight) "删除这条高亮？" else "删除这条手划？") },
                text = {
                    Column {
                        if (!mark.text.isNullOrBlank()) {
                            Text(
                                mark.text!!.take(160),
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text("第 ${mark.page + 1} 页的自由手划", fontSize = 13.sp)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingDelete = null
                        deleteMark(mark)
                    }) { Text("删除") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDelete = null }) { Text("取消") }
                },
            )
        }
    }
}

@Composable
private fun ToolMenuItem(label: String, selected: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        if (selected) Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun PdfColorBar(
    tool: PdfTool,
    highlightColor: String,
    inkColor: String,
    onHighlightColor: (String) -> Unit,
    onInkColor: (String) -> Unit,
) {
    val palette = remember { PdfMarkPalette }
    val selected = if (tool == PdfTool.highlight) highlightColor else inkColor
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (tool == PdfTool.highlight) "高亮颜色" else "手划颜色",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        palette.forEach { hex ->
            val color = parsePdfColor(hex)
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(color)
                    .clickable {
                        if (tool == PdfTool.highlight) onHighlightColor(hex) else onInkColor(hex)
                    },
            ) {
                if (selected.equals(hex, ignoreCase = true)) {
                    Box(
                        Modifier.fillMaxSize().padding(2.dp)
                            .clip(CircleShape)
                            .background(Color.Transparent),
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            drawCircle(
                                color = Color.Black.copy(alpha = 0.5f),
                                radius = size.minDimension / 2f - 1f,
                                style = Stroke(width = 2f),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 一页：位图 + 标注层 + 手势层。
 *
 * 手势分工（互不打架）：
 *  - 浏览：不消费 down，水平/垂直滚动优先；未滚动时 up 才算点按（命中划线→删除，否则显隐工具栏）。
 *  - 文本高亮：长按（未超过触摸阈值）后消费后续 move，选词/扩选；普通滑动仍交给翻页。
 *  - 手划：按下即消费，单指绘制（翻页改用底部进度条）。
 */
@Composable
private fun PdfPageItem(
    pageIndex: Int,
    pageShape: PdfPageShape?,
    renderWidthPx: Int,
    cache: PdfPageBitmapCache,
    tool: PdfTool,
    highlightColor: String,
    inkColor: String,
    marks: List<PDFMark>,
    textLoader: PdfTextLayerLoader?,
    textLayerState: TextLayerState,
    onAddMark: (PDFMark) -> Unit,
    onDeleteRequest: (PDFMark) -> Unit,
    onTapToggleChrome: () -> Unit,
    onHint: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var bitmap by remember(pageIndex, renderWidthPx) { mutableStateOf<Bitmap?>(null) }
    var attempted by remember(pageIndex, renderWidthPx) { mutableStateOf(false) }
    var pageChars by remember(pageIndex) { mutableStateOf<List<PdfChar>?>(null) }
    var selectionRects by remember(pageIndex) { mutableStateOf<List<PDFRect>>(emptyList()) }
    var inkPreview by remember(pageIndex) { mutableStateOf<List<PDFPoint>>(emptyList()) }
    val pageMarks = remember(marks, pageIndex) { marks.filter { it.page == pageIndex } }
    val aspect = pageShape?.aspectRatio ?: 1.414f

    LaunchedEffect(pageIndex, renderWidthPx, cache) {
        bitmap = cache.bitmapFor(pageIndex, renderWidthPx)
        attempted = true
    }
    // 文本层只在本页进入「文本高亮」时按需提取；滚动到时才解析，不在打开书时全量扫。
    LaunchedEffect(tool, textLoader, pageIndex) {
        if (tool == PdfTool.highlight && textLoader != null && pageChars == null) {
            pageChars = textLoader.pageText(pageIndex).chars
        }
    }
    LaunchedEffect(tool) {
        if (tool != PdfTool.highlight && selectionRects.isNotEmpty()) selectionRects = emptyList()
        if (tool != PdfTool.ink && inkPreview.isNotEmpty()) inkPreview = emptyList()
    }

    Box(
        modifier
            .aspectRatio(1f / aspect)
            .background(Color.White)
            .semantics { contentDescription = "PDF 第 ${pageIndex + 1} 页" },
    ) {
        val loaded = bitmap
        DisposableEffect(loaded) {
            if (loaded != null && !loaded.isRecycled) cache.pin(loaded)
            onDispose { if (loaded != null) cache.unpin(loaded) }
        }
        if (loaded != null && !loaded.isRecycled) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.Center) {
                if (!attempted) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = Color.Gray, strokeWidth = 2.dp)
                } else {
                    Text("页面渲染失败", color = Color.Gray, fontSize = 12.sp)
                }
            }
        }

        // 标注层（用户划线与选中预览）。
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            for (mark in pageMarks) {
                when (mark.type) {
                    PdfMarkType.highlight -> {
                        val color = parsePdfColor(mark.color).copy(alpha = 0.34f)
                        for (rect in mark.rects) {
                            drawRoundRect(
                                color = color,
                                topLeft = Offset((rect.x * w).toFloat(), (rect.y * h).toFloat()),
                                size = Size((rect.w * w).toFloat(), (rect.h * h).toFloat()),
                                cornerRadius = CornerRadius(2f, 2f),
                            )
                        }
                    }

                    PdfMarkType.ink -> {
                        val color = parsePdfColor(mark.color)
                        val stroke = max(1.5f, (mark.lineWidth * w).toFloat())
                        if (mark.points.size == 1) {
                            drawCircle(
                                color = color,
                                radius = stroke / 2f,
                                center = Offset((mark.points[0].x * w).toFloat(), (mark.points[0].y * h).toFloat()),
                            )
                        } else {
                            for (i in 0 until mark.points.size - 1) {
                                drawLine(
                                    color = color,
                                    start = Offset((mark.points[i].x * w).toFloat(), (mark.points[i].y * h).toFloat()),
                                    end = Offset((mark.points[i + 1].x * w).toFloat(), (mark.points[i + 1].y * h).toFloat()),
                                    strokeWidth = stroke,
                                )
                            }
                        }
                    }
                }
            }
            // 拖选预览：半透明色块比正式划线更浅，松手后提交。
            for (rect in selectionRects) {
                drawRoundRect(
                    color = parsePdfColor(highlightColor).copy(alpha = 0.28f),
                    topLeft = Offset((rect.x * w).toFloat(), (rect.y * h).toFloat()),
                    size = Size((rect.w * w).toFloat(), (rect.h * h).toFloat()),
                    cornerRadius = CornerRadius(2f, 2f),
                )
            }
            if (inkPreview.size >= 2) {
                val color = parsePdfColor(inkColor)
                val stroke = max(1.5f, (PDFMark.DEFAULT_LINE_WIDTH * w).toFloat())
                for (i in 0 until inkPreview.size - 1) {
                    drawLine(
                        color = color,
                        start = Offset((inkPreview[i].x * w).toFloat(), (inkPreview[i].y * h).toFloat()),
                        end = Offset((inkPreview[i + 1].x * w).toFloat(), (inkPreview[i + 1].y * h).toFloat()),
                        strokeWidth = stroke,
                    )
                }
            }
        }

        // 手势层：全透明覆盖在页面之上。
        Box(
            Modifier.fillMaxSize().pointerInput(tool, pageIndex, pageChars, pageMarks, textLayerState) {
                when (tool) {
                    PdfTool.ink -> {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            if (width <= 0f || height <= 0f) return@awaitEachGesture
                            val points = mutableListOf(normalizedPoint(down.position, width, height))
                            var last = down.position
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                change.consume()
                                if (!change.pressed) break
                                val position = change.position
                                if ((position - last).getDistance() >= 2f) {
                                    val point = normalizedPoint(position, width, height)
                                    points.add(point)
                                    last = position
                                    inkPreview = points.toList()
                                }
                            }
                            inkPreview = emptyList()
                            if (points.size == 1) {
                                val p = points.first()
                                points.add(PDFPoint((p.x + 0.0005).coerceAtMost(1.0), p.y))
                            }
                            onAddMark(
                                PDFMark(
                                    page = pageIndex,
                                    type = PdfMarkType.ink,
                                    color = inkColor,
                                    points = points.toList(),
                                    lineWidth = PDFMark.DEFAULT_LINE_WIDTH,
                                ),
                            )
                        }
                    }

                    PdfTool.highlight -> {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            if (width <= 0f || height <= 0f) return@awaitEachGesture
                            val longPress = awaitLongPressOrCancellation(down.id)
                            if (longPress == null) return@awaitEachGesture // 普通滑动：让翻页/滚动接手
                            if (textLayerState == TextLayerState.loading) {
                                onHint("文本层正在加载，请稍等…")
                                return@awaitEachGesture
                            }
                            val chars = pageChars
                            if (chars.isNullOrEmpty()) {
                                onHint("本页没有文本层（扫描页），请切到「手划」划线")
                                return@awaitEachGesture
                            }
                            val anchorIndex = nearestPdfCharIndex(
                                chars = chars,
                                xNorm = (longPress.position.x / width).toDouble(),
                                yNorm = (longPress.position.y / height).toDouble(),
                                pageWidthPx = width,
                                pageHeightPx = height,
                                maxDistancePx = with(density) { 36.dp.toPx() },
                            )
                            if (anchorIndex == null) {
                                onHint("长按的位置没有文字，可以换一处或用手划")
                                return@awaitEachGesture
                            }
                            val word = pdfWordRangeAt(chars, anchorIndex)
                            var range = word
                            selectionRects = pdfSelectionRects(chars, range)
                            longPress.consume()
                            var reachedUp = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                change.consume()
                                if (!change.pressed) {
                                    reachedUp = true
                                    break
                                }
                                val focus = nearestPdfCharIndex(
                                    chars = chars,
                                    xNorm = (change.position.x / width).toDouble(),
                                    yNorm = (change.position.y / height).toDouble(),
                                    pageWidthPx = width,
                                    pageHeightPx = height,
                                    maxDistancePx = width, // 扩选允许离字远一点
                                ) ?: continue
                                val next = pdfSelectionRange(
                                    minOf(word.first, focus),
                                    maxOf(word.last, focus),
                                )
                                if (next != range) {
                                    range = next
                                    selectionRects = pdfSelectionRects(chars, range)
                                }
                            }
                            val rects = pdfSelectionRects(chars, range)
                            val text = pdfSelectionText(chars, range)
                            selectionRects = emptyList()
                            if (reachedUp && rects.isNotEmpty() && text.isNotBlank()) {
                                onAddMark(
                                    PDFMark(
                                        page = pageIndex,
                                        type = PdfMarkType.highlight,
                                        color = highlightColor,
                                        text = text,
                                        rects = rects,
                                    ),
                                )
                            }
                        }
                    }

                    PdfTool.browse -> {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            if (down.isConsumed || up.isConsumed) return@awaitEachGesture
                            val width = size.width.toFloat()
                            val height = size.height.toFloat()
                            if (width <= 0f || height <= 0f) return@awaitEachGesture
                            val tapX = (up.position.x / width).toDouble()
                            val tapY = (up.position.y / height).toDouble()
                            val tolerance = with(density) { 12.dp.toPx() }
                            val hit = pageMarks.firstOrNull { mark ->
                                hitTestPdfMark(mark, tapX, tapY, width, height, tolerance)
                            }
                            if (hit != null) onDeleteRequest(hit) else onTapToggleChrome()
                        }
                    }
                }
            },
        )
    }
}

/** 底部进度条：轨道局部坐标 clamp 到 0..1；拖动只预览，松手才跳页。 */
@Composable
private fun PdfProgressBar(
    pageCount: Int,
    currentPage: Int,
    previewPage: Int?,
    onPreview: (Int) -> Unit,
    onCommit: (Int) -> Unit,
    onCancel: () -> Unit,
    color: Color,
) {
    var dragging by remember { mutableStateOf(false) }
    var dragPage by remember { mutableStateOf<Int?>(null) }
    val shownPage = previewPage ?: currentPage
    val fraction = if (pageCount > 0) (shownPage + 1).toFloat() / pageCount.toFloat() else 0f
    Box(
        Modifier
            .fillMaxWidth()
            .height(26.dp)
            .pointerInput(pageCount) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragging = true
                        val page = pdfPageForTrackX(offset.x, size.width.toFloat(), pageCount)
                        dragPage = page
                        onPreview(page)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val page = pdfPageForTrackX(change.position.x, size.width.toFloat(), pageCount)
                        dragPage = page
                        onPreview(page)
                    },
                    onDragEnd = {
                        dragging = false
                        val page = dragPage
                        dragPage = null
                        if (page != null) onCommit(page) else onCancel()
                    },
                    onDragCancel = {
                        dragging = false
                        dragPage = null
                        onCancel()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(if (dragging) 10.dp else 4.dp)) {
            val trackHeight = size.height
            val y = size.height / 2f
            drawLine(
                color = color.copy(alpha = 0.18f),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = trackHeight,
            )
            drawLine(
                color = color.copy(alpha = 0.80f),
                start = Offset(0f, y),
                end = Offset(size.width * fraction.coerceIn(0f, 1f), y),
                strokeWidth = trackHeight,
            )
            drawCircle(
                color = color,
                radius = if (dragging) 9f else 5f,
                center = Offset(size.width * fraction.coerceIn(0f, 1f), y),
            )
        }
    }
}

private fun normalizedPoint(position: Offset, width: Float, height: Float): PDFPoint =
    PDFPoint(
        (position.x / width).toDouble().coerceIn(0.0, 1.0),
        (position.y / height).toDouble().coerceIn(0.0, 1.0),
    )

private val PdfMarkPalette = listOf(
    "#FFD54F",
    "#FF9EB5",
    "#9BC7FF",
    "#A8E6A1",
    "#D5B8FF",
    "#E53935",
)

private const val PREF_MODE = "bookself.pdf.readMode"
private const val PREF_HIGHLIGHT_COLOR = "bookself.pdf.highlightColor"
private const val PREF_INK_COLOR = "bookself.pdf.inkColor"

private fun parsePdfColor(hex: String): Color = runCatching {
    Color(android.graphics.Color.parseColor(hex))
}.getOrElse { Color(0xFFFFD54F) }

private fun readerSurround(dark: Boolean): Color =
    if (dark) Color(0xFF121214) else Color(0xFFE6E6E8)

/**
 * AND-P1-09：PDF 阅读器深色判定与 EPUB 阅读器同口径——读 `bookself.reader.appearance`
 * （dark / light / system），未设置或无法识别时跟随系统。
 */
@Composable
private fun pdfReaderDark(prefs: android.content.SharedPreferences): Boolean {
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val appearance = remember(prefs) { prefs.getString("bookself.reader.appearance", "system") ?: "system" }
    return when (appearance) {
        "dark" -> true
        "light" -> false
        else -> systemDark
    }
}

/** 渲染宽度：屏宽（和 1080 屏上的位图 1:1，缩放交给 Compose）。 */
private fun cacheRenderWidth(context: android.content.Context): Int {
    val metrics = context.resources.displayMetrics
    return metrics.widthPixels.coerceAtLeast(1)
}

private fun android.content.Context.findActivity(): android.app.Activity? {
    var current = this
    while (current is android.content.ContextWrapper) {
        if (current is android.app.Activity) return current
        current = current.baseContext
    }
    return null
}
