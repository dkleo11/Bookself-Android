package com.leo.bookself.model

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Home-server connection + local cache preferences. Mirrors iOS `ServerSettings`. */
@Serializable
data class ServerSettings(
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

    fun normalizedFolderPath(): String {
        val trimmed = folderPath.trim().trim('/')
        return if (trimmed.isEmpty()) "/" else "/$trimmed"
    }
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
 * Friendship with UserDefaults: same key names as iOS, password kept in
 * EncryptedSharedPreferences instead of Keychain.
 */
class ServerSettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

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

    var settings: ServerSettings
        get() {
            val raw = prefs.getString(KEY_SETTINGS, null) ?: return ServerSettings()
            return runCatching { json.decodeFromString<ServerSettings>(raw) }.getOrElse { ServerSettings() }
        }
        set(value) {
            prefs.edit().putString(KEY_SETTINGS, json.encodeToString(value)).apply()
            onChanged?.invoke(value)
        }

    var onChanged: ((ServerSettings) -> Unit)? = null

    var password: String
        get() = securePrefs.getString(KEY_PASSWORD, "") ?: ""
        set(value) {
            securePrefs.edit().putString(KEY_PASSWORD, value).apply()
        }

    companion object {
        private const val KEY_SETTINGS = "bookself.serverSettings"
        private const val KEY_PASSWORD = "bookself.smbPassword"
    }
}
