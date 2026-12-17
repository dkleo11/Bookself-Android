package com.leo.bookself.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.services.BookSyncState
import com.leo.bookself.services.ConflictChoice
import com.leo.bookself.services.SyncConflict
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.floor

/**
 * 阅读记录同步的 UI 部件（书库卡片 / 阅读器共用）：
 *  - 卡片右上角的状态图标：未同步 / 同步中 / 冲突 / 失败；已同步与不同步不画。
 *  - 卡片「更多」菜单里的手动同步条目文案与图标。
 *  - 失败弹窗（记录已暂存本机，可重试）。
 *  - 冲突弹窗：两份进度百分比 + 页码 + 来源设备 + 时间，单选后确认。
 */

private val SyncMomentFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("M月d日 HH:mm").withZone(ZoneId.systemDefault())

/** ISO-8601 时间 → 本地可读；解析失败时原样返回（不因坏日期藏掉来源信息）。 */
fun syncMomentText(iso: String): String {
    val instant = iso8601Parse(iso) ?: return iso
    return runCatching { SyncMomentFormat.format(instant) }.getOrDefault(iso)
}

/**
 * 冲突弹窗里的进度文案（P2-9）：与主 UI [Book.progressText] 同口径。
 *  - 非有限 / <=0 → 「未读」；
 *  - >= 100% → 「已读完」，不再显示「已读 100%」；
 *  - 0 < progress < 1 → 「已读 N%」（四舍五入用 floor(x * 100 + 0.5)，0.5 进位；
 *    不足半个百分点显示「<1%」），有页码时追加「 · 第 N 页」。
 */
fun syncProgressText(record: BookRecord): String {
    val progress = record.progress
    if (!progress.isFinite()) return "未读"
    if (progress >= 1.0) return "已读完"
    val clamped = progress.coerceIn(0.0, 1.0)
    if (clamped <= 0.0) return "未读"
    val percent = floor(clamped * 100 + 0.5).toInt()
    val percentText = if (percent <= 0) "<1%" else "$percent%"
    val page = record.page
    return if (page == null) "已读 $percentText" else "已读 $percentText · 第 $page 页"
}

fun syncSourceText(record: BookRecord): String =
    record.deviceName.ifBlank { "未知设备" }

/** 卡片上只保留「需要用户知道」的四种状态；其他状态不占位置。 */
fun syncBadgeIcon(state: BookSyncState?): ImageVector? = when (state) {
    BookSyncState.IN_PROGRESS -> Icons.Filled.Sync
    BookSyncState.NOT_SYNCED, BookSyncState.PENDING -> Icons.Filled.SyncProblem
    BookSyncState.CONFLICT -> Icons.Filled.SyncProblem
    BookSyncState.FAILED -> Icons.Filled.ErrorOutline
    else -> null
}

fun syncMenuLabel(state: BookSyncState?): String = when (state) {
    BookSyncState.IN_PROGRESS -> "正在同步…"
    BookSyncState.CONFLICT -> "处理进度冲突"
    BookSyncState.PENDING, BookSyncState.FAILED -> "重试同步"
    else -> "同步阅读记录"
}

fun syncMenuIcon(state: BookSyncState?): ImageVector = when (state) {
    BookSyncState.CONFLICT -> Icons.Filled.SyncProblem
    BookSyncState.PENDING, BookSyncState.NOT_SYNCED, BookSyncState.FAILED -> Icons.Filled.CloudOff
    else -> Icons.Filled.Sync
}

@Composable
fun SyncStatusBadge(
    state: BookSyncState?,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 15.dp,
) {
    val icon = syncBadgeIcon(state) ?: return
    val tint = when (state) {
        BookSyncState.IN_PROGRESS -> MaterialTheme.colorScheme.primary
        BookSyncState.CONFLICT, BookSyncState.FAILED -> BooksTheme.accent
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Icon(
        imageVector = icon,
        contentDescription = syncMenuLabel(state),
        tint = tint,
        modifier = modifier.size(size),
    )
}

/** 失败弹窗：标题按状态区分「待重试（已存本机）」与硬失败。 */
@Composable
fun SyncFailureDialog(
    book: Book,
    message: String,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("未能同步阅读记录", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("《${book.title}》", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(message, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (canRetry) {
                    Text(
                        "记录已保存在本机，网络恢复后点「重试同步」即可补写服务器。",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (canRetry) {
                TextButton(onClick = onRetry) { Text("重试同步") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("好") } },
    )
}

/** 冲突弹窗：两份记录并排单选；确认后调用方按选择落盘。 */
@Composable
fun SyncConflictDialog(
    book: Book,
    conflict: SyncConflict,
    onChoose: (ConflictChoice) -> Unit,
    onDismiss: () -> Unit,
    busy: Boolean = false,
) {
    var choice by remember(conflict) { mutableStateOf(ConflictChoice.KEEP_LOCAL) }
    AlertDialog(
        onDismissRequest = if (busy) ({}) else onDismiss,
        title = { Text("阅读进度冲突", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("《${book.title}》在两台设备上都更新了进度。书签、笔记和标注会同时保留，只需选择采用哪一份进度。", fontSize = 13.sp, lineHeight = 19.sp)
                ConflictOption(
                    label = "本机进度",
                    record = conflict.local,
                    selected = choice == ConflictChoice.KEEP_LOCAL,
                    onSelect = { choice = ConflictChoice.KEEP_LOCAL },
                )
                ConflictOption(
                    label = "服务器进度",
                    record = conflict.remote,
                    selected = choice == ConflictChoice.KEEP_REMOTE,
                    onSelect = { choice = ConflictChoice.KEEP_REMOTE },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { onChoose(choice) }) {
                Text(if (busy) "正在保存…" else "采用${if (choice == ConflictChoice.KEEP_LOCAL) "本机" else "服务器"}进度")
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("稍后处理") }
        },
    )
}

@Composable
private fun ConflictOption(
    label: String,
    record: BookRecord,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val border = if (selected) BooksTheme.accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) BooksTheme.accent.copy(alpha = 0.10f) else Color.Transparent,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                if (selected) {
                    Text("已选择", fontSize = 11.sp, color = BooksTheme.accent)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(syncProgressText(record), fontSize = 13.sp)
            Text(
                "来源：${syncSourceText(record)} · ${syncMomentText(record.updatedAt)}",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
