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
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= 80) { "收藏夹名称需为 1 至 80 个字符。" }
        val collections = load()
        require(collections.none { it.name == trimmed }) { "当前书库已有同名收藏夹。" }
        return (collections + ShelfCollection(UUID.randomUUID().toString(), trimmed, listOfNotNull(bookKey))).also { save(it) }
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
