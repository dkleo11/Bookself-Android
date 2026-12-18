package com.leo.bookself

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.services.UpdateChecker
import com.leo.bookself.ui.components.EmptyShelf
import com.leo.bookself.ui.screens.DetailScreen
import com.leo.bookself.ui.screens.FolderBrowserScreen
import com.leo.bookself.ui.screens.HomeScreen
import com.leo.bookself.ui.screens.LibraryScreen
import com.leo.bookself.ui.screens.PdfReaderScreen
import com.leo.bookself.ui.screens.ReaderScreen
import com.leo.bookself.ui.screens.SearchScreen
import com.leo.bookself.ui.screens.SettingsScreen

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val Tabs = listOf(
    Tab("home", "首页", Icons.Filled.Home),
    Tab("library", "书库", Icons.AutoMirrored.Filled.MenuBook),
    Tab("search", "搜索", Icons.Filled.Search),
    Tab("settings", "设置", Icons.Filled.Settings),
)

@Composable
fun BookselfRoot(
    repository: LibraryRepository,
    updateChecker: UpdateChecker,
    appearanceMode: String,
    onAppearanceMode: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("bookself", android.content.Context.MODE_PRIVATE) }
    val nav = rememberNavController()
    // 与 iOS `bookself.selectedTab` 同键：重开 App 停在上次的 Tab，而不是每次都回首页。
    val startRoute = remember {
        prefs.getString("bookself.selectedTab", null)
            ?.takeIf { saved -> Tabs.any { it.route == saved } }
            ?: "home"
    }
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val showTabs = route == null || route in Tabs.map { it.route }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (showTabs) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    Tabs.forEach { tab ->
                        NavigationBarItem(
                            selected = route == tab.route,
                            onClick = {
                                prefs.edit().putString("bookself.selectedTab", tab.route).apply()
                                if (route != tab.route) {
                                    nav.navigate(tab.route) {
                                        popUpTo(startRoute) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            NavHost(navController = nav, startDestination = startRoute) {
                composable("home") {
                    HomeScreen(
                        library = repository,
                        onOpenBook = { nav.navigate("detail/${it.id}") },
                    )
                }
                composable("library") {
                    LibraryScreen(
                        library = repository,
                        onOpenBook = { nav.navigate("detail/${it.id}") },
                    )
                }
                composable("search") {
                    SearchScreen(
                        library = repository,
                        onOpenBook = { nav.navigate("detail/${it.id}") },
                    )
                }
                composable("settings") {
                    SettingsScreen(
                        library = repository,
                        updateChecker = updateChecker,
                        appearanceMode = appearanceMode,
                        onAppearanceChange = onAppearanceMode,
                        onBrowseFolders = { nav.navigate("folders") },
                    )
                }
                composable(
                    route = "detail/{bookId}",
                    arguments = listOf(navArgument("bookId") { type = NavType.StringType }),
                ) { entry ->
                    val bookId = entry.arguments?.getString("bookId").orEmpty()
                    // 书库状态一变（服务器刷新 / 切目录 / 换 profile）就重算：书被移除时
                    // 这条路由必须自己有出口，不能只剩背景（P2-33）。
                    val ui by repository.state.collectAsState()
                    val book = repository.accessibleBooks(ui.books).firstOrNull { it.id == bookId }
                    if (!ui.ready) {
                        // 冷启动 / 进程被回收后书库还没读完：不能先判「书不在书库」，
                        // 否则每次恢复详情路由都会闪一下空态。
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else if (book != null) {
                        DetailScreen(
                            book = book,
                            library = repository,
                            onBack = { nav.popBackStack() },
                            onRead = { b -> nav.navigate("reader/${b.id}") },
                        )
                    } else {
                        MissingBookRoute(onBack = { nav.popBackStack() })
                    }
                }
                composable(
                    route = "reader/{bookId}",
                    arguments = listOf(navArgument("bookId") { type = NavType.StringType }),
                ) { entry ->
                    val bookId = entry.arguments?.getString("bookId").orEmpty()
                    // PDF 走整页渲染阅读器（PdfRenderer）；EPUB 继续走排版阅读器。
                    val book = repository.bookById(bookId)
                    if (book?.format == com.leo.bookself.model.BookFormat.pdf) {
                        PdfReaderScreen(
                            repo = repository,
                            bookId = bookId,
                            onClose = { nav.popBackStack() },
                        )
                    } else {
                        ReaderScreen(
                            repo = repository,
                            bookId = bookId,
                            onClose = { nav.popBackStack() },
                        )
                    }
                }
                composable("folders") {
                    FolderBrowserScreen(
                        settingsStore = repository.settingsStore,
                        smb = repository.smb,
                        onBack = { nav.popBackStack() },
                        onSelect = { path ->
                            val settings = repository.settingsStore.settings
                            repository.settingsStore.settings = settings.copy(folderPath = path)
                            nav.popBackStack()
                            repository.startRefreshRemoteLibrary()
                        },
                    )
                }
            }
        }
    }

    UpdateAlert(updateChecker)
}

/**
 * 详情路由的空态（P2-33）：书因服务器刷新、切目录、换 profile 而不再可访问时，
 * 以前这条路由整块空白（底栏也隐藏），用户只能靠系统返回键退出。这里给标题、原因与
 * 「返回书库」按钮，和书库空态用同一套 EmptyShelf 外观。
 */
@Composable
private fun MissingBookRoute(onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        EmptyShelf(
            title = "这本书已不在书库",
            message = "可能已被服务器刷新移除，或属于另一个服务器配置。",
            extraMessage = "返回书库后会重新载入当前服务器的书架。",
        )
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = onBack,
            shape = RoundedCornerShape(22.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = BooksTheme.accent,
                contentColor = Color.White,
            ),
        ) {
            Text("返回书库", fontWeight = FontWeight.SemiBold)
        }
    }
}

/// 「发现新版本」弹窗：支持一键下载并安装，也可降级跳转官方发布页。
@Composable
private fun UpdateAlert(checker: UpdateChecker) {
    val context = LocalContext.current
    val prompt by checker.prompt.collectAsState()
    val downloadState by checker.downloadState.collectAsState()
    val item = prompt ?: return

    fun openReleasePage() {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.releasePageUrl)))
        }
    }

    AlertDialog(
        onDismissRequest = { checker.clearPrompt() },
        title = { Text("发现新版本 ${item.version}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val meta = buildString {
                    append("版本 ${item.version}（构建 ${item.build}）")
                    item.sizeBytes?.let { bytes ->
                        append(" · ${Formatter.formatFileSize(context, bytes)}")
                    }
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.notes.isNotBlank()) {
                    Text(
                        text = item.notes,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                when (val state = downloadState) {
                    is UpdateChecker.DownloadState.Idle -> {
                        if (item.canDirectInstall) {
                            Text(
                                text = "可点击下方「一键下载并安装」直接在应用内更新。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = {
                                    checker.clearPrompt()
                                    openReleasePage()
                                },
                            ) {
                                Text("或前往 GitHub 发布页手动下载")
                            }
                        } else {
                            Text(
                                text = "点击「前往下载」打开发布页获取安装包。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is UpdateChecker.DownloadState.Downloading -> {
                        val ratio = state.progress
                        if (ratio != null) {
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        val progressText = if (state.totalBytes > 0L && ratio != null) {
                            val pct = (ratio * 100f).toInt().coerceIn(0, 100)
                            "正在下载：${Formatter.formatFileSize(context, state.downloadedBytes)} / ${Formatter.formatFileSize(context, state.totalBytes)} ($pct%)"
                        } else {
                            "正在下载：${Formatter.formatFileSize(context, state.downloadedBytes)}"
                        }
                        Text(
                            text = progressText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateChecker.DownloadState.Verifying -> {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            text = "正在校验安装包…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateChecker.DownloadState.NeedsInstallPermission -> {
                        Text(
                            text = "安装包已下载完成，需先开启「允许安装未知应用」权限。开启后返回本应用会自动弹出安装界面。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateChecker.DownloadState.ReadyToInstall -> {
                        Text(
                            text = "安装包已准备就绪，请在系统安装界面完成更新。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdateChecker.DownloadState.Failed -> {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (downloadState) {
                is UpdateChecker.DownloadState.Idle -> {
                    if (item.canDirectInstall) {
                        Button(onClick = { checker.startDownloadAndInstall(item) }) {
                            Text("一键下载并安装")
                        }
                    } else {
                        TextButton(onClick = {
                            checker.clearPrompt()
                            openReleasePage()
                        }) {
                            Text("前往下载")
                        }
                    }
                }
                is UpdateChecker.DownloadState.Downloading -> {
                    TextButton(onClick = { checker.clearPrompt() }) {
                        Text("后台下载")
                    }
                }
                is UpdateChecker.DownloadState.Verifying -> {
                    TextButton(onClick = { checker.clearPrompt() }) {
                        Text("后台运行")
                    }
                }
                is UpdateChecker.DownloadState.NeedsInstallPermission -> {
                    Button(onClick = { checker.openUnknownSourcesSettings(context) }) {
                        Text("前往授权")
                    }
                }
                is UpdateChecker.DownloadState.ReadyToInstall -> {
                    Button(onClick = { checker.launchInstallerNow(context) }) {
                        Text("立即安装")
                    }
                }
                is UpdateChecker.DownloadState.Failed -> {
                    Button(onClick = { checker.startDownloadAndInstall(item) }) {
                        Text("重试")
                    }
                }
            }
        },
        dismissButton = {
            when (downloadState) {
                is UpdateChecker.DownloadState.Downloading -> {
                    TextButton(onClick = { checker.cancelDownload() }) {
                        Text("取消下载")
                    }
                }
                is UpdateChecker.DownloadState.Verifying -> Unit
                is UpdateChecker.DownloadState.NeedsInstallPermission -> {
                    TextButton(onClick = { checker.clearPrompt() }) {
                        Text("稍后安装")
                    }
                }
                is UpdateChecker.DownloadState.ReadyToInstall -> {
                    TextButton(onClick = { checker.clearPrompt() }) {
                        Text("关闭")
                    }
                }
                is UpdateChecker.DownloadState.Failed -> {
                    TextButton(onClick = {
                        checker.resetDownloadState()
                        checker.clearPrompt()
                        openReleasePage()
                    }) {
                        Text("打开发布页")
                    }
                }
                is UpdateChecker.DownloadState.Idle -> {
                    TextButton(onClick = { checker.clearPrompt() }) {
                        Text("以后再说")
                    }
                }
            }
        },
    )
}
