package com.leo.bookself.ui.screens

import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.activity.compose.BackHandler
import com.leo.bookself.data.LibraryRepository
import com.leo.bookself.data.RemoteState
import com.leo.bookself.design.BooksTheme
import com.leo.bookself.model.ServerSettingsStore
import com.leo.bookself.services.SmbClient
import com.leo.bookself.model.CacheLimitOption
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.services.BookCache
import com.leo.bookself.services.EInkMode
import com.leo.bookself.services.UpdateChecker
import com.leo.bookself.ui.components.AppIconSection
import com.leo.bookself.ui.components.ScreenTitleRow
import com.leo.bookself.ui.components.isWideLayout
import kotlinx.coroutines.Dispatchers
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
    val syncStatus by library.syncStatus.collectAsState()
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
    var profiles by remember { mutableStateOf(settingsStore.profiles) }
    var activeProfileID by remember { mutableStateOf(settingsStore.activeProfileID) }
    var serverView by remember { mutableStateOf<ServerView>(ServerView.Main) }
    var appearance by remember { mutableStateOf(appearanceMode) }
    // 全局 E-Ink Mode：重启生效。这里只读「已保存」的偏好用于显示勾选状态，
    // 运行期行为由 Application 启动时的 EInkMode.isBootEnabled 快照决定。
    var eInkMode by remember { mutableStateOf(EInkMode.isEnabled(context)) }
    EnsureImeResize()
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

    // 软件更新：开关、立即检查的即时反馈与一键下载安装状态。软件源 / 发布页为官方地址，不可修改。
    var autoUpdateCheck by remember { mutableStateOf(updateChecker.autoCheckEnabled) }
    var manualChecking by remember { mutableStateOf(false) }
    var manualMessage by remember { mutableStateOf<String?>(null) }
    var manualMessageIsError by remember { mutableStateOf(false) }
    val updateOutcome by updateChecker.lastOutcome.collectAsState()
    val availableUpdate by updateChecker.latestAvailable.collectAsState()
    val downloadState by updateChecker.downloadState.collectAsState()

    fun applySettings(next: ServerSettings) {
        settings = next
        settingsStore.settings = next
    }

    fun changeGoal(delta: Int) {
        val next = (goalMinutes + delta).coerceIn(5, 180)
        if (next != goalMinutes) {
            goalMinutes = next
            readingPlan.dailyGoalMinutes = next
            // 目标改完 0.8 秒后自动并进服务器 `reading-plan.json`（goalUpdatedAt
            // 用这一刻的 LWW 时间戳）；连续点 Stepper 只发最后一次，失败落 pending。
            library.requestReadingPlanSync(force = true, delayMs = 800L)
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

    // 文件夹选择器写在父级的 store 里，本页要跟着刷新。以前是每 800ms 无限轮询
    // （`AND-P2-06`：耗电，墨水屏下还会持续白唤醒）；现在订阅 ServerSettingsStore.revision，
    // 只在配置真的被写过时才更新状态。
    LaunchedEffect(settingsStore) {
        settingsStore.revision.collect {
            val latest = settingsStore.settings
            val latestProfiles = settingsStore.profiles
            val latestActive = settingsStore.activeProfileID
            if (latest != settings) settings = latest
            if (latestProfiles != profiles) profiles = latestProfiles
            if (latestActive != activeProfileID) activeProfileID = latestActive
        }
    }

    // `AND-P2-05`：切换 / 删除服务器会换到另一套 cacheLimitBytes，缓存上限必须立刻跟上，
    // 否则旧配额一直生效到下次进设置页。
    val syncCacheLimit = {
        val limit = settingsStore.settings.cacheLimitBytes
        if (cache.limitBytes != limit) scope.launch(Dispatchers.IO) { cache.setLimit(limit) }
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
    val lastSyncText = syncStatus.lastSyncAt?.let { millis ->
        java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(millis))
    } ?: "还没有同步过"

    // 软件更新的状态行：手动检查的即时结论优先，其次是自动检查的结论。
    val updateStatusText = manualMessage
        ?: updateOutcome
        ?: "尚未检查过更新。"
    val updateStatusIsError = manualMessage != null && manualMessageIsError

    // 服务器管理是设置页内的二级界面：主屏只显示名称 / 地址摘要，用户名与密码
    // 只在编辑页出现。这里提前返回，避免把整页设置重新排版。
    if (serverView != ServerView.Main) {
        when (val view = serverView) {
            is ServerView.Profiles -> ServerProfilesPane(
                settingsStore = settingsStore,
                activeProfileID = activeProfileID,
                onBack = { serverView = ServerView.Main; profiles = settingsStore.profiles; activeProfileID = settingsStore.activeProfileID; settings = settingsStore.settings },
                onAdd = {
                    val profile = settingsStore.addProfile()
                    profiles = settingsStore.profiles
                    activeProfileID = settingsStore.activeProfileID
                    serverView = ServerView.Edit(profile, "", isNew = true)
                },
                onEdit = { profile ->
                    // `AND-P1-15`：必须区分「本来就没设密码」和「密文解不开」，否则编辑页
                    // 会把空串当成用户清空，静默覆盖掉还能用的密码；反过来也会挡住主动清空。
                    val secure = settingsStore.readPassword(profile)
                    serverView = ServerView.Edit(
                        profile = profile,
                        password = secure.value,
                        passwordUnavailable = secure.unavailable,
                    )
                },
                onActivate = { profile ->
                    settingsStore.activate(profile.profileID)
                    library.activeServerChanged()
                    library.startRefreshRemoteLibrary()
                    profiles = settingsStore.profiles
                    activeProfileID = settingsStore.activeProfileID
                    settings = settingsStore.settings
                    syncCacheLimit()
                },
                onDelete = { profile ->
                    settingsStore.deleteProfile(profile.profileID)
                    library.activeServerChanged()
                    if (settingsStore.activeProfileID != activeProfileID) {
                        library.startRefreshRemoteLibrary()
                    }
                    profiles = settingsStore.profiles
                    activeProfileID = settingsStore.activeProfileID
                    settings = settingsStore.settings
                    syncCacheLimit()
                },
            )
            is ServerView.Edit -> ServerProfileEditorPane(
                initial = view.profile,
                initialPassword = view.password,
                passwordUnavailable = view.passwordUnavailable,
                isNew = view.isNew,
                isActive = view.profile.profileID == activeProfileID,
                smb = library.smb,
                onBack = { serverView = ServerView.Profiles },
                onBrowse = { draft, secret ->
                    serverView = ServerView.Browse(draft, secret)
                },
                onSave = { draft, secret, makeActive, secretTouched ->
                    settingsStore.updateProfile(draft)
                    // `AND-P1-15`：只有「密文读不出来 且 用户没动过密码框」才跳过写入，
                    // 免得把解不开的旧密文替换成空串；用户主动清空密码点保存必须真的落盘为空。
                    val skipWrite = view.passwordUnavailable && !secretTouched
                    if (!skipWrite) {
                        settingsStore.setPassword(secret, draft)
                    }
                    if (makeActive && settingsStore.activeProfileID != draft.profileID) {
                        settingsStore.activate(draft.profileID)
                    }
                    val activeNow = settingsStore.activeProfileID == draft.profileID
                    if (activeNow) {
                        library.activeServerChanged()
                        // 容器确保 + 列表刷新都在仓库 scope：保存后立刻离开设置页也不会取消（P2-5）。
                        library.startRefreshRemoteLibrary(
                            ensureContainerFor = if (draft.isConfigured) draft to secret else null,
                        )
                    }
                    profiles = settingsStore.profiles
                    activeProfileID = settingsStore.activeProfileID
                    settings = settingsStore.settings
                    serverView = ServerView.Profiles
                },
            )
            is ServerView.Browse -> FolderBrowserScreen(
                settingsStore = settingsStore,
                smb = library.smb,
                onBack = { serverView = ServerView.Edit(view.profile, view.password) },
                onSelect = { picked ->
                    serverView = ServerView.Edit(view.profile.copy(folderPath = picked), view.password)
                },
                profile = view.profile,
                overridePassword = view.password,
            )
            ServerView.Main -> Unit
        }
        return
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBackground)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(Modifier)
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

            // E-Ink Mode（全局最简轻量）：墨水屏上减少动画/网络/大面积重绘。
            SettingsSection(title = "电子墨水", cardColor = cardColor) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "E-Ink Mode",
                            fontSize = 16.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "最简轻量：阅读器直接切页，搜索不自动拉远端封面（重启后生效）",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = eInkMode,
                        onCheckedChange = { checked ->
                            eInkMode = checked
                            // 只写 prefs，不更新本进程快照：当前会话行为不变。
                            EInkMode.setEnabled(context, checked)
                            Toast.makeText(context, "已保存，重启应用后生效", Toast.LENGTH_SHORT).show()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = BooksTheme.accent,
                        ),
                    )
                }
            }
            SettingsFooter("适合电子墨水屏：关闭滑动/淡化转场与按需远端封面请求，翻页和列表更少刷新；正文排版、字号与记录不受影响。切换后需重启应用生效。")

            // 应用图标（独立组件，只在这里插入一行）
            AppIconSection(cardColor = cardColor)

            // 同步：与 iOS 设置页同口径的「立即同步」+ 上次同步时间/结果。
            // 与「从服务器刷新书库」共用 repository.fullSync()，不会再出现
            // 「只刷列表、记录与计划没动」的分叉。
            SettingsSection(title = "同步", cardColor = cardColor) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = settings.isConfigured && !syncStatus.running) {
                            library.startFullSync()
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (syncStatus.running) {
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
                        text = if (syncStatus.running) "正在同步…" else "立即同步",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "上次同步",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = lastSyncText,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                }
                if (syncStatus.lastSummary.isNotBlank()) {
                    Text(
                        text = syncStatus.lastSummary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            }
            SettingsFooter("立即同步会刷新服务器书库，并把阅读记录（进度 / 标注 / 书签）、阅读计划、首页记录与收藏夹一起推送和拉取。App 在前台时每约 30 秒被动检查一次服务器：本机有未同步改动会先上传再拉取，失败只落本机待重试并显示图标，不会打断阅读。")

            // 服务器：主屏只显示每台配置的名称与地址摘要；用户名/密码在二级编辑页。
            SettingsSection(title = "服务器", cardColor = cardColor) {
                if (profiles.isEmpty()) {
                    Text(
                        text = "还没有服务器配置。",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    profiles.forEach { profile ->
                        val selected = profile.profileID == activeProfileID
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !selected) {
                                    settingsStore.activate(profile.profileID)
                                    library.activeServerChanged()
                                    profiles = settingsStore.profiles
                                    activeProfileID = settingsStore.activeProfileID
                                    settings = settingsStore.settings
                                    library.startRefreshRemoteLibrary()
                                }
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = if (selected) Icons.Filled.Check else Icons.Filled.Wifi,
                                contentDescription = null,
                                tint = if (selected) BooksTheme.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = profile.displayName,
                                    fontSize = 16.sp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = profile.endpointSummary,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (selected) {
                                Text(
                                    text = "当前",
                                    fontSize = 12.sp,
                                    color = BooksTheme.accent,
                                )
                            }
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { serverView = ServerView.Profiles }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (profiles.isEmpty()) Icons.Filled.Add else Icons.Outlined.Dns,
                        contentDescription = null,
                        tint = BooksTheme.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (profiles.isEmpty()) "添加服务器…" else "管理服务器…",
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Filled.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                )

                if (settings.isConfigured) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = remote !is RemoteState.Loading && !syncStatus.running) {
                                // 与「立即同步」同一链路：刷新列表的同时推送/拉取记录、
                                // 阅读计划、home.json 与收藏夹，不再只换列表；同样交给
                                // 仓库长生命周期 scope，切 Tab / 旋转不会取消（P1-1）。
                                library.startFullSync()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (remote is RemoteState.Loading || syncStatus.running) {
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
                        text = "点「管理服务器」填写地址、共享名和账户后即可刷新书库。",
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
            SettingsFooter("可以保存多台 SMB 服务器，首页与书库跟随当前选中的服务器；切换不删除其它服务器的书。")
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
                        readingTimeBusy = true
                        readingTimeStatus = null
                        scope.launch {
                            try {
                                val result = library.syncQueue.syncReadingPlanNow(force = true)
                                if (settingsStore.settings == target) {
                                    readingTimeStatus = if (result.success) {
                                        result.message
                                    } else {
                                        "${result.message}（已暂存本机，稍后重试）"
                                    }
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                if (settingsStore.settings == target) {
                                    readingTimeStatus = "同步失败：${error.localizedMessage.orEmpty()}"
                                }
                            } finally {
                                readingTimeBusy = false
                            }
                        }
                    },
                ) { Text(if (readingTimeBusy) "正在同步阅读计划…" else "同步阅读计划") }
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
                val targetUpdate = availableUpdate
                val activeDownload = downloadState
                if (targetUpdate != null || activeDownload !is UpdateChecker.DownloadState.Idle) {
                    HorizontalDivider(
                        modifier = Modifier.padding(start = 16.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val headerText = if (targetUpdate != null) {
                            buildString {
                                append("可用更新：v${targetUpdate.version}（构建 ${targetUpdate.build}）")
                                targetUpdate.sizeBytes?.let { bytes ->
                                    append(" · ${Formatter.formatFileSize(context, bytes)}")
                                }
                            }
                        } else {
                            "软件更新"
                        }
                        Text(
                            text = headerText,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        fun openReleasePage() {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(UpdateChecker.OFFICIAL_RELEASE_PAGE_URL)),
                                )
                            }
                        }
                        when (activeDownload) {
                            is UpdateChecker.DownloadState.Idle -> if (targetUpdate != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = {
                                            if (targetUpdate.canDirectInstall) {
                                                updateChecker.startDownloadAndInstall(targetUpdate)
                                            } else {
                                                openReleasePage()
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = BooksTheme.accent,
                                            contentColor = Color.White,
                                        ),
                                    ) {
                                        Text(
                                            text = if (targetUpdate.canDirectInstall) "一键下载并安装" else "打开发布页",
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    if (targetUpdate.canDirectInstall) {
                                        TextButton(onClick = { openReleasePage() }) {
                                            Text("发布页")
                                        }
                                    }
                                }
                            }
                            is UpdateChecker.DownloadState.Downloading -> {
                                val ratio = activeDownload.progress
                                if (ratio != null) {
                                    LinearProgressIndicator(
                                        progress = { ratio },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = BooksTheme.accent,
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = BooksTheme.accent,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val desc = if (activeDownload.totalBytes > 0L && ratio != null) {
                                        val pct = (ratio * 100f).toInt().coerceIn(0, 100)
                                        "正在下载：${Formatter.formatFileSize(context, activeDownload.downloadedBytes)} / ${Formatter.formatFileSize(context, activeDownload.totalBytes)} ($pct%)"
                                    } else {
                                        "正在下载：${Formatter.formatFileSize(context, activeDownload.downloadedBytes)}"
                                    }
                                    Text(
                                        text = desc,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { updateChecker.cancelDownload() }) {
                                        Text("取消")
                                    }
                                }
                            }
                            is UpdateChecker.DownloadState.Verifying -> {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = BooksTheme.accent,
                                )
                                Text(
                                    text = "正在校验安装包…",
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            is UpdateChecker.DownloadState.NeedsInstallPermission -> {
                                Text(
                                    text = "安装包已下载完成，请先允许安装未知应用；开启后返回本页面将自动安装。",
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(
                                    onClick = { updateChecker.openUnknownSourcesSettings(context) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = BooksTheme.accent,
                                        contentColor = Color.White,
                                    ),
                                ) {
                                    Text("前往授权")
                                }
                            }
                            is UpdateChecker.DownloadState.ReadyToInstall -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "安装包已就绪，点击继续系统安装。",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Button(
                                        onClick = { updateChecker.launchInstallerNow(context) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = BooksTheme.accent,
                                            contentColor = Color.White,
                                        ),
                                    ) {
                                        Text("立即安装")
                                    }
                                }
                            }
                            is UpdateChecker.DownloadState.Failed -> {
                                Text(
                                    text = activeDownload.message,
                                    fontSize = 13.sp,
                                    lineHeight = 18.sp,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (targetUpdate != null && targetUpdate.canDirectInstall) {
                                        Button(
                                            onClick = { updateChecker.startDownloadAndInstall(targetUpdate) },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = BooksTheme.accent,
                                                contentColor = Color.White,
                                            ),
                                        ) {
                                            Text("重试")
                                        }
                                    }
                                    TextButton(onClick = { openReleasePage() }) {
                                        Text("打开发布页")
                                    }
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 16.dp),
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                )
                // 只读展示实际访问的官方地址（不是输入框）：保持透明，同时不提供编辑入口。
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = "软件源（只读）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = UpdateChecker.OFFICIAL_FEED_URL,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "发布页（只读）",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = UpdateChecker.OFFICIAL_RELEASE_PAGE_URL,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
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
            SettingsFooter("开启后每次打开 App 会自动检查（两小时节流），同一版本只自动弹窗一次；发现新版本后可手动一键下载并安装。软件源与发布页为官方地址，不可修改。")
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
                                // AND-P1-10 接线：清缓存后同步把 DONE 下载态退回 IDLE，
                                // 并等删完再刷新用量（否则读到清除前的数字）。
                                library.clearBookCacheNow()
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
    val dismissIme = rememberImeDismiss()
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
            keyboardActions = KeyboardActions(
                onDone = { dismissIme() },
                onGo = { dismissIme() },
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

// MARK: - Server management (secondary screens)

private sealed interface ServerView {
    data object Main : ServerView
    data object Profiles : ServerView
    data class Edit(
        val profile: ServerSettings,
        val password: String,
        val isNew: Boolean = false,
        /** 密文读不出来（Keystore / 密文损坏）：`password` 是空串，但不代表「用户没设过密码」。 */
        val passwordUnavailable: Boolean = false,
    ) : ServerView
    data class Browse(val profile: ServerSettings, val password: String) : ServerView
}

@Composable
private fun ServerProfilesPane(
    settingsStore: ServerSettingsStore,
    activeProfileID: String,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (ServerSettings) -> Unit,
    onActivate: (ServerSettings) -> Unit,
    onDelete: (ServerSettings) -> Unit,
) {
    val profiles = settingsStore.profiles
    var pendingDelete by remember { mutableStateOf<ServerSettings?>(null) }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val pageBackground = if (dark) {
        MaterialTheme.colorScheme.background
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }
    BackHandler(onBack = onBack)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBackground)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BooksTheme.screenPadding)
            .padding(top = 8.dp, bottom = 24.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = "管理服务器",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onAdd) {
                Text("添加", fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.height(12.dp))

        profiles.forEach { profile ->
            val selected = profile.profileID == activeProfileID
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 5.dp)
                    .clickable { onEdit(profile) },
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (dark) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (selected) Icons.Filled.Check else Icons.Filled.Wifi,
                            contentDescription = null,
                            tint = if (selected) BooksTheme.accent else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = profile.displayName,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Text("当前", fontSize = 12.sp, color = BooksTheme.accent)
                        }
                    }
                    Text(
                        text = profile.endpointSummary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Row(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (!selected) {
                            TextButton(onClick = { onActivate(profile) }) {
                                Text("设为当前", fontSize = 13.sp)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        if (profiles.size > 1) {
                            androidx.compose.material3.IconButton(
                                onClick = { pendingDelete = profile },
                            ) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "删除服务器",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        SettingsFooter("当前服务器决定首页与书库显示哪一组书。删除配置只影响本机列表，服务器上的书和阅读记录不会被删除。")
    }

    pendingDelete?.let { profile ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除服务器配置？", fontWeight = FontWeight.Bold) },
            text = {
                Text("将从本机移除「${profile.displayName}」及其密码。服务器上的图书与阅读记录不会被删除。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        onDelete(profile)
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun ServerProfileEditorPane(
    initial: ServerSettings,
    initialPassword: String,
    passwordUnavailable: Boolean,
    isNew: Boolean,
    isActive: Boolean,
    smb: SmbClient,
    onBack: () -> Unit,
    onBrowse: (ServerSettings, String) -> Unit,
    onSave: (ServerSettings, String, Boolean, Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(initial.name) }
    var host by remember { mutableStateOf(initial.host) }
    var portText by remember { mutableStateOf(initial.port.toString()) }
    var share by remember { mutableStateOf(initial.share) }
    var username by remember { mutableStateOf(initial.username) }
    var folderPath by remember { mutableStateOf(initial.folderPath) }
    var secret by remember { mutableStateOf(initialPassword) }
    // 用户是否亲手动过密码框：只有「读不出密文 + 没动过」才不允许覆盖（`AND-P1-15`）。
    var secretTouched by remember { mutableStateOf(false) }
    var makeActive by remember { mutableStateOf(isActive) }
    var isTesting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun draft(): ServerSettings = initial.copy(
        name = name.trim(),
        host = host.trim(),
        port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: 445,
        share = share.trim(),
        username = username.trim(),
        folderPath = SmbClient.normalizePath(folderPath),
    )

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
    BackHandler(onBack = onBack)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBackground)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = BooksTheme.screenPadding)
            .padding(top = 8.dp, bottom = 32.dp),
    ) {
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = if (isNew) "添加服务器" else "服务器详情",
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                enabled = !name.trim().isEmpty(),
                onClick = { onSave(draft(), secret, makeActive, secretTouched) },
            ) {
                Text("保存", fontWeight = FontWeight.SemiBold)
            }
        }

        SettingsSection(title = "名称", cardColor = cardColor, topSpacing = 18.dp) {
            SettingsFieldRow(
                label = "名称",
                value = name,
                onValueChange = { name = it },
                placeholder = "如 书房 NAS",
            )
        }
        SettingsFooter("名称只用于本机区分多台服务器，不影响服务器上的数据。")

        SettingsSection(title = "连接", cardColor = cardColor, topSpacing = 18.dp) {
            SettingsFieldRow(
                label = "地址",
                value = host,
                onValueChange = { host = it; status = null; statusIsError = false },
                placeholder = "如 192.168.1.20",
            )
            FieldDivider()
            SettingsFieldRow(
                label = "端口",
                value = portText,
                onValueChange = { raw ->
                    if (raw.length <= 5 && raw.all { it.isDigit() }) portText = raw
                    status = null
                    statusIsError = false
                },
                placeholder = "445",
                keyboardType = KeyboardType.Number,
            )
            FieldDivider()
            SettingsFieldRow(
                label = "共享名",
                value = share,
                onValueChange = { share = it; status = null; statusIsError = false },
                placeholder = "如 personal_folder",
            )
        }

        SettingsSection(title = "账户", cardColor = cardColor, topSpacing = 18.dp) {
            SettingsFieldRow(
                label = "用户名",
                value = username,
                onValueChange = { username = it; status = null; statusIsError = false },
                placeholder = "如 leo",
            )
            FieldDivider()
            SettingsFieldRow(
                label = "密码",
                value = secret,
                onValueChange = { secret = it; secretTouched = true; status = null; statusIsError = false },
                placeholder = "未设置",
                keyboardType = KeyboardType.Password,
                isPassword = true,
            )
        }
        SettingsFooter("密码保存在 EncryptedSharedPreferences，服务器配置 JSON 里不含密码。")

        SettingsSection(title = "图书文件夹", cardColor = cardColor, topSpacing = 18.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (draft().isConfigured) onBrowse(draft(), secret)
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("当前位置", fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        text = if (folderPath == "/" || folderPath.isBlank()) "共享根目录" else folderPath,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text("浏览…", fontSize = 14.sp, color = BooksTheme.accent)
            }
        }

        SettingsSection(title = "启用", cardColor = cardColor, topSpacing = 18.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "设为当前服务器",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = makeActive,
                    onCheckedChange = { makeActive = it },
                    enabled = draft().isConfigured,
                )
            }
        }
        SettingsFooter("切换当前服务器后，首页与书库显示这台服务器的书；其它服务器的书仍保留在本机，可随时切回。")

        SettingsSection(title = "连接测试", cardColor = cardColor, topSpacing = 18.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = draft().isConfigured && !isTesting) {
                        isTesting = true
                        status = null
                        statusIsError = false
                        scope.launch {
                            try {
                                val entries = smb.list(draft(), secret, draft().normalizedFolderPath())
                                isTesting = false
                                statusIsError = false
                                status = "连接成功，共 ${entries.size} 个文件/文件夹。"
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                // 离开编辑页是取消，不是连接失败；不能把 CancellationException
                                // 显示成「连接失败：StandaloneCoroutine was cancelled」。
                                throw e
                            } catch (e: Exception) {
                                isTesting = false
                                statusIsError = true
                                status = "连接失败：${e.message ?: e.javaClass.simpleName}"
                            }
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
                    Icon(Icons.Filled.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Text(
                    text = if (isTesting) "正在连接…" else "测试连接",
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
            status?.let {
                Text(
                    text = it,
                    fontSize = 13.sp,
                    color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }
}
