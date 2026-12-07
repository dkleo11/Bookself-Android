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
    val coverName = book.coverName
    if (coverName != null && CoverStore.coverFileExists(context, coverName)) {
        AsyncImage(
            model = File(CoverStore.fileFor(context, coverName).absolutePath),
            contentDescription = book.title,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .clip(RoundedCornerShape(BooksTheme.coverCornerRadius))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
    } else {
        GeneratedCover(book.title, book.author, modifier)
    }
}

@Composable
fun GeneratedCover(title: String, author: String, modifier: Modifier = Modifier) {
    val (start, end) = BooksTheme.palette(title)
    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(BooksTheme.coverCornerRadius))
            .background(Brush.linearGradient(listOf(start, end))),
    ) {
        val widthDp = maxWidth.value.takeIf { it.isFinite() && it > 1f } ?: 100f
        val titleSize = (widthDp * 0.115f).coerceAtLeast(11f)
        val authorSize = (widthDp * 0.072f).coerceAtLeast(8f)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                color = Color.White,
                fontSize = titleSize.sp,
                lineHeight = (titleSize * 1.3f).sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 5,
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
