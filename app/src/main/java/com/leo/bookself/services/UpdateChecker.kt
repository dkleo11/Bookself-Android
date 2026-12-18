package com.leo.bookself.services

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * 版本 / 构建号比较、一次性提示键、节流判定的纯逻辑。
 * 不依赖 Android framework，JVM 单测直接跑。
 *
 * Android 侧「构建号」是 versionCode（Long），iOS 侧是 CFBundleVersion。
 */
object UpdateLogic {
    /** 「1.2.3」→ [1,2,3]；任一段不是整数就整体判为无法解析。 */
    fun numericParts(raw: String?): List<Long>? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val parts = text.split(".").map { it.toLongOrNull() ?: return null }
        return parts.ifEmpty { null }
    }

    /** 按段数值比较，缺位补 0：「1.0」与「1.0.0」视为相同。 */
    fun compareNumeric(left: List<Long>, right: List<Long>): Int {
        for (index in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(index) { 0L }
            val r = right.getOrElse(index) { 0L }
            if (l != r) return if (l > r) 1 else -1
        }
        return 0
    }

    fun buildNumber(raw: String?): Long? = raw?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()

    /**
     * 是否有更新：先比版本号（跨版本时以版本号为准，避免「旧版本号 + 更大构建号」误报），
     * 版本号相同再比构建号；版本号解析不出来时才只看构建号。
     * 都不可解析一律判「没有新版」——宁可漏提示，也不能误报。
     */
    fun isNewer(
        remoteVersion: String?,
        remoteBuild: String?,
        localVersionName: String?,
        localVersionCode: Long,
    ): Boolean {
        val remote = numericParts(remoteVersion)
        val local = numericParts(localVersionName)
        if (remote != null && local != null) {
            val order = compareNumeric(remote, local)
            if (order != 0) return order > 0
        }
        val build = buildNumber(remoteBuild) ?: return false
        return build > localVersionCode
    }

    /** 一次性提示键：版本号 + 构建号都变才算下一个版本。 */
    fun promptKey(version: String, build: String): String =
        "${version.trim()}/${build.trim()}"

    /** 自动检查节流：开关关闭不检查；从未检查过则检查；间隔内跳过。手动检查不走这里。 */
    fun isDue(lastCheckAtMillis: Long?, nowMillis: Long, autoEnabled: Boolean, intervalMs: Long): Boolean {
        if (!autoEnabled) return false
        if (lastCheckAtMillis == null) return true
        return nowMillis - lastCheckAtMillis >= intervalMs
    }

    /** 检查结论：比本机新 → 提示（同版本已提示过则只记「已提示」），否则已是最新。 */
    sealed class Decision {
        object UpToDate : Decision()
        data class AlreadyNotified(val version: String) : Decision()
        data class Prompt(val version: String, val build: String, val key: String) : Decision()
    }

    fun decide(
        remoteVersion: String?,
        remoteBuild: String?,
        localVersionName: String?,
        localVersionCode: Long,
        promptedKey: String?,
    ): Decision {
        if (!isNewer(remoteVersion, remoteBuild, localVersionName, localVersionCode)) {
            return Decision.UpToDate
        }
        val version = remoteVersion.orEmpty()
        val build = remoteBuild.orEmpty()
        val key = promptKey(version, build)
        return if (key == promptedKey) Decision.AlreadyNotified(version) else Decision.Prompt(version, build, key)
    }

    const val OFFICIAL_DOWNLOAD_PATH_PREFIX = "/dkleo11/Bookself-Android/releases/download/"

    private val TRUSTED_REDIRECT_HOSTS = setOf(
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com",
    )

    private val UNSAFE_FILE_CHARS = Regex("[^A-Za-z0-9._-]")

    /** 校验软件源中的安装包地址：仅允许官方 GitHub Releases 的 HTTPS `.apk` 链接。 */
    fun isTrustedDownloadUrl(raw: String?): Boolean {
        val trimmed = raw?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.host.equals("github.com", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val rawPath = uri.rawPath ?: return false
        if (rawPath.split('/').any { it == ".." || it == "." }) return false
        val path = uri.path ?: return false
        if (!path.startsWith(OFFICIAL_DOWNLOAD_PATH_PREFIX)) return false
        if (!path.endsWith(".apk", ignoreCase = true)) return false
        return true
    }

    /** 校验下载过程中的 HTTP 重定向目标：仅允许官方 GitHub 下载域名且全程 HTTPS。 */
    fun isTrustedRedirectUrl(raw: String?): Boolean {
        val trimmed = raw?.trim().takeIf { !it.isNullOrEmpty() } ?: return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.port != -1 || uri.userInfo != null) return false
        val host = uri.host?.lowercase() ?: return false
        if (host !in TRUSTED_REDIRECT_HOSTS) return false
        if (host == "github.com") return isTrustedDownloadUrl(trimmed)
        return true
    }

    fun apkFileName(version: String, build: String): String {
        val safeVersion = version.trim()
            .replace(UNSAFE_FILE_CHARS, "_")
            .trimStart('.')
            .ifEmpty { "unknown" }
        val safeBuild = build.trim()
            .replace(UNSAFE_FILE_CHARS, "_")
            .trimStart('.')
            .ifEmpty { "0" }
        return "Bookself-$safeVersion-$safeBuild.apk"
    }

    /** APK 本质是 ZIP 包，前 4 字节必须为 ZIP Local File Header（PK\x03\x04）。 */
    fun isValidApkHeader(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    /** 校验已落盘安装包是否完整：存在非空、大小匹配（如源里声明了 size）、且为有效 ZIP/APK 头。 */
    fun validateDownloadedFile(file: File, expectedSizeBytes: Long?): String? {
        if (!file.isFile || file.length() <= 0L) {
            return "安装包文件不存在或为空，请重试。"
        }
        if (expectedSizeBytes != null && expectedSizeBytes > 0L && file.length() != expectedSizeBytes) {
            return "安装包大小校验失败，请重试或前往发布页下载。"
        }
        val header = ByteArray(4)
        val read = runCatching {
            FileInputStream(file).use { input -> input.read(header) }
        }.getOrDefault(-1)
        if (read < 4 || !isValidApkHeader(header)) {
            return "下载的文件不是有效的 APK 安装包，请重试或前往发布页下载。"
        }
        return null
    }
}

/** 平台渠道：iOS 与 Android 的条目在同一份软件源里按各自字段匹配，互不误用。 */
enum class UpdateChannel { IOS, ANDROID }

data class FeedVersion(
    val version: String,
    val build: String,
    val notes: String,
    val downloadUrl: String? = null,
    val sizeBytes: Long? = null,
)

sealed class UpdateFeedError(message: String) : Exception(message) {
    object Unreadable : UpdateFeedError("更新源内容无法解析，请稍后重试。")
    class MissingChannel(identifier: String) :
        UpdateFeedError("更新源里没有 $identifier 的版本信息。")
}

/** 软件源（AltStore source.json 的子集）解析。宽松读取：version / buildVersion / size 可为字符串或数字。 */
object UpdateFeed {
    /** 遍历匹配渠道的所有版本，选出最新的一条（不假设 versions[0] 一定排在最前）。 */
    fun latest(json: String, channel: UpdateChannel, packageName: String): FeedVersion {
        val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: throw UpdateFeedError.Unreadable
        val apps = root["apps"]?.jsonArray ?: throw UpdateFeedError.Unreadable
        for (element in apps) {
            val app = element as? JsonObject ?: continue
            if (!matches(app, channel, packageName)) continue
            val candidates = app["versions"]?.jsonArray
                ?.mapNotNull { it as? JsonObject }
                ?.map { item ->
                    FeedVersion(
                        version = scalar(item["version"]),
                        build = scalar(item["buildVersion"]),
                        notes = (item["localizedDescription"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                        downloadUrl = scalar(item["downloadURL"]).ifBlank { null },
                        sizeBytes = scalar(item["size"]).toLongOrNull()?.takeIf { it > 0L },
                    )
                }
                .orEmpty()
            var best = candidates.firstOrNull() ?: continue
            for (candidate in candidates.drop(1)) {
                val bestBuild = UpdateLogic.buildNumber(best.build) ?: 0L
                if (UpdateLogic.isNewer(candidate.version, candidate.build, best.version, bestBuild)) {
                    best = candidate
                }
            }
            return best
        }
        throw UpdateFeedError.MissingChannel(packageName)
    }

    /**
     * 渠道分开匹配：Android 只认同 androidPackageName（或显式 platform=android 的条目），
     * iOS 只认 bundleIdentifier 且不是 Android 条目 —— 同一个包名两端共存时各取各的版本。
     */
    private fun matches(app: JsonObject, channel: UpdateChannel, packageName: String): Boolean {
        val platform = (app["platform"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        val bundleId = (app["bundleIdentifier"] as? JsonPrimitive)?.contentOrNull
        return when (channel) {
            UpdateChannel.IOS -> platform != "android" && bundleId == packageName
            UpdateChannel.ANDROID -> {
                val androidPackage = (app["androidPackageName"] as? JsonPrimitive)?.contentOrNull
                (androidPackage == packageName) || (platform == "android" && bundleId == packageName)
            }
        }
    }

    private fun scalar(element: JsonElement?): String =
        (element as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    fun parseApps(json: String): List<JsonObject> {
        val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: throw UpdateFeedError.Unreadable
        return root["apps"]?.jsonArray?.mapNotNull { it as? JsonObject }
            ?: throw UpdateFeedError.Unreadable
    }
}

/**
 * 检查更新与一键下载安装：从官方自托管的 AltStore 兼容软件源读取最新版本。
 * 设置 › 软件更新 的「自动检查更新」开启后，App 启动 / 回前台时静默检查；
 * 发现比本机新的版本弹一次窗，同一个版本（versionName + versionCode）只自动提示一次；
 * 用户可随时在弹窗或设置页点击「一键下载并安装」下载官方 APK 并唤起系统安装器。
 *
 * 软件源与发布页地址硬编码为官方地址（与 iOS 端一致），设置里不提供修改入口。
 */
class UpdateChecker(context: Context) {
    companion object {
        /** Android 渠道标识：默认用 applicationId 匹配软件源条目。 */
        const val CHANNEL_PACKAGE = "com.leo.bookself"

        /** 官方软件源（AltStore 兼容 source.json 子集），托管在 Bookself-Android 仓库的 GitHub Pages。 */
        const val OFFICIAL_FEED_URL = "https://dkleo11.github.io/Bookself-Android/source.json"

        /** 官方发布页；一键下载不可用或失败时可由此跳转。 */
        const val OFFICIAL_RELEASE_PAGE_URL = "https://github.com/dkleo11/Bookself-Android/releases/latest"

        /** 自动检查节流：两小时内不重复请求网络；手动检查不受限。 */
        const val AUTO_INTERVAL_MS = 2L * 60 * 60 * 1000

        const val KEY_AUTO = "autoUpdateCheck"
        const val KEY_LAST_CHECK = "updateLastCheckAt"
        const val KEY_PROMPTED = "updatePromptedVersion"
        /**
         * 旧版本（≤1.1.1）遗留的「可编辑软件源 / 发布页」键名。
         * 新版本不再读取，只在 [UpdateChecker] 构造时清除，防止升级后自定义值继续生效。
         */
        internal const val LEGACY_KEY_FEED_URL = "updateFeedUrl"
        internal const val LEGACY_KEY_RELEASE_PAGE_URL = "updateReleasePageUrl"

        private const val MAX_REDIRECTS = 8
        private const val PROGRESS_EMIT_INTERVAL_MS = 100L
        private const val PROGRESS_EMIT_BYTES = 131_072L
    }

    data class Prompt(
        val version: String,
        val build: String,
        val notes: String,
        val downloadUrl: String? = null,
        val sizeBytes: Long? = null,
    ) {
        val key: String get() = UpdateLogic.promptKey(version, build)

        /** 更新弹窗降级跳转地址：恒为官方发布页，调用方无法注入自定义地址。 */
        val releasePageUrl: String get() = OFFICIAL_RELEASE_PAGE_URL

        /** 经官方域名与路径白名单校验的直接安装包地址。 */
        val trustedDownloadUrl: String?
            get() = downloadUrl?.takeIf { UpdateLogic.isTrustedDownloadUrl(it) }

        val canDirectInstall: Boolean get() = trustedDownloadUrl != null
    }

    sealed class DownloadState {
        object Idle : DownloadState()
        data class Downloading(
            val version: String,
            val build: String,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : DownloadState() {
            val progress: Float?
                get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
        }

        data class Verifying(val version: String, val build: String) : DownloadState()
        data class NeedsInstallPermission(
            val version: String,
            val build: String,
            val apkPath: String,
        ) : DownloadState()

        data class ReadyToInstall(
            val version: String,
            val build: String,
            val apkPath: String,
        ) : DownloadState()

        data class Failed(
            val version: String,
            val build: String,
            val message: String,
        ) : DownloadState()
    }

    sealed class ManualResult {
        data class UpToDate(val current: String) : ManualResult()
        data class Prompted(val version: String) : ManualResult()
        data class AlreadyNotified(val version: String) : ManualResult()
        data class Failed(val message: String) : ManualResult()
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadLock = Any()
    private var downloadJob: Job? = null
    private val updatesDir: File get() = File(appContext.cacheDir, "updates")

    init {
        // 旧版本允许用户自定义软件源 / 发布页；升级后残留值一律清掉，避免继续生效。
        clearLegacyUpdateSourcePrefs(prefs)
        downloadScope.launch { cleanupStaleUpdates(onlyExpired = true) }
    }

    private val busy = AtomicBoolean(false)

    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt

    /** 最近发现的可用更新（即便已自动提示过也保留，供设置页随时一键安装）。 */
    private val _latestAvailable = MutableStateFlow<Prompt?>(null)
    val latestAvailable: StateFlow<Prompt?> = _latestAvailable

    /** 安装包下载 / 校验 / 授权 / 安装状态。 */
    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState

    /** 最近一次检查的结论，设置页就地显示。 */
    private val _lastOutcome = MutableStateFlow<String?>(null)
    val lastOutcome: StateFlow<String?> = _lastOutcome

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking

    val autoCheckEnabled: Boolean
        get() = if (!prefs.contains(KEY_AUTO)) true else prefs.getBoolean(KEY_AUTO, true)

    fun setAutoCheckEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    /**
     * 当前生效的软件源：写死为官方地址，设置页不提供修改入口。
     * 旧版本的自定义值已在构造时清除，任何情况下都不会再被读取。
     */
    val feedUrl: String
        get() = OFFICIAL_FEED_URL

    // 发布页没有独立的 checker getter：弹窗「前往下载」统一用 Prompt.releasePageUrl，
    // 避免同一个官方地址出现第二个可被误接回配置的事实来源。

    val versionName: String
        get() = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrNull() ?: "1.0"

    val versionCode: Long
        get() = runCatching {
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        }.getOrDefault(0L)

    val versionText: String get() = "$versionName ($versionCode)"

    fun clearPrompt() {
        _prompt.value = null
    }

    /** 自动检查（启动 / 回前台调用）：开关关闭或处于节流窗口时直接跳过。 */
    suspend fun checkIfDue() {
        if (busy.get()) return
        val last = if (prefs.contains(KEY_LAST_CHECK)) prefs.getLong(KEY_LAST_CHECK, 0L) else null
        if (!UpdateLogic.isDue(last, System.currentTimeMillis(), autoCheckEnabled, AUTO_INTERVAL_MS)) return
        runCheck()
    }

    /** 手动检查（设置页「立即检查更新」）：不受节流限制。 */
    suspend fun checkNow(): ManualResult = runCheck()

    private suspend fun runCheck(): ManualResult {
        if (!busy.compareAndSet(false, true)) {
            return ManualResult.Failed("正在检查更新，请稍候。")
        }
        try {
            val url = feedUrl
            _checking.value = true
            // 先落检查时间再发请求：无论成败，节流窗口都从这次尝试算起。
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            return try {
                val json = withContext(Dispatchers.IO) { fetch(url) }
                val remote = UpdateFeed.latest(json, UpdateChannel.ANDROID, CHANNEL_PACKAGE)
                val promptKeyBefore = prefs.getString(KEY_PROMPTED, null)
                when (val decision = UpdateLogic.decide(
                    remoteVersion = remote.version,
                    remoteBuild = remote.build,
                    localVersionName = versionName,
                    localVersionCode = versionCode,
                    promptedKey = promptKeyBefore,
                )) {
                    is UpdateLogic.Decision.UpToDate -> {
                        _latestAvailable.value = null
                        _lastOutcome.value = "已是最新版本（$versionText）"
                        ManualResult.UpToDate(versionText)
                    }
                    is UpdateLogic.Decision.AlreadyNotified -> {
                        _latestAvailable.value = Prompt(
                            version = remote.version,
                            build = remote.build,
                            notes = remote.notes,
                            downloadUrl = remote.downloadUrl,
                            sizeBytes = remote.sizeBytes,
                        )
                        _lastOutcome.value = "新版本 ${decision.version} 此前已提示过"
                        ManualResult.AlreadyNotified(decision.version)
                    }
                    is UpdateLogic.Decision.Prompt -> {
                        val prompt = Prompt(
                            version = decision.version,
                            build = decision.build,
                            notes = remote.notes,
                            downloadUrl = remote.downloadUrl,
                            sizeBytes = remote.sizeBytes,
                        )
                        // 先落记录再弹窗：同一个版本无论检查多少次都只提示一次。
                        prefs.edit().putString(KEY_PROMPTED, decision.key).apply()
                        _lastOutcome.value = "发现新版本 ${decision.version}（构建 ${decision.build}）"
                        _latestAvailable.value = prompt
                        _prompt.value = prompt
                        ManualResult.Prompted(decision.version)
                    }
                }
            } catch (error: UpdateFeedError) {
                val message = error.message ?: "更新源内容无法解析，请稍后重试。"
                _lastOutcome.value = message
                ManualResult.Failed(message)
            } catch (error: HttpFailure) {
                val message = "更新源返回 HTTP ${error.code}，请稍后重试。"
                _lastOutcome.value = message
                ManualResult.Failed(message)
            } catch (error: CancellationException) {
                // 取消不是网络失败：离开设置页 / 协程收尾时不能把取消写成「检查失败」。
                throw error
            } catch (error: Exception) {
                val message = "暂时无法检查更新，请确认网络后重试。"
                _lastOutcome.value = message
                ManualResult.Failed(message)
            }
        } finally {
            _checking.value = false
            busy.set(false)
        }
    }

    /** 触发一键下载并安装：若同版本 APK 已完整缓存且校验通过，直接唤起安装流程。 */
    fun startDownloadAndInstall(target: Prompt) {
        val downloadUrl = target.trustedDownloadUrl
        if (downloadUrl == null) {
            _downloadState.value = DownloadState.Failed(
                target.version,
                target.build,
                "更新源未提供可信的官方安装包地址，请前往发布页下载。",
            )
            return
        }
        synchronized(downloadLock) {
            if (downloadJob?.isActive == true) return
            downloadJob = downloadScope.launch {
                performDownloadAndInstall(target, downloadUrl)
            }
        }
    }

    fun cancelDownload() {
        synchronized(downloadLock) {
            downloadJob?.cancel()
            downloadJob = null
        }
        _downloadState.value = DownloadState.Idle
    }

    fun resetDownloadState() {
        val current = _downloadState.value
        if (current !is DownloadState.Downloading && current !is DownloadState.Verifying) {
            _downloadState.value = DownloadState.Idle
        }
    }

    /** 从系统「安装未知应用」授权页返回时调用，若已获权限则自动继续拉起系统安装器。 */
    fun resumePendingInstallIfPermitted() {
        val state = _downloadState.value as? DownloadState.NeedsInstallPermission ?: return
        if (!appContext.packageManager.canRequestPackageInstalls()) return
        val file = File(state.apkPath)
        if (!file.isFile) {
            _downloadState.value = DownloadState.Idle
            return
        }
        _downloadState.value = DownloadState.ReadyToInstall(state.version, state.build, file.absolutePath)
        launchApkInstaller(appContext, file)
    }

    fun openUnknownSourcesSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun launchInstallerNow(context: Context) {
        val (version, build, apkPath) = when (val state = _downloadState.value) {
            is DownloadState.ReadyToInstall -> Triple(state.version, state.build, state.apkPath)
            is DownloadState.NeedsInstallPermission -> Triple(state.version, state.build, state.apkPath)
            else -> return
        }
        val file = File(apkPath)
        if (!file.isFile) {
            _downloadState.value = DownloadState.Failed(version, build, "安装包缓存已被清理，请重新下载。")
            return
        }
        if (!appContext.packageManager.canRequestPackageInstalls()) {
            _downloadState.value = DownloadState.NeedsInstallPermission(version, build, apkPath)
            openUnknownSourcesSettings(context)
            return
        }
        _downloadState.value = DownloadState.ReadyToInstall(version, build, apkPath)
        launchApkInstaller(context, file)
    }

    private suspend fun performDownloadAndInstall(target: Prompt, url: String) {
        updatesDir.mkdirs()
        val fileName = UpdateLogic.apkFileName(target.version, target.build)
        val finalFile = File(updatesDir, fileName)
        val partFile = File(updatesDir, "$fileName.part")

        if (finalFile.isFile &&
            UpdateLogic.validateDownloadedFile(finalFile, target.sizeBytes) == null &&
            verifyApkPackage(finalFile) == null
        ) {
            launchInstallerOrRequestPermission(finalFile, target.version, target.build)
            return
        }

        cleanupStaleUpdates(onlyExpired = false)
        _downloadState.value = DownloadState.Downloading(
            version = target.version,
            build = target.build,
            downloadedBytes = 0L,
            totalBytes = target.sizeBytes ?: -1L,
        )

        try {
            downloadApk(url, partFile, target.sizeBytes) { downloaded, total ->
                _downloadState.value = DownloadState.Downloading(
                    version = target.version,
                    build = target.build,
                    downloadedBytes = downloaded,
                    totalBytes = total,
                )
            }
            _downloadState.value = DownloadState.Verifying(target.version, target.build)
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            val fileError = UpdateLogic.validateDownloadedFile(finalFile, target.sizeBytes)
                ?: verifyApkPackage(finalFile)
            if (fileError != null) {
                finalFile.delete()
                _downloadState.value = DownloadState.Failed(target.version, target.build, fileError)
                return
            }
            launchInstallerOrRequestPermission(finalFile, target.version, target.build)
        } catch (error: CancellationException) {
            partFile.delete()
            _downloadState.value = DownloadState.Idle
            throw error
        } catch (error: HttpFailure) {
            partFile.delete()
            _downloadState.value = DownloadState.Failed(
                target.version,
                target.build,
                "下载失败（HTTP ${error.code}），请稍后重试或前往发布页下载。",
            )
        } catch (error: SecurityException) {
            partFile.delete()
            _downloadState.value = DownloadState.Failed(
                target.version,
                target.build,
                error.message ?: "下载地址校验失败，请前往发布页下载。",
            )
        } catch (error: Exception) {
            partFile.delete()
            _downloadState.value = DownloadState.Failed(
                target.version,
                target.build,
                "下载失败，请检查网络连接后重试。",
            )
        } finally {
            val currentJob = coroutineContext[Job]
            synchronized(downloadLock) {
                if (downloadJob == currentJob) {
                    downloadJob = null
                }
            }
        }
    }

    private suspend fun downloadApk(
        initialUrl: String,
        destination: File,
        expectedSizeBytes: Long?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) {
        var currentUrl = initialUrl
        var connection: HttpURLConnection? = null
        try {
            for (hop in 0..MAX_REDIRECTS) {
                coroutineContext.ensureActive()
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    requestMethod = "GET"
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location").orEmpty()
                    conn.disconnect()
                    if (location.isBlank() || hop == MAX_REDIRECTS) {
                        throw HttpFailure(code)
                    }
                    val resolved = URL(URL(currentUrl), location).toString()
                    if (!UpdateLogic.isTrustedRedirectUrl(resolved)) {
                        throw SecurityException("下载地址重定向至非官方域名，已中止下载。")
                    }
                    currentUrl = resolved
                    continue
                }
                if (code !in 200..299) {
                    conn.disconnect()
                    throw HttpFailure(code)
                }
                connection = conn
                break
            }
            val activeConn = connection ?: throw HttpFailure(310)
            val totalBytes = activeConn.contentLengthLong.takeIf { it > 0L } ?: expectedSizeBytes ?: -1L
            var downloaded = 0L
            var lastEmitAt = 0L
            var lastEmitBytes = 0L
            val buffer = ByteArray(32 * 1024)
            activeConn.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitAt >= PROGRESS_EMIT_INTERVAL_MS ||
                            downloaded - lastEmitBytes >= PROGRESS_EMIT_BYTES
                        ) {
                            lastEmitAt = now
                            lastEmitBytes = downloaded
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.fd.sync()
                }
            }
            onProgress(downloaded, totalBytes)
        } finally {
            connection?.disconnect()
        }
    }

    private fun verifyApkPackage(apkFile: File): String? {
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        }.getOrNull() ?: return "安装包已损坏或无法解析，请重新下载。"
        if (info.packageName != appContext.packageName) {
            return "安装包应用标识不匹配，已拒绝安装。"
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val localCode = versionCode
        if (localCode > 0L && archiveCode < localCode) {
            return "安装包版本低于当前已安装版本，已取消安装。"
        }
        return null
    }

    private fun launchInstallerOrRequestPermission(apkFile: File, version: String, build: String) {
        if (!appContext.packageManager.canRequestPackageInstalls()) {
            _downloadState.value = DownloadState.NeedsInstallPermission(version, build, apkFile.absolutePath)
            return
        }
        _downloadState.value = DownloadState.ReadyToInstall(version, build, apkFile.absolutePath)
        launchApkInstaller(appContext, apkFile)
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${appContext.packageName}.fileprovider", apkFile)
        }.getOrNull()
        if (uri == null) {
            val current = _downloadState.value
            val ver = (current as? DownloadState.ReadyToInstall)?.version.orEmpty()
            val bld = (current as? DownloadState.ReadyToInstall)?.build.orEmpty()
            _downloadState.value = DownloadState.Failed(ver, bld, "无法生成安装包访问权限，请前往发布页下载。")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            val current = _downloadState.value
            val ver = (current as? DownloadState.ReadyToInstall)?.version.orEmpty()
            val bld = (current as? DownloadState.ReadyToInstall)?.build.orEmpty()
            _downloadState.value = DownloadState.Failed(ver, bld, "无法唤起系统安装器，请前往发布页手动安装。")
        }
    }

    private fun cleanupStaleUpdates(onlyExpired: Boolean) {
        val dir = updatesDir
        if (!dir.isDirectory) return
        val localCode = versionCode
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name.endsWith(".part")) {
                file.delete()
                return@forEach
            }
            if (!onlyExpired) {
                file.delete()
                return@forEach
            }
            val info = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.packageManager.getPackageArchiveInfo(
                        file.absolutePath,
                        PackageManager.PackageInfoFlags.of(0L),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    appContext.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
                }
            }.getOrNull()
            val archiveCode = info?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode
                else @Suppress("DEPRECATION") it.versionCode.toLong()
            }
            if (info == null || archiveCode == null || (localCode > 0L && archiveCode <= localCode)) {
                file.delete()
            }
        }
    }

    class HttpFailure(val code: Int) : Exception("HTTP $code")

    private fun fetch(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            requestMethod = "GET"
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw HttpFailure(code)
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * 清除旧版本（≤1.1.1）遗留的「可编辑软件源 / 发布页」prefs 键，并迁移旧的 opt-out 意图。
 *
 * 旧版本里「显式清空软件源」表示用户不想请求任何更新源。新版本地址写死为官方常量，
 * 因此升级时把「旧源存在且为空」翻译成关闭自动检查（KEY_AUTO=false），避免升级后
 * 反而开始请求官方源；旧源存在且非空（自定义地址已作废）时只删键，自动检查保持原值；
 * 两个旧键都不存在时直接返回，不创建 Editor。抽成顶层函数便于单测直接验证。
 */
internal fun clearLegacyUpdateSourcePrefs(prefs: SharedPreferences) {
    if (!prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL) &&
        !prefs.contains(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL)
    ) {
        return
    }
    val legacyFeed = prefs.getString(UpdateChecker.LEGACY_KEY_FEED_URL, null)
    val optedOut = prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL) &&
        legacyFeed?.trim().isNullOrEmpty()
    // 单次 Editor：先按迁移结论写 KEY_AUTO（只写 false，不覆盖用户的其它取值），再删旧键。
    prefs.edit()
        .apply { if (optedOut) putBoolean(UpdateChecker.KEY_AUTO, false) }
        .remove(UpdateChecker.LEGACY_KEY_FEED_URL)
        .remove(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL)
        .apply()
}
