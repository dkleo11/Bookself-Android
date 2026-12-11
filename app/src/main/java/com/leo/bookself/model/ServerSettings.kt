package com.leo.bookself.model

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.leo.bookself.data.serverIdentityFor
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Home-server connection + local cache preferences. Mirrors iOS `ServerSettings`. */
@Serializable
data class ServerSettings(
    /** Stable profile id; the pre-multi-profile config migrates to [LEGACY_PROFILE_ID]. */
    var profileID: String = "",
    /** User-visible name ("书房 NAS"). Empty falls back to [displayName]. */
    var name: String = "",
    var host: String = "",
    var port: Int = 445,
    var share: String = "",
    var username: String = "",
    /** Directory inside the share that holds the books. "/" means share root. */
    var folderPath: String = "/",
    var cacheLimitBytes: Long = CacheLimitOption.DEFAULT.bytes,
) {
    val isConfigured: Boolean
        get() = host.trim().isNotEmpty() && share.trim().isNotEmpty() && username.trim().isNotEmpty()

    val serverURLText: String
        get() = if (port == 445) "smb://$host/$share" else "smb://$host:$port/$share"

    val folderDisplay: String
        get() = if (folderPath.isEmpty() || folderPath == "/") "共享根目录" else folderPath

    /** 主屏只显示名称；没有自定义名称时退回共享名 /「家庭服务器」。 */
    val displayName: String
        get() = name.trim().ifEmpty {
            share.trim().ifEmpty { "家庭服务器" }
        }

    /** 书库左上角选择器的主文案：自定义名称优先；未命名时回退服务器地址。 */
    val selectorTitle: String
        get() = name.trim().ifEmpty { serverURLText }

    /** 一行地址说明，绝不包含用户名或密码。 */
    val endpointSummary: String
        get() = if (!isConfigured) "尚未配置" else "$serverURLText · $folderDisplay"

    fun normalizedFolderPath(): String {
        val trimmed = folderPath.trim().trim('/')
        return if (trimmed.isEmpty()) "/" else "/$trimmed"
    }

    companion object {
        const val LEGACY_PROFILE_ID = "legacy"
    }
}

/**
 * 作者栏的来源名：本机书 → 「本机」；服务器书按 [Book.remoteShelfIdentity]
 * 匹配 profile 的显示名（如「家庭服务器」「书房 NAS」）；匹配不到（旧数据没有
 * 身份、或这台服务器已被删除）→ 「服务器」。
 *
 * 纯函数，便于单测；UI 走 [ServerSettingsStore.sourceNameFor]。
 */
fun bookSourceName(book: Book, profiles: List<ServerSettings>): String {
    if (book.originResolved != BookOrigin.server) return "本机"
    val identity = book.remoteShelfIdentity?.takeIf { it.isNotBlank() } ?: return "服务器"
    return profiles.firstOrNull { serverIdentityFor(it) == identity }?.displayName ?: "服务器"
}

/**
 * 详情页「位置」一行：本机书 → 「本机」；服务器书按 [Book.remoteShelfIdentity]
 * 匹配 profile 的显示名（如「家庭服务器」「书房 NAS」），匹配不到（旧数据没有
 * 身份、或这台服务器已被删除）→ 「服务器」；连 [Book.origin] 都没记录（既不是
 * 本机也不是服务器）→ 「—」，不猜一个看起来合理的位置。
 *
 * 与作者栏 [bookSourceName] 共用同一套身份匹配；纯函数，便于单测。
 */
fun bookLocationName(book: Book, profiles: List<ServerSettings>): String {
    val origin = book.origin ?: return "—"
    if (origin == BookOrigin.local) return "本机"
    val identity = book.remoteShelfIdentity?.takeIf { it.isNotBlank() } ?: return "服务器"
    return profiles.firstOrNull { serverIdentityFor(it) == identity }?.displayName ?: "服务器"
}

object CacheLimitOption {
    data class Option(val bytes: Long, val label: String)
    val ALL = listOf(
        Option(10L * 1024 * 1024, "10 MB"),
        Option(50L * 1024 * 1024, "50 MB"),
        Option(100L * 1024 * 1024, "100 MB"),
        Option(300L * 1024 * 1024, "300 MB"),
        Option(500L * 1024 * 1024, "500 MB"),
        Option(1024L * 1024 * 1024, "1 GB"),
        Option(1536L * 1024 * 1024, "1.5 GB"),
        Option(2048L * 1024 * 1024, "2 GB"),
    )
    val DEFAULT = ALL[3]

    fun labelFor(bytes: Long): String =
        ALL.firstOrNull { it.bytes == bytes }?.label ?: "${bytes / 1024 / 1024} MB"
}

/**
 * 多服务器配置仓库：`profiles` 多套共存，`settings` 指向当前服务器。
 *
 * - 老的单配置（`bookself.serverSettings`）自动迁成第一条（固定 id `legacy`），
 *   host/share/folder 不变，所以服务器身份、书 id、缓存 key 与侧车记录都不变。
 * - 密码按 profile 分区存 EncryptedSharedPreferences；老密码会复制到新键。
 * - 仍然写一份老 `settings` 键，兼容 `BookCache` 与旧版本。
 */
class ServerSettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val listSerializer = ListSerializer(ServerSettings.serializer())

    private val securePrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "bookself_secure",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private var cache: MutableList<ServerSettings>? = null
    private var cachedActiveID: String? = null

    /** 全部服务器配置（副本）。 */
    val profiles: List<ServerSettings>
        get() = ensureLoaded().toList()

    val activeProfileID: String
        get() {
            ensureLoaded()
            return cachedActiveID.orEmpty()
        }

    /** 当前服务器的配置。写入即更新当前 profile 并持久化。 */
    var settings: ServerSettings
        get() {
            val list = ensureLoaded()
            val active = cachedActiveID
            return list.firstOrNull { it.profileID == active } ?: list.firstOrNull() ?: ServerSettings()
        }
        set(value) {
            var next = value
            if (next.profileID.isBlank()) {
                next = next.copy(profileID = activeProfileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID })
            }
            val list = ensureLoaded()
            val index = list.indexOfFirst { it.profileID == next.profileID }
            if (index >= 0) list[index] = next else list.add(next)
            if (cachedActiveID.isNullOrBlank() || cachedActiveID == next.profileID) {
                setActive(next.profileID)
                writeLegacyActive(next)
            }
            persistProfiles(list)
            onChanged?.invoke(next)
        }

    var onChanged: ((ServerSettings) -> Unit)? = null

    fun profile(id: String): ServerSettings? = ensureLoaded().firstOrNull { it.profileID == id }

    /** 切换当前服务器；不自动刷新书库，调用方负责触发。 */
    fun activate(id: String) {
        val list = ensureLoaded()
        if (list.none { it.profileID == id }) return
        if (cachedActiveID == id) return
        setActive(id)
        writeLegacyActive(profile(id) ?: return)
        onChanged?.invoke(settings)
    }

    /** 新增一台服务器（未配置），不自动切换当前服务器。 */
    fun addProfile(name: String? = null): ServerSettings {
        val list = ensureLoaded()
        val profile = ServerSettings().copy(
            profileID = java.util.UUID.randomUUID().toString(),
            name = name?.trim().orEmpty().ifEmpty { "服务器 ${list.size + 1}" },
            cacheLimitBytes = settings.cacheLimitBytes,
        )
        list.add(profile)
        persistProfiles(list)
        return profile
    }

    /** 编辑页保存：替换整条配置。 */
    fun updateProfile(profile: ServerSettings) {
        val list = ensureLoaded()
        val index = list.indexOfFirst { it.profileID == profile.profileID }
        if (index < 0) return
        list[index] = profile
        if (cachedActiveID == profile.profileID) {
            writeLegacyActive(profile)
            onChanged?.invoke(profile)
        }
        persistProfiles(list)
    }

    fun deleteProfile(id: String) {
        val list = ensureLoaded()
        if (list.size <= 1) return
        list.removeAll { it.profileID == id }
        if (cachedActiveID == id) {
            val next = list.first()
            setActive(next.profileID)
            writeLegacyActive(next)
            onChanged?.invoke(next)
        }
        persistProfiles(list)
        securePrefs.edit().remove(passwordKey(id)).apply()
        if (id == ServerSettings.LEGACY_PROFILE_ID) {
            securePrefs.edit().remove(KEY_LEGACY_PASSWORD).apply()
        }
    }

    /** 作者栏的来源名（「本机」/ profile 显示名 / 「服务器」），按书的服务器身份匹配。 */
    fun sourceNameFor(book: Book): String = bookSourceName(book, profiles)

    // ---------------------------------------------------------------- password

    var password: String
        get() = passwordFor(settings)
        set(value) = setPassword(value, settings)

    fun passwordFor(profile: ServerSettings): String {
        val scoped = securePrefs.getString(passwordKey(profile.profileID), "") ?: ""
        if (scoped.isNotEmpty()) return scoped
        if (profile.profileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID } == ServerSettings.LEGACY_PROFILE_ID) {
            return securePrefs.getString(KEY_LEGACY_PASSWORD, "") ?: ""
        }
        return ""
    }

    fun setPassword(value: String, profile: ServerSettings) {
        val id = profile.profileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID }
        securePrefs.edit().putString(passwordKey(id), value).apply()
        if (id == ServerSettings.LEGACY_PROFILE_ID) {
            // 兼容仍读老键的 BookCache / 旧版本。
            securePrefs.edit().putString(KEY_LEGACY_PASSWORD, value).apply()
        }
        onChanged?.invoke(settings)
    }

    // ------------------------------------------------------------ persistence

    @Synchronized
    private fun ensureLoaded(): MutableList<ServerSettings> {
        cache?.let { return it }
        var list: MutableList<ServerSettings> = decodeProfiles()?.toMutableList() ?: mutableListOf()
        if (list.isEmpty()) {
            var legacy = decodeLegacy() ?: ServerSettings()
            legacy = legacy.copy(
                profileID = ServerSettings.LEGACY_PROFILE_ID,
                name = legacy.name.trim().ifEmpty { "家庭服务器" },
            )
            list = mutableListOf(legacy)
            val storedLegacy = securePrefs.getString(KEY_LEGACY_PASSWORD, "") ?: ""
            if (storedLegacy.isNotEmpty() &&
                (securePrefs.getString(passwordKey(legacy.profileID), "") ?: "").isEmpty()
            ) {
                securePrefs.edit().putString(passwordKey(legacy.profileID), storedLegacy).apply()
            }
            persistProfiles(list)
            setActive(legacy.profileID)
            writeLegacyActive(legacy)
        }
        cache = list
        if (cachedActiveID == null) {
            val stored = prefs.getString(KEY_ACTIVE_PROFILE, null)
            cachedActiveID = stored?.takeIf { id -> list.any { it.profileID == id } }
                ?: list.first().profileID
            prefs.edit().putString(KEY_ACTIVE_PROFILE, cachedActiveID).apply()
        }
        return list
    }

    private fun decodeProfiles(): List<ServerSettings>? {
        val raw = prefs.getString(KEY_PROFILES, null) ?: return null
        return runCatching { json.decodeFromString(listSerializer, raw) }.getOrNull()
    }

    private fun decodeLegacy(): ServerSettings? {
        val raw = prefs.getString(KEY_LEGACY_SETTINGS, null) ?: return null
        return runCatching { json.decodeFromString(ServerSettings.serializer(), raw) }.getOrNull()
    }

    private fun persistProfiles(list: List<ServerSettings>) {
        prefs.edit().putString(KEY_PROFILES, json.encodeToString(listSerializer, list)).apply()
    }

    private fun setActive(id: String) {
        cachedActiveID = id
        prefs.edit().putString(KEY_ACTIVE_PROFILE, id).apply()
    }

    /** BookCache / 旧版本读的仍是老单配置键。 */
    private fun writeLegacyActive(value: ServerSettings) {
        prefs.edit().putString(KEY_LEGACY_SETTINGS, json.encodeToString(ServerSettings.serializer(), value)).apply()
    }

    private fun passwordKey(profileID: String): String =
        "bookself.smbPassword.${profileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID }}"

    companion object {
        private const val KEY_PROFILES = "bookself.serverProfiles"
        private const val KEY_ACTIVE_PROFILE = "bookself.activeServerProfileID"
        private const val KEY_LEGACY_SETTINGS = "bookself.serverSettings"
        private const val KEY_LEGACY_PASSWORD = "bookself.smbPassword"
    }
}
