package com.leo.bookself.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.Book
import com.leo.bookself.services.CoverStore
import java.io.File

/** Real cover if extracted, otherwise the deterministic gradient placeholder. */
@Composable
fun BookCover(book: Book, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    // 封面名还在但文件被清掉时等同于没有封面，PDF 同样显示占位。
    val usableCoverName = book.coverName?.takeIf { CoverStore.coverFileExists(context, it) }
    if (usableCoverName != null) {
        AsyncImage(
            model = File(CoverStore.fileFor(context, usableCoverName).absolutePath),
            contentDescription = book.title,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .clip(RoundedCornerShape(BooksTheme.coverCornerRadius))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
    } else {
        GeneratedCover(
            title = book.title,
            author = book.author,
            modifier = modifier,
            showPdfBadge = CoverStore.showsPDFPlaceholder(book.format, usableCoverName),
        )
    }
}

@Composable
fun GeneratedCover(
    title: String,
    author: String,
    modifier: Modifier = Modifier,
    showPdfBadge: Boolean = false,
) {
    val (start, end) = BooksTheme.palette(title)
    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(BooksTheme.coverCornerRadius))
            .background(Brush.linearGradient(listOf(start, end))),
    ) {
        val widthDp = maxWidth.value.takeIf { it.isFinite() && it > 1f } ?: 100f
        val heightDp = maxHeight.value.takeIf { it.isFinite() && it > 1f } ?: 150f
        val titleSize = (widthDp * 0.115f).coerceAtLeast(11f)
        val authorSize = (widthDp * 0.072f).coerceAtLeast(8f)
        // 列表小缩略图（约 52×78dp）放不下图标 + 书名 + 作者：只显示 PDF 图标与角标。
        val compact = heightDp < 100f
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            if (showPdfBadge) {
                Box(
                    modifier = Modifier
                        .size((widthDp * 0.30f).coerceAtLeast(18f).dp)
                        .background(
                            Color.Black.copy(alpha = 0.22f),
                            RoundedCornerShape((widthDp * 0.06f).dp),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.PictureAsPdf,
                        contentDescription = "PDF 尚未下载",
                        tint = Color.White,
                        modifier = Modifier.size((widthDp * 0.20f).coerceAtLeast(12f).dp),
                    )
                }
                Spacer(Modifier.height((widthDp * 0.045f).coerceAtLeast(4f).dp))
            }
            if (!compact) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = titleSize.sp,
                    lineHeight = (titleSize * 1.3f).sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = if (showPdfBadge) 4 else 5,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .fillMaxWidth(0.28f)
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.35f))
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = author,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = authorSize.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
        if (showPdfBadge) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding((widthDp * 0.05f).coerceAtLeast(3f).dp),
                shape = CircleShape,
                color = Color.Black.copy(alpha = 0.35f),
                contentColor = Color.White,
            ) {
                Text(
                    text = "PDF",
                    fontSize = (widthDp * 0.075f).coerceAtLeast(9f).sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(
                        horizontal = (widthDp * 0.07f).coerceAtLeast(4f).dp,
                        vertical = (widthDp * 0.028f).coerceAtLeast(1.5f).dp,
                    ),
                )
            }
        }
    }
}

/** 48dp circular floating header button, iOS `circleButtonFill` equivalent. */
@Composable
fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = BooksTheme.headerCircle,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Surface(
        modifier = modifier.size(size),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
    ) {
        androidx.compose.material3.IconButton(onClick = onClick) {
            Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
fun BooksSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    androidx.compose.foundation.layout.Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            fontSize = BooksTheme.sectionTitle,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        trailing?.invoke()
    }
}
