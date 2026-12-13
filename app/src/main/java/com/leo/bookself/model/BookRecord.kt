package com.leo.bookself.model

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

fun iso8601Now(): String = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
    .withZone(ZoneOffset.UTC)
    .format(Instant.now())

fun iso8601Parse(value: String?): Instant? = value?.let { runCatching { Instant.parse(it) }.getOrNull() }

/**
 * Per-book reading record. Stored in `<books folder>/.bookself/records/<bookKey>.json`
 * for server books and `filesDir/Records/<bookID>.json` for local books.
 * Field names and ISO-8601 dates are wire-compatible with iOS Bookself.
 */
@Serializable
data class BookRecord(
    var bookKey: String = "",
    var relativePath: String = "",
    var title: String = "",
    var progress: Double = 0.0,
    var locator: String? = null,
    var page: Int? = null,
    var bookmarks: List<BookBookmark> = emptyList(),
    var notes: List<BookNote> = emptyList(),
    var highlights: List<BookHighlight> = emptyList(),
    /**
     * PDF 阅读器的划线标注。iOS 1.1 起同名字段，元素格式见 [PDFMark]。
     * 可选 + 默认空列表：旧侧车 JSON 没有这个字段也能解码，旧客户端解码时
     * 靠 `ignoreUnknownKeys` 忽略它。
     */
    var pdfMarks: List<PDFMark> = emptyList(),
    /**
     * PDF 划线的删除墓碑（小写 UUID 字符串）。旧客户端不认识这个键会忽略；
     * 合并取并集并在落库前过滤，避免「一端删掉的划线被另一端的旧副本并集复活」。
     * Optional + 默认 null 保证旧侧车 JSON 可解码。
     */
    var pdfMarkDeletions: List<String>? = null,
    var updatedAt: String = iso8601Now(),
    var deviceName: String = "",
    /**
     * 完成状态的**事件**时间（用户真正到达末页 / 取消已读完的时刻），ISO-8601 与
     * 其它日期同格式。iOS 1.1 起同名键；旧侧车缺键 → null，比较时退回 [updatedAt]。
     *
     * 不能用 [updatedAt] 代替：它是队列写入 / 推送时刻，离线读完延迟上传会晚于
     * 另一台设备的取消，用写入时间决胜等于让旧完成反杀新取消。
     */
    var finishedChangedAt: String? = null,
    /**
     * 「取消已读完」的持久事实标记（与 [finishedChangedAt] 的取消时刻配套）。
     *
     * 独立于 progress 标量存在：取消后进度可能落在 0，单看 progress 这条记录会被
     * 「空记录」判定（[mirrorNeedsPush] / `BookRecordSyncer.isEmptyBody`）清掉，
     * 取消就丢了。true 表示这条记录代表一次取消事件。
     * Optional + 默认 null 保证旧侧车 JSON 可解码，旧客户端也会忽略这个键。
     */
    var cancelled: Boolean? = null,
    /**
     * 删除墓碑（书签 / 笔记 / 标注）。iOS 1.0.1 起写入；旧客户端不认识这个字段会忽略。
     *
     * 不带它就参与不了「并集合并」：另一端删掉的标注会被自己的旧副本重新加回来，
     * 表现为「删了又出现」。Optional + 默认 null 保证旧侧车 JSON 仍能解码。
     */
    var deletions: List<RecordDeletion>? = null,
    /**
     * 旧坐标重新锚定的版本标记（与 iOS 同名字段同一线格式）。
     *
     * 它只是跨设备的**快路径提示**：另一端可能不认识这个字段，真正的硬保证是
     * 「记录里的校验片段是否就是当前文本在该偏移处的片段」（见 `FootnoteOffsetMigration`）。
     * Optional + 默认 null 保证旧侧车 JSON 仍能解码。
     */
    var footnoteOffsetVersion: String? = null,
) {
    val allDeletions: List<RecordDeletion> get() = deletions ?: emptyList()
    val allPdfMarkDeletions: List<String> get() = pdfMarkDeletions ?: emptyList()

    /** 这条记录是否代表一次「取消已读完」事件（不依赖 progress 标量）。 */
    val isCancelFact: Boolean get() = cancelled == true
}

/** 一条删除墓碑：kind + id + 删除时刻（ISO-8601 无小数秒，与 iOS 同一线格式）。 */
@Serializable
data class RecordDeletion(
    var id: String,
    var kind: Kind,
    var deletedAt: String,
) {
    @Serializable
    enum class Kind {
        bookmark, note, highlight
    }
}

@Serializable
data class BookBookmark(
    var id: String = java.util.UUID.randomUUID().toString(),
    var locator: String,
    var page: Int? = null,
    var label: String = "",
    var createdAt: String = iso8601Now(),
)

@Serializable
data class BookNote(
    var id: String = java.util.UUID.randomUUID().toString(),
    var locator: String,
    var text: String,
    var quote: String? = null,
    var createdAt: String = iso8601Now(),
    var updatedAt: String = iso8601Now(),
)

@Serializable
data class BookHighlight(
    var id: String = java.util.UUID.randomUUID().toString(),
    var locator: String,
    var text: String,
    var colorHex: String = "#FFD54A",
    var note: String? = null,
    var createdAt: String = iso8601Now(),
)

/**
 * Conflict policy contract (mirrors iOS `SidecarStore.merged` byte-for-byte):
 * remote is the newer base so its scalars win; bookmarks/notes/highlights are
 * unioned by id; deletion tombstones are unioned (latest wins) and suppress
 * entries whose own stamp is not newer than the tombstone.
 */
fun mergeRecords(local: BookRecord, remote: BookRecord): BookRecord {
    var merged = remote.copy()
    if (merged.bookKey.isEmpty()) merged.bookKey = local.bookKey
    if (merged.relativePath.isEmpty()) merged.relativePath = local.relativePath
    if (merged.title.isEmpty()) merged.title = local.title

    val deletions = mergeDeletions(local.allDeletions, remote.allDeletions)
    merged.deletions = deletions.ifEmpty { null }

    // 版本标记只在两端一致时保留：任一端缺失或不同就清空，让「重新锚定」按坐标判据
    // 再跑一遍（幂等），避免「一端已迁移、另一端未迁移」的合并结果被当成全部已迁移。
    merged.footnoteOffsetVersion = local.footnoteOffsetVersion
        ?.takeIf { it == remote.footnoteOffsetVersion }

    merged.bookmarks = applyingDeletions(
        mergeByID(
            local.bookmarks, remote.bookmarks,
            idOf = { it.id },
            newer = { a, b -> stampOf(a.createdAt) > stampOf(b.createdAt) },
            tieBreak = { "${it.label}|${it.locator}|${it.page ?: 0}" },
        ),
        kind = RecordDeletion.Kind.bookmark,
        deletions = deletions,
        idOf = { it.id },
        stamp = { it.createdAt },
    )
    merged.notes = applyingDeletions(
        mergeByID(
            local.notes, remote.notes,
            idOf = { it.id },
            newer = { a, b -> stampOf(a.updatedAt) > stampOf(b.updatedAt) },
            tieBreak = { "${it.text}|${it.quote ?: ""}" },
        ),
        kind = RecordDeletion.Kind.note,
        deletions = deletions,
        idOf = { it.id },
        stamp = { it.updatedAt },
    )
    merged.highlights = applyingDeletions(
        mergeByID(
            local.highlights, remote.highlights,
            idOf = { it.id },
            newer = { a, b -> stampOf(a.createdAt) > stampOf(b.createdAt) },
            tieBreak = { "${it.colorHex}|${it.note ?: ""}|${it.text}" },
        ),
        kind = RecordDeletion.Kind.highlight,
        deletions = deletions,
        idOf = { it.id },
        stamp = { it.createdAt },
    )
    // PDF 划线：按 id 并集。同一个 id 两端都有时取 createdAt 较新的一份
    // （划线不可编辑，通常只有一份）。删除用独立的 `pdfMarkDeletions` 墓碑传递：
    // 只有并集才能让「A 端新画的线」不被「B 端的旧记录」整组覆盖；墓碑并集保证
    // 删除不会被另一端的旧副本复活。两端字段名与语义与 iOS 逐字一致。
    val pdfMarkDeletions = mergePdfMarkDeletions(local.pdfMarkDeletions, remote.pdfMarkDeletions)
    merged.pdfMarkDeletions = pdfMarkDeletions.ifEmpty { null }
    val deletedMarkIds = pdfMarkDeletions.toSet()
    merged.pdfMarks = mergeByID(
        local.pdfMarks, remote.pdfMarks,
        // iOS UUID 写回是大写、Android 默认小写：按小写 id 归并，避免同一条
        // 划线被当成两条（或删除墓碑匹配不上）。
        idOf = { it.id.lowercase() },
        newer = { a, b -> stampOf(a.createdAt) > stampOf(b.createdAt) },
        tieBreak = { mark -> markStableKey(mark) },
    ).filterNot { it.id.lowercase() in deletedMarkIds }
    return merged
}

/** PDF 划线删除墓碑的并集（小写、去空、排序保证序列化稳定）。 */
fun mergePdfMarkDeletions(local: List<String>?, remote: List<String>?): List<String> =
    (local.orEmpty() + remote.orEmpty())
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSortedSet()
        .toList()

/** 同 id 的 PDF 划线在 createdAt 相同时的确定性裁决串（与参数顺序无关）。 */
private fun markStableKey(mark: PDFMark): String = buildString {
    append(mark.page).append('|')
    append(mark.type.name).append('|')
    append(mark.color).append('|')
    append(mark.text.orEmpty())
    for (rect in mark.rects) {
        append('|').append(rect.x).append(',').append(rect.y)
            .append(',').append(rect.w).append(',').append(rect.h)
    }
    append('#')
    for (point in mark.points) {
        append(point.x).append(',').append(point.y).append(';')
    }
}

/**
 * 用户删除书签 / 笔记 / 标注时，把被删条目的 id 记成删除墓碑。
 *
 * 只从列表里 `filterNot` 而不写墓碑，是「删除复活」的根因：另一台设备 / 服务器副本
 * 里还留着这条记录，下一次 `mergeRecords` 按 id 取并集就会把它加回来。墓碑的
 * `deletedAt` 必须 >= 被删条目自身的 `createdAt/updatedAt` 才压得住（两边都是
 * 「现在」写的，正常情况下成立）。
 *
 * 同一个 id 已有墓碑时取 `deletedAt` 较晚的一条（[mergeDeletions]），重复删除不会
 * 让墓碑数组无限增长。
 */
fun BookRecord.deleting(
    kind: RecordDeletion.Kind,
    ids: Collection<String>,
    at: String = iso8601Now(),
): BookRecord {
    val valid = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    if (valid.isEmpty()) return this
    val tombstones = valid.map { RecordDeletion(id = it, kind = kind, deletedAt = at) }
    return copy(deletions = mergeDeletions(allDeletions, tombstones).ifEmpty { null })
}

/**
 * 墓碑并集：同 kind + id 只保留 `deletedAt` 最晚的一条；顺序固定，
 * 保证同一次合并的序列化结果稳定（两端不会因为数组顺序不同而反复覆盖）。
 */
internal fun mergeDeletions(a: List<RecordDeletion>, b: List<RecordDeletion>): List<RecordDeletion> {
    val newest = HashMap<String, RecordDeletion>()
    for (tombstone in a + b) {
        val key = "${tombstone.kind.name}|${tombstone.id}"
        val existing = newest[key]
        if (existing != null && stampOf(existing.deletedAt) >= stampOf(tombstone.deletedAt)) continue
        newest[key] = tombstone
    }
    return newest.values.sortedWith(
        compareByDescending<RecordDeletion> { stampOf(it.deletedAt) }
            .thenBy { it.kind.name }
            .thenBy { it.id },
    )
}

/** 墓碑晚于（或等于）条目自身版本 → 该条目已被删除；更晚创建的同 id 新条目不会被旧墓碑误删。 */
private fun <T> applyingDeletions(
    items: List<T>,
    kind: RecordDeletion.Kind,
    deletions: List<RecordDeletion>,
    idOf: (T) -> String,
    stamp: (T) -> String,
): List<T> {
    if (deletions.isEmpty()) return items
    return items.filter { item ->
        val itemStamp = stampOf(stamp(item))
        deletions.none { tombstone ->
            tombstone.kind == kind &&
                tombstone.id == idOf(item) &&
                stampOf(tombstone.deletedAt) >= itemStamp
        }
    }
}

/**
 * 同 id 条目取「更新的那份」。时间戳相同时（同秒内两端各改一次）**必须**按内容
 * 做确定性裁决：只用 newer 的话 `merged(A,B)` 选 A、`merged(B,A)` 选 B，
 * 两台设备各留各的，每次同步都把自己的版本推回去，形成无限互相覆盖。
 */
private fun <T> mergeByID(
    local: List<T>,
    remote: List<T>,
    idOf: (T) -> String,
    newer: (T, T) -> Boolean,
    tieBreak: (T) -> String,
): List<T> {
    val result = remote.toMutableList()
    for (item in local) {
        val index = result.indexOfFirst { idOf(it) == idOf(item) }
        if (index >= 0) {
            result[index] = preferred(item, result[index], newer, tieBreak)
        } else {
            result.add(item)
        }
    }
    return result
}

/** 对称比较：一方严格更新就用它；时间相同按 tieBreak 字典序取大者，结果与参数顺序无关。 */
private fun <T> preferred(a: T, b: T, newer: (T, T) -> Boolean, tieBreak: (T) -> String): T {
    val aWins = newer(a, b)
    val bWins = newer(b, a)
    if (aWins != bWins) return if (aWins) a else b
    return if (tieBreak(a) >= tieBreak(b)) a else b
}

/** ISO-8601 无小数秒字符串 → Instant；坏值按「最旧」处理，与 iOS `?? .distantPast` 同义。 */
private fun stampOf(value: String): Instant = iso8601Parse(value) ?: Instant.MIN

/** Clamp external input exactly like the iOS record cleaner. */
fun cleanRecord(record: BookRecord): BookRecord {
    val progress = if (record.progress.isFinite()) record.progress.coerceIn(0.0, 1.0) else 0.0
    val pdfMarkDeletions = record.pdfMarkDeletions
        ?.map { it.trim().lowercase() }
        ?.filter { it.isNotEmpty() }
        ?.toSortedSet()
        ?.toList()
        ?.ifEmpty { null }
    return record.copy(
        progress = progress,
        page = record.page?.let { if (it < 0) 0 else it },
        bookmarks = record.bookmarks.filter { it.locator.isNotBlank() },
        notes = record.notes.filter { it.locator.isNotBlank() && it.text.isNotBlank() },
        highlights = record.highlights.filter { it.locator.isNotBlank() },
        pdfMarks = cleanPdfMarks(record.pdfMarks)
            .filterNot { it.id.lowercase() in pdfMarkDeletions.orEmpty() },
        pdfMarkDeletions = pdfMarkDeletions,
        // 墓碑必须原样保留（否则下一次保存就把删除证据洗掉了）；只丢掉空 id。
        deletions = record.deletions?.filter { it.id.isNotBlank() }?.ifEmpty { null },
    )
}
