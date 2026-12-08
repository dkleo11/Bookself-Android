package com.leo.bookself

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.services.UpdateChecker
import com.leo.bookself.ui.screens.DetailScreen
import com.leo.bookself.ui.screens.FolderBrowserScreen
import com.leo.bookself.ui.screens.HomeScreen
import com.leo.bookself.ui.screens.LibraryScreen
import com.leo.bookself.ui.screens.ReaderScreen
import com.leo.bookself.ui.screens.SearchScreen
import com.leo.bookself.ui.screens.SettingsScreen
import kotlinx.coroutines.launch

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
    val scope = rememberCoroutineScope()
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
                    val book = repository.bookById(bookId)
                    if (book != null) {
                        DetailScreen(
                            book = book,
                            library = repository,
                            onBack = { nav.popBackStack() },
                            onRead = { b -> nav.navigate("reader/${b.id}") },
                        )
                    }
                }
                composable(
                    route = "reader/{bookId}",
                    arguments = listOf(navArgument("bookId") { type = NavType.StringType }),
                ) { entry ->
                    val bookId = entry.arguments?.getString("bookId").orEmpty()
                    ReaderScreen(
                        repo = repository,
                        bookId = bookId,
                        onClose = { nav.popBackStack() },
                    )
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
                            scope.launch { repository.refreshRemoteLibrary() }
                        },
                    )
                }
            }
        }
    }

    UpdateAlert(updateChecker)
}

/// 「发现新版本」弹窗：只提示，不下载。「前往下载」固定跳官方发布页。
@Composable
private fun UpdateAlert(checker: UpdateChecker) {
    val context = LocalContext.current
    val prompt by checker.prompt.collectAsState()
    val item = prompt ?: return
    val message = buildString {
        if (item.notes.isNotBlank()) {
            append(item.notes)
            append("\n\n")
        }
        append("在侧载工具 / 应用商店里更新，也可以点「前往下载」打开发布页。")
        append("\n\n")
        append("新版本 ${item.version}（构建 ${item.build}）。")
    }
    AlertDialog(
        onDismissRequest = { checker.clearPrompt() },
        title = { Text("发现新版本 ${item.version}") },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = {
                val url = item.releasePageUrl
                checker.clearPrompt()
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(url),
                        ),
                    )
                }
            }) { Text("前往下载") }
        },
        dismissButton = {
            TextButton(onClick = { checker.clearPrompt() }) { Text("以后再说") }
        },
    )
}
