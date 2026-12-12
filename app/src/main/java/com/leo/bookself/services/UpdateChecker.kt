package com.leo.bookself.services

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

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
}

/** 平台渠道：iOS 与 Android 的条目在同一份软件源里按各自字段匹配，互不误用。 */
enum class UpdateChannel { IOS, ANDROID }

data class FeedVersion(val version: String, val build: String, val notes: String)

sealed class UpdateFeedError(message: String) : Exception(message) {
    object Unreadable : UpdateFeedError("更新源内容无法解析，请稍后重试。")
    class MissingChannel(identifier: String) :
        UpdateFeedError("更新源里没有 $identifier 的版本信息。")
}

/** 软件源（AltStore source.json 的子集）解析。宽松读取：version / buildVersion 可为字符串或数字。 */
object UpdateFeed {
    /** AltStore 约定 versions[0] 是最新版。 */
    fun latest(json: String, channel: UpdateChannel, packageName: String): FeedVersion {
        val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: throw UpdateFeedError.Unreadable
        val apps = root["apps"]?.jsonArray ?: throw UpdateFeedError.Unreadable
        for (element in apps) {
            val app = element as? JsonObject ?: continue
            if (!matches(app, channel, packageName)) continue
            val first = app["versions"]?.jsonArray?.firstOrNull() as? JsonObject ?: continue
            return FeedVersion(
                version = scalar(first["version"]),
                build = scalar(first["buildVersion"]),
                notes = (first["localizedDescription"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
            )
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
 * 检查更新：从官方自托管的 AltStore 兼容软件源读取最新版本。
 * 设置 › 软件更新 的「自动检查更新」开启后，App 启动 / 回前台时静默检查；
 * 发现比本机新的版本弹一次窗，同一个版本（versionName + versionCode）只提示一次。
 * 只提示，不下载、不安装。
 *
 * 软件源与发布页地址硬编码为官方地址（与 iOS 端一致），设置里不提供修改入口。
 */
class UpdateChecker(context: Context) {
    companion object {
        /** Android 渠道标识：默认用 applicationId 匹配软件源条目。 */
        const val CHANNEL_PACKAGE = "com.leo.bookself"

        /** 官方软件源（AltStore 兼容 source.json 子集），托管在 Bookself-Android 仓库的 GitHub Pages。 */
        const val OFFICIAL_FEED_URL = "https://dkleo11.github.io/Bookself-Android/source.json"

        /** 官方发布页；更新弹窗的「前往下载」跳这里。 */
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
    }

    data class Prompt(
        val version: String,
        val build: String,
        val notes: String,
    ) {
        val key: String get() = UpdateLogic.promptKey(version, build)

        /** 更新弹窗「前往下载」的跳转地址：恒为官方发布页，调用方无法注入自定义地址。 */
        val releasePageUrl: String get() = OFFICIAL_RELEASE_PAGE_URL
    }

    sealed class ManualResult {
        data class UpToDate(val current: String) : ManualResult()
        data class Prompted(val version: String) : ManualResult()
        data class AlreadyNotified(val version: String) : ManualResult()
        data class Failed(val message: String) : ManualResult()
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("bookself", Context.MODE_PRIVATE)

    init {
        // 旧版本允许用户自定义软件源 / 发布页；升级后残留值一律清掉，避免继续生效。
        clearLegacyUpdateSourcePrefs(prefs)
    }

    private val busy = AtomicBoolean(false)

    private val _prompt = MutableStateFlow<Prompt?>(null)
    val prompt: StateFlow<Prompt?> = _prompt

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
                        _lastOutcome.value = "已是最新版本（$versionText）"
                        ManualResult.UpToDate(versionText)
                    }
                    is UpdateLogic.Decision.AlreadyNotified -> {
                        _lastOutcome.value = "新版本 ${decision.version} 此前已提示过"
                        ManualResult.AlreadyNotified(decision.version)
                    }
                    is UpdateLogic.Decision.Prompt -> {
                        // 先落记录再弹窗：同一个版本无论检查多少次都只提示一次。
                        prefs.edit().putString(KEY_PROMPTED, decision.key).apply()
                        _lastOutcome.value = "发现新版本 ${decision.version}（构建 ${decision.build}）"
                        _prompt.value = Prompt(decision.version, decision.build, remote.notes)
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
            } catch (error: kotlinx.coroutines.CancellationException) {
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
