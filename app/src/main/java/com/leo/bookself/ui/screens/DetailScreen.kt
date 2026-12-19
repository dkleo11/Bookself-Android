package com.leo.bookself.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.FileSizeFormatter
import com.leo.bookself.model.bookLocationName
import com.leo.bookself.model.authorLine
import com.leo.bookself.services.BookFileParser
import com.leo.bookself.services.CoverStore
import com.leo.bookself.ui.components.BookCover
import com.leo.bookself.ui.components.HeaderCircleButton
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情页主按钮文案：完成状态一律读归一化后的 [Book.isFinishedResolved]（P1-2），
 * 与 MetaRow 的 progressText 同口径，不再出现「已读完」文案配「继续阅读」按钮。
 */
internal fun detailActionTitle(book: Book, downloading: Boolean): String = when {
    downloading -> "正在下载…"
    book.isFinishedResolved -> "重新阅读"
    book.progress > 0.0 -> "继续阅读"
    else -> "阅读"
}

/** >85% 且按归一化口径尚未读完时才给「标记为已读完」收尾入口（P1-2）。 */
internal fun shouldOfferMarkFinished(book: Book): Boolean =
    !book.isFinishedResolved && book.progress > 0.85

/**
 * 详情 — cover over a cover-tinted gradient, centred title, filled capsule
 * read button, blurb, metadata card, back + finished toggle header buttons.
 */
@Composable
fun DetailScreen(
    book: Book,
    library: LibraryRepository,
    onBack: () -> Unit,
    onRead: (Book) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uiState by library.state.collectAsState()
    val current = uiState.books.firstOrNull { it.id == book.id } ?: book
    // 详情页大封面：服务器书按需拉真实封面。
    androidx.compose.runtime.LaunchedEffect(current.id) { library.requestRemoteCovers(listOf(current)) }
    val isWide = isWideLayout()
    val padding = BooksTheme.padding(isWide)
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f

    val tint = BooksTheme.cardTint(current.title)
    val background = MaterialTheme.colorScheme.background
    val coverWidth = if (isWide) 232.dp else 196.dp
    val coverHeight = coverWidth * 1.5f
    var showDownloadPrompt by remember { mutableStateOf(false) }
    // 点「阅读」自动下载后，等仓库状态变 DONE 再进阅读页；失败清掉，不自动重试。
    var pendingOpenAfterDownload by remember(current.id) { mutableStateOf(false) }
    // 下载状态放在仓库（长生命周期）：离开详情页不会取消，重进页面还能看到「正在下载」。
    val downloadStates by library.downloadStates.collectAsState()
    val cacheGeneration by library.cache.generation.collectAsState()
    val downloadState = downloadStates[book.id] ?: LibraryRepository.DownloadState.IDLE
    val downloading = downloadState == LibraryRepository.DownloadState.RUNNING
    val actionTitle = detailActionTitle(current, downloading)
    // 下载成功后本地立即放行阅读，不依赖 library 状态流是否恰好发射（封面未变时
    // StateFlow 会合并相等值，needsDownload 就永远不会重算）。
    val downloadError = if (downloadState == LibraryRepository.DownloadState.FAILED) {
        "下载失败，请重试"
    } else null
    // 未下载探测不能在组合里做 File.isFile（每次重组一次主线程磁盘 IO，还会误 touch
    // 缓存 LRU）；用 produceState 在 IO 上按书/封面/下载状态重算一次。
    // AND-P1-10：只认磁盘命中——旧实现在 downloadState == DONE 时直接短路成 false，
    // 缓存被「清除设备缓存」或 LRU 淘汰后按钮仍隐藏「下载到本机」，点阅读才报错。
    // CONTRACT 已接线：cacheGeneration 在缓存清除/淘汰后 +1，进 key 触发重算。
    val needsDownload by produceState(
        initialValue = false,
        current.id,
        current.remotePath,
        current.coverName,
        downloadState,
        cacheGeneration,
    ) {
        value = if (current.originResolved != BookOrigin.server) {
            false
        } else {
            withContext(Dispatchers.IO) {
                library.parser.cachedFile(current, touch = false) == null
            }
        }
    }

    // 自动下载完成后由这里进阅读页（下载状态在仓库里，离开页面也继续）。
    LaunchedEffect(downloadState) {
        when (downloadState) {
            LibraryRepository.DownloadState.DONE -> {
                if (pendingOpenAfterDownload) {
                    pendingOpenAfterDownload = false
                    library.markOpened(current)
                    onRead(current)
                }
            }
            LibraryRepository.DownloadState.FAILED -> {
                // 失败一次就不自动重试：保持 PDF 占位，按钮回到「下载到本机」。
                pendingOpenAfterDownload = false
            }
            else -> Unit
        }
    }

    fun startDownload() {
        library.startDownload(current)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(background)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to tint.copy(alpha = if (dark) 0.50f else 0.32f),
                        0.42f to background.copy(alpha = 0f),
                        1f to background.copy(alpha = 0f),
                    )
                )
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .padding(horizontal = padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(modifier = Modifier.padding(top = 96.dp)) {
                    BookCover(
                        book = current,
                        modifier = Modifier
                            .width(coverWidth)
                            .height(coverHeight),
                    )
                }

                Column(
                    modifier = Modifier.padding(horizontal = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = current.title,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = authorLine(current.author, library.settingsStore.sourceNameFor(current)),
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                Button(
                    onClick = {
                        if (needsDownload) {
                            // C：用户真正打开的服务器 PDF 自动整本下载（只下载这一本），
                            // 成功后由上面的 LaunchedEffect 进阅读页；失败过就只提示，
                            // 不无限重试，用户可点「下载到本机」手动重来。
                            if (!downloading) {
                                val autoDownload = CoverStore.shouldAutoDownloadOnOpen(
                                    format = current.format,
                                    cached = false,
                                    configured = library.settingsStore.settings.isConfigured,
                                    previouslyFailed =
                                        downloadState == LibraryRepository.DownloadState.FAILED,
                                )
                                if (autoDownload) {
                                    pendingOpenAfterDownload = true
                                    startDownload()
                                } else {
                                    showDownloadPrompt = true
                                }
                            }
                        } else {
                            library.markOpened(current)
                            onRead(current)
                        }
                    },
                    enabled = !downloading,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BooksTheme.accent,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 24.dp),
                ) {
                    Text(
                        text = actionTitle,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                // 读到 >85% 还没（按归一化口径）读完时给一个收尾入口：点击走与头部勾选相同的
                // toggleFinished，进度记为 100%，首页/详情随之显示「已读完」。
                if (shouldOfferMarkFinished(current)) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = { library.toggleFinished(current) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .semantics {
                                    contentDescription = "标记《${current.title}》为已读完"
                                },
                            shape = CircleShape,
                            border = BorderStroke(1.dp, BooksTheme.accent.copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = BooksTheme.accent,
                            ),
                            contentPadding = PaddingValues(horizontal = 24.dp),
                        ) {
                            Text(
                                text = "标记为已读完",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            text = "已读到 ${current.progressText}，标记后显示「已读完」",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                if (needsDownload) {
                    OutlinedButton(
                        onClick = { startDownload() },
                        enabled = !downloading,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, BooksTheme.accent.copy(alpha = 0.7f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = BooksTheme.accent,
                        ),
                        contentPadding = PaddingValues(horizontal = 24.dp),
                    ) {
                        Text(
                            text = if (downloading) "正在下载…" else "下载到本机",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                downloadError?.let { message ->
                    Text(
                        text = message,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                }
                // P2-23：服务器书在未配置服务器时会退回本机记录，这里常驻一行说明，
                // 不新增任何入口（iOS 在阅读页首次 toast 同义）。
                if (current.originResolved == BookOrigin.server &&
                    !library.settingsStore.settings.isConfigured
                ) {
                    Text(
                        text = "服务器未配置，阅读记录暂存在本机",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                if (current.blurb.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "简介",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = current.blurb,
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                MetaCard(
                    book = current,
                    parser = library.parser,
                    locationName = bookLocationName(current, library.settingsStore.profiles),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HeaderCircleButton(
                icon = Icons.Filled.ChevronLeft,
                contentDescription = "返回",
                onClick = onBack,
            )
            Spacer(Modifier.weight(1f))
            // 完成状态统一读 isFinishedResolved，与 MetaRow 的 progressText 同口径（P1-2）。
            val finished = current.isFinishedResolved
            val checkIcon = if (finished) {
                Icons.Filled.CheckCircle
            } else {
                Icons.Outlined.CheckCircle
            }
            HeaderCircleButton(
                icon = checkIcon,
                contentDescription = if (finished) "标记为未读" else "标记已读完",
                onClick = { library.toggleFinished(current) },
                tint = if (finished) {
                    BooksTheme.accent
                } else {
                    MaterialTheme.colorScheme.onBackground
                },
            )
        }
    }

    if (showDownloadPrompt) {
        AlertDialog(
            onDismissRequest = { showDownloadPrompt = false },
            title = { Text("尚未下载到本机") },
            text = {
                Text(
                    "《${current.title}》还没有下载到本机。点「下载到本机」保存离线副本，" +
                        "之后就能离线阅读；阅读记录仍然写在服务器上，多台设备共享。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDownloadPrompt = false
                        startDownload()
                    }
                ) {
                    Text("下载到本机", color = BooksTheme.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDownloadPrompt = false }) {
                    Text("取消")
                }
            },
        )
    }
}

// MARK: - Metadata card

@Composable
private fun MetaCard(book: Book, parser: BookFileParser, locationName: String) {
    // 文件长度是磁盘 IO：不在组合里直接 File.length()（同详情页 needsDownload 的约定），
    // 在 IO 线程按书的文件身份重算一次；算好之前先显示「—」，不闪一个假数字。
    val fileSizeBytes by produceState<Long?>(
        initialValue = null,
        book.id,
        book.fileName,
        book.remotePath,
        book.remoteSize,
        book.origin,
    ) {
        value = withContext(Dispatchers.IO) {
            val localFile = if (book.originResolved == BookOrigin.local) {
                parser.localFile(book)?.length()
            } else {
                null
            }
            FileSizeFormatter.bookBytes(book, localFile)
        }
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column {
            MetaRow(
                label = "格式",
                value = if (book.format == BookFormat.epub) "EPUB" else "PDF",
            )
            HorizontalDivider(
                modifier = Modifier.padding(start = 16.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            MetaRow(label = "文件大小", value = FileSizeFormatter.format(fileSizeBytes))
            HorizontalDivider(
                modifier = Modifier.padding(start = 16.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            MetaRow(label = "位置", value = locationName)
            HorizontalDivider(
                modifier = Modifier.padding(start = 16.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            MetaRow(label = "进度", value = book.progressText)
            HorizontalDivider(
                modifier = Modifier.padding(start = 16.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            MetaRow(label = "加入日期", value = RefDate.formatDate(book.dateAdded))
        }
    }
}

@Composable
private fun MetaRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = value,
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
