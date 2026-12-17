package com.leo.bookself.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.leo.bookself.services.BookSyncState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book

/** Tablet detection: orientation-independent, like iOS regular size class. */
@Composable
fun isWideLayout(): Boolean = LocalConfiguration.current.smallestScreenWidthDp >= 600

/**
 * Large 34sp title with optional trailing circular header buttons.
 * Matches the iOS header row: title left, actions right, 12dp gap.
 */
@Composable
fun ScreenTitleRow(
    title: String,
    isWide: Boolean,
    modifier: Modifier = Modifier,
    applyHorizontalPadding: Boolean = true,
    titleContent: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (applyHorizontalPadding) {
                    Modifier.padding(horizontal = BooksTheme.padding(isWide))
                } else {
                    Modifier
                }
            )
            .heightIn(min = BooksTheme.headerCircle),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (titleContent != null) {
            Box(Modifier.weight(1f)) { titleContent() }
        } else {
            Text(
                text = title,
                fontSize = BooksTheme.largeTitle,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        actions()
    }
}

/** 22sp bold section heading ("继续阅读", "待读", …). */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        fontSize = BooksTheme.sectionTitle,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = modifier,
    )
}

/** 48dp circular header button filled with surfaceVariant, like iOS tertiarySystemFill. */
@Composable
fun HeaderCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onBackground,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant,
    iconSize: Dp = 20.dp,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier
            .size(BooksTheme.headerCircle)
            .clip(CircleShape)
            .background(containerColor),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

/** 32dp circular close button used in bottom-sheet headers. */
@Composable
fun SheetCloseButton(
    onClick: () -> Unit,
    contentDescription: String = "关闭",
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * Centred empty / failure shelf. Mirrors HomeEmptyShelf and LibraryEmptyShelf:
 * 46dp tertiary icon, 22sp title, 15sp secondary copy, optional 13sp hint.
 */
@Composable
fun EmptyShelf(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Filled.Book,
    extraMessage: String? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
            modifier = Modifier.size(46.dp),
        )
        Text(
            text = title,
            fontSize = BooksTheme.sectionTitle,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Text(
            text = message,
            fontSize = 15.sp,
            lineHeight = 21.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (extraMessage != null) {
            Text(
                text = extraMessage,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * 「更多」菜单的完成切换文案：与卡片 progressText / 筛选同口径，
 * 一律读归一化后的 [Book.isFinishedResolved]（P1-2）。
 */
internal fun toggleFinishedMenuLabel(book: Book): String =
    if (book.isFinishedResolved) "标记为未读" else "标记已读完"

/**
 * Ellipsis button with the only implemented shelf action — toggling the
 * finished flag. No "remove from library" entry: that operation does not exist.
 * 服务器书额外显示「同步阅读记录 / 重试同步 / 处理进度冲突」，`extraMenu` 供书库
 * 追加收藏夹条目（本机书与首页复用时保持默认值即可，不出现新入口）。
 */
@Composable
fun BookOverflowMenu(
    book: Book,
    onToggleFinished: (Book) -> Unit,
    modifier: Modifier = Modifier,
    iconSize: Dp = 13.dp,
    touchWidth: Dp = 28.dp,
    touchHeight: Dp = 24.dp,
    syncState: BookSyncState? = null,
    onSync: (() -> Unit)? = null,
    extraMenu: (@Composable (closeMenu: () -> Unit) -> Unit)? = null,
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .size(width = touchWidth, height = touchHeight)
                .clip(RoundedCornerShape(6.dp))
                // onClickLabel 只是动作名，节点本身没名字，TalkBack 只读「双击以更多操作」。
                .semantics {
                    contentDescription = "${book.title} 更多操作"
                    role = Role.Button
                }
                .clickable(onClickLabel = "更多操作") { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.MoreHoriz,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(iconSize),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(toggleFinishedMenuLabel(book)) },
                onClick = {
                    expanded = false
                    onToggleFinished(book)
                },
            )
            if (onSync != null) {
                DropdownMenuItem(
                    text = { Text(syncMenuLabel(syncState)) },
                    enabled = syncState != BookSyncState.IN_PROGRESS,
                    leadingIcon = {
                        Icon(
                            imageVector = syncMenuIcon(syncState),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    onClick = {
                        expanded = false
                        onSync()
                    },
                )
            }
            extraMenu?.invoke { expanded = false }
        }
    }
}
