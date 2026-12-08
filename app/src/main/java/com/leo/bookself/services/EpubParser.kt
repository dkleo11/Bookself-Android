package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

data class EpubMeta(
    val title: String?,
    val author: String?,
    val coverEntry: String?,
    val spineEntries: List<String>,
)

/**
 * Minimal read-only EPUB reader — same approach as the iOS CoverExtractor:
 * container.xml → OPF → manifest/spine, no external EPUB library.
 */
object EpubParser {
    private val containerPath = "META-INF/container.xml"
    private val TAG_NAME = Regex("^</?\\s*([a-zA-Z][a-zA-Z0-9]*)")

    fun readMeta(file: File): EpubMeta {
        ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip) ?: return EpubMeta(null, null, null, emptyList())
            val opfBytes = readEntry(zip, opfPath) ?: return EpubMeta(null, null, null, emptyList())
            val baseDir = opfPath.substringBeforeLast('/', "")
            // OPF 是坏 XML 时只丢元数据 / spine，不能把整本书判成「导入失败」：
            // chapters() 会退到「zip 里所有 html」兜底，正文仍然读得出来。
            val doc = runCatching { newDocumentBuilder().parse(InputSource(ByteArrayInputStream(opfBytes))) }
                .getOrNull() ?: return EpubMeta(null, null, null, emptyList())

            fun textOf(tag: String): String? =
                doc.getElementsByTagNameNS("*", tag).item(0)?.textContent?.trim()?.ifEmpty { null }

            val title = textOf("title")
            val author = textOf("creator")

            val items = doc.getElementsByTagNameNS("*", "item")
            val manifest = HashMap<String, Pair<String, String>>() // id -> href, media-type
            var coverHref: String? = null
            for (i in 0 until items.length) {
                val el = items.item(i) as? Element ?: continue
                val id = el.getAttribute("id")
                val href = el.getAttribute("href")
                val type = el.getAttribute("media-type")
                manifest[id] = href to type
                val props = el.getAttribute("properties")
                if (coverHref == null && props.split(' ').contains("cover-image")) {
                    coverHref = href
                }
            }
            // EPUB2: <meta name="cover" content="cover-image"/>
            if (coverHref == null) {
                val metas = doc.getElementsByTagNameNS("*", "meta")
                for (i in 0 until metas.length) {
                    val el = metas.item(i) as? Element ?: continue
                    if (el.getAttribute("name").equals("cover", true)) {
                        val contentId = el.getAttribute("content")
                        coverHref = manifest[contentId]?.first
                        if (coverHref == null && contentId.contains('.')) coverHref = contentId
                    }
                }
            }
            if (coverHref == null) {
                coverHref = manifest.values.firstOrNull { (href, type) ->
                    type.startsWith("image/") && href.substringAfterLast('/').contains("cover", true)
                }?.first
            }

            val spine: List<String> = run {
                val refs = doc.getElementsByTagNameNS("*", "itemref")
                val result = ArrayList<String>()
                for (i in 0 until refs.length) {
                    val el = refs.item(i) as? Element ?: continue
                    // linear="no" 是封面 / 脚注等跳转目标，不属于正文顺序（iOS ImportService 同规则）。
                    if (el.getAttribute("linear").equals("no", true)) continue
                    val idRef = el.getAttribute("idref")
                    manifest[idRef]?.first?.let { result.add(resolve(baseDir, it)) }
                }
                result
            }

            return EpubMeta(
                title = title,
                author = author,
                coverEntry = coverHref?.let { resolve(baseDir, it) },
                spineEntries = spine,
            )
        }
    }

    /** One page per spine item, XHTML reduced to plain text (iOS parity). */
    fun chapterTexts(file: File): List<String> = chapters(file).map { it.text }

    data class Chapter(
        val title: String,
        val text: String,
        /** 章节稳定标识：spine 归一化 zip 路径（PDF 为 `pdf/<页下标>`）。跨端续读/标注锚点。 */
        val key: String = "",
        val links: List<EpubLink> = emptyList(),
        val anchors: Map<String, Int> = emptyMap(),
    )

    /** 章内链接：正文 UTF-16 range + 目标章下标（-1 = 目标不在本书内）+ 锚点 id。 */
    data class EpubLink(
        val start: Int,
        val length: Int,
        val targetChapter: Int,
        val anchor: String? = null,
    )

    private data class RawLink(val start: Int, val length: Int, val href: String?)

    /** 解析中间态：等全部章节读完、路径 → 下标表建好后，再解析跨章链接。 */
    private data class DraftChapter(
        val entry: String,
        val title: String,
        val text: String,
        val rawLinks: List<RawLink>,
        val anchors: Map<String, Int>,
        /** 归一化 zip 路径：两端一致的章节稳定标识（OPF href 可能带 %20，条目名带空格）。 */
        val key: String,
    )

    private data class LinkedHtml(
        val text: String,
        val links: List<RawLink>,
        val anchors: Map<String, Int>,
    )

    /** Chapters with titles (title tag → first line → 第 N 章), like iOS `chapterTitle`. */
    fun chapters(file: File): List<Chapter> {
        val meta = readMeta(file)
        ZipFile(file).use { zip ->
            val draft = ArrayList<DraftChapter>()
            for (entry in meta.spineEntries) {
                val bytes = readEntry(zip, entry) ?: continue
                val html = decodeChapterText(bytes)
                val parsed = linkedHtml(html)
                val text = parsed.text
                if (text.isBlank()) continue
                draft.add(
                    DraftChapter(
                        entry = entry,
                        title = chapterTitle(html, text, draft.size),
                        text = text,
                        rawLinks = parsed.links,
                        anchors = parsed.anchors,
                        key = normalizeZipPath(entry),
                    )
                )
            }
            if (draft.isNotEmpty()) return resolveChapters(draft)

            // spine 坏掉时退化为「manifest 里所有 HTML，按文件名排序」；此时链接全部禁用（iOS 同样处理）。
            val fallback = ArrayList<DraftChapter>()
            zip.entries().asSequence()
                .filter { !it.isDirectory }
                .filter {
                    // 扩展名大小写不敏感：`CH1.XHTML` 也是正文。
                    val lower = it.name.lowercase()
                    lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
                }
                .sortedBy { it.name }
                .forEach { e ->
                    val bytes = readBytes(zip, e) ?: return@forEach
                    val html = decodeChapterText(bytes)
                    val parsed = linkedHtml(html)
                    if (parsed.text.isNotBlank()) {
                        fallback.add(
                            DraftChapter(
                                entry = e.name,
                                title = chapterTitle(html, parsed.text, fallback.size),
                                text = parsed.text,
                                rawLinks = parsed.links,
                                anchors = parsed.anchors,
                                key = normalizeZipPath(e.name),
                            )
                        )
                    }
                }
            return fallback.map { Chapter(it.title, it.text, key = it.key, anchors = it.anchors) }
        }
    }

    /** 把每章里的 href 解析成「目标章节下标 + anchor」，跨章相对路径支持 `./`、`../` 与 `#fragment`。 */
    private fun resolveChapters(draft: List<DraftChapter>): List<Chapter> {
        val indexByPath = HashMap<String, Int>()
        for ((index, chapter) in draft.withIndex()) {
            indexByPath.putIfAbsent(chapter.entry, index)
            indexByPath.putIfAbsent(normalizeZipPath(chapter.entry), index)
        }
        val result = ArrayList<Chapter>(draft.size)
        for ((index, chapter) in draft.withIndex()) {
            val baseDir = chapter.entry.substringBeforeLast('/', "")
            val links = chapter.rawLinks.mapNotNull { raw ->
                val href = raw.href?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val pieces = href.split('#', limit = 2)
                val pathPart = pieces.getOrElse(0) { "" }.trim()
                val anchor = pieces.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                // 站外链接（http/mailto 等）不做成正文链接，避免误触打开浏览器。
                if (pathPart.contains("://") || pathPart.startsWith("mailto:")) return@mapNotNull null
                val target = if (pathPart.isEmpty() || pathPart == ".") {
                    index
                } else {
                    val combined = if (baseDir.isEmpty()) pathPart else "$baseDir/$pathPart"
                    indexByPath[normalizeZipPath(combined)] ?: -1
                }
                EpubLink(raw.start, raw.length, target, anchor)
            }
            result.add(Chapter(chapter.title, chapter.text, key = chapter.key, links = links, anchors = chapter.anchors))
        }
        return result
    }

    private fun chapterTitle(html: String, text: String, index: Int): String {
        val titleTag = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { decodeEntities(Regex("<[^>]*>").replace(it, "")).trim() }
        if (!titleTag.isNullOrEmpty() && titleTag.length <= 40) return titleTag
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (firstLine.isNotEmpty() && firstLine.length <= 24) return firstLine
        return "第 ${index + 1} 章"
    }

    fun extractCover(file: File, destination: File): Boolean {
        val meta = readMeta(file)
        val entry = meta.coverEntry ?: return false
        ZipFile(file).use { zip ->
            val bytes = readEntry(zip, entry) ?: return false
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
            destination.parentFile?.mkdirs()
            destination.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            return true
        }
    }

    /**
     * EPUB 是不可信输入：关掉外部实体 / 外部 DTD 解析，防止 `<!ENTITY xxe SYSTEM "file://…">`
     * 把本机文件读进书名或正文。各平台解析器不认某些 feature 时静默跳过。
     */
    private fun newDocumentBuilder(): javax.xml.parsers.DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { isExpandEntityReferences = false }
        }
        return factory.newDocumentBuilder()
    }

    private fun findOpfPath(zip: ZipFile): String? {
        val bytes = readEntry(zip, containerPath) ?: return null
        return runCatching {
            val doc = newDocumentBuilder()
                .parse(InputSource(ByteArrayInputStream(bytes)))
            val nodes = doc.getElementsByTagNameNS("*", "rootfile")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val path = el.getAttribute("full-path")
                if (path.isNotEmpty()) return@runCatching path
            }
            null
        }.getOrNull()
    }

    /**
     * 按 OPF/container 里的路径读 zip 条目。
     *
     * 路径的历史处理是「先百分号解码」，而 zip 条目名可能是原样带转义的
     * （`Chap%201.xhtml`）。精确查找一旦落空，整章正文会被静默跳过 ——
     * 这里再按归一化名字（顺便处理反斜杠 / `..` / 大小写）兜底命中。
     * 解码本身也要防坏转义：`URLDecoder` 遇到孤立的 `%` 会抛 IllegalArgumentException。
     */
    private fun readEntry(zip: ZipFile, path: String): ByteArray? {
        zip.getEntry(path)?.let { return readBytes(zip, it) }
        val decoded = runCatching { percentDecode(path) }.getOrNull()
        if (decoded != null && decoded != path) {
            zip.getEntry(decoded)?.let { return readBytes(zip, it) }
        }
        val wanted = normalizeZipPath(path)
        var caseInsensitive: ZipEntry? = null
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val normalized = normalizeZipPath(entry.name)
            if (normalized == wanted) return readBytes(zip, entry)
            if (caseInsensitive == null && normalized.equals(wanted, ignoreCase = true)) {
                caseInsensitive = entry
            }
        }
        return caseInsensitive?.let { readBytes(zip, it) }
    }

    private fun readBytes(zip: ZipFile, entry: ZipEntry): ByteArray? =
        runCatching { zip.getInputStream(entry).readBytes() }.getOrNull()

    private fun resolve(baseDir: String, href: String): String {
        val decoded = percentDecode(href.substringBefore('#')).replace('\\', '/')
        val combined = if (baseDir.isEmpty()) decoded else "$baseDir/$decoded"
        return normalizeZipPath(combined)
    }

    /**
     * 非 UTF-8 EPUB 不乱码（P2-26）：先 UTF-8 严格解码；失败回退 GB18030 / GBK；
     * 最后才用宽松 UTF-8（非法字节显示 �）。老中文 EPUB 多为 GBK。
     */
    private fun decodeChapterText(bytes: ByteArray): String {
        strictDecode(bytes, Charsets.UTF_8)?.let { return it }
        for (name in listOf("GB18030", "GBK")) {
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            strictDecode(bytes, charset)?.let { return it }
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun strictDecode(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun percentDecode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    /** 相对 href 的 ./ ../ 归一化，结果与 zip entry 名同一坐标系。 */
    private fun normalizeZipPath(raw: String): String {
        val parts = ArrayList<String>()
        for (part in percentDecode(raw).replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }

    /** XHTML → text with paragraph breaks. The iOS reader does the same strip. */
    fun htmlToText(html: String): String = linkedHtml(html).text

    /**
     * 一次遍历 HTML：同时产出纯文本、链接 Range（UTF-16）与锚点偏移。
     * 链接 Range 必须落在最终文本上，所以这里边扫描边折叠空白 / 换行。
     */
    private fun linkedHtml(html: String): LinkedHtml {
        val cleaned = html
            .replace(Regex("<head[^>]*>.*?</head>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")

        val output = StringBuilder(cleaned.length)
        val links = ArrayList<RawLink>()
        val anchors = HashMap<String, Int>()
        var linkStart = -1
        var linkHref: String? = null

        fun appendNewline() {
            while (output.isNotEmpty() && output.last() == ' ') output.deleteCharAt(output.length - 1)
            var count = 0
            var index = output.length - 1
            while (index >= 0 && output[index] == '\n') {
                count++
                index--
            }
            if (output.isNotEmpty() && count < 2) output.append('\n')
        }

        fun appendText(raw: String) {
            if (raw.isEmpty()) return
            val decoded = decodeEntities(raw.replace("\r\n", "\n").replace('\r', '\n'))
            for (ch in decoded) {
                when (ch) {
                    '\n' -> appendNewline()
                    '\t', ' ' -> if (output.isNotEmpty() && output.last() != ' ' && output.last() != '\n') {
                        output.append(' ')
                    }
                    else -> output.append(ch)
                }
            }
        }

        fun closeLink() {
            if (linkStart >= 0 && output.length > linkStart) {
                links.add(RawLink(linkStart, output.length - linkStart, linkHref))
            }
            linkStart = -1
            linkHref = null
        }

        var cursor = 0
        for (match in Regex("<[^>]*>").findAll(cleaned)) {
            if (match.range.first > cursor) appendText(cleaned.substring(cursor, match.range.first))
            val tag = match.value
            val lower = tag.lowercase()
            // 精确取标签名：`<a` 前缀会误吞 <aside>/<abbr>，`</a` 会误吞 </aside>。
            val name = TAG_NAME.find(lower)?.groupValues?.get(1)
            when {
                name == "a" && lower.startsWith("</") -> closeLink()
                name == "a" -> {
                    attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
                    if (linkStart < 0) {
                        linkStart = output.length
                        linkHref = attrValue("href", tag)
                    }
                }
                name == "br" -> appendNewline()
                lower.startsWith("</") && isBlockEndTag(lower) -> appendNewline()
                else -> attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
            }
            cursor = match.range.last + 1
        }
        if (cursor < cleaned.length) appendText(cleaned.substring(cursor))
        closeLink()

        // 裁掉首尾空白，并把链接 Range / 锚点一起平移。
        val rawText = output.toString()
        var start = 0
        var end = rawText.length
        while (start < end && rawText[start].isWhitespace()) start++
        while (end > start && rawText[end - 1].isWhitespace()) end--
        val text = rawText.substring(start, end)
        val adjustedLinks = links.mapNotNull { link ->
            val clippedStart = maxOf(link.start, start)
            val clippedEnd = minOf(link.start + link.length, end)
            if (clippedStart >= clippedEnd) null
            else RawLink(clippedStart - start, clippedEnd - clippedStart, link.href)
        }
        val adjustedAnchors = HashMap<String, Int>()
        for ((id, offset) in anchors) {
            val shifted = offset - start
            if (shifted in 0..text.length) adjustedAnchors[id] = shifted
        }
        return LinkedHtml(text, adjustedLinks, adjustedAnchors)
    }

    /** 与 htmlToText 共用同一套「块级标签换行」规则。 */
    private fun isBlockEndTag(lowerTag: String): Boolean {
        val names = listOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr",
            "blockquote", "section", "article", "pre")
        return names.any { lowerTag.startsWith("</$it") }
    }

    private fun attrValue(name: String, tag: String): String? {
        val match = Regex("$name\\s*=\\s*(\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE).find(tag) ?: return null
        val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
        return decodeEntities(value)
    }

    private fun decodeEntities(text: String): String {
        var out = text
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
        // 越界 / 代理区码点不能让字符静默消失（iOS 保留原始实体文本），
        // 只能整段保留 `&#x110000;` 这种原文。
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m ->
            numericEntity(m.groupValues[1], 16) ?: m.value
        }
        out = Regex("&#([0-9]+);").replace(out) { m ->
            numericEntity(m.groupValues[1], 10) ?: m.value
        }
        return out
    }

    private fun numericEntity(raw: String, radix: Int): String? {
        val code = raw.toIntOrNull(radix) ?: return null
        return runCatching { String(Character.toChars(code)) }.getOrNull()
    }
}
