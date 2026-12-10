package com.leo.bookself.services

import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * 分页结果落盘缓存（E1）。
 *
 * 背景（实测基线见 `docs/eink-baseline.md`）：整本 1230 页一次分完要 **5449 ms**（中位），
 * 每次开书都重跑一遍 `StaticLayout`；二次打开目标 <500 ms。
 *
 * 设计要点：
 *  - 缓存内容是**分页蓝图**（每页：章节 key、起始偏移、文本长度、整章页标记、图片页标记），
 *    不存正文。正文按偏移从当前解析结果切出来，因此不会出现「缓存文本与最新解析文本
 *    不一致」的第二份真相。
 *  - key = (bookID, 字号, 页宽, 页高, 字体标识, 行距[, 字体版本]) 以及所有会改变行布局的
 *    参数（字距 / 两端对齐 / hyphenation / breakStrategy / 图注字号 / E-Ink / 有无插图读取器）。
 *    任一 key 项变化即 miss：文件名由「书 + 排版参数」摘要决定（同一本书换 mtime 会覆盖旧条目），
 *    文件头再逐项核对，双重保险。
 *  - 书文件变化也 miss：见 [FileIdentity] 的「大小 + 内容指纹」。**不能直接用 mtime**：
 *    `BookCache.cachedFile` 每次命中都会 `setLastModified` 做 LRU，服务器书的 mtime 每开一次
 *    都变；按 mtime 判会把「同一文件」误判成变化，永远 miss。
 *  - 上限 [DEFAULT_MAX_BYTES]（20 MB），超限按「最久未使用」淘汰（命中时刷新文件 mtime）。
 *  - 整章页不落盘：写入端永远写 `wholeChapter = false`，读取端遇到 `true` 直接当作损坏
 *    （整章一页只允许是「分页进行中」的临时状态）。
 *
 * 纯 JVM 逻辑（只用 java.io / java.security / java.util.zip），单测直接跑。
 */
class PaginationCache(
    val directory: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * 一本书 + 一个文件的身份。
     *
     * 不用 mtime 做失效判据的原因见类注释；[lastModified] 只保留作诊断输出，**不参与相等判定**。
     * [contentStamp] 取样「首 64KB + 尾 64KB + 文件大小」的 CRC32：整本 EPUB 只有几 MB，
     * 采样读 128KB 足够便宜（毫秒级），而替换文件（大小或内容变化）几乎必然改变指纹。
     */
    class FileIdentity(
        val bookId: String,
        val path: String,
        val sizeBytes: Long,
        val contentStamp: Long,
        val lastModified: Long = 0L,
    ) {
        override fun equals(other: Any?): Boolean =
            other is FileIdentity &&
                other.bookId == bookId &&
                other.path == path &&
                other.sizeBytes == sizeBytes &&
                other.contentStamp == contentStamp

        override fun hashCode(): Int {
            var result = bookId.hashCode()
            result = 31 * result + path.hashCode()
            result = 31 * result + sizeBytes.hashCode()
            result = 31 * result + contentStamp.hashCode()
            return result
        }

        override fun toString(): String =
            "FileIdentity(bookId=$bookId, path=$path, size=$sizeBytes, stamp=$contentStamp, mtime=$lastModified)"
    }

    /** 一套完整的分页输入（失效判据就是它逐项相等）。 */
    data class Key(
        val file: FileIdentity,
        val textSizePx: Float,
        val widthPx: Int,
        val heightPx: Int,
        /** 字体标识：调用方给的 `id@version`，或按字体度量算出的指纹（见 PageTextStyle.fontIdentity）。 */
        val fontIdentity: String,
        val fontVersion: Int,
        val lineSpacingMultiplier: Float,
        val letterSpacingEm: Float,
        val justify: Boolean,
        val hyphenationFrequency: Int,
        val breakStrategy: Int,
        val captionTextSizePx: Float,
        val eInk: Boolean,
        /** 分页时有没有插图读取器：能测图与不能测图排出来的页不同。 */
        val imagesMeasured: Boolean,
        /** 分页算法版本：算法改了必须让旧结果失效（改算法时手工 +1）。 */
        val algorithmVersion: Int = DEFAULT_ALGORITHM_VERSION,
    ) {
        /**
         * 同一本书 + 同一组排版参数共用一个文件：书文件 mtime/大小变了 → 文件头核对失败 →
         * miss 后覆盖写回，不会留下「同一本书每种 mtime 一份」的垃圾。
         */
        internal fun fileStem(): String = sha256Hex(
            buildString {
                append(file.bookId).append('\u0000')
                append(file.path).append('\u0000')
                append(floatBits(textSizePx)).append('\u0000')
                append(widthPx).append('\u0000')
                append(heightPx).append('\u0000')
                append(fontIdentity).append('\u0000')
                append(fontVersion).append('\u0000')
                append(floatBits(lineSpacingMultiplier)).append('\u0000')
                append(floatBits(letterSpacingEm)).append('\u0000')
                append(if (justify) 1 else 0).append('\u0000')
                append(hyphenationFrequency).append('\u0000')
                append(breakStrategy).append('\u0000')
                append(floatBits(captionTextSizePx)).append('\u0000')
                append(if (eInk) 1 else 0).append('\u0000')
                append(if (imagesMeasured) 1 else 0).append('\u0000')
                append(algorithmVersion)
            }
        )

        /** 除 [FileIdentity.lastModified]（LRU 触碰）之外逐项相等。 */
        internal fun matches(other: Key): Boolean =
            file == other.file &&
                textSizePx == other.textSizePx &&
                widthPx == other.widthPx &&
                heightPx == other.heightPx &&
                fontIdentity == other.fontIdentity &&
                fontVersion == other.fontVersion &&
                lineSpacingMultiplier == other.lineSpacingMultiplier &&
                letterSpacingEm == other.letterSpacingEm &&
                justify == other.justify &&
                hyphenationFrequency == other.hyphenationFrequency &&
                breakStrategy == other.breakStrategy &&
                captionTextSizePx == other.captionTextSizePx &&
                eInk == other.eInk &&
                imagesMeasured == other.imagesMeasured &&
                algorithmVersion == other.algorithmVersion
    }

    /** 页内插图（文本页的占位符插图 / 图片页本身）：尺寸是分页算好的，渲染照用。 */
    data class ImageRecord(
        val index: Int = 0,
        val entry: String? = null,
        val caption: String? = null,
        val widthPx: Int = 0,
        val heightPx: Int = 0,
        val imageWidthPx: Int = 0,
        val imageHeightPx: Int = 0,
    )

    /**
     * 一页的蓝图。[wholeChapter] 永远为 false（整章页不许落盘）；[imagePage] 为 true 时
     * [imageOffset] 是该图在本章 `images` 里的字符偏移，[images] 恰好 1 项。
     * 文本页的 [images] 是页内占位符插图（[ImageRecord.index] = 页内偏移）。
     */
    data class PageRecord(
        val chapterKey: String,
        val start: Int,
        val length: Int,
        val wholeChapter: Boolean = false,
        val imagePage: Boolean = false,
        val imageOffset: Int = 0,
        val images: List<ImageRecord> = emptyList(),
    )

    data class Snapshot(
        val lineHeightPx: Float,
        val chapterCount: Int,
        val pages: List<PageRecord>,
    )

    private val lock = Any()

    /**
     * 读缓存。任何异常（文件损坏 / 截断 / 版本不符 / key 不匹配）都返回 null（= miss），
     * 绝不抛出——分页缓存坏掉不能影响开书。
     */
    fun load(key: Key): Snapshot? = synchronized(lock) {
        val file = fileFor(key)
        if (!file.isFile) return null
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (length <= 0 || length > MAX_ENTRY_BYTES) {
            runCatching { file.delete() }
            return null
        }
        val text = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val snapshot = runCatching { parse(key, text) }.getOrNull() ?: return null
        // 命中 → 把文件 mtime 推新（淘汰顺序 = 最久未使用）。
        runCatching { file.setLastModified(clock()) }
        snapshot
    }

    /**
     * 写缓存：先写临时文件再 rename，避免中途被杀留下半个文件。
     * 返回 false 表示这次没写（内容超单文件上限 / 写失败）；调用方可忽略。
     */
    fun save(
        key: Key,
        lineHeightPx: Float,
        chapterCount: Int,
        pages: List<PageRecord>,
    ): Boolean = synchronized(lock) {
        if (pages.isEmpty()) return false
        val body = runCatching { encode(key, lineHeightPx, chapterCount, pages) }.getOrNull() ?: return false
        if (body.length.toLong() > MAX_ENTRY_BYTES) return false
        val dir = directory
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val target = fileFor(key)
        // 唯一临时名 + 原子替换：固定 `x.tmp` 在两路并发写同一 key 时（重排 + 旋转）
        // 会互相截断；先删目标再 rename 会把「新写失败」变成「旧缓存也没了」。
        val tmp = File.createTempFile(target.name + ".", ".tmp", dir)
        val written = runCatching {
            tmp.writeText(body, StandardCharsets.UTF_8)
            runCatching { tmp.setLastModified(clock()) }
            runCatching {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }.recoverCatching {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.getOrThrow()
            true
        }.getOrDefault(false)
        if (!written) {
            runCatching { tmp.delete() }
            return false
        }
        prune()
        true
    }

    fun clear() {
        synchronized(lock) {
            directory.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    internal fun fileFor(key: Key): File = File(directory, key.fileStem() + SUFFIX)

    internal fun totalBytesForTest(): Long =
        synchronized(lock) { cachedFiles().sumOf { it.length() } }

    internal fun fileCountForTest(): Int = synchronized(lock) { cachedFiles().size }

    /** 超过总上限时按最久未使用（mtime 最旧）逐个删除。 */
    private fun prune() {
        val files = cachedFiles()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= maxBytes) break
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) total -= size
        }
    }

    private fun cachedFiles(): List<File> =
        directory.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }?.toList() ?: emptyList()

    private fun encode(
        key: Key,
        lineHeightPx: Float,
        chapterCount: Int,
        pages: List<PageRecord>,
    ): String = buildString {
        append(MAGIC).append('\t')
        append(FORMAT_VERSION).append('\t')
        append(key.algorithmVersion).append('\t')
        append(escape(key.file.bookId)).append('\t')
        append(escape(key.file.path)).append('\t')
        append(key.file.sizeBytes).append('\t')
        append(key.file.contentStamp).append('\t')
        append(key.file.lastModified).append('\t')
        append(floatBits(key.textSizePx)).append('\t')
        append(key.widthPx).append('\t')
        append(key.heightPx).append('\t')
        append(escape(key.fontIdentity)).append('\t')
        append(key.fontVersion).append('\t')
        append(floatBits(key.lineSpacingMultiplier)).append('\t')
        append(floatBits(key.letterSpacingEm)).append('\t')
        append(if (key.justify) 1 else 0).append('\t')
        append(key.hyphenationFrequency).append('\t')
        append(key.breakStrategy).append('\t')
        append(floatBits(key.captionTextSizePx)).append('\t')
        append(if (key.eInk) 1 else 0).append('\t')
        append(if (key.imagesMeasured) 1 else 0).append('\t')
        append(floatBits(lineHeightPx)).append('\t')
        append(chapterCount).append('\t')
        append(pages.size)
        for (page in pages) {
            append('\n')
            append(escape(page.chapterKey)).append(',')
            append(page.start).append(',')
            append(page.length).append(',')
            append(
                (if (page.wholeChapter) FLAG_WHOLE_CHAPTER else 0) or
                    (if (page.imagePage) FLAG_IMAGE_PAGE else 0)
            ).append(',')
            append(page.imageOffset).append(',')
            append(encodeImages(page.images))
        }
    }

    private fun parse(expected: Key, text: String): Snapshot? {
        val lines = text.split('\n')
        if (lines.size < 2) return null
        val header = lines[0].split('\t')
        if (header.size != HEADER_FIELDS || header[0] != MAGIC) return null
        if (header[1].toIntOrNull() != FORMAT_VERSION) return null
        val algorithmVersion = header[2].toIntOrNull() ?: return null
        val file = FileIdentity(
            bookId = unescape(header[3]),
            path = unescape(header[4]),
            sizeBytes = header[5].toLongOrNull() ?: return null,
            contentStamp = header[6].toLongOrNull() ?: return null,
            // mtime 只作诊断：LRU 触碰会改它，不参与命中判定。
            lastModified = header[7].toLongOrNull() ?: 0L,
        )
        val key = Key(
            file = file,
            textSizePx = bitsToFloat(header[8]) ?: return null,
            widthPx = header[9].toIntOrNull() ?: return null,
            heightPx = header[10].toIntOrNull() ?: return null,
            fontIdentity = unescape(header[11]),
            fontVersion = header[12].toIntOrNull() ?: return null,
            lineSpacingMultiplier = bitsToFloat(header[13]) ?: return null,
            letterSpacingEm = bitsToFloat(header[14]) ?: return null,
            justify = (header[15].toIntOrNull() ?: return null) != 0,
            hyphenationFrequency = header[16].toIntOrNull() ?: return null,
            breakStrategy = header[17].toIntOrNull() ?: return null,
            captionTextSizePx = bitsToFloat(header[18]) ?: return null,
            eInk = (header[19].toIntOrNull() ?: return null) != 0,
            imagesMeasured = (header[20].toIntOrNull() ?: return null) != 0,
            algorithmVersion = algorithmVersion,
        )
        if (!key.matches(expected)) return null
        val lineHeightPx = bitsToFloat(header[21]) ?: return null
        if (!lineHeightPx.isFinite() || lineHeightPx <= 0f) return null
        val chapterCount = header[22].toIntOrNull() ?: return null
        val pageCount = header[23].toIntOrNull() ?: return null
        if (chapterCount <= 0) return null
        if (pageCount <= 0 || lines.size - 1 != pageCount) return null
        val pages = ArrayList<PageRecord>(pageCount)
        for (index in 1..pageCount) {
            pages.add(parsePage(lines[index]) ?: return null)
        }
        return Snapshot(lineHeightPx, chapterCount, pages)
    }

    private fun parsePage(line: String): PageRecord? {
        if (line.isEmpty()) return null
        // 第 6 项（图片）本身用 ',' 分隔并整体转义，split(limit = 6) 保住它。
        val parts = line.split(',', limit = PAGE_FIELDS)
        if (parts.size != PAGE_FIELDS) return null
        val start = parts[1].toIntOrNull() ?: return null
        val length = parts[2].toIntOrNull() ?: return null
        if (start < 0 || length < 0) return null
        val flags = parts[3].toIntOrNull() ?: return null
        if (flags and FLAG_MASK.inv() != 0) return null
        val imageOffset = parts[4].toIntOrNull() ?: return null
        if (imageOffset < 0) return null
        return PageRecord(
            chapterKey = unescape(parts[0]),
            start = start,
            length = length,
            wholeChapter = flags and FLAG_WHOLE_CHAPTER != 0,
            imagePage = flags and FLAG_IMAGE_PAGE != 0,
            imageOffset = imageOffset,
            images = parseImages(parts[5]) ?: return null,
        )
    }

    private fun encodeImages(images: List<ImageRecord>): String {
        // 空列表也要写一个非空占位：page 行按 limit=6 切字段，末尾的空串会被吞掉。
        if (images.isEmpty()) return NULL_MARK
        fun nullable(value: String?): String = value?.let { escape(it) } ?: NULL_MARK
        return images.joinToString(IMAGE_SEPARATOR.toString()) { image ->
            buildString {
                append(image.index).append(',')
                append(nullable(image.entry)).append(',')
                append(nullable(image.caption)).append(',')
                append(image.widthPx).append(',')
                append(image.heightPx).append(',')
                append(image.imageWidthPx).append(',')
                append(image.imageHeightPx)
            }
        }
    }

    private fun parseImages(field: String): List<ImageRecord>? {
        if (field.isEmpty() || field == NULL_MARK) return emptyList()
        val result = ArrayList<ImageRecord>()
        for (raw in field.split(IMAGE_SEPARATOR)) {
            val parts = raw.split(',')
            if (parts.size != IMAGE_FIELDS) return null
            val index = parts[0].toIntOrNull() ?: return null
            if (index < 0) return null
            fun nullable(value: String): String? = if (value == NULL_MARK) null else unescape(value)
            val width = parts[3].toIntOrNull() ?: return null
            val height = parts[4].toIntOrNull() ?: return null
            val imageWidth = parts[5].toIntOrNull() ?: return null
            val imageHeight = parts[6].toIntOrNull() ?: return null
            if (width < 0 || height < 0 || imageWidth < 0 || imageHeight < 0) return null
            result.add(
                ImageRecord(
                    index = index,
                    entry = nullable(parts[1]),
                    caption = nullable(parts[2]),
                    widthPx = width,
                    heightPx = height,
                    imageWidthPx = imageWidth,
                    imageHeightPx = imageHeight,
                )
            )
        }
        return result
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 20L * 1024 * 1024
        const val SUFFIX: String = ".pag"
        const val FORMAT_VERSION: Int = 1
        /** 分页算法变了要让旧结果整体失效：BookPaginator 每次改算法时把它 +1。 */
        const val DEFAULT_ALGORITHM_VERSION: Int = 1

        private const val MAGIC = "bookself-pagination"
        /** 单文件上限：再大也不写（1230 页 ≈ 60KB，正常书远达不到）。 */
        private const val MAX_ENTRY_BYTES = 8L * 1024 * 1024
        private const val HEADER_FIELDS = 24
        private const val PAGE_FIELDS = 6
        private const val IMAGE_FIELDS = 7
        private const val IMAGE_SEPARATOR = '|'
        private const val NULL_MARK = "~"
        private const val FLAG_WHOLE_CHAPTER = 1
        private const val FLAG_IMAGE_PAGE = 2
        private const val FLAG_MASK = FLAG_WHOLE_CHAPTER or FLAG_IMAGE_PAGE
        private const val SAMPLE_BYTES = 64 * 1024

        /**
         * 计算一本书的身份。[bookId] 优先用调用方给的真实 book id；没有时退化成
         * 「文件绝对路径」的稳定摘要（同一本书稳定、不同书不同，且含路径所以换目录/换 profile
         * 不会串用）。纯 IO，读首尾各 64KB。
         */
        fun identityFor(file: File, bookId: String? = null): FileIdentity {
            val absolutePath = file.absolutePath
            val id = bookId?.takeIf { it.isNotBlank() }
                ?: "path:" + sha256Hex(absolutePath).take(24)
            val size = runCatching { file.length() }.getOrDefault(0L)
            val stamp = runCatching { contentStamp(file, size) }.getOrDefault(0L)
            val modified = runCatching { file.lastModified() }.getOrDefault(0L)
            return FileIdentity(id, absolutePath, size, stamp, modified)
        }

        internal fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(text.toByteArray(StandardCharsets.UTF_8))
            return bytes.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        }

        /** 首 64KB + 尾 64KB + 大小的 CRC32（大文件也只读 128KB）。 */
        private fun contentStamp(file: File, size: Long): Long {
            val crc = CRC32()
            crc.update(java.nio.ByteBuffer.allocate(8).putLong(size).array())
            val headLength = minOf(size, SAMPLE_BYTES.toLong()).toInt()
            if (headLength > 0) {
                FileInputStream(file).use { input ->
                    var remaining = headLength
                    val buffer = ByteArray(minOf(SAMPLE_BYTES, headLength))
                    while (remaining > 0) {
                        val read = input.read(buffer, 0, minOf(remaining, buffer.size))
                        if (read <= 0) break
                        crc.update(buffer, 0, read)
                        remaining -= read
                    }
                }
            }
            if (size > SAMPLE_BYTES) {
                val tailLength = minOf(size - SAMPLE_BYTES, SAMPLE_BYTES.toLong()).toInt()
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(size - tailLength)
                    val buffer = ByteArray(tailLength)
                    var offset = 0
                    while (offset < tailLength) {
                        val read = raf.read(buffer, offset, tailLength - offset)
                        if (read <= 0) break
                        offset += read
                    }
                    crc.update(buffer, 0, offset)
                }
            }
            return crc.value
        }

        private fun floatBits(value: Float): Int = java.lang.Float.floatToRawIntBits(
            if (value == 0f) 0f else value
        )

        private fun bitsToFloat(text: String): Float? {
            val bits = text.toIntOrNull() ?: return null
            val value = java.lang.Float.intBitsToFloat(bits)
            if (!value.isFinite()) return null
            return value
        }

        private fun escape(value: String): String {
            if (value.isEmpty()) return value
            val out = StringBuilder(value.length)
            for (character in value) {
                when (character) {
                    '%' -> out.append("%25")
                    '\t' -> out.append("%09")
                    '\n' -> out.append("%0A")
                    '\r' -> out.append("%0D")
                    ',' -> out.append("%2C")
                    IMAGE_SEPARATOR -> out.append("%7C")
                    '~' -> out.append("%7E")
                    else -> out.append(character)
                }
            }
            return out.toString()
        }

        private fun unescape(value: String): String {
            if ('%' !in value) return value
            val out = StringBuilder(value.length)
            var index = 0
            while (index < value.length) {
                val character = value[index]
                if (character == '%' && index + 2 < value.length) {
                    val code = value.substring(index + 1, index + 3).toIntOrNull(16)
                    if (code != null) {
                        out.append(code.toChar())
                        index += 3
                        continue
                    }
                }
                out.append(character)
                index += 1
            }
            return out.toString()
        }
    }
}
