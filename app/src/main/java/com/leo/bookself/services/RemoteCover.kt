package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Inflater

/**
 * 远端书的封面预览：直接从 SMB 服务器上的 EPUB 里抽封面图，**不下载整本书**。
 *
 * 与 iOS `RemoteCoverExtractor` / `RemoteZipReader` 同规则：
 * 1. 读文件尾部（≤ 64 KB）找 ZIP 的 EOCD → 中央目录；
 * 2. 读 `META-INF/container.xml` → OPF；
 * 3. 按 iOS 的优先级选封面条目（`meta name=cover` → `properties="cover-image"`
 *    → 文件名含 cover → 第一张图片），只 range 读那一个条目。
 *
 * 一本通常几十 KB 往返，书库一屏 10 本也就几百 KB。PDF 不做（PDFKit 需要整本，
 * iOS 同样只在本机文件命中后渲染首页）。
 *
 * 这一层不依赖 Android，可在 JVM 单测里用 [FileByteRangeSource] 直接跑。
 */
interface ByteRangeSource {
    suspend fun size(): Long
    suspend fun read(offset: Long, length: Int): ByteArray
}

/** 本机文件的 range 源（单测与「已下载到缓存」复用）。 */
class FileByteRangeSource(private val file: File) : ByteRangeSource {
    override suspend fun size(): Long = file.length()

    override suspend fun read(offset: Long, length: Int): ByteArray {
        if (length <= 0 || offset < 0) return ByteArray(0)
        RandomAccessFile(file, "r").use { handle ->
            val available = (handle.length() - offset).coerceAtLeast(0).toInt()
            val want = minOf(length, available)
            if (want <= 0) return ByteArray(0)
            handle.seek(offset)
            val buffer = ByteArray(want)
            handle.readFully(buffer)
            return buffer
        }
    }
}

/** SMB 上的 range 源（走 SmbClient.readRange，逐段取字节）。 */
class SmbByteRangeSource(
    private val smb: SmbClient,
    private val settings: ServerSettings,
    private val password: String,
    private val path: String,
) : ByteRangeSource {
    override suspend fun size(): Long = smb.fileSize(settings, password, path)

    override suspend fun read(offset: Long, length: Int): ByteArray =
        smb.readRange(settings, password, path, offset, length)
}

/**
 * 远端 ZIP 的最小只读实现：只解析中央目录，条目按需读「局部头 + 压缩数据」。
 * 与本地 `ZipReader` / iOS `RemoteZipReader` 的字段偏移一致。
 */
class RangeZipReader(private val source: ByteRangeSource) {
    data class Entry(
        val method: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    )

    private var entries: Map<String, Entry> = emptyMap()
    private var opened = false

    val names: List<String> get() = entries.keys.toList()

    suspend fun open(): Boolean {
        if (opened) return entries.isNotEmpty()
        opened = true
        val size = runCatching { source.size() }.getOrDefault(0L)
        if (size <= 22) return false
        val tailLength = minOf(size, 66_000L).toInt()
        val tail = runCatching { source.read(size - tailLength, tailLength) }.getOrNull()
            ?: return false
        if (tail.size < 22) return false

        val eocd = findEocdOffset(tail)
        if (eocd < 0) return false

        val cdSize = tail.u32(eocd + 12)
        val cdOffset = tail.u32(eocd + 16)
        if (cdSize <= 0 || cdOffset < 0 || cdOffset + cdSize > size || cdSize > MAX_CENTRAL_DIRECTORY) {
            return false
        }
        val cd = runCatching { source.read(cdOffset, cdSize.toInt()) }.getOrNull() ?: return false

        val parsed = LinkedHashMap<String, Entry>()
        var p = 0
        while (p + 46 <= cd.size && cd.u32(p) == 0x02014b50L) {
            val flags = cd.u16(p + 8)
            val method = cd.u16(p + 10)
            val compressed = cd.u32(p + 20)
            val uncompressed = cd.u32(p + 24)
            val nameLength = cd.u16(p + 28)
            val extraLength = cd.u16(p + 30)
            val commentLength = cd.u16(p + 32)
            val localOffset = cd.u32(p + 42)
            if (p + 46 + nameLength > cd.size) break
            val name = String(cd, p + 46, nameLength, Charsets.UTF_8)
            // 加密条目与 ZIP64 尺寸（0xFFFFFFFF）跳过，和本地 ZipReader 一致。
            val zip64 = compressed == 0xFFFFFFFFL || uncompressed == 0xFFFFFFFFL
            if (flags and 1 == 0 && (compressed > 0 || uncompressed == 0L) && !zip64) {
                parsed[name] = Entry(method, compressed, uncompressed, localOffset)
            }
            p += 46 + nameLength + extraLength + commentLength
        }
        entries = parsed
        return parsed.isNotEmpty()
    }

    suspend fun data(name: String): ByteArray? {
        val entry = entries[name] ?: return null
        if (entry.compressedSize <= 0 || entry.compressedSize > MAX_ENTRY_BYTES) return null
        val header = runCatching { source.read(entry.localHeaderOffset, 30) }.getOrNull()
            ?: return null
        if (header.size != 30 || header.u32(0) != 0x04034b50L) return null
        val nameLength = header.u16(26)
        val extraLength = header.u16(28)
        val start = entry.localHeaderOffset + 30 + nameLength + extraLength
        val raw = runCatching { source.read(start, entry.compressedSize.toInt()) }.getOrNull()
            ?: return null
        if (raw.isEmpty()) return null
        return when (entry.method) {
            0 -> raw
            8 -> inflate(raw, entry.uncompressedSize.toInt())
            else -> null
        }
    }

    private fun inflate(raw: ByteArray, expected: Int): ByteArray? {
        if (expected <= 0 || expected > MAX_ENTRY_BYTES) return null
        val inflater = Inflater(true) // ZIP 里是 raw deflate，没有 zlib 头
        try {
            inflater.setInput(raw)
            val out = ByteArray(expected)
            var total = 0
            while (total < expected && !inflater.finished()) {
                val read = inflater.inflate(out, total, expected - total)
                if (read <= 0) break
                total += read
            }
            // 少解出来的（截断 / CRC 不符）不猜，交给调用方回退生成封面。
            return if (total == expected) out else null
        } catch (e: Exception) {
            return null
        } finally {
            inflater.end()
        }
    }

    private fun ByteArray.u16(offset: Int): Int {
        if (offset < 0 || offset + 2 > size) return 0
        return (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun ByteArray.u32(offset: Int): Long {
        if (offset < 0 || offset + 4 > size) return 0
        return (this[offset].toLong() and 0xFF) or
            ((this[offset + 1].toLong() and 0xFF) shl 8) or
            ((this[offset + 2].toLong() and 0xFF) shl 16) or
            ((this[offset + 3].toLong() and 0xFF) shl 24)
    }

    private companion object {
        const val MAX_CENTRAL_DIRECTORY = 8L * 1024 * 1024
        const val MAX_ENTRY_BYTES = 24 * 1024 * 1024
    }
}

/**
 * 在 ZIP 尾部窗口里定位 EOCD（End Of Central Directory）记录的起点，找不到返回 -1。
 *
 * 只比对签名 `0x06054b50` 不够：压缩数据或存档注释里出现同样 4 个字节时会被误判，
 * 中央目录大小/偏移随之读成垃圾值 → 封面随机抽取失败。真实 EOCD 的注释长度字段必须
 * 正好等于记录之后剩余的字节数（EOCD 永远在文件末尾）。
 */
internal fun findEocdOffset(tail: ByteArray): Int {
    if (tail.size < 22) return -1
    var index = tail.size - 22
    while (index >= 0) {
        if (tail.u32At(index) == 0x06054b50L) {
            val commentLength = tail.u16At(index + 20)
            if (index + 22 + commentLength == tail.size) return index
        }
        index -= 1
    }
    return -1
}

private fun ByteArray.u16At(offset: Int): Int {
    if (offset < 0 || offset + 2 > size) return 0
    return (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)
}

private fun ByteArray.u32At(offset: Int): Long {
    if (offset < 0 || offset + 4 > size) return 0
    return (this[offset].toLong() and 0xFF) or
        ((this[offset + 1].toLong() and 0xFF) shl 8) or
        ((this[offset + 2].toLong() and 0xFF) shl 16) or
        ((this[offset + 3].toLong() and 0xFF) shl 24)
}

object RemoteCoverExtractor {
    /** 抽封面原始字节。读不到返回 null（调用方继续用生成封面）。 */
    suspend fun coverBytes(source: ByteRangeSource): ByteArray? {
        val zip = RangeZipReader(source)
        if (!zip.open()) return null
        val opfPath = packagePath(zip)
        val baseDir = opfPath?.substringBeforeLast('/', "") ?: ""
        val text = opfPath?.let { path -> zip.data(path)?.toString(Charsets.UTF_8) }

        if (text != null) {
            val items = tags("item", text)
            // 1) EPUB2 `<meta name="cover" content="item-id">`
            coverHrefOf(items, text)?.let { href ->
                zip.data(resolve(href, baseDir))?.let { return it }
            }
            // 2) EPUB3：properties 里声明 cover-image
            items.firstOrNull { attribute("properties", it)?.contains("cover-image") == true }
                ?.let { item ->
                    attribute("href", item)?.let { href ->
                        zip.data(resolve(href, baseDir))?.let { return it }
                    }
                }
            // 3) id / href 里带 cover 的图片条目
            for (item in items) {
                val href = attribute("href", item) ?: continue
                val type = attribute("media-type", item).orEmpty()
                if (!type.startsWith("image/")) continue
                val key = (attribute("id", item).orEmpty() + " " + href).lowercase()
                if (!key.contains("cover")) continue
                zip.data(resolve(href, baseDir))?.let { return it }
            }
            // 4) 清单里的第一张图片
            for (item in items) {
                val href = attribute("href", item) ?: continue
                val type = attribute("media-type", item).orEmpty()
                if (!type.startsWith("image/")) continue
                zip.data(resolve(href, baseDir))?.let { return it }
            }
        }

        // 5) OPF 解析不出来：直接在 zip 里找名字带 cover 的图片，再退到任意图片
        for (mustContainCover in listOf(true, false)) {
            for (name in imageExtensionNames(zip.names, mustContainCover)) {
                zip.data(name)?.let { return it }
            }
        }
        return null
    }

    /**
     * 远端 EPUB 的作者：与封面同一条 range 路径（container.xml → OPF），只解析
     * `dc:creator`，不读正文、不下载整本。读不到返回 null，调用方保持原状。
     *
     * 旧版从 SMB 目录建书时把作者写死成「家庭服务器」，服务器书首次刷新后由
     * 后台补全流程用这个函数拿真实作者。
     */
    suspend fun authorOf(source: ByteRangeSource): String? {
        val zip = RangeZipReader(source)
        if (!zip.open()) return null
        // container.xml 缺失 / 异常时，退到 zip 里任意 .opf（与封面兜底同级）。
        val opfPath = packagePath(zip)
            ?: zip.names.firstOrNull { it.endsWith(".opf", ignoreCase = true) }
            ?: return null
        val text = zip.data(opfPath)?.toString(Charsets.UTF_8) ?: return null
        return creatorOf(text)
    }

    /** OPF 里的第一个非空 `dc:creator`（含实体反转义、去内嵌标签）；没有返回 null。 */
    internal fun creatorOf(opfText: String): String? {
        val matches = CREATOR_TAG.findAll(opfText)
        for (match in matches) {
            val text = stripTags(match.groupValues[1])
                .let(::decodeEntities)
                .trim()
            if (text.isNotEmpty()) return text
        }
        return null
    }

    private fun stripTags(text: String): String = text.replace(Regex("<[^>]+>"), "")

    private fun decodeEntities(raw: String): String {
        var text = raw
        text = text.replace("&lt;", "<").replace("&gt;", ">")
        text = text.replace("&quot;", "\"").replace("&apos;", "'")
        text = Regex("&#x([0-9a-fA-F]+);").replace(text) { match ->
            match.groupValues[1].toIntOrNull(16)?.let { code ->
                runCatching { String(Character.toChars(code)) }.getOrNull()
            } ?: match.value
        }
        text = Regex("&#([0-9]+);").replace(text) { match ->
            match.groupValues[1].toIntOrNull()?.let { code ->
                runCatching { String(Character.toChars(code)) }.getOrNull()
            } ?: match.value
        }
        return text.replace("&amp;", "&")
    }

    /** EPUB2 `<meta name="cover" content="item-id">` → 对应图片条目 href。 */
    private fun coverHrefOf(items: List<String>, opfText: String): String? {
        val coverId = tags("meta", opfText)
            .firstOrNull { attribute("name", it)?.equals("cover", ignoreCase = true) == true }
            ?.let { attribute("content", it) }
            ?: return null
        val item = items.firstOrNull { attribute("id", it) == coverId }
        return item?.let { attribute("href", it) } ?: coverId.takeIf { it.contains('.') }
    }

    private fun imageExtensionNames(names: List<String>, mustContainCover: Boolean): List<String> =
        names.filter { name ->
            val lower = name.lowercase()
            val ext = lower.substringAfterLast('.', "")
            ext in IMAGE_EXTENSIONS && (!mustContainCover || lower.contains("cover"))
        }

    private suspend fun packagePath(zip: RangeZipReader): String? {
        val container = zip.data("META-INF/container.xml") ?: return null
        val text = container.toString(Charsets.UTF_8)
        return tags("rootfile", text).firstOrNull()?.let { attribute("full-path", it) }
    }

    private fun tags(name: String, text: String): List<String> =
        Regex("<$name\\s[^>]*", RegexOption.IGNORE_CASE).findAll(text).map { it.value }.toList()

    private fun attribute(name: String, tag: String): String? {
        val match = Regex("$name\\s*=\\s*(\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE).find(tag)
            ?: return null
        val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
        return value.replace("&amp;", "&")
    }

    private fun resolve(href: String, baseDir: String): String {
        val decoded = runCatching { java.net.URLDecoder.decode(href.replace("+", "%2B"), "UTF-8") }
            .getOrDefault(href)
            .replace('\\', '/')
            .substringBefore('#')
        val combined = if (baseDir.isEmpty()) decoded else "$baseDir/$decoded"
        val parts = ArrayList<String>()
        for (part in combined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")

    /**
     * `<dc:creator …>…</dc:creator>`（前缀可有可无、大小写不敏感）。
     * OPF 是 XML 片段，正则只取第一个非空 creator；不做完整 XML DOM 解析，
     * 因为 range 读回来的只是 OPF 文本，坏 XML 也不能让整条补全流程崩。
     */
    private val CREATOR_TAG = Regex(
        "<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?creator(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?creator\\s*>",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
}
