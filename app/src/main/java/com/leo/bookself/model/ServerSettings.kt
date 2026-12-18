package com.leo.bookself.model

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * 加密字符串存储端口（只存服务器密码）。
 *
 * 读 / 写都可能抛异常：换机恢复、Keystore 主密钥损坏、系统安全存储不可用时，
 * 密文还在却解不开（`AEADBadTagException` / `GeneralSecurityException`）。
 * 调用方必须区分「根本没设过密码」与「读不出来」——见 [ServerSettingsStore.readPassword]。
 */
internal interface SecureStringStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)

    /** 丢弃损坏的加密存储（含密文文件），下次访问重建一份空存储。 */
    fun reset() = Unit
}

/** [SecureStringStore] 的 `EncryptedSharedPreferences` 实现。 */
internal class EncryptedSecureStringStore(private val context: Context) : SecureStringStore {
    private var cached: SharedPreferences? = null

    private fun open(): SharedPreferences = synchronized(this) {
        cached ?: run {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                SECURE_PREF_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            ).also { cached = it }
        }
    }

    override fun get(key: String): String? = open().getString(key, null)

    override fun put(key: String, value: String) {
        open().edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        open().edit().remove(key).apply()
    }

    /**
     * 密钥失配后重建：旧密文已不可能解开，删掉整份偏好让下一次访问重新生成
     * （与 `AND-P0-01` 的「安全重建损坏密钥文件」同一件事）。
     */
    override fun reset() {
        synchronized(this) { cached = null }
        runCatching { context.deleteSharedPreferences(SECURE_PREF_NAME) }
    }

    companion object {
        const val SECURE_PREF_NAME = "bookself_secure"
    }
}

/**
 * 密码读取结果。[unavailable] 为 true 表示**加密存储读不出来**，不是「用户没设过密码」：
 * 此时 [value] 一定是空串，但调用方不得据此把空密码写回去（`AND-P1-15`）。
 */
data class SecurePassword(val value: String, val unavailable: Boolean = false)

/**
 * 多服务器配置仓库：`profiles` 多套共存，`settings` 指向当前服务器。
 *
 * - 老的单配置（`bookself.serverSettings`）自动迁成第一条（固定 id `legacy`），
 *   host/share/folder 不变，所以服务器身份、书 id、缓存 key 与侧车记录都不变。
 * - 密码按 profile 分区存 EncryptedSharedPreferences；老密码会复制到新键。
 * - 仍然写一份老 `settings` 键，兼容 `BookCache` 与旧版本。
 */
class ServerSettingsStore internal constructor(
    private val prefs: SharedPreferences,
    private val secure: SecureStringStore,
) {
    /** App 入口：普通配置走 `bookself`，密码走 EncryptedSharedPreferences。 */
    constructor(context: Context) : this(
        prefs = context.getSharedPreferences(LEGACY_PREF_FILE, Context.MODE_PRIVATE),
        secure = EncryptedSecureStringStore(context),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val listSerializer = ListSerializer(ServerSettings.serializer())

    private var cache: MutableList<ServerSettings>? = null
    private var cachedActiveID: String? = null

    /** 最近一次加解密失败的原始异常（只作诊断用，不参与业务逻辑）。 */
    @Volatile
    var lastSecureError: Throwable? = null
        private set

    private val _revision = MutableStateFlow(0)

    /**
     * 配置代数（`AND-P2-06`）：任何一次真实写入（改当前配置、新增 / 编辑 / 删除 / 切换
     * 服务器、写密码）后 +1。设置页订阅它刷新界面，替掉原来 800ms 一轮的无限轮询。
     */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private fun bumpRevision() {
        _revision.value = _revision.value + 1
    }

    /** 全部服务器配置（副本）。 */
    val profiles: List<ServerSettings>
        @Synchronized get() = ensureLoaded().toList()

    val activeProfileID: String
        @Synchronized get() {
            ensureLoaded()
            return cachedActiveID.orEmpty()
        }

    /** 当前服务器的配置。写入即更新当前 profile 并持久化。 */
    var settings: ServerSettings
        @Synchronized get() {
            val list = ensureLoaded()
            val active = cachedActiveID
            return list.firstOrNull { it.profileID == active } ?: list.firstOrNull() ?: ServerSettings()
        }
        @Synchronized set(value) {
            val list = ensureLoaded()
            var next = value
            if (next.profileID.isBlank()) {
                next = next.copy(profileID = cachedActiveID ?: ServerSettings.LEGACY_PROFILE_ID)
            }
            val index = list.indexOfFirst { it.profileID == next.profileID }
            if (index >= 0) list[index] = next else list.add(next)
            if (cachedActiveID.isNullOrBlank() || cachedActiveID == next.profileID) {
                setActive(next.profileID)
                writeLegacyActive(next)
            }
            persistProfiles(list)
            onChanged?.invoke(next)
            bumpRevision()
        }

    var onChanged: ((ServerSettings) -> Unit)? = null

    @Synchronized
    fun profile(id: String): ServerSettings? = ensureLoaded().firstOrNull { it.profileID == id }

    /** 切换当前服务器；不自动刷新书库，调用方负责触发。 */
    @Synchronized
    fun activate(id: String) {
        val list = ensureLoaded()
        if (list.none { it.profileID == id }) return
        if (cachedActiveID == id) return
        setActive(id)
        writeLegacyActive(list.first { it.profileID == id })
        onChanged?.invoke(settings)
        bumpRevision()
    }

    /** 新增一台服务器（未配置），不自动切换当前服务器。 */
    @Synchronized
    fun addProfile(name: String? = null): ServerSettings {
        val list = ensureLoaded()
        val profile = ServerSettings().copy(
            profileID = java.util.UUID.randomUUID().toString(),
            name = name?.trim().orEmpty().ifEmpty { "服务器 ${list.size + 1}" },
            cacheLimitBytes = settings.cacheLimitBytes,
        )
        list.add(profile)
        persistProfiles(list)
        bumpRevision()
        return profile
    }

    /** 编辑页保存：替换整条配置。 */
    @Synchronized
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
        bumpRevision()
    }

    /** 删除一台服务器；至少保留一台。 */
    @Synchronized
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
        runCatching {
            secure.remove(passwordKey(id))
            if (id == ServerSettings.LEGACY_PROFILE_ID) secure.remove(KEY_LEGACY_PASSWORD)
        }.onFailure { lastSecureError = it }
        bumpRevision()
    }

    /** 作者栏的来源名（「本机」/ profile 显示名 / 「服务器」），按书的服务器身份匹配。 */
    fun sourceNameFor(book: Book): String = bookSourceName(book, profiles)

    // ---------------------------------------------------------------- password

    var password: String
        @Synchronized get() = passwordFor(settings)
        @Synchronized set(value) = setPassword(value, settings)

    /**
     * 读密码，并把「没设过密码」与「密文解不开」分开告诉调用方（`AND-P0-01` / `AND-P1-15`）。
     *
     * 以前这里直接访问 `EncryptedSharedPreferences`：换机恢复、Keystore 主密钥失效时
     * `getString` 会抛 `AEADBadTagException`，在设置页 / 同步线程上直接崩。
     */
    @Synchronized
    fun readPassword(profile: ServerSettings): SecurePassword {
        return try {
            val scoped = secure.get(passwordKey(profile.profileID)) ?: ""
            if (scoped.isNotEmpty()) {
                SecurePassword(scoped)
            } else if (isLegacyProfile(profile)) {
                SecurePassword(secure.get(KEY_LEGACY_PASSWORD) ?: "")
            } else {
                SecurePassword("")
            }
        } catch (e: Exception) {
            // 解不开就不给密码，但明确标记 unavailable：调用方不能把空串当「用户清空」写回。
            lastSecureError = e
            SecurePassword("", unavailable = true)
        }
    }

    fun passwordFor(profile: ServerSettings): String = readPassword(profile).value

    /**
     * 写密码。加密存储不可用时先重建一次（旧密文反正解不开），仍失败就只记录错误，
     * 绝不把异常抛到 UI / 同步线程上（`AND-P0-01`）。
     */
    @Synchronized
    fun setPassword(value: String, profile: ServerSettings) {
        val id = profile.profileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID }
        val keys = buildList {
            add(passwordKey(id))
            // 兼容仍读老键的 BookCache / 旧版本。
            if (id == ServerSettings.LEGACY_PROFILE_ID) add(KEY_LEGACY_PASSWORD)
        }
        repeat(2) { attempt ->
            try {
                keys.forEach { secure.put(it, value) }
                lastSecureError = null
                onChanged?.invoke(settings)
                return
            } catch (e: Exception) {
                lastSecureError = e
                if (attempt == 0) runCatching { secure.reset() }
            }
        }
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
            // 老密码复制到新键：加密存储不可用时静默跳过（首次加载不该因此崩）。
            runCatching {
                val storedLegacy = secure.get(KEY_LEGACY_PASSWORD) ?: ""
                if (storedLegacy.isNotEmpty() &&
                    (secure.get(passwordKey(legacy.profileID)) ?: "").isEmpty()
                ) {
                    secure.put(passwordKey(legacy.profileID), storedLegacy)
                }
            }.onFailure { lastSecureError = it }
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

    private fun isLegacyProfile(profile: ServerSettings): Boolean =
        profile.profileID.ifBlank { ServerSettings.LEGACY_PROFILE_ID } == ServerSettings.LEGACY_PROFILE_ID

    companion object {
        /** 普通配置的偏好文件名（与旧版本一致，迁移后才能读到老配置）。 */
        private const val LEGACY_PREF_FILE = "bookself"
        private const val KEY_PROFILES = "bookself.serverProfiles"
        private const val KEY_ACTIVE_PROFILE = "bookself.activeServerProfileID"
        private const val KEY_LEGACY_SETTINGS = "bookself.serverSettings"
        private const val KEY_LEGACY_PASSWORD = "bookself.smbPassword"
    }
}
