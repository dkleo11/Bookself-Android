package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.data.AtomicJsonFile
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
    private fun readRecordFile(bookId: String): BookRecord? {
        val file = fileFor(bookId)
        if (!file.isFile) return null
        return runCatching {
            json.decodeFromString<BookRecord>(file.readText())
        }.getOrElse { error ->
            // 「文件损坏」与「没有记录」不能合并成同一个 null：前者若被当成空起点，
            // 下一次翻页就把原记录整条覆盖，进度静默清零。归档留现场，本次返回 null
            // 让调用方回退到服务器/镜像。
            android.util.Log.e("Bookself", "本机记录损坏，已归档：${file.name}", error)
            runCatching {
                file.renameTo(File(dir, "${file.nameWithoutExtension}.corrupt-${System.currentTimeMillis()}.json"))
            }
            // 置一次性提示位：Reader 开书时消费（与同步失败共用同一枚键）。
            prefs.edit().putBoolean("bookself.reader.syncFailed.$bookId", true).apply()
            null
        }
    }

    fun saveRecord(record: BookRecord): Boolean {
        synchronized(writeLock) {
            return runCatching {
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
                // 固定临时名（`xxx.tmp`）在并发写时会互相截断，rename 后可能把半份 JSON
                // 变成正式记录。统一走 AtomicJsonFile：每次唯一临时名 + 原子替换。
                AtomicJsonFile.write(file, json.encodeToString(cleaned))
            }.fold(
                onSuccess = { true },
                onFailure = { error ->
                    android.util.Log.e("Bookself", "本机记录写入失败：${error.message}", error)
                    // 写入失败不再静默：阅读器开书时读同一枚标志位并提示用户。
                    prefs.edit().putBoolean("bookself.reader.syncFailed.${record.bookKey}", true).apply()
                    false
                },
            )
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

/**
 * 本机同步元数据：每个 bookKey 一份「上次成功同步的基线」和一份「待重试的暂存」。
 * 落在 `filesDir/Records/SyncMeta/{base,pending}/<key>.json`，纯本机、不进侧车格式，
 * 服务器与其他设备看不到；断网时暂存、恢复后由 `BookRecordSyncer.retryPending` 重放。
 *
 * 全部异常吞掉并返回 null / 静默：元数据损坏只影响「下次是否误判冲突」，绝不影响正文
 * 与侧车记录本身；下次同步会重新写基线自愈。
 */
class FileSyncMetaStore(private val root: java.io.File) : SyncMetaStore {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }
    private val baseDir = java.io.File(root, "base")
    private val pendingDir = java.io.File(root, "pending")

    private fun fileFor(dir: java.io.File, bookKey: String): java.io.File =
        java.io.File(dir, fileName(bookKey) + ".json")

    override fun readBaseline(bookKey: String): BookRecord? =
        readJson(fileFor(baseDir, bookKey))

    override fun writeBaseline(bookKey: String, record: BookRecord): Boolean =
        writeJson(fileFor(baseDir, bookKey), json.encodeToString(record))

    override fun clearBaseline(bookKey: String) {
        runCatching { fileFor(baseDir, bookKey).delete() }
    }

    override fun readPending(bookKey: String): PendingEdit? =
        readJson(fileFor(pendingDir, bookKey))

    override fun writePending(bookKey: String, edit: PendingEdit): Boolean =
        writeJson(fileFor(pendingDir, bookKey), json.encodeToString(edit))

    override fun clearPending(bookKey: String) {
        runCatching { fileFor(pendingDir, bookKey).delete() }
    }

    /** 当前命名空间下所有待重试 bookKey（文件名为安全化后的 key，正常是纯 hex）。 */
    fun pendingBookKeys(): List<String> =
        pendingDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
            ?.map { it.name.removeSuffix(".json") }
            .orEmpty()

    private inline fun <reified T> readJson(file: java.io.File): T? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) null else json.decodeFromString<T>(text)
        }.getOrNull()
    }

    /**
     * 原子写一份 JSON；返回是否真的落盘。
     *
     * P1-2：旧实现把异常吞掉只打日志，`writeBaseline`/`writePending` 的调用方无法
     * 知道失败；回读「非空」时旧文件会让失败伪装成成功。现在失败必须返回 false，
     * 由调用方上报未确认并保留 pending。
     */
    private fun writeJson(file: java.io.File, text: String): Boolean {
        // 同 saveRecord：唯一临时名 + 原子替换，避免固定 `.tmp` 互相截断。
        return runCatching { AtomicJsonFile.write(file, text) }
            .onFailure { e ->
                // android.util.Log 在纯 JVM 单测里会抛「not mocked」：日志自身绝不能把
                // 「写失败」变成另一种异常（返回 false 才是调用方要的信号）。
                runCatching { android.util.Log.e("Bookself", "同步元数据写入失败：${e.message}", e) }
            }
            .isSuccess
    }

    companion object {
        /** bookKey 正常是 hex；异常输入过滤成文件名安全字符，避免拼出 `../`。 */
        fun fileName(bookKey: String): String {
            val safe = bookKey.trim().filter { ch ->
                ch.code < 128 && (ch.isLetterOrDigit() || ch == '-' || ch == '_')
            }
            return safe.ifEmpty { Hashing.sha256Hex(bookKey.trim()).take(24) }
        }

        /** 与 LocalRecordStore 一致的本机目录布局（`filesDir/Records`）。 */
        fun forContext(context: Context): FileSyncMetaStore =
            FileSyncMetaStore(java.io.File(context.filesDir, "Records/SyncMeta"))
    }
}

@kotlinx.serialization.Serializable
private data class LegacyBookmark(
    val id: String? = null,
    val locator: String? = null,
    val page: Int? = null,
    val label: String? = null,
)
