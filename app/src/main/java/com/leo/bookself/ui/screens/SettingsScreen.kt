package com.leo.bookself.ui.screens

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.CacheLimitOption
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.services.BookCache
import com.leo.bookself.services.UpdateChecker
import com.leo.bookself.ui.components.AppIconSection
import com.leo.bookself.ui.components.ScreenTitleRow
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val APPEARANCE_KEY = "bookself.appearanceMode"

/**
 * 设置 — grouped Material 3 cards laid out like the iOS Form:
 * 外观 / 服务器 (fields + books folder + refresh) / 阅读目标 / 缓存.
 *
 * The host server, password, reading plan and cache store are shared with the
 * rest of the app; every edit is written through immediately.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    library: LibraryRepository,
    updateChecker: UpdateChecker,
    appearanceMode: String,
    onAppearanceChange: (String) -> Unit,
    onBrowseFolders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uiState by library.state.collectAsState()
    val isWide = isWideLayout()
    val padding = BooksTheme.padding(isWide)
    val settingsStore = library.settingsStore
    val readingPlan = library.readingPlan
    val cache = library.cache
    val scope = rememberCoroutineScope()
    val prefs = remember(context) {
        context.getSharedPreferences("bookself", android.content.Context.MODE_PRIVATE)
    }

    var settings by remember { mutableStateOf(settingsStore.settings) }
    var password by remember { mutableStateOf(settingsStore.password) }
    var portText by remember { mutableStateOf(settings.port.toString()) }
    var appearance by remember { mutableStateOf(appearanceMode) }
    var goalMinutes by remember { mutableStateOf(readingPlan.dailyGoalMinutes) }
    var readingTimeBusy by remember { mutableStateOf(false) }
    var readingTimeStatus by remember { mutableStateOf<String?>(null) }
    var usage by remember { mutableStateOf<BookCache.Usage?>(null) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var cacheMenuExpanded by remember { mutableStateOf(false) }
    var isTesting by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testFailed by remember { mutableStateOf(false) }
    // 与 iOS 的 CFBundleShortVersionString / CFBundleVersion 对齐：versionName 对应版本号，
    // versionCode 对应构建号。构建未开启 buildConfig（AGP 8 默认关闭，构建文件不在本次改动范围），
    // 因此从 PackageManager 读同一组值。
    val versionName = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "1.0"
    }
    val versionCode = remember(context) {
        runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }.getOrDefault(0L)
    }

    // 软件更新：开关、立即检查的即时反馈（软件源与发布页硬编码，不可在此更改）。
    var autoUpdateCheck by remember { mutableStateOf(updateChecker.autoCheckEnabled) }
    var manualChecking by remember { mutableStateOf(false) }
    var manualMessage by remember { mutableStateOf<String?>(null) }
    var manualMessageIsError by remember { mutableStateOf(false) }
    val updateOutcome by updateChecker.lastOutcome.collectAsState()

    fun applySettings(next: ServerSettings) {
        settings = next
        settingsStore.settings = next
    }

    fun changeGoal(delta: Int) {
        val next = (goalMinutes + delta).coerceIn(5, 180)
        if (next != goalMinutes) {
            goalMinutes = next
            readingPlan.dailyGoalMinutes = next
        }
    }

    fun runManualUpdateCheck() {
        if (manualChecking) return
        manualChecking = true
        manualMessage = null
        manualMessageIsError = false
        scope.launch {
            val result = updateChecker.checkNow()
            manualChecking = false
            when (result) {
                is UpdateChecker.ManualResult.UpToDate -> {
                    manualMessage = "已是最新版本（${result.current}）。"
                    manualMessageIsError = false
                }
                is UpdateChecker.ManualResult.AlreadyNotified -> {
                    manualMessage = "新版本 ${result.version} 此前已提示过。"
                    manualMessageIsError = false
                }
                is UpdateChecker.ManualResult.Prompted -> {
                    // 更新弹窗由根视图弹出，这里不重复反馈。
                    manualMessage = null
                }
                is UpdateChecker.ManualResult.Failed -> {
                    manualMessage = result.message
                    manualMessageIsError = true
                }
            }
        }
    }

    fun chooseCacheLimit(bytes: Long) {
        applySettings(settings.copy(cacheLimitBytes = bytes))
        scope.launch {
            withContext(Dispatchers.IO) { cache.setLimit(bytes) }
            usage = withContext(Dispatchers.IO) { cache.usage() }
        }
    }

    LaunchedEffect(Unit) {
        val storedLimit = settingsStore.settings.cacheLimitBytes
        withContext(Dispatchers.IO) {
            if (cache.limitBytes != storedLimit) cache.setLimit(storedLimit)
        }
        usage = withContext(Dispatchers.IO) { cache.usage() }
    }

    // Folder selection happens in the parent-owned browser; poll the shared
    // store so the displayed path refreshes once the picker writes it.
    LaunchedEffect(settingsStore) {
        while (true) {
            delay(800)
            val latest = settingsStore.settings
            if (latest != settings) {
                if (latest.port != settings.port) portText = latest.port.toString()
                settings = latest
            }
        }
    }

    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val pageBackground = if (dark) {
        MaterialTheme.colorScheme.background
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }
    val cardColor = if (dark) {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        MaterialTheme.colorScheme.surface
    }

    val remote = uiState.remote
    val remoteStatusText = when (remote) {
        RemoteState.Idle -> "尚未从服务器载入书库。"
        RemoteState.Loading -> "正在读取服务器上的图书…"
        is RemoteState.Loaded -> "已载入 ${remote.count} 本图书。"
        is RemoteState.Failed -> remote.message
    }
    val remoteStatusColor = if (remote is RemoteState.Failed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val usageText = usage?.let {
        "${Formatter.formatFileSize(context, it.totalBytes)} · ${it.fileCount} 个文件"
    } ?: "–"

    // 软件更新的状态行：手动检查的即时结论优先，其次是自动检查的结论。
    val updateStatusText = manualMessage
        ?: updateOutcome
        ?: "尚未检查过更新。"
    val updateStatusIsError = manualMessage != null && manualMessageIsError

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBackground)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = padding)
                .padding(top = 8.dp, bottom = 24.dp),
        ) {
            ScreenTitleRow(
                title = "设置",
                isWide = isWide,
                applyHorizontalPadding = false,
            )

            // 外观
            SettingsSection(
                title = "外观",
                cardColor = cardColor,
                topSpacing = 24.dp,
            ) {
                Box(modifier = Modifier.padding(16.dp)) {
                    val options = listOf(
                        "system" to "跟随系统",
                        "light" to "浅色",
                        "dark" to "深色",
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        options.forEachIndexed { index, (value, label) ->
                            SegmentedButton(
                                selected = appearance == value,
                                onClick = {
                                    appearance = value
                                    prefs.edit().putString(APPEARANCE_KEY, value).apply()
                                    onAppearanceChange(value)
                                },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = options.size,
                                ),
                                colors = SegmentedButtonDefaults.colors(
                                    activeContainerColor = BooksTheme.accent,
                                    activeContentColor = Color.White,
                                    activeBorderColor = BooksTheme.accent,
                                    inactiveContainerColor = Color.Transparent,
                                    inactiveContentColor = MaterialTheme.colorScheme.onSurface,
                                    inactiveBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                ),
                                label = {
                                    Text(label, fontSize = 14.sp, maxLines = 1)
                                },
                            )
                        }
                    }
                }
            }
            SettingsFooter("只影响 App 界面，不影响阅读页的书页配色。")

            // 应用图标（独立组件，只在这里插入一行）
            AppIconSection(cardColor = cardColor)

            // 服务器
            SettingsSection(title = "服务器", cardColor = cardColor) {
                SettingsFieldRow(
                    label = "地址",
                    value = settings.host,
                    onValueChange = { applySettings(settings.copy(host = it)) },
                    placeholder = "如 192.168.1.20",
                )
                FieldDivider()
                SettingsFieldRow(
                    label = "端口",
                    value = portText,
                    onValueChange = { raw ->
                        if (raw.length <= 5 && raw.all { it.isDigit() }) {
                            portText = raw
                            val port = raw.toIntOrNull()
                            if (port != null && port in 1..65535) {
                                applySettings(settings.copy(port = port))
                            }
                        }
                    },
                    placeholder = "445",
                    keyboardType = KeyboardType.Number,
                )
                FieldDivider()
                SettingsFieldRow(
                    label = "共享名",
                    value = settings.share,
                    onValueChange = { applySettings(settings.copy(share = it)) },
                    placeholder = "如 personal_folder",
                )
                FieldDivider()
                SettingsFieldRow(
                    label = "用户名",
                    value = settings.username,
                    onValueChange = { applySettings(settings.copy(username = it)) },
                    placeholder = "如 leo",
                )
                FieldDivider()
                SettingsFieldRow(
                    label = "密码",
                    value = password,
                    onValueChange = {
                        password = it
                        settingsStore.password = it
                    },
                    placeholder = "未设置",
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                )

                HorizontalDivider(
                    modifier = Modifier.padding(top = 6.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = settings.isConfigured && !isTesting) {
                            isTesting = true
                            testStatus = null
                            testFailed = false
                            scope.launch {
                                val result = runCatching {
                                    library.smb.list(settings, password, settings.normalizedFolderPath())
                                }
                                testFailed = result.isFailure
                                testStatus = result.fold(
                                    onSuccess = { "连接成功，共 ${it.size} 个文件/文件夹。" },
                                    onFailure = { "连接失败：${it.message ?: it.javaClass.simpleName}" },
                                )
                                isTesting = false
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isTesting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = BooksTheme.accent,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Wifi,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Text(
                        text = if (isTesting) "正在连接…" else "测试连接",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
                testStatus?.let { status ->
                    Text(
                        text = status,
                        fontSize = 13.sp,
                        color = if (testFailed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = settings.isConfigured) { onBrowseFolders() }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "图书文件夹",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = settings.folderDisplay,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (settings.isConfigured) {
                        Icon(
                            imageVector = Icons.Filled.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )

                if (settings.isConfigured) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = remote !is RemoteState.Loading) {
                                scope.launch { library.refreshRemoteLibrary() }
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (remote is RemoteState.Loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = BooksTheme.accent,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                tint = BooksTheme.accent,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Text(
                            text = "从服务器刷新书库",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (remote !is RemoteState.Loading) {
                            Icon(
                                imageVector = Icons.Filled.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        text = remoteStatusText,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = remoteStatusColor,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                } else {
                    Text(
                        text = "先填写服务器地址、共享名和用户名，才能刷新书库。",
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            SettingsFooter("SMB 共享。地址填 NAS 的局域网 IP 或主机名，例如 192.168.1.20。")
            SettingsFooter("阅读进度、书签、笔记和重点标注会保存在该文件夹的 .bookself 目录里，其他设备连同一个文件夹即可读写。")

            // 阅读目标
            SettingsSection(title = "阅读目标", cardColor = cardColor) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "每日阅读目标",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    StepButton(
                        icon = Icons.Filled.Remove,
                        contentDescription = "减少阅读目标",
                        enabled = goalMinutes > 5,
                        onClick = { changeGoal(-5) },
                    )
                    Text(
                        text = "$goalMinutes 分钟",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 76.dp),
                    )
                    StepButton(
                        icon = Icons.Filled.Add,
                        contentDescription = "增加阅读目标",
                        enabled = goalMinutes < 180,
                        onClick = { changeGoal(5) },
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "今日已读",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "${readingPlan.minutesFor()} 分钟 / 目标 $goalMinutes 分钟",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
                TextButton(
                    enabled = settings.isConfigured && !readingTimeBusy,
                    onClick = {
                        val target = settingsStore.settings
                        val secret = settingsStore.password
                        readingTimeBusy = true
                        readingTimeStatus = null
                        scope.launch {
                            try {
                                readingPlan.syncReadingTime(library.smb, target, secret) { settingsStore.settings == target }
                                if (settingsStore.settings == target) readingTimeStatus = "阅读时长已同步"
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                if (settingsStore.settings == target) readingTimeStatus = "同步失败：${error.localizedMessage.orEmpty()}"
                            } finally {
                                readingTimeBusy = false
                            }
                        }
                    },
                ) { Text(if (readingTimeBusy) "正在同步阅读时长…" else "同步阅读时长") }
                readingTimeStatus?.let { Text(it, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) }
            }
            SettingsFooter("这是每日阅读目标。首页右上角的圆环显示「今日已读分钟 / 每日目标」的完成进度，跨天自动从零开始。")

            // 缓存
            SettingsSection(title = "缓存", cardColor = cardColor) {
                Box {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { cacheMenuExpanded = true }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "缓存上限",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = CacheLimitOption.labelFor(settings.cacheLimitBytes),
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Filled.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = cacheMenuExpanded,
                        onDismissRequest = { cacheMenuExpanded = false },
                    ) {
                        CacheLimitOption.ALL.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label, fontSize = 15.sp) },
                                onClick = {
                                    cacheMenuExpanded = false
                                    chooseCacheLimit(option.bytes)
                                },
                                trailingIcon = {
                                    if (settings.cacheLimitBytes == option.bytes) {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "已占用",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = usageText,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )
                Text(
                    text = "清除设备缓存",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showClearConfirm = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
            SettingsFooter("只缓存已打开的书；超过上限会按最近最少使用自动清理，不影响服务器上的文件和阅读记录。")

            // 关于
            SettingsSection(title = "关于", cardColor = cardColor) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "版本",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "$versionName ($versionCode)",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                )
                // 软件更新：开关默认开；关掉后启动 / 回前台不再自动检查。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "自动检查更新",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = autoUpdateCheck,
                        onCheckedChange = { checked ->
                            autoUpdateCheck = checked
                            updateChecker.setAutoCheckEnabled(checked)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = BooksTheme.accent,
                        ),
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !manualChecking) { runManualUpdateCheck() }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (manualChecking) "正在检查…" else "立即检查更新",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (manualChecking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                )
                Text(
                    text = updateStatusText,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = if (updateStatusIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                )
                Text(
                    text = "Bookself 只读取你自己服务器上的图书，不包含书店与有声书。",
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            SettingsFooter("开启后每次打开 App 会自动检查新版本，同一版本只提示一次；只提示，不会自动下载或安装。")
        }

        if (showClearConfirm) {
            AlertDialog(
                onDismissRequest = { showClearConfirm = false },
                title = { Text("清除设备缓存？") },
                text = {
                    Text("已下载的书会被删除，下次打开时从服务器重新下载。阅读记录保存在服务器文件夹里，不受影响。")
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearConfirm = false
                            scope.launch {
                                withContext(Dispatchers.IO) { cache.clear() }
                                usage = withContext(Dispatchers.IO) { cache.usage() }
                            }
                        }
                    ) {
                        Text("清除", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearConfirm = false }) {
                        Text("取消")
                    }
                },
            )
        }
    }
}

// MARK: - Section building blocks

@Composable
private fun SettingsSection(
    title: String,
    cardColor: Color,
    topSpacing: Dp = 28.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Spacer(Modifier.height(topSpacing))
    Text(
        text = title,
        fontSize = BooksTheme.sectionTitle,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
    )
    Spacer(Modifier.height(8.dp))
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = cardColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(content = content)
    }
}

@Composable
private fun SettingsFooter(text: String) {
    Spacer(Modifier.height(8.dp))
    Text(
        text = text,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun FieldDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
    )
}

@Composable
private fun SettingsFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    isPassword: Boolean = false,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 16.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.width(88.dp),
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            singleLine = true,
            textStyle = TextStyle(
                fontSize = 16.sp,
                textAlign = TextAlign.End,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            placeholder = {
                Text(
                    text = placeholder,
                    fontSize = 14.sp,
                    textAlign = TextAlign.End,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                capitalization = KeyboardCapitalization.None,
                imeAction = if (isPassword) ImeAction.Done else ImeAction.Next,
            ),
            visualTransformation = if (isPassword) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            shape = RoundedCornerShape(10.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BooksTheme.accent,
                unfocusedBorderColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                cursorColor = BooksTheme.accent,
            ),
        )
    }
}

@Composable
private fun StepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(
                if (enabled) {
                    MaterialTheme.colorScheme.surfaceVariant
                } else {
                    Color.Transparent
                }
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) {
                BooksTheme.accent
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
            },
            modifier = Modifier.size(16.dp),
        )
    }
}
