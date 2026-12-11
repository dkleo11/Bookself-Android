package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.ServerSettings
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class ShelfCollection(val id: String, val name: String, val bookKeys: List<String> = emptyList()) {
    companion object {
        fun bookKey(bookId: String, remotePath: String?, folder: String?): String? {
            if (folder == null) return bookId.takeIf { remotePath == null }
            if (remotePath == null) return null
            val prefix = SmbClient.normalizePath(folder).trimEnd('/') + "/"
            val path = SmbClient.normalizePath(remotePath)
            return path.removePrefix(prefix).takeIf { path.startsWith(prefix) && it.isNotEmpty() }
        }
    }
}

/**
 * 收藏夹的纯规则：名称校验、删除、重命名。
 *
 * 抽成不依赖 Android / SMB 的对象，Store 与 JVM 单测共用同一份判据，
 * 避免「界面上看着能改名、写盘后才发现重名」这类只藏在持久化层的问题。
 */
internal object ShelfCollectionRules {
    const val MAX_NAME_CODE_POINTS = 80

    /** 校验并返回 trim 后的名称；重名只与**其它**收藏夹比较（改回本名是允许的）。 */
    fun validateName(name: String, collections: List<ShelfCollection>, excludingId: String? = null): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= MAX_NAME_CODE_POINTS) {
            "收藏夹名称需为 1 至 80 个字符。"
        }
        require(collections.none { it.id != excludingId && it.name == trimmed }) {
            "当前书库已有同名收藏夹，请换一个名称。"
        }
        return trimmed
    }

    fun delete(collections: List<ShelfCollection>, id: String): List<ShelfCollection> {
        require(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        return collections.filterNot { it.id == id }
    }

    fun rename(collections: List<ShelfCollection>, id: String, newName: String): List<ShelfCollection> {
        require(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        val trimmed = validateName(newName, collections, excludingId = id)
        return collections.map { collection ->
            if (collection.id == id) collection.copy(name = trimmed) else collection
        }
    }
}

class ShelfCollectionStore(
    context: Context,
    private val smb: SmbClient,
    private val settings: ServerSettings? = null,
    private val password: String = "",
) {
    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val key = "bookself.localShelfCollections.v1"
    private val path = SmbClient.normalizePath((settings?.normalizedFolderPath() ?: "/") + "/.bookself/collections-v1.json")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun load(): List<ShelfCollection> {
        val source = if (settings == null) {
            prefs.getString(key, null) ?: return emptyList()
        } else {
            try {
                smb.readFile(settings, password, path).decodeToString()
            } catch (error: Exception) {
                val missing = generateSequence<Throwable>(error) { it.cause }
                    .filterIsInstance<SMBApiException>().any {
                        it.statusCode == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value ||
                            it.statusCode == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value ||
                            it.statusCode == NtStatus.STATUS_NO_SUCH_FILE.value
                    }
                if (missing) return emptyList()
                throw error
            }
        }
        return json.decodeFromString(source)
    }

    suspend fun create(name: String, bookKey: String? = null): List<ShelfCollection> {
        val collections = load()
        val trimmed = ShelfCollectionRules.validateName(name, collections)
        return (collections + ShelfCollection(UUID.randomUUID().toString(), trimmed, listOfNotNull(bookKey))).also { save(it) }
    }

    suspend fun delete(id: String): List<ShelfCollection> {
        val collections = load()
        return ShelfCollectionRules.delete(collections, id).also { save(it) }
    }

    suspend fun rename(id: String, newName: String): List<ShelfCollection> {
        val collections = load()
        return ShelfCollectionRules.rename(collections, id, newName).also { save(it) }
    }

    suspend fun toggle(bookKey: String, id: String): List<ShelfCollection> {
        val collections = load()
        check(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        return collections.map { collection ->
            if (collection.id != id) collection else {
                val keys = collection.bookKeys
                collection.copy(bookKeys = if (bookKey in keys) keys - bookKey else keys + bookKey)
            }
        }.also { save(it) }
    }

    private suspend fun save(collections: List<ShelfCollection>) {
        val encoded = json.encodeToString(collections)
        if (settings == null) {
            check(prefs.edit().putString(key, encoded).commit()) { "无法保存收藏夹。" }
        } else {
            smb.writeFile(settings, password, path, encoded.encodeToByteArray())
        }
    }
}
