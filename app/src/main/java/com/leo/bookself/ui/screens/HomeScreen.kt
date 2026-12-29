package com.leo.bookself.ui.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.authorLine
import com.leo.bookself.model.homeShelfSections
import com.leo.bookself.ui.components.BookCover
import com.leo.bookself.ui.components.BookOverflowMenu
import com.leo.bookself.ui.components.EmptyShelf
import com.leo.bookself.ui.components.ScreenTitleRow
import com.leo.bookself.ui.components.SectionTitle
import com.leo.bookself.ui.components.isWideLayout

/**
 * 首页 — Apple Books home tab: large title + reading goal ring, a horizontally
 * scrolling 继续阅读 shelf, then 待读 and 已读完 cover shelves.
 *
 * Metrics follow docs/UI-DEV-NOTES.md: 32dp iPhone / 40dp tablet insets,
 * 249×92 cards (280×96 on tablets; height grows with the user's font scale so
 * two-line titles stay readable), 112dp cover tiles, 34pt goal ring.
 */
@Composable
fun HomeScreen(
    library: LibraryRepository,
    onOpenBook: (Book) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by library.state.collectAsState()
    val isWide = isWideLayout()
    val padding = BooksTheme.padding(isWide)
    val readingPlan = library.readingPlan

    // ReadingPlan is a plain SharedPreferences store: observe it so the ring
    // updates after the reader or Settings writes today's minutes / goal.
    val prefs = remember(context) {
        context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    }
    var planTick by remember { mutableStateOf(0) }
    // AND-P1-16：跨零点/改系统日期后要重算「今天」。minutesFor() 每次按 LocalDate.now() 读，
    // 所以这里把 today 作为 remember 的 key，日期一变（广播 / ON_RESUME 轮询）就重读。
    var today by remember { mutableStateOf(java.time.LocalDate.now()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(prefs, lifecycleOwner) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // AND-P1-16：同行设备同步来的时长写在 bookself.readingTime.peerSeconds.* 前缀下
            // （ReadingPlan.syncReadingTime 写），只监听 bookself.readingPlan* 会漏掉。
            // model/ReadingPlan.kt 归 WS-C；建议后续由它暴露前缀常量，这里改用引用。
            if (key == null ||
                key.startsWith("bookself.readingPlan") ||
                key.startsWith("bookself.readingTime.peerSeconds.")
            ) {
                planTick += 1
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        // 日期变更：Android 没有 iOS .NSCalendarDayChanged 那样的回调，
        // 用 ACTION_DATE_CHANGED（改日期/时区/时间）广播 + ON_RESUME 校验兜底。
        val dateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                today = java.time.LocalDate.now()
                planTick += 1
            }
        }
        val dateFilter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, dateReceiver, dateFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val now = java.time.LocalDate.now()
                if (now != today) today = now
                planTick += 1
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            runCatching { context.unregisterReceiver(dateReceiver) }
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    val todayMinutes = remember(planTick, today, readingPlan) { readingPlan.minutesFor() }
    val dailyGoal = remember(planTick, today, readingPlan) { readingPlan.dailyGoalMinutes }

    var showReadingPlan by remember { mutableStateOf(false) }

    val settings = library.settingsStore.settings
    val serverBooks = library.booksForCurrentServer(uiState.books)
    val localBooks = uiState.books.filter { it.originResolved == BookOrigin.local }
    // 首页内容跟随「当前激活的服务器」：三个服务器分区由这一台的 home.json 记录
    // 派生（缺记录时仓库已用离线镜像 / 书架快照回退）。本机书单独一个分区；
    // 书库页的「来源」只是书库列表筛选，不影响首页（见 docs/PARITY.md）。
    val sections = remember(serverBooks, localBooks, uiState.homeIndex) {
        homeShelfSections(serverBooks, uiState.homeIndex, localBooks)
    }
    val books = sections.allBooks
    // 作者栏统一「作者-来源」：来源名按书的服务器身份匹配 profile，本机为「本机」。
    val authorTextOf: (Book) -> String = { book ->
        authorLine(book.author, library.settingsStore.sourceNameFor(book))
    }
    val loaded = uiState.ready
    val loadingServer = settings.isConfigured && uiState.remote is RemoteState.Loading
    // 启动停在上次选中的服务器、但本机还没有该服务器的书时，首页自己拉一次：
    // 以前只有进「书库」页才会触发刷新，首页会一直显示空书架。
    LaunchedEffect(loaded, settings.serverURLText, settings.normalizedFolderPath(), uiState.activeServerID) {
        if (loaded && settings.isConfigured && serverBooks.isEmpty() && uiState.remote is RemoteState.Idle) {
            library.startRefreshRemoteLibrary()
        }
    }
    // 服务器书的真实封面按需拉取（首页展示的这几本）。
    androidx.compose.runtime.LaunchedEffect(books) { library.requestRemoteCovers(books) }
    val failure = (uiState.remote as? RemoteState.Failed)?.message
    // 服务器还没返回目录（首次刷新 / 正在刷新）时显示「载入中」；只有服务器确实
    // 返回了空目录、且首页记录与离线镜像都为空时，才显示「书库还没有图书」。
    val waitingForServerListing = settings.isConfigured && uiState.remote !is RemoteState.Loaded

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(32.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ScreenTitleRow(title = "首页", isWide = isWide) {
                    GoalRingButton(
                        minutes = todayMinutes,
                        goal = dailyGoal,
                        onClick = { showReadingPlan = true },
                    )
                }
                // 首页内容跟随当前激活服务器，明确显示这一台的名字（书库页的「来源」
                // 只是列表筛选，不影响这里）。
                Text(
                    text = if (settings.isConfigured) {
                        "服务器：${settings.displayName}"
                    } else {
                        "本机图书"
                    },
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = padding),
                )
            }

            if (books.isEmpty()) {
                EmptyShelf(
                    title = when {
                        !loaded -> "正在载入书库…"
                        !uiState.homeIndexReady -> "正在载入首页记录…"
                        failure != null -> "无法载入服务器书库"
                        loadingServer || waitingForServerListing -> "正在载入服务器书库…"
                        else -> "书库还没有图书"
                    },
                    message = when {
                        !loaded -> "正在读取本机书库，请稍候。"
                        !uiState.homeIndexReady -> "正在读取这台服务器的首页记录，请稍候。"
                        failure != null -> failure
                        loadingServer || waitingForServerListing -> "正在从服务器读取图书列表，请稍候。"
                        else -> "在「书库」中导入 EPUB 或 PDF，开始你的阅读。"
                    },
                    extraMessage = if (failure != null) {
                        "到「设置」检查服务器与图书文件夹，然后点「从服务器刷新书库」。"
                    } else {
                        null
                    },
                    icon = if (failure != null) Icons.Filled.Warning else Icons.Filled.Book,
                    modifier = Modifier.padding(top = 40.dp),
                )
            } else {
                // 有书时服务器刷新失败以前完全看不见：加一条与书库页同文案的横幅，
                // 用户至少知道当前列表可能是旧的。
                if (failure != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = padding)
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
                            text = "服务器书库刷新失败：$failure",
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (sections.continueReading.isNotEmpty()) {
                    HomeSection(title = "继续阅读", isWide = isWide) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = padding, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(sections.continueReading.distinctBy { it.id }, key = { it.id }) { book ->
                                ContinueReadingCard(
                                    book = book,
                                    authorText = authorTextOf(book),
                                    isWide = isWide,
                                    onOpen = { onOpenBook(book) },
                                    onToggleFinished = { library.toggleFinished(it) },
                                )
                            }
                        }
                    }
                }

                if (sections.wantToRead.isNotEmpty()) {
                    HomeSection(title = "待读", isWide = isWide) {
                        HomeCoverShelf(
                            books = sections.wantToRead,
                            padding = padding,
                            authorTextOf = authorTextOf,
                            onOpenBook = onOpenBook,
                        )
                    }
                }

                if (sections.finished.isNotEmpty()) {
                    HomeSection(title = "已读完", isWide = isWide) {
                        HomeCoverShelf(
                            books = sections.finished,
                            padding = padding,
                            authorTextOf = authorTextOf,
                            onOpenBook = onOpenBook,
                        )
                    }
                }

                // 本机导入的书单独一个分区：不随激活服务器变化，也不混进服务器三分区。
                if (sections.local.isNotEmpty()) {
                    HomeSection(title = "本机", isWide = isWide) {
                        HomeCoverShelf(
                            books = sections.local,
                            padding = padding,
                            authorTextOf = authorTextOf,
                            onOpenBook = onOpenBook,
                        )
                    }
                }
            }
        }

        if (showReadingPlan) {
            ReadingPlanSheet(
                minutes = todayMinutes,
                goal = dailyGoal,
                onDismiss = { showReadingPlan = false },
            )
        }
    }
}

// MARK: - Sections

@Composable
private fun HomeSection(
    title: String,
    isWide: Boolean,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionTitle(
            text = title,
            modifier = Modifier.padding(horizontal = BooksTheme.padding(isWide)),
        )
        content()
    }
}

@Composable
private fun HomeCoverShelf(
    books: List<Book>,
    padding: Dp,
    authorTextOf: (Book) -> String,
    onOpenBook: (Book) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = padding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(books.distinctBy { it.id }, key = { it.id }) { book ->
            HomeShelfTile(
                book = book,
                authorText = authorTextOf(book),
                onOpen = { onOpenBook(book) },
            )
        }
    }
}

// MARK: - Continue-reading card

/** Card vertical padding (6dp top + 6dp bottom) around the text column. */
private const val CardVerticalPaddingDp = 12f

/** Text column at fontScale 1.0: 2×38.9 title + 19.0 author + 17.1 progress + 2dp spacing. */
private const val CardTextBlockBaseDp = 77f

/** Baseline bottom slack the 92/96dp cards already had (80dp content vs 77dp text). */
private const val CardTextSlackDp = 3f

/**
 * Height of a continue-reading card, in dp.
 *
 * The text inside the card is sized in sp, so its height grows linearly with the
 * user's font scale while the 12dp vertical padding stays fixed. Scaling the
 * measured text block and keeping the baseline slack gives the two-line title,
 * author and progress line enough room at every scale:
 * 1.0 → 92 (content 80 ≥ 77), 1.3 → 115.1 (103.1 ≥ 100.1), 2.0 → 169 (157 ≥ 154).
 *
 * The same inputs always produce the same height, so every card in a LazyRow is
 * the same size at any font scale. Font scales below 1.0 do not shrink the card.
 */
internal fun continueReadingCardHeightDp(isWide: Boolean, fontScale: Float): Float {
    val base = if (isWide) 96f else 92f
    val scale = if (fontScale.isFinite() && fontScale > 1f) fontScale else 1f
    val scaledTextDp = CardTextBlockBaseDp * scale + CardTextSlackDp
    return maxOf(base, CardVerticalPaddingDp + scaledTextDp)
}

@Composable
private fun ContinueReadingCard(
    book: Book,
    authorText: String,
    isWide: Boolean,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
) {
    val width = if (isWide) 280.dp else 249.dp
    // 80dp 是照 iOS 点值抄来的：iOS 的 SF 字体三行（2×17.9 + 15.5 + 14.3）刚好
    // 塞进 80−12=68pt。Android 中文字体的行盒更高，实测标题两行 38.9dp、
    // 作者 19.0dp、进度 17.1dp，加 2dp 行距共 77dp，68dp 里放不下，
    // Column 的最后一行「图书 · N%」被卡片内容区从底部硬裁掉。
    // 百分比修复给了 92/96dp 后默认字号够用了，但文字块随 fontScale 线性变高，
    // 固定 dp 高度在系统字号 1.3 就把标题第二行压掉、2.0 连作者/进度行都保不住。
    // 因此按「实测文字块 × fontScale + 原有 3dp 余量」定高，默认 1.0 仍是 92/96dp；
    // 同一 fontScale 下所有卡片高度一致，LazyRow 仍对齐。
    val height = continueReadingCardHeightDp(
        isWide = isWide,
        fontScale = LocalDensity.current.fontScale,
    ).dp
    val tint = BooksTheme.cardTint(book.title)

    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(14.dp))
            .background(tint.copy(alpha = 0.30f))
            .clickable(onClick = onOpen)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(37.dp)
                    .height(56.dp)
                    .clip(RoundedCornerShape(4.dp))
            ) {
                BookCover(book = book, modifier = Modifier.fillMaxSize())
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 18.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = book.title,
                    // 标题只拿作者行和进度行剩下的高度。算出的卡片高度已保证
                    // 1.0/1.3/2.0 两行标题放得下；weight 只作为极端字号下
                    // 保护「图书 · N%」不被挤出的最后一道闸。
                    modifier = Modifier.weight(1f, fill = false),
                    fontSize = 15.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = authorText,
                    fontSize = 13.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "图书 · ${book.progressText}",
                    fontSize = 12.sp,
                    lineHeight = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        BookOverflowMenu(
            book = book,
            onToggleFinished = onToggleFinished,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 2.dp, end = 2.dp),
            iconSize = 13.dp,
            touchWidth = 24.dp,
            touchHeight = 24.dp,
        )
    }
}

// MARK: - Cover shelf tile

@Composable
private fun HomeShelfTile(
    book: Book,
    authorText: String,
    onOpen: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(112.dp)
            .clickable(onClick = onOpen),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BookCover(
            book = book,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f / BooksTheme.coverAspect),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = book.title,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = authorText,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

// MARK: - Reading goal ring

@Composable
private fun GoalRingButton(
    minutes: Int,
    goal: Int,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = "阅读计划：今日已读 $minutes 分钟，每日目标 $goal 分钟"
            },
        contentAlignment = Alignment.Center,
    ) {
        GoalRing(minutes = minutes, goal = goal)
    }
}

/** 34dp ring, 3dp stroke, minutes / goal stacked inside. */
@Composable
private fun GoalRing(
    minutes: Int,
    goal: Int,
    scale: Float = 1f,
) {
    val fraction = if (goal > 0) (minutes.toFloat() / goal).coerceIn(0f, 1f) else 0f
    val diameter = (34f * scale).dp
    val strokeWidth = (3f * scale).dp
    val trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)

    Box(modifier = Modifier.size(diameter), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = strokeWidth.toPx()
            drawCircle(
                color = trackColor,
                radius = (size.minDimension - strokePx) / 2f,
                style = Stroke(width = strokePx),
            )
            if (fraction > 0f) {
                drawArc(
                    color = BooksTheme.accent,
                    startAngle = -90f,
                    sweepAngle = 360f * fraction,
                    useCenter = false,
                    topLeft = Offset(strokePx / 2f, strokePx / 2f),
                    size = Size(size.width - strokePx, size.height - strokePx),
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = minutes.toString(),
                fontSize = (12f * scale).sp,
                lineHeight = (12.5f * scale).sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = goal.toString(),
                fontSize = (7f * scale).sp,
                lineHeight = (8f * scale).sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// MARK: - Reading plan sheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReadingPlanSheet(
    minutes: Int,
    goal: Int,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val statusSentence = if (minutes >= goal) {
        "今天的每日阅读目标已完成。"
    } else {
        "今天已读 $minutes 分钟，距每日目标还差 ${(goal - minutes).coerceAtLeast(0)} 分钟。"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp)
                .padding(top = 8.dp, bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "阅读计划",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) {
                    Text("完成", fontSize = 17.sp)
                }
            }
            Spacer(Modifier.height(26.dp))
            GoalRing(minutes = minutes, goal = goal, scale = 2.8f)
            Spacer(Modifier.height(26.dp))
            Text(
                text = "$minutes / $goal 分钟",
                fontSize = 24.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = statusSentence,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(18.dp))
            Text(
                text = "每日目标可在「设置」中调整。",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            )
        }
    }
}
