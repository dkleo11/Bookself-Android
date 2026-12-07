package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.cleanRecord
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local-book records: `filesDir/Records/<bookID>.json`.
 * Pure on-device, never touches SMB, so reading works offline.
 */
class LocalRecordStore(context: Context) {
    private val dir = File(context.filesDir, "Records").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    private fun fileFor(bookId: String): File = File(dir, "$bookId.json")

    fun loadRecord(bookId: String): BookRecord? {
        val file = fileFor(bookId)
        if (!file.isFile) return migrateLegacy(bookId)
        return runCatching {
            json.decodeFromString<BookRecord>(file.readText())
        }.getOrNull()
    }

    fun saveRecord(record: BookRecord) {
        runCatching {
            val cleaned = cleanRecord(record).copy(
                deviceName = record.deviceName.ifBlank { android.os.Build.MODEL ?: "Android" }
            )
            val file = fileFor(cleaned.bookKey)
            val temp = File(dir, file.name + ".tmp")
            temp.writeText(json.encodeToString(cleaned))
            runCatching {
                java.nio.file.Files.move(
                    temp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.onFailure {
                java.nio.file.Files.move(
                    temp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }.onFailure {
            android.util.Log.e("Bookself", "本机记录写入失败：${it.message}", it)
        }
    }

    fun deleteRecord(bookId: String) {
        fileFor(bookId).delete()
    }

    /**
     * One-time seed from the old UserDefaults-era keys
     * (`bookself.reader.page.<id>`, `bookself.bookmarks.<id>`), just like iOS.
     */
    private fun migrateLegacy(bookId: String): BookRecord? {
        val page = prefs.getInt("bookself.reader.page.$bookId", -1)
        val bookmarksJson = prefs.getString("bookself.bookmarks.$bookId", null)
        if (page < 0 && bookmarksJson == null) return null

        val record = BookRecord(
            bookKey = bookId,
            page = page.takeIf { it >= 0 },
            bookmarks = emptyList(),
        )
        runCatching {
            val bm = json.decodeFromString<List<LegacyBookmark>>(bookmarksJson ?: "[]")
            record.bookmarks = bm.map { BookBookmarkCompat(it) }
        }
        saveRecord(record)
        prefs.edit()
            .remove("bookself.reader.page.$bookId")
            .remove("bookself.bookmarks.$bookId")
            .apply()
        return record
    }

    private fun BookBookmarkCompat(legacy: LegacyBookmark): com.leo.bookself.model.BookBookmark =
        com.leo.bookself.model.BookBookmark(
            id = legacy.id ?: java.util.UUID.randomUUID().toString(),
            locator = legacy.locator ?: "page:${legacy.page ?: 0}",
            page = legacy.page,
            label = legacy.label ?: "",
        )
}

@kotlinx.serialization.Serializable
private data class LegacyBookmark(
    val id: String? = null,
    val locator: String? = null,
    val page: Int? = null,
    val label: String? = null,
)
