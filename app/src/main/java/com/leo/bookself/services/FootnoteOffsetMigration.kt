package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.iso8601Now

/**
 * 迁移用的一章只读索引：当前章文本 + 折叠索引。
 *
 * 折叠索引去掉所有 U+FFFC 占位符（图标型脚注标记与图片占位符）、把空白折成单个空格，
 * 并记下「折叠下标 → 当前文本下标」。旧记录是按「没有这些占位符」的正文写的，校验片段
 * 跨过插入点时只有在这份折叠文本里才可能连续命中。
 *
 * 纯 JVM（只依赖 kotlin stdlib），可在单测里直接跑。
 */
class FootnoteChapterIndex(val text: String, val iconOffsets: List<Int> = emptyList()) {

    /** UTF-16 单元数（Kotlin String 就是 UTF-16 序列，与 iOS `Array(text.utf16)` 一致）。 */
    val length: Int get() = text.length

    private val foldedCache: Pair<CharArray, IntArray> by lazy { buildFolded() }

    val foldedUnits: CharArray get() = foldedCache.first
    val foldedOrigins: IntArray get() = foldedCache.second

    private fun buildFolded(): Pair<CharArray, IntArray> {
        val units = CharArray(text.length)
        val origins = IntArray(text.length)
        var size = 0
        var pendingSpace = -1
        for (index in 0 until text.length) {
            val unit = text[index]
            if (unit.code == 0xFFFC) continue
            if (ReaderLocator.isWhitespace(unit)) {
                if (pendingSpace < 0) pendingSpace = index
            } else {
                if (pendingSpace >= 0 && size > 0) {
                    units[size] = ' '
                    origins[size] = pendingSpace
                    size += 1
                }
                pendingSpace = -1
                units[size] = unit
                origins[size] = index
                size += 1
            }
        }
        return units.copyOf(size) to origins.copyOf(size)
    }

    companion object {
        /** 从一章的链接区间里取索引：长度恰为 1 且落在 U+FFFC 上的链接就是图标占位符。 */
        fun fromLinks(text: String, links: List<Pair<Int, Int>>): FootnoteChapterIndex {
            val icons = mutableListOf<Int>()
            for ((start, len) in links) {
                if (len != 1 || start < 0 || start >= text.length) continue
                if (text[start].code == 0xFFFC) icons.add(start)
            }
            return FootnoteChapterIndex(text, icons.sorted())
        }
    }
}

/**
 * 旧坐标重新锚定（reanchor-1）。
 *
 * 背景：章文本会随解析器演进变化（图片占位符与它前后的换行、图注并进图片 attachment、
 * 图标型脚注标记等），修复前写下的 `ep:` 章内偏移会整体漂移。漂移量取决于「该位置之前
 * 被插入了多少字符」，既不是固定值也推不出来，所以**不猜漂移量**，而是用 locator 自带的
 * 校验片段在当前正文里重新定位。
 *
 * 规则（与 iOS `FootnoteOffsetMigration` 逐条一致）：
 *  1. 只碰 `ep:` locator；`page:` 是某套排版的页号，不是章内坐标，迁移不了也不该碰。
 *  2. 先在「去掉占位符」的折叠文本里找，再回退到通用解析器；取离旧偏移最近的一处。
 *  3. 命中位置 == 旧偏移 → 这条本来就是当前坐标，一条都不动（幂等的硬保证）。
 *  4. 命中位置 != 旧偏移 → 偏移改成命中位置，长度保留并夹到章末；校验片段重写成当前文本
 *     在新偏移处的片段，渲染/跳页才能精确命中。
 *  5. 片段缺失或过短、当前正文里找不到、章文本取不到 → 保守不动并记日志，绝不靠猜。
 */
object FootnoteOffsetMigration {
    /** 已迁移标记值。改规则必须换版本号，否则旧标记会让新规则不再执行。 */
    const val version: String = "reanchor-2"
    /** 重新定位时允许的最大漂移；超过就认为「不是同一处文字」，保守不动。 */
    const val maxDrift: Int = 4096
    /** 校验片段短于这个长度就不足以唯一定位，保守不动。 */
    const val minimumQuoteUnits: Int = 8

    data class Outcome(
        val record: BookRecord,
        /** 有 locator 被改写。 */
        val changed: Boolean = false,
        /** 所有需要的章节都能取到（可以落「已迁移」标记）。 */
        val complete: Boolean = true,
        val migrated: List<String> = emptyList(),
        /** 位置对不上、按保守策略原样不动的条目。 */
        val unresolved: List<String> = emptyList(),
        /** 章文本取不到、只能留到下次的条目。 */
        val deferred: List<String> = emptyList(),
    )

    fun isMigrated(record: BookRecord): Boolean = record.footnoteOffsetVersion == version

    /** 记录里是否存在需要按章节文本判断的 `ep:` 坐标。 */
    fun needsChapterIndex(record: BookRecord): Boolean {
        if (record.locator?.let { isChapterLocator(it) } == true) return true
        return record.bookmarks.any { isChapterLocator(it.locator) }
            || record.notes.any { isChapterLocator(it.locator) }
            || record.highlights.any { isChapterLocator(it.locator) }
    }

    fun isChapterLocator(raw: String): Boolean =
        ReaderLocator.parse(raw) is ReaderLocator.Target.Chapter

    fun migrate(
        record: BookRecord,
        now: String = iso8601Now(),
        chapterIndex: (String) -> FootnoteChapterIndex?,
    ): Outcome {
        if (isMigrated(record)) return Outcome(record)
        if (!needsChapterIndex(record)) return Outcome(record)

        var changed = false
        var complete = true
        val migrated = mutableListOf<String>()
        val unresolved = mutableListOf<String>()
        val deferred = mutableListOf<String>()

        var result = record.copy()

        result.locator?.let { raw ->
            migratedLocator(raw, "record", chapterIndex, migrated, unresolved, deferred, { complete = false })?.let {
                result = result.copy(locator = it)
                changed = true
            }
        }
        result = result.copy(
            bookmarks = migrateList(result.bookmarks, "bookmark", { it.locator }, { it.id }, chapterIndex,
                migrated, unresolved, deferred) { complete = false }
                .also { if (it != result.bookmarks) changed = true },
        )
        result = result.copy(
            notes = migrateList(result.notes, "note", { it.locator }, { it.id }, chapterIndex,
                migrated, unresolved, deferred) { complete = false }
                .also { if (it != result.notes) changed = true },
        )
        result = result.copy(
            highlights = migrateList(result.highlights, "highlight", { it.locator }, { it.id }, chapterIndex,
                migrated, unresolved, deferred) { complete = false }
                .also { if (it != result.highlights) changed = true },
        )

        if (complete) {
            // 只改坐标与时间；集合顺序、id、墓碑全部原样保留。
            result = result.copy(
                footnoteOffsetVersion = version,
                updatedAt = if (changed) now else result.updatedAt,
            )
        }
        return Outcome(result, changed, complete, migrated, unresolved, deferred)
    }

    private fun <T> migrateList(
        items: List<T>,
        kind: String,
        locator: (T) -> String,
        id: (T) -> String,
        chapterIndex: (String) -> FootnoteChapterIndex?,
        migrated: MutableList<String>,
        unresolved: MutableList<String>,
        deferred: MutableList<String>,
        onDeferred: () -> Unit,
    ): List<T> = items.map { item ->
        val next = migratedLocator(
            locator(item), "$kind:${id(item)}", chapterIndex, migrated, unresolved, deferred, onDeferred
        )
        if (next == null) item else replaceLocator(item, next)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> replaceLocator(item: T, locator: String): T = when (item) {
        is com.leo.bookself.model.BookBookmark -> item.copy(locator = locator) as T
        is com.leo.bookself.model.BookNote -> item.copy(locator = locator) as T
        is com.leo.bookself.model.BookHighlight -> item.copy(locator = locator) as T
        else -> item
    }

    private fun migratedLocator(
        raw: String,
        id: String,
        chapterIndex: (String) -> FootnoteChapterIndex?,
        migrated: MutableList<String>,
        unresolved: MutableList<String>,
        deferred: MutableList<String>,
        onDeferred: () -> Unit,
    ): String? {
        val target = ReaderLocator.parse(raw) as? ReaderLocator.Target.Chapter ?: return null
        val chapter = chapterIndex(target.key)
        if (chapter == null) {
            onDeferred()
            deferred.add("$id@${target.key}")
            return null
        }

        val needle = ReaderLocator.normalizeSnippet(target.quote).toCharArray()
        if (needle.size < minimumQuoteUnits) {
            // 片段缺失或过短：无法证明这条写于哪一版正文，保守不动。
            unresolved.add("$id：校验片段缺失或过短")
            return null
        }

        // 先在「去掉占位符」的折叠文本里找：旧片段跨过图标/图片占位符时只有这样才连续。
        val foldedUnits = chapter.foldedUnits
        val foldedOrigins = chapter.foldedOrigins
        var resolved: Int? = null
        if (needle.size <= foldedUnits.size) {
            var bestDistance = Int.MAX_VALUE
            var start = 0
            while (start <= foldedUnits.size - needle.size) {
                var matched = true
                var k = 0
                while (k < needle.size) {
                    if (foldedUnits[start + k] != needle[k]) {
                        matched = false
                        break
                    }
                    k += 1
                }
                if (matched) {
                    val origin = foldedOrigins[start]
                    val distance = kotlin.math.abs(origin - target.offset)
                    if (distance < bestDistance) {
                        bestDistance = distance
                        resolved = origin
                    }
                }
                start += 1
            }
            if (bestDistance > maxDrift) resolved = null
        }
        // 回退：占位符之外的正文变化（换行、图注并入 attachment 等）用通用解析器再找一次。
        if (resolved == null) {
            resolved = ReaderLocator.resolveOffset(
                chapterText = chapter.text,
                recordedOffset = target.offset,
                quote = target.quote,
                maxDrift = maxDrift,
            )
        }
        val newStart = resolved
        if (newStart == null) {
            unresolved.add("$id@${target.key}：片段在当前正文里找不到")
            return null
        }
        if (newStart == target.offset) return null  // 已经是当前坐标：绝不二次修正

        val newLength = maxOf(0, minOf(target.length, chapter.length - newStart))
        val quoteLimit = minOf(maxOf(needle.size, 32), 128)
        val freshQuote = ReaderLocator.snippet(chapter.text, newStart, quoteLimit)
        migrated.add("$id@${target.key}:${target.offset}→$newStart")
        return ReaderLocator.encode(target.key, newStart, newLength, freshQuote)
    }
}
