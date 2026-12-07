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
    var updatedAt: String = iso8601Now(),
    var deviceName: String = "",
)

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
 * Same conflict policy as iOS `SidecarStore.merged`: the newer record supplies
 * scalars (progress/page/locator), bookmarks/notes/highlights are unioned by id
 * and the later timestamp wins per id.
 */
fun mergeRecords(local: BookRecord, remote: BookRecord): BookRecord {
    val merged = remote.copy()
    if (merged.bookKey.isEmpty()) merged.bookKey = local.bookKey
    if (merged.relativePath.isEmpty()) merged.relativePath = local.relativePath
    if (merged.title.isEmpty()) merged.title = local.title
    merged.bookmarks = mergeByID(local.bookmarks, remote.bookmarks, { it.id }, { a, b ->
        (iso8601Parse(a.createdAt) ?: Instant.MIN) >= (iso8601Parse(b.createdAt) ?: Instant.MIN)
    })
    merged.notes = mergeByID(local.notes, remote.notes, { it.id }, { a, b ->
        (iso8601Parse(a.updatedAt) ?: Instant.MIN) >= (iso8601Parse(b.updatedAt) ?: Instant.MIN)
    })
    merged.highlights = mergeByID(local.highlights, remote.highlights, { it.id }, { a, b ->
        (iso8601Parse(a.createdAt) ?: Instant.MIN) >= (iso8601Parse(b.createdAt) ?: Instant.MIN)
    })
    return merged
}

private fun <T> mergeByID(
    local: List<T>,
    remote: List<T>,
    idOf: (T) -> String,
    newer: (T, T) -> Boolean,
): List<T> {
    val result = remote.toMutableList()
    for (item in local) {
        val index = result.indexOfFirst { idOf(it) == idOf(item) }
        if (index >= 0) {
            if (newer(item, result[index])) result[index] = item
        } else {
            result.add(item)
        }
    }
    return result
}

/** Clamp external input exactly like the iOS record cleaner. */
fun cleanRecord(record: BookRecord): BookRecord {
    val progress = if (record.progress.isFinite()) record.progress.coerceIn(0.0, 1.0) else 0.0
    return record.copy(
        progress = progress,
        page = record.page?.let { if (it < 0) 0 else it },
        bookmarks = record.bookmarks.filter { it.locator.isNotBlank() },
        notes = record.notes.filter { it.locator.isNotBlank() && it.text.isNotBlank() },
        highlights = record.highlights.filter { it.locator.isNotBlank() },
    )
}
