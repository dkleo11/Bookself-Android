package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.CacheLimitOption
import com.leo.bookself.model.ServerSettings
import kotlinx.serialization.json.Json
import java.io.File

/**
 * On-device LRU cache for downloaded books and cover images.
 * `cacheDir/BookCache/{Books, Covers}/<sha256(key) first 32 hex>.<ext>`.
 * Eviction sorts by lastModified ascending; `cachedFile` refreshes mtime on a
 * hit, so recently opened books are evicted last. Files modified in the last
 * 60 seconds are never evicted (protects a book being opened right now).
 */
class BookCache(context: Context) {
    data class Usage(
        val totalBytes: Long,
        val booksBytes: Long,
        val coversBytes: Long,
        val limitBytes: Long,
        val fileCount: Int,
    )

    private val root = File(context.cacheDir, "BookCache")
    private val booksDir = File(root, "Books").apply { mkdirs() }
    private val coversDir = File(root, "Covers").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)

    /** 冷启动就按用户上次在设置里选的档位，而不是写死 300 MB（iOS `persistedLimit`）。 */
    var limitBytes: Long = cacheLimitFromStoredSettings(
        prefs.getString("bookself.serverSettings", null)
    )
        private set

    private val coverExtensions = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp", "tif", "tiff")

    fun usage(): Usage {
        val books = booksDir.walkTopDown().filter { it.isFile }.toList()
        val covers = coversDir.walkTopDown().filter { it.isFile }.toList()
        val all = books + covers
        return Usage(
            totalBytes = all.sumOf { it.length() },
            booksBytes = books.sumOf { it.length() },
            coversBytes = covers.sumOf { it.length() },
            limitBytes = limitBytes,
            fileCount = all.size,
        )
    }

    fun setLimit(bytes: Long) {
        limitBytes = bytes.coerceAtLeast(0)
        evict()
    }

    private fun dirFor(extension: String): File =
        if (extension.lowercase() in coverExtensions) coversDir else booksDir

    private fun cacheFile(key: String, extension: String): File {
        val name = Hashing.sha256Hex(key).take(32) + "." + extension.lowercase()
        return File(dirFor(extension), name)
    }

    @Throws(java.io.IOException::class)
    fun store(data: ByteArray, key: String, fileExtension: String): File {
        if (data.isEmpty()) throw java.io.IOException("空文件不能写入缓存")
        val file = cacheFile(key, fileExtension)
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeBytes(data)
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) throw java.io.IOException("缓存写入失败")
        evict()
        return file
    }

    /** Cache hit refreshes lastModified (LRU touch) and returns the file. */
    fun cachedFile(key: String, fileExtension: String): File? {
        val file = cacheFile(key, fileExtension)
        if (!file.isFile) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun clear() {
        booksDir.listFiles()?.forEach { it.delete() }
        coversDir.listFiles()?.forEach { it.delete() }
    }

    fun evict() {
        val files = (booksDir.listFiles() ?: emptyArray()) + (coversDir.listFiles() ?: emptyArray())
        var total = files.sumOf { it.length() }
        val now = System.currentTimeMillis()
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= limitBytes) return@forEach
            if (now - file.lastModified() < 60_000L) return@forEach
            val length = file.length()
            if (file.delete()) total -= length
        }
    }
}

private val storedSettingsJson = Json { ignoreUnknownKeys = true }

/**
 * 从持久化的 `bookself.serverSettings` JSON 解析缓存上限，语义对齐 iOS
 * `BookCache.persistedLimit`：没存过 / 解析失败 / 非正数都退回默认 300 MB。
 */
internal fun cacheLimitFromStoredSettings(raw: String?): Long {
    if (raw.isNullOrBlank()) return CacheLimitOption.DEFAULT.bytes
    val stored = runCatching {
        storedSettingsJson.decodeFromString<ServerSettings>(raw)
    }.getOrNull() ?: return CacheLimitOption.DEFAULT.bytes
    return stored.cacheLimitBytes.takeIf { it > 0 } ?: CacheLimitOption.DEFAULT.bytes
}
