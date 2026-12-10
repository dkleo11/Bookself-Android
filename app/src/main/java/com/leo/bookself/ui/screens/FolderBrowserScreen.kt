package com.leo.bookself.ui.screens

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.services.RemoteEntry
import com.leo.bookself.services.SmbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * SMB folder picker: browses directories inside the configured share and
 * returns the chosen share-relative path ("/" = share root).
 */
@Composable
fun FolderBrowserScreen(
    settingsStore: ServerSettingsStore,
    smb: SmbClient,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    /** 编辑某台（可能不是当前的）服务器时传入它的草稿配置；默认浏览当前配置。 */
    profile: com.leo.bookself.model.ServerSettings? = null,
    /** 与 profile 配套的密码；默认读当前服务器已保存的密码。 */
    overridePassword: String? = null,
) {
    val settings = profile ?: settingsStore.settings
    val password = overridePassword ?: settingsStore.password
    val initialPath = settings.normalizedFolderPath()
    var path by rememberSaveable(initialPath) { mutableStateOf(initialPath) }
    var retry by remember { mutableStateOf(0) }
    var loadedPath by remember { mutableStateOf<String?>(null) }
    val canGoBack = path != initialPath && path.startsWith(initialPath.trimEnd('/') + "/")
    val parent = { path = path.substringBeforeLast('/', "").ifEmpty { "/" } }
    // 返回键与左上角箭头走同一条路：能向上就上一层，否则退出选择器回到编辑页。
    // 原来只在「能向上」时注册，根目录按返回会直落 NavHost 把整个设置页弹出，
    // 服务器编辑草稿（serverView 是 remember）随之丢失。
    BackHandler { if (canGoBack) parent() else onBack() }
    var entries by remember { mutableStateOf<List<RemoteEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // 双击 / 连点「选择」只算一次（否则会并发跑两遍建目录 + 刷新书库）。
    var didSelect by remember { mutableStateOf(false) }
    LaunchedEffect(path, retry) {
        val requestedPath = path
        loading = true
        error = null
        try {
            val all = withContext(Dispatchers.IO) {
                smb.list(settings, password, requestedPath)
            }
            entries = all.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
            loadedPath = requestedPath
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadedPath = requestedPath
            error = "读取文件夹失败：${e.message ?: e.javaClass.simpleName}"
            entries = emptyList()
        } finally {
            loading = false
        }
    }

    val awaitingDirectory = loading || loadedPath != path

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = BooksTheme.screenPadding),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = if (canGoBack) parent else onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = "选择图书文件夹",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    if (didSelect) return@TextButton
                    didSelect = true
                    onSelect(path)
                },
                enabled = !awaitingDirectory && error == null && !didSelect,
            ) {
                Text("选择", fontWeight = FontWeight.SemiBold)
            }
        }
        Text(
            text = "${settings.serverURLText} · $path",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 48.dp, bottom = 8.dp),
        )

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(vertical = 8.dp)) {
                if (path != "/") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                path = path.substringBeforeLast('/', "").ifEmpty { "/" }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text("上一级", fontSize = 15.sp)
                    }
                    Row(Modifier.fillMaxWidth().height(1.dp)) {
                        Box(Modifier.fillMaxWidth().height(1.dp).padding(start = 48.dp))
                    }
                }

                if (awaitingDirectory) {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else if (error != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = error!!,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 14.sp,
                        )
                        TextButton(
                            onClick = { loading = true; retry += 1 },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        ) {
                            Text("重试", fontWeight = FontWeight.SemiBold)
                        }
                    }
                } else {
                    LazyColumn {
                        items(entries) { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { path = entry.path }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(12.dp))
                                Text(entry.name, fontSize = 15.sp, modifier = Modifier.weight(1f))
                                Icon(
                                    Icons.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (entries.isEmpty()) {
                            item {
                                Text(
                                    "这个文件夹里没有子文件夹。可直接点右上角「选择」。",
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Start) {
            Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(6.dp))
            Text(
                "当前选择：${if (path == "/") "共享根目录" else path}",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
