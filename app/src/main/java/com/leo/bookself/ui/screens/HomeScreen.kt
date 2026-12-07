package com.leo.bookself.ui.screens

import android.content.Context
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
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
 * Metrics follow docs/APPLE_BOOKS_UI.md: 32dp iPhone / 40dp tablet insets,
 * 249×80 cards (280×84 on tablets), 112dp cover tiles, 34pt goal ring.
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
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.startsWith("bookself.readingPlan")) {
                planTick += 1
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val todayMinutes = remember(planTick, readingPlan) { readingPlan.minutesFor() }
    val dailyGoal = remember(planTick, readingPlan) { readingPlan.dailyGoalMinutes }

    var showReadingPlan by remember { mutableStateOf(false) }

    val continueReading = remember(uiState.books) {
        uiState.books
            .filter { it.progress > 0.0 && !it.isFinished }
            .sortedWith(
                compareByDescending<Book> { it.lastOpened ?: Double.NEGATIVE_INFINITY }
                    .thenBy { it.id }
            )
    }
    val wantToRead = remember(uiState.books) {
        uiState.books.filter { it.progress == 0.0 && !it.isFinished }
    }
    val finished = remember(uiState.books) {
        uiState.books.filter { it.isFinished }
    }
    val failure = (uiState.remote as? RemoteState.Failed)?.message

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
            ScreenTitleRow(title = "首页", isWide = isWide) {
                GoalRingButton(
                    minutes = todayMinutes,
                    goal = dailyGoal,
                    onClick = { showReadingPlan = true },
                )
            }

            if (uiState.books.isEmpty()) {
                EmptyShelf(
                    title = if (failure == null) "书库还没有图书" else "无法载入服务器书库",
                    message = failure
                        ?: "在「书库」中导入 EPUB 或 PDF，开始你的阅读。",
                    extraMessage = if (failure != null) {
                        "到「设置」检查服务器与图书文件夹，然后点「从服务器刷新书库」。"
                    } else {
                        null
                    },
                    icon = if (failure != null) Icons.Filled.Warning else Icons.Filled.Book,
                    modifier = Modifier.padding(top = 40.dp),
                )
            } else {
                if (continueReading.isNotEmpty()) {
                    HomeSection(title = "继续阅读", isWide = isWide) {
                        LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = padding, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(continueReading, key = { it.id }) { book ->
                                ContinueReadingCard(
                                    book = book,
                                    isWide = isWide,
                                    onOpen = { onOpenBook(book) },
                                    onToggleFinished = { library.toggleFinished(it) },
                                )
                            }
                        }
                    }
                }

                if (wantToRead.isNotEmpty()) {
                    HomeSection(title = "待读", isWide = isWide) {
                        HomeCoverShelf(
                            books = wantToRead,
                            padding = padding,
                            onOpenBook = onOpenBook,
                        )
                    }
                }

                if (finished.isNotEmpty()) {
                    HomeSection(title = "已读完", isWide = isWide) {
                        HomeCoverShelf(
                            books = finished,
                            padding = padding,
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
    onOpenBook: (Book) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = padding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(books, key = { it.id }) { book ->
            HomeShelfTile(book = book, onOpen = { onOpenBook(book) })
        }
    }
}

// MARK: - Continue-reading card

@Composable
private fun ContinueReadingCard(
    book: Book,
    isWide: Boolean,
    onOpen: () -> Unit,
    onToggleFinished: (Book) -> Unit,
) {
    val width = if (isWide) 280.dp else 249.dp
    val height = if (isWide) 84.dp else 80.dp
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
                    fontSize = 15.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = book.authorText,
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
                text = book.authorText,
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
