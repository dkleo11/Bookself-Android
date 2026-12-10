package com.leo.bookself.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.services.AppIconCatalog
import com.leo.bookself.services.AppIconController
import com.leo.bookself.services.AppIconOption

/**
 * 设置页的「应用图标」分区：六款（棕色默认 / 蓝色 / 四张 renders）。
 *
 * 切换会真的改桌面入口（activity-alias），不是只改界面预览；
 * 选中标记只认系统里实际启用的 alias，切换失败时不做乐观更新。
 * 自带标题与脚注，调用方在 Form 里插一行即可。
 */
@Composable
fun AppIconSection(
    cardColor: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val controller = remember(context) { AppIconController(context.applicationContext) }
    // 切换在控制器自己的进程级 scope 里跑，页面只观察结果（P2-32）。
    // `currentId` 初值来自系统实际启用的 alias，切完由 controller 复核后回写；
    // 离开设置页再回来重新读一次系统状态，不会出现「图标换了、界面不知道」。
    val state by controller.switchState.collectAsState()
    val currentId = state.currentId
    val pendingId = state.pendingId
    val errorMessage = state.errorMessage

    fun choose(option: AppIconOption) {
        // 失败/成功都由 controller 落进 switchState；页面不再自己起协程写状态。
        controller.selectAsync(option)
    }

    Spacer(Modifier.height(28.dp))
    Text(
        text = "应用图标",
        fontSize = BooksTheme.sectionTitle,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
    )
    Spacer(Modifier.height(8.dp))
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = cardColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 六款图标：3 列 2 行，避免 96dp 单元格在手机上横向溢出。
            AppIconCatalog.options.chunked(3).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    row.forEach { option ->
                        AppIconChoice(
                            option = option,
                            selected = currentId == option.id,
                            pending = pendingId == option.id,
                            enabled = pendingId == null,
                            onClick = { choose(option) },
                        )
                    }
                }
            }
        }
        if (errorMessage != null) {
            Text(
                text = errorMessage.orEmpty(),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp),
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    Text(
        text = "桌面图标会立即更换，重启后保留。棕色是默认图标，另有五款可选。",
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AppIconChoice(
    option: AppIconOption,
    selected: Boolean,
    pending: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(96.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(vertical = 2.dp),
    ) {
        Box(modifier = Modifier.size(64.dp)) {
            Image(
                painter = painterResource(option.previewRes),
                contentDescription = option.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(14.dp)),
            )
            if (selected) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .border(2.dp, BooksTheme.accent, RoundedCornerShape(14.dp))
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(BooksTheme.accent),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
            if (pending) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = 0.35f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = option.title,
            fontSize = 13.sp,
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}
