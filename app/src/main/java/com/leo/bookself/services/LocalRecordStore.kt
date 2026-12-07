package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.cleanRecord
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.model.mergeRecords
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

    companion object {
        /** 本机记录有多个写入入口（每页进度 / 书签 / 笔记），串行化
         *  load→merge→save，避免后写的一方拿旧快照覆盖刚写入的字段。 */
        private val writeLock = Any()
    }

    private fun fileFor(bookId: String): File = File(dir, "$bookId.json")

    fun loadRecord(bookId: String): BookRecord? {
        val file = fileFor(bookId)
        if (!file.isFile) return migrateLegacy(bookId)
        return readRecordFile(bookId)
    }

    /** 只读记录文件，不触发旧 UserDefaults 迁移（saveRecord 内部使用，避免递归）。 */
    private fun readRecordFile(bookId: String): BookRecord? =
        runCatching {
            json.decodeFromString<BookRecord>(fileFor(bookId).readText())
        }.getOrNull()

    fun saveRecord(record: BookRecord) {
        synchronized(writeLock) {
            runCatching {
                val local = cleanRecordForWrite(record).copy(
                    deviceName = record.deviceName.ifBlank { android.os.Build.MODEL ?: "Android" }
                )
                // 与 iOS LocalRecordStore.save 相同的「较新副本合并」：磁盘上的版本比这次
                // 要写的更新（从备份/服务器拷回来的记录）时按 sidecar 同一规则合并，
                // 否则本机新加的书签会被整条覆盖掉。
                val existing = readRecordFile(local.bookKey)
                // 合并后的最终记录再清洗一次：较新一方（可能是另一台设备拷回的
                // 记录）也可能自带 NaN 进度 / 负页码，必须保证落库前是干净的。
                val cleaned = cleanRecordForWrite(mergeLocalRecordForSave(local, existing))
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

/**
 * 本机记录保存前的合并决策，对齐 iOS `LocalRecordStore.save`：只有磁盘上的副本
 * 比这次要写的更新时才合并；合并以较新一方为底（标量），集合按 id 并集。
 */
internal fun mergeLocalRecordForSave(local: BookRecord, existing: BookRecord?): BookRecord =
    if (existing != null && isRecordNewer(existing.updatedAt, local.updatedAt)) {
        mergeRecords(local, existing)
    } else {
        local
    }

/**
 * 落库前的统一清洗：`cleanRecord` 之外，书签里的负页码也归 0。
 * 笔记/标注没有 page 字段（页码只存在于 locator 中），保持原样。
 */
internal fun cleanRecordForWrite(record: BookRecord): BookRecord {
    val cleaned = cleanRecord(record)
    if (cleaned.bookmarks.none { (it.page ?: 0) < 0 }) return cleaned
    return cleaned.copy(
        bookmarks = cleaned.bookmarks.map { bookmark ->
            val page = bookmark.page
            if (page != null && page < 0) bookmark.copy(page = 0) else bookmark
        },
    )
}

/** ISO-8601 字符串比较：能解析就按时刻，坏日期退回字典序（等价 iOS 的 Date 比较）。 */
internal fun isRecordNewer(candidate: String, reference: String): Boolean {
    val a = iso8601Parse(candidate)
    val b = iso8601Parse(reference)
    return if (a != null && b != null) a.isAfter(b) else candidate > reference
}

@kotlinx.serialization.Serializable
private data class LegacyBookmark(
    val id: String? = null,
    val locator: String? = null,
    val page: Int? = null,
    val label: String? = null,
)
