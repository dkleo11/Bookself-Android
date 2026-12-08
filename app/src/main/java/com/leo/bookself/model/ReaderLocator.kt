package com.leo.bookself.model

/**
 * 跨排版定位串：`ep:<章节稳定标识>:<章内 UTF-16 偏移>:<长度>:<可校验片段>`
 *
 * 旧记录是「某套排版的页号」：`page:<0 基页号>`（进度/书签）或
 * `page:<0 基页号>:<页内 start>:<length>`（重点标示/笔记）。换字号、换设备后页号会
 * 指向别的正文；新格式锚在「章节 + 章内字符偏移」，渲染时换算成当前排版的页，
 * 片段用于校验/纠正偏移（另一端的解析器可能多/少几个空白）。
 *
 * 与 iOS `ReaderLocator.swift` 是同一套字节级规则：两端生成的字符串必须逐字一致。
 * 纯 JVM（只依赖 kotlin stdlib / java），可在单测里直接跑 RED/GREEN。
 */
object ReaderLocator {

    /** 当前排版里的一页在章节中的位置。 */
    data class PageAnchor(val chapterKey: String, val startOffset: Int, val length: Int)

    /** 页内区间（UTF-16，相对页文本 start，长度 length）。 */
    data class LocalRange(val start: Int, val length: Int)

    sealed class Target {
        data class Chapter(val key: String, val offset: Int, val length: Int, val quote: String) : Target()
        data class LegacyPage(val page: Int, val start: Int?, val length: Int?) : Target()
    }

    fun encode(chapterKey: String, offset: Int, length: Int, quote: String): String =
        "ep:${encodeKey(chapterKey)}:${offset.coerceAtLeast(0)}:${length.coerceAtLeast(0)}:$quote"

    fun parse(raw: String?): Target? {
        if (raw.isNullOrEmpty()) return null
        val parts = raw.split(":", limit = 5)
        return when (parts.firstOrNull()) {
            "ep" -> {
                if (parts.size < 4 || parts[1].isEmpty()) return null
                val offset = parts[2].toIntOrNull() ?: return null
                val length = parts[3].toIntOrNull() ?: return null
                val key = decodeKey(parts[1]) ?: return null
                val quote = if (parts.size >= 5) parts[4] else ""
                if (offset < 0 || length < 0) null else Target.Chapter(key, offset, length, quote)
            }
            "page" -> {
                val page = parts.getOrNull(1)?.toIntOrNull() ?: return null
                val start = if (parts.size >= 3) parts[2].toIntOrNull() ?: return null else null
                val length = if (parts.size >= 4) parts[3].toIntOrNull() ?: return null else null
                if (page < 0) null else Target.LegacyPage(page, start, length)
            }
            else -> null
        }
    }

    /** key 里只保留 ASCII 字母数字与 `._~-/`，其余（空格、`%`、`:`、中文）按 UTF-8 百分号编码。 */
    fun encodeKey(key: String): String {
        val out = StringBuilder(key.length)
        for (byte in key.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val keep = (value in 0x30..0x39) || (value in 0x41..0x5A) || (value in 0x61..0x7A) ||
                value == 0x2E || value == 0x5F || value == 0x7E || value == 0x2D || value == 0x2F
            if (keep) out.append(value.toChar()) else out.append('%').append(hexDigit(value shr 4)).append(hexDigit(value and 0x0F))
        }
        return out.toString()
    }

    fun decodeKey(encoded: String): String? {
        val bytes = ArrayList<Byte>(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            if (ch == '%' && i + 2 < encoded.length) {
                val high = hexValue(encoded[i + 1])
                val low = hexValue(encoded[i + 2])
                if (high >= 0 && low >= 0) {
                    bytes.add(((high shl 4) or low).toByte())
                    i += 3
                    continue
                }
            }
            bytes.add(ch.code.toByte())
            i += 1
        }
        return runCatching { String(bytes.toByteArray(), Charsets.UTF_8) }.getOrNull()
    }

    private fun hexDigit(value: Int): Char = if (value < 10) ('0' + value) else ('A' + value - 10)

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'A'..'F' -> ch - 'A' + 10
        in 'a'..'f' -> ch - 'a' + 10
        else -> -1
    }

    /**
     * 空白统一折叠成单个 ASCII 空格；两端必须用同一套判定（UTF-16 单元级）。
     * Kotlin String 就是 UTF-16 序列，与 Swift `Array(text.utf16)` 逐单元一致。
     */
    fun normalizeSnippet(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            if (isWhitespace(ch)) {
                if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            } else {
                out.append(ch)
            }
        }
        while (out.endsWith(' ')) out.setLength(out.length - 1)
        trimDanglingSurrogate(out)
        return out.toString()
    }

    /** 页首可校验片段：从 offset 起跳空白、折空白，截到 limit 个 UTF-16 单元。 */
    fun snippet(text: String, offset: Int, limit: Int = 48): String {
        val out = StringBuilder(limit)
        var i = offset.coerceIn(0, text.length)
        while (i < text.length && out.length < limit) {
            val ch = text[i]
            if (isWhitespace(ch)) {
                if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            } else {
                out.append(ch)
            }
            i += 1
        }
        while (out.endsWith(' ')) out.setLength(out.length - 1)
        trimDanglingSurrogate(out)
        return out.toString()
    }

    /** 校验片段并把偏移纠正到当前这份章节文本上；找不到就 null（调用方回退页码/进度）。 */
    fun resolveOffset(chapterText: String, recordedOffset: Int, quote: String, maxDrift: Int = 2048): Int? {
        val clamped = recordedOffset.coerceIn(0, chapterText.length)
        val needle = normalizeSnippet(quote)
        if (needle.isEmpty()) return clamped

        // 归一化文本 + 「归一化下标 → 原文 UTF-16 下标」映射。
        val norm = StringBuilder(chapterText.length)
        val origin = ArrayList<Int>(chapterText.length)
        var pendingSpace: Int? = null
        for (index in chapterText.indices) {
            val ch = chapterText[index]
            if (isWhitespace(ch)) {
                if (pendingSpace == null) pendingSpace = index
            } else {
                pendingSpace?.let {
                    norm.append(' ')
                    origin.add(it)
                    pendingSpace = null
                }
                norm.append(ch)
                origin.add(index)
            }
        }

        var bestOrigin = -1
        var bestDistance = Int.MAX_VALUE
        if (needle.length <= norm.length) {
            var start = 0
            while (start <= norm.length - needle.length) {
                var matched = true
                for (k in needle.indices) {
                    if (norm[start + k] != needle[k]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    val position = origin[start]
                    val distance = kotlin.math.abs(position - clamped)
                    if (distance < bestDistance) {
                        bestDistance = distance
                        bestOrigin = position
                    }
                    // 重叠出现（如「哈哈」）也要看，但按片段长度跳进不影响取最近。
                    start += 1
                } else {
                    start += 1
                }
            }
        }
        return bestOrigin.takeIf { it >= 0 && bestDistance <= maxDrift }
    }

    private fun trimDanglingSurrogate(out: StringBuilder) {
        if (out.isEmpty()) return
        val last = out.last()
        if (last.code in 0xD800..0xDBFF) out.setLength(out.length - 1)
    }

    /** 与 iOS 完全一致的空白集合（UTF-16 单元）。 */
    fun isWhitespace(ch: Char): Boolean = when (ch.code) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20, 0x85, 0xA0, 0x1680,
        in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> false
    }

    /** 找到当前排版中包含该章内偏移的页；偏移落在章末之后归本章最后一页。 */
    fun pageIndex(chapterKey: String, offset: Int, anchors: List<PageAnchor>): Int? {
        var first: Int? = null
        var last: Int? = null
        for ((index, anchor) in anchors.withIndex()) {
            if (anchor.chapterKey != chapterKey) continue
            if (first == null) first = index
            last = index
            if (offset >= anchor.startOffset && offset < anchor.startOffset + anchor.length) return index
        }
        val firstIndex = first ?: return null
        val lastIndex = last ?: return null
        return if (offset < anchors[firstIndex].startOffset) firstIndex else lastIndex
    }

    /**
     * 新/旧 locator 统一换算成「这一页文本里的页内区间」。跨页标注只取本页交集，
     * 存量 `page:` 标注仍按原页号渲染（不丢旧标注）。
     */
    fun localRange(
        locator: String?,
        pageIndex: Int,
        chapterKey: String,
        chapterStartOffset: Int,
        pageLength: Int,
    ): LocalRange? {
        if (pageLength <= 0) return null
        return when (val target = parse(locator)) {
            is Target.LegacyPage -> {
                val start = target.start ?: return null
                val length = target.length ?: return null
                if (target.page != pageIndex || start < 0 || length <= 0 || start >= pageLength) return null
                LocalRange(start, minOf(length, pageLength - start))
            }
            is Target.Chapter -> {
                if (target.key != chapterKey || target.length <= 0 || target.offset < 0) return null
                val pageStart = chapterStartOffset.coerceAtLeast(0)
                val start = maxOf(target.offset, pageStart)
                val end = minOf(target.offset + target.length, pageStart + pageLength)
                if (start >= end) return null
                LocalRange(start - pageStart, end - start)
            }
            null -> null
        }
    }
}
