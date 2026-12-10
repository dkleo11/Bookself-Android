package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.WeakHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

data class EpubMeta(
    val title: String?,
    val author: String?,
    val coverEntry: String?,
    val spineEntries: List<String>,
    /** EPUB3 导航文档（manifest properties 含 nav），目录真实标题从这里读。 */
    val navEntry: String? = null,
    /** EPUB2 NCX（media-type application/x-dtbncx+xml），没有 nav 时用它。 */
    val ncxEntry: String? = null,
)

/**
 * Minimal read-only EPUB reader — same approach as the iOS CoverExtractor:
 * container.xml → OPF → manifest/spine, no external EPUB library.
 */
object EpubParser {
    private val containerPath = "META-INF/container.xml"
    private val TAG_NAME = Regex("^</?\\s*([a-zA-Z][a-zA-Z0-9]*)")

    /**
     * 「归一化条目名 → ZipEntry」索引，按 ZipFile 实例缓存（弱引用，ZipFile 关闭/回收后自动丢弃）。
     *
     * P1-8：以前 readEntry 每次 miss 都 `zip.entries()` 全表扫一遍；300 章的 EPUB 是
     * O(章数 × 条目数) 的字符串归一化，打开/分页在墨水屏上要等好几秒。这个索引只在第一次
     * 兜底查找时建一次，之后 O(1)。ZipFile 交给这里时仍是打开状态；ZipEntry 本身不引用
     * ZipFile，所以值不会把被弱引用的 key 又拉住。
     */
    private val entryIndexCache = WeakHashMap<ZipFile, EntryIndex>()

    private class EntryIndex(
        /** 归一化（百分号解码、反斜杠、`..`、去空段）后的条目名 → 条目。 */
        val normalized: Map<String, ZipEntry>,
        /** 小写归一化名 → 条目：大小写不敏感兜底。 */
        val lowercased: Map<String, ZipEntry>,
    )

    private fun entryIndexFor(zip: ZipFile): EntryIndex = synchronized(entryIndexCache) {
        entryIndexCache[zip]?.let { return it }
        val normalized = HashMap<String, ZipEntry>()
        val lowercased = HashMap<String, ZipEntry>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val name = normalizeZipPath(entry.name)
            normalized.putIfAbsent(name, entry)
            lowercased.putIfAbsent(name.lowercase(), entry)
        }
        EntryIndex(normalized, lowercased).also { entryIndexCache[zip] = it }
    }

    /** 就地注释块允许的标签名（与 iOS `isNoteBlockTag` 同一集合）。 */
    private val SKIP_NOTE_BLOCK_TAGS = setOf(
        "aside", "section", "div", "article", "p", "li", "ol", "ul", "blockquote", "td",
    )
    private const val XML_NAMESPACE = "http://www.w3.org/XML/1998/namespace"
    /** 注释弹窗正文上限（字符）：href 指向整节尾注时也只取开头一段。 */
    private const val MAX_NOTE_CHARS = 1000
    private const val OPS_NAMESPACE = "http://www.idpf.org/2007/ops"

    /** 块级元素：注释正文的边界、以及 `<br>` 之外的换行来源。 */
    private val NOTE_BLOCK_TAGS = setOf(
        "p", "div", "li", "ul", "ol", "dl", "dd", "dt", "td", "th", "tr", "blockquote",
        "aside", "section", "article", "figure", "figcaption", "pre",
        "h1", "h2", "h3", "h4", "h5", "h6",
    )

    /** 段落级块：读注释正文时到 `</p>` / `</li>` 就停，不越过它去拿下一段正文。 */
    private val NOTE_PARAGRAPH_TAGS = setOf(
        "p", "li", "dd", "dt", "td", "th", "blockquote", "figcaption", "pre",
        "h1", "h2", "h3", "h4", "h5", "h6",
    )

    /** 只由这些字形组成的链接是「返回正文」的回跳箭头。 */
    private const val BACKLINK_GLYPHS = "↩↑↵⇧⏎↖←」』"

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
            var navHref: String? = null
            var ncxHref: String? = null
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
                // EPUB3 nav / EPUB2 NCX：目录的真实标题只从这两个文件里取。
                if (navHref == null && props.split(' ').contains("nav")) navHref = href
                if (ncxHref == null && type.equals("application/x-dtbncx+xml", true)) ncxHref = href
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
            // 有些 EPUB2 的 NCX 只在 <spine toc="ncx"> 里引用，manifest 的 media-type 不规范：
            // 只要 spine 指明 toc，就按那一条读目录。
            if (ncxHref == null) {
                val spineElement = doc.getElementsByTagNameNS("*", "spine").item(0) as? Element
                val tocId = spineElement?.getAttribute("toc").orEmpty()
                if (tocId.isNotBlank()) ncxHref = manifest[tocId]?.first
            }

            return EpubMeta(
                title = title,
                author = author,
                coverEntry = coverHref?.let { resolve(baseDir, it) },
                spineEntries = spine,
                navEntry = navHref?.let { resolve(baseDir, it) },
                ncxEntry = ncxHref?.let { resolve(baseDir, it) },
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
        /**
         * 章内插图。**不占正文字符**：`offset` 是「图片出现在第几个 UTF-16 字符之前」，
         * 所以正文与 iOS 的纯文本逐字节一致（locator 的章内偏移不会因为插图而漂移）。
         * 分页时插图单独成页。
         */
        val images: List<EpubImage> = emptyList(),
    )

    /** 章内插图：`entry` 是 zip 条目（相对路径已归一化），`inline` 是 data URI 解出的字节。 */
    data class EpubImage(
        val offset: Int,
        val entry: String? = null,
        val inline: ByteArray? = null,
        /**
         * 图注（`<figcaption>`）文字。与 iOS 同口径：图注**不留在正文**里，而是并进
         * 图片 attachment 一起排版/绘制，图片与图注永远同页、同一 glyph。
         *
         * 图注从正文移除会改变章内字符数（iOS 早已如此），因此解析器版本变化由
         * `FootnoteOffsetMigration`（reanchor）按 locator 校验片段重新锚定旧标注。
         */
        val caption: String? = null,
    )

    /** 章内链接：正文 UTF-16 range + 目标章下标（-1 = 目标不在本书内）+ 锚点 id。 */
    data class EpubLink(
        val start: Int,
        val length: Int,
        val targetChapter: Int,
        val anchor: String? = null,
        /**
         * 脚注/尾注正文：只有「点击直接弹注释」的引用（同文件锚点、aside 注释块、
         * 图标型标记、或目标根本不在正文页序里）才有值；跨文档的尾注引用留 null，
         * 点击按普通内链直接跳过去（不弹面板、不问「是否跳转」）。
         */
        val footnote: String? = null,
        /** 图标型脚注标记（`<a><img/></a>`）的图片 zip 条目：渲染成可点的小图标。 */
        val icon: String? = null,
    )

    private data class RawLink(
        val start: Int,
        val length: Int,
        val href: String?,
        /** 这一条是脚注/尾注引用（解析完目标文件后再填 footnote 正文）。 */
        val noteRef: Boolean = false,
        /** href 只有 `#anchor`：目标与被引用文字在同一文档里。 */
        val sameDoc: Boolean = false,
        /** 链接里包的图（图标型脚注标记）原始 src。 */
        val icon: String? = null,
        val iconAlt: String? = null,
    )

    /** 注释目标：正文 + 它是不是 `aside[epub:type=footnote|endnote]` 这类注释块。 */
    private data class NoteTarget(val text: String, val noteBlock: Boolean)

    /** 解析中间态里的插图：章内偏移 + 原始 href（相对路径或 data URI）。 */
    private data class RawImage(
        val offset: Int,
        val href: String,
        /** 图注（已从正文里摘掉）：分页/渲染把它并进图片 attachment。 */
        val caption: String? = null,
    )

    /** 解析中间态：等全部章节读完、路径 → 下标表建好后，再解析跨章链接。 */
    private data class DraftChapter(
        val entry: String,
        val title: String,
        val text: String,
        val rawLinks: List<RawLink>,
        val anchors: Map<String, Int>,
        /** 归一化 zip 路径：两端一致的章节稳定标识（OPF href 可能带 %20，条目名带空格）。 */
        val key: String,
        val rawImages: List<RawImage> = emptyList(),
    )

    private data class LinkedHtml(
        val text: String,
        val links: List<RawLink>,
        val anchors: Map<String, Int>,
        val images: List<RawImage> = emptyList(),
    )

    /** Chapters with titles (title tag → first line → 第 N 章), like iOS `chapterTitle`. */
    fun chapters(file: File): List<Chapter> {
        val meta = readMeta(file)
        ZipFile(file).use { zip ->
            // 真实 EPUB 目录（nav/NCX）→ 章节稳定路径的标题；找不到才退回 title/首行。
            val tocTitles = readTocTitles(zip, meta)
            val draft = ArrayList<DraftChapter>()
            for (entry in meta.spineEntries) {
                val bytes = readEntry(zip, entry) ?: continue
                val html = decodeChapterText(bytes)
                val parsed = linkedHtml(html)
                val text = parsed.text
                // 只有插图的章节（分卷扉页、图版页）以前会被当成「空章」丢掉，
                // 连带整张图消失；有图就保留。
                if (text.isBlank() && parsed.images.isEmpty()) continue
                draft.add(
                    DraftChapter(
                        entry = entry,
                        title = tocTitles[normalizeZipPath(entry)]
                            ?: chapterTitle(html, text, draft.size),
                        text = text,
                        rawLinks = parsed.links,
                        anchors = parsed.anchors,
                        key = normalizeZipPath(entry),
                        rawImages = parsed.images,
                    )
                )
            }
            if (draft.isNotEmpty()) return resolveChapters(draft, collectFootnotes(zip, draft))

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
                    if (parsed.text.isNotBlank() || parsed.images.isNotEmpty()) {
                        fallback.add(
                            DraftChapter(
                                entry = e.name,
                                title = tocTitles[normalizeZipPath(e.name)]
                                    ?: chapterTitle(html, parsed.text, fallback.size),
                                text = parsed.text,
                                rawLinks = parsed.links,
                                anchors = parsed.anchors,
                                key = normalizeZipPath(e.name),
                                rawImages = parsed.images,
                            )
                        )
                    }
                }
            return fallback.map {
                Chapter(it.title, it.text, key = it.key, anchors = it.anchors, images = resolveImages(it))
            }
        }
    }

    /**
     * 真实 EPUB 目录标题：优先 EPUB3 nav 文档（`properties="nav"`），其次 EPUB2 NCX。
     *
     * 只把「目标文件路径 → 第一处标题」放进 map；章节标题仍以 spine 归一化路径为 key，
     * 所以目录名称变准了，跨端 locator / 章节 key 一个字节都不会变。nav 或 NCX 解析失败
     * 时返回空表，调用方继续用 `<title>` / 首行 / 「第 N 章」兜底。
     */
    private fun readTocTitles(zip: ZipFile, meta: EpubMeta): Map<String, String> {
        val result = HashMap<String, String>()

        fun accept(baseDir: String, rawHref: String?, rawTitle: String?) {
            val href = rawHref?.trim().orEmpty()
            val title = rawTitle?.trim().orEmpty()
            if (href.isEmpty() || title.isEmpty()) return
            if (href.contains("://")) return
            val path = href.substringBefore('#').trim()
            if (path.isEmpty()) return
            val key = normalizeZipPath(resolve(baseDir, path))
            if (key.isEmpty()) return
            if (result[key].isNullOrBlank()) result[key] = title
        }

        meta.navEntry?.let { entry ->
            val bytes = readEntry(zip, entry) ?: return@let
            val html = decodeChapterText(bytes)
            val baseDir = entry.substringBeforeLast('/', "")
            val doc = runCatching {
                newDocumentBuilder().parse(InputSource(ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))))
            }.getOrNull()
            if (doc != null) {
                val anchors = doc.getElementsByTagNameNS("*", "a")
                for (i in 0 until anchors.length) {
                    val el = anchors.item(i) as? Element ?: continue
                    accept(baseDir, el.getAttribute("href"), el.textContent)
                }
            } else {
                // nav 是 XHTML，可能带 `&nbsp;` 等 XML 未定义实体；DOM 失败时退回正则。
                Regex("<a[^>]*href\\s*=\\s*(['\"])([^'\"]+)\\1[^>]*>(.*?)</a>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    .findAll(html)
                    .forEach { match ->
                        accept(
                            baseDir,
                            match.groupValues[2],
                            stripTags(decodeEntities(match.groupValues[3])),
                        )
                    }
            }
        }

        // EPUB3 没有 nav（或 nav 一项都没解析出来）才读 NCX；两者都有时 nav 优先。
        if (result.isEmpty()) {
            meta.ncxEntry?.let { entry ->
                val bytes = readEntry(zip, entry) ?: return@let
                val xml = decodeChapterText(bytes)
                val baseDir = entry.substringBeforeLast('/', "")
                val doc = runCatching {
                    newDocumentBuilder().parse(InputSource(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))))
                }.getOrNull()
                if (doc != null) {
                    val points = doc.getElementsByTagNameNS("*", "navPoint")
                    for (i in 0 until points.length) {
                        val point = points.item(i) as? Element ?: continue
                        val label = point.getElementsByTagNameNS("*", "text").item(0)?.textContent
                        val src = point.getElementsByTagNameNS("*", "content").item(0)?.let { content ->
                            (content as? Element)?.getAttribute("src")
                        }
                        accept(baseDir, src, label)
                    }
                } else {
                    val blocks = Regex("<navPoint[^>]*>(.*?)</navPoint>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    for (block in blocks.findAll(xml)) {
                        val body = block.groupValues[1]
                        val label = Regex("<text[^>]*>(.*?)</text>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                            .find(body)?.groupValues?.getOrNull(1)?.let { stripTags(decodeEntities(it)) }
                        val src = Regex("src\\s*=\\s*(['\"])([^'\"]+)\\1", RegexOption.IGNORE_CASE)
                            .find(body)?.groupValues?.getOrNull(2)
                        accept(baseDir, src, label)
                    }
                }
            }
        }
        return result
    }

    private fun stripTags(raw: String): String =
        decodeEntities(Regex("<[^>]*>").replace(raw, "")).replace(Regex("\\s+"), " ").trim()
    private fun resolveImages(chapter: DraftChapter): List<EpubImage> {
        if (chapter.rawImages.isEmpty()) return emptyList()
        val baseDir = chapter.entry.substringBeforeLast('/', "")
        val result = ArrayList<EpubImage>(chapter.rawImages.size)
        for (raw in chapter.rawImages) {
            val href = raw.href.trim()
            if (href.isEmpty()) continue
            // 站外图片（http/mailto）不读；阅读器不会去联网取图。
            if (href.contains("://") && !href.startsWith("data:", ignoreCase = true)) continue
            val inline = if (href.startsWith("data:", ignoreCase = true)) decodeDataUri(href) else null
            val entry = if (inline == null) {
                if (href.startsWith("data:", ignoreCase = true)) continue
                resolve(baseDir, href).takeIf { it.isNotEmpty() }
            } else null
            if (entry == null && inline == null) continue
            result.add(
                EpubImage(
                    offset = raw.offset.coerceIn(0, chapter.text.length),
                    entry = entry,
                    inline = inline,
                    caption = raw.caption?.trim()?.takeIf { it.isNotEmpty() },
                )
            )
        }
        return result
    }

    /** `data:image/png;base64,…` / `data:image/svg+xml,%3Csvg…` → 字节；坏数据返回 null。 */
    private fun decodeDataUri(uri: String): ByteArray? {
        val comma = uri.indexOf(',')
        if (comma <= 0) return null
        val header = uri.substring(5, comma)
        val payload = uri.substring(comma + 1)
        return runCatching {
            if (header.contains(";base64", ignoreCase = true)) {
                java.util.Base64.getMimeDecoder().decode(payload)
            } else {
                percentDecode(payload).toByteArray(Charsets.UTF_8)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 把每章里的 href 解析成「目标章节下标 + anchor」，跨章相对路径支持 `./`、`../` 与 `#fragment`。 */
    private fun resolveChapters(
        draft: List<DraftChapter>,
        notes: Map<String, NoteTarget> = emptyMap(),
    ): List<Chapter> {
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
                val targetPath = if (pathPart.isEmpty() || pathPart == ".") {
                    normalizeZipPath(chapter.entry)
                } else {
                    resolve(baseDir, pathPart)
                }
                val target = if (pathPart.isEmpty() || pathPart == ".") index else indexByPath[targetPath] ?: -1
                val note = if (raw.noteRef && anchor != null) notes["$targetPath#$anchor"] else null
                // 注释的两种行为（Apple Books 同款，用户明确要求）：
                //  · 弹出型：同文档锚点 / aside 注释块 / 图标型标记 / 目标压根不在正文页序里
                //    → 点击直接弹面板（不跳页、不询问）。
                //  · 跳转型：跨文档的尾注页（K-Pop 的 bm01.xhtml）→ 直接跳过去。
                val popsUp = raw.noteRef && anchor != null && (
                    raw.sameDoc || raw.icon != null || note?.noteBlock == true ||
                        (target < 0 && note != null)
                )
                // 图标型标记取不到 aside 正文时，用 <img alt> 兜底（多数书的 alt 就是注释全文）。
                val noteText = if (popsUp) {
                    note?.text?.takeIf { it.isNotBlank() }
                        ?: raw.iconAlt?.trim()?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val icon = raw.icon?.takeIf { !it.startsWith("data:", ignoreCase = true) }
                    ?.let { src -> resolve(baseDir, src) }?.takeIf { it.isNotEmpty() }
                EpubLink(raw.start, raw.length, target, anchor, noteText, icon)
            }
            result.add(
                Chapter(
                    chapter.title,
                    chapter.text,
                    key = chapter.key,
                    links = links,
                    anchors = chapter.anchors,
                    images = resolveImages(chapter),
                )
            )
        }
        return result
    }

    /**
     * 收集脚注/尾注正文。
     *
     * 「轻点弹窗看注释」要求注释正文在分页期就拿到：脚注文件常常是 `linear="no"`
     * （不在正文页序里），分页层没法把它当作可跳转章节。同一目标文件只读一次，
     * 结果按「归一化路径#锚点」缓存给 [EpubLink.footnote]。
     */
    private fun collectFootnotes(zip: ZipFile, draft: List<DraftChapter>): Map<String, NoteTarget> {
        val anchorsByPath = HashMap<String, LinkedHashSet<String>>()
        for (chapter in draft) {
            val baseDir = chapter.entry.substringBeforeLast('/', "")
            for (link in chapter.rawLinks) {
                if (!link.noteRef) continue
                val href = link.href?.trim().orEmpty()
                if (href.isEmpty() || href.contains("://")) continue
                val pieces = href.split('#', limit = 2)
                val anchor = pieces.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val pathPart = pieces[0].trim()
                val path = if (pathPart.isEmpty() || pathPart == ".") {
                    normalizeZipPath(chapter.entry)
                } else {
                    resolve(baseDir, pathPart)
                }
                if (path.isEmpty()) continue
                anchorsByPath.getOrPut(path) { LinkedHashSet() }.add(anchor)
            }
        }
        if (anchorsByPath.isEmpty()) return emptyMap()
        val result = HashMap<String, NoteTarget>()
        for ((path, anchors) in anchorsByPath) {
            // 目标 HTML 只在这个循环里存活：逐文件解析完即可被回收，大书不会整本常驻。
            val html = readEntry(zip, path)?.let { decodeChapterText(it) } ?: continue
            for (anchor in anchors) {
                noteTarget(html, anchor)?.let { target -> result["$path#$anchor"] = target }
            }
        }
        return result
    }

    /**
     * 取「锚点所指的注释正文」。DOM 优先（能正确处理嵌套 `<p>` 的多段尾注），失败退回
     * 正则切片 —— 真实 EPUB 常带 `&nbsp;` 等 XML 未定义实体，DOM 会直接解析失败。
     * 取不到时返回 null：调用方把链接保持成普通内链，绝不弹空面板。
     */
    internal fun extractNoteText(html: String, anchorId: String): String? {
        val target = noteTarget(html, anchorId) ?: return null
        val trimmed = target.text.trim()
        if (trimmed.isEmpty()) return null
        return truncateNoteText(trimmed)
    }

    /** 注释目标：正文 + 是否 `aside[epub:type=footnote|endnote]` 注释块（决定点击行为）。 */
    private fun noteTarget(html: String, anchorId: String): NoteTarget? {
        val id = anchorId.trim()
        if (id.isEmpty()) return null
        val cleaned = html
            .replace(Regex("<head[^>]*>.*?</head>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
            .replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "")
        // DOM 优先：合法的 XHTML 能正确处理嵌套块、回跳链接与实体。
        val dom = domNoteTarget(cleaned, id)
        if (dom != null && dom.text.isNotBlank()) return dom
        // 真实 EPUB 常带 `&nbsp;` 等 XML 未定义实体（DOM 直接解析失败）：退回正则切片。
        val markup = regexNoteMarkup(cleaned, id) ?: return dom
        val text = stripLeadingNoteMarker(normalizeNoteText(markup)).trim()
        val noteBlock = dom?.noteBlock ?: regexNoteBlockFlag(cleaned, id)
        return NoteTarget(text, noteBlock)
    }

    private fun domNoteTarget(html: String, id: String): NoteTarget? {
        val doc = runCatching {
            newDocumentBuilder().parse(InputSource(ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))))
        }.getOrNull() ?: return null
        val element = findElementById(doc, id) ?: return null
        return NoteTarget(domNoteText(element), isNoteBlockElement(element))
    }

    /** 目标元素是不是 `aside/section[epub:type=footnote|endnote]` 这类「就地注释块」。 */
    private fun isNoteBlockElement(element: Element): Boolean {
        if (tagName(element) !in NOTE_BLOCK_TAGS) return false
        val type = element.getAttribute("epub:type")
            .ifEmpty { element.getAttributeNS(OPS_NAMESPACE, "type") }
            .lowercase()
        val role = element.getAttribute("role").lowercase()
        return type.contains("footnote") || type.contains("endnote") ||
            role == "doc-footnote" || role == "doc-endnote"
    }

    private fun regexNoteBlockFlag(html: String, id: String): Boolean {
        val startTag = Regex("<([a-zA-Z][\\w:-]*)(\\s[^>]*)>").findAll(html).firstOrNull { match ->
            attrValue("id", match.value) == id || attrValue("xml:id", match.value) == id
        }?.value ?: return false
        val tag = startTag.lowercase()
        val type = attrValue("epub:type", tag).orEmpty().lowercase()
        val role = attrValue("role", tag).orEmpty().lowercase()
        return type.contains("footnote") || type.contains("endnote") ||
            role == "doc-footnote" || role == "doc-endnote"
    }

    /**
     * 注释正文的两种真实形态：
     *
     *  1. **锚点本身是块**（`<div id="fn1"><p>…</p><p>…</p></div>`、`<li id="fn1">…</li>`、
     *     `<aside epub:type="footnote" id="fn1">…</aside>`）：取它自己的文本，多段按段拼接。
     *  2. **锚点是正文里的内联标记**（`<p class="BN"><a id="fn1">1</a>. James Boswell, …</p>`，
     *     K-Pop.epub 的 bm01.xhtml 就是这种）：注释正文是它的**兄弟文本**。只取
     *     `element.textContent` 会得到一个「1」，弹窗里就只有序号——必须取所在段落块的
     *     完整文本，再去掉开头的回跳标记与序号。
     */
    private fun domNoteText(element: Element): String {
        val elementTag = tagName(element)
        if (elementTag in NOTE_BLOCK_TAGS) {
            // 尾注多段：按段拼接（每段之间空行），弹窗里读起来和印刷书一致。
            val paragraphs = element.getElementsByTagNameNS("*", "p")
            if (paragraphs.length > 0) {
                val joined = (0 until paragraphs.length)
                    .mapNotNull { index ->
                        (paragraphs.item(index) as? Element)?.let(::blockText)?.takeIf(String::isNotEmpty)
                    }
                    .joinToString("\n\n")
                if (joined.isNotBlank()) return joined
            }
            val own = stripLeadingNoteMarker(blockText(element))
            if (own.isNotEmpty()) return own
        }

        val block = nearestNoteBlock(element)
            ?: return element.textContent?.trim().orEmpty()
        // 容器块（div/section）里可能并排堆着好几条注释：遇到下一个带 id 的块就收手。
        val blockTag = tagName(block)
        val stopAtBlockId = blockTag !in NOTE_PARAGRAPH_TAGS
        val marker = element.textContent?.trim().orEmpty()
        val tail = textAfter(element, block, stopAtBlockId)
        val body = stripLeadingNoteMarker(tail, marker)
        if (body.isNotEmpty()) return body
        // 锚点挂在段末（`<p>注释正文<a id="fn1"/></p>`）：正文在锚点之前，退回整段。
        return stripLeadingNoteMarker(blockText(block), marker)
    }

    private fun findElementById(doc: Document, id: String): Element? {
        val all = doc.getElementsByTagNameNS("*", "*")
        for (index in 0 until all.length) {
            val element = all.item(index) as? Element ?: continue
            if (element.getAttribute("id") == id) return element
            if (element.getAttributeNS(XML_NAMESPACE, "id") == id) return element
        }
        // 坏 EPUB 里 id 与 href 大小写不一致：最后再宽松匹配一次。
        for (index in 0 until all.length) {
            val element = all.item(index) as? Element ?: continue
            if (element.getAttribute("id").equals(id, ignoreCase = true)) return element
        }
        return null
    }

    /**
     * 正则兜底：定位带 id 的开始标签。
     * 块级标签取它自己的内容；内联标签（`<a>`/`<span>`，注释正文在兄弟位置）优先取
     * 「锚点之后到段落结束」的文本 —— 只取 `<a>` 自己的内容会拿到一个序号。
     */
    private fun regexNoteMarkup(html: String, id: String): String? {
        val startTag = Regex("<([a-zA-Z][\\w:-]*)(\\s[^>]*)>").findAll(html).firstOrNull { match ->
            attrValue("id", match.value) == id || attrValue("xml:id", match.value) == id
        } ?: return null
        val name = startTag.groupValues[1].lowercase()
        val contentStart = startTag.range.last + 1
        if (startTag.value.trimEnd().endsWith("/>")) {
            return paragraphTail(html, contentStart)
        }
        val close = Regex("</\\s*${Regex.escape(name)}\\s*>", RegexOption.IGNORE_CASE).find(html, contentStart)
        val inner = close?.let { html.substring(contentStart, it.range.first) }
        if (name !in NOTE_BLOCK_TAGS) {
            // 兄弟文本优先（`<a id="fn1">1</a>. 注释正文`）；空锚点也走这条路。
            paragraphTail(html, contentStart)?.let { tail ->
                if (stripTags(tail).isNotEmpty()) return tail
            }
        }
        if (inner != null && stripTags(inner).isNotEmpty()) return inner
        return paragraphTail(html, contentStart)
    }

    /** 从 [from] 取到所在段落/列表项结束；找不到段落边界时返回 null（不越界拿整章）。 */
    private fun paragraphTail(html: String, from: Int): String? {
        val end = Regex("</\\s*(p|li|td|dd|dt|blockquote|figcaption)\\s*>", RegexOption.IGNORE_CASE)
            .find(html, from)?.range?.first ?: return null
        if (end <= from) return null
        return html.substring(from, end)
    }

    /** 最近一层段落级块（p/li/td…）：注释正文到这里结束；没有才退回容器块（div/section）。 */
    private fun nearestNoteBlock(element: Element): Element? {
        var node: Node? = element.parentNode
        var container: Element? = null
        while (node != null && node.nodeType == Node.ELEMENT_NODE) {
            val candidate = node as Element
            val tag = tagName(candidate)
            if (tag in NOTE_PARAGRAPH_TAGS) return candidate
            if (container == null && tag in NOTE_BLOCK_TAGS) container = candidate
            node = candidate.parentNode
        }
        return container
    }

    /** 目标锚点之后、到所在块结束的文本（内联注释正文就长在这里）。 */
    private fun textAfter(element: Element, block: Element, stopAtBlockId: Boolean): String {
        val sb = StringBuilder()
        var node: Node = element
        while (true) {
            var sibling: Node? = node.nextSibling
            while (sibling != null) {
                if (appendNodeText(sibling, sb, stopAtBlockId)) return sb.toString()
                sibling = sibling.nextSibling
            }
            val parent = node.parentNode
            if (parent == null || parent === block) break
            node = parent
        }
        return sb.toString()
    }

    /** 整个块（跳过回跳链接），块内多段之间留空行。 */
    private fun blockText(element: Element): String {
        val sb = StringBuilder()
        appendNodeText(element, sb, stopAtBlockId = false)
        return normalizeNoteText(sb.toString())
    }

    /**
     * 把一个节点的文本追加到 [sb]；返回 true 表示「撞到下一条注释的块」，调用方应停止收集。
     * 回跳链接（“↩ 返回正文”）整棵跳过：它不属于注释正文。
     */
    private fun appendNodeText(node: Node, sb: StringBuilder, stopAtBlockId: Boolean): Boolean {
        when (node.nodeType) {
            Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                sb.append(node.nodeValue ?: "")
                return false
            }
            Node.ELEMENT_NODE -> Unit
            else -> return false
        }
        val element = node as Element
        if (isBacklink(element)) return false
        val tag = tagName(element)
        if (tag == "br") {
            sb.append('\n')
            return false
        }
        if (stopAtBlockId && tag in NOTE_BLOCK_TAGS && hasId(element)) return true
        val blockLevel = tag in NOTE_BLOCK_TAGS
        if (blockLevel && sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append("\n\n")
        var child: Node? = element.firstChild
        while (child != null) {
            if (appendNodeText(child, sb, stopAtBlockId)) return true
            child = child.nextSibling
        }
        if (blockLevel && sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append("\n\n")
        return false
    }

    private fun tagName(element: Element): String =
        (element.localName ?: element.nodeName).substringAfter(':').lowercase()

    private fun hasId(element: Element): Boolean =
        element.getAttribute("id").isNotEmpty() ||
            element.getAttributeNS(XML_NAMESPACE, "id").isNotEmpty()

    /** “返回正文”的回跳链接：epub:type/role/class 标了 backlink，或链接文字只有回跳箭头。 */
    private fun isBacklink(element: Element): Boolean {
        if (tagName(element) != "a") return false
        val type = element.getAttribute("epub:type")
            .ifEmpty { element.getAttributeNS(OPS_NAMESPACE, "type") }
            .lowercase()
        val role = element.getAttribute("role").lowercase()
        val classes = element.getAttribute("class").lowercase()
        if (type.contains("backlink") || role.contains("doc-backlink") || classes.contains("backlink")) return true
        val text = element.textContent?.trim().orEmpty()
        return text.isNotEmpty() && text.all { it in BACKLINK_GLYPHS }
    }

    /**
     * 去掉注释开头的「回跳标记 / 序号」：`1. James Boswell…` → `James Boswell…`。
     * 只在确实是「标记 + 分隔符」时动手，避免把「1990 年代…」这类正文年份吃掉。
     */
    private fun stripLeadingNoteMarker(text: String, marker: String = ""): String {
        var body = text.trim()
        val prefix = marker.trim()
        if (prefix.isNotEmpty() && body.startsWith(prefix)) {
            val next = body.getOrNull(prefix.length)
            if (next == null || !next.isLetterOrDigit()) body = body.substring(prefix.length)
        }
        // 序号 + 分隔符（`1.` / `[2]、` / `(3):`）。
        body = body.replace(Regex("^\\s*(?:[\\[(（]\\d{1,3}[\\])）]|\\d{1,3})\\s*[.、．:：)）]\\s*"), "")
        // 序号后残留的纯标点（去掉锚点后剩下的那个「.」）。
        body = body.trimStart { it.isWhitespace() || it in ".．,，、;；:：)）]】}»-—–" }
        return body
    }

    private fun normalizeNoteText(markup: String): String {
        val withBreaks = markup
            .replace(Regex("<br\\s*/?\\s*>", RegexOption.IGNORE_CASE), "\n")
            .replace(
                Regex("</(p|div|li|blockquote|h[1-6]|tr|section|aside)\\s*>", RegexOption.IGNORE_CASE),
                "\n\n",
            )
        val text = decodeEntities(Regex("<[^>]*>").replace(withBreaks, ""))
            .replace('\u00A0', ' ')
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        return text.split('\n')
            .map { line -> line.replace(Regex("""[ \t\u000B\f]+"""), " ").trim() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /**
     * 弹窗只显示「目标内容块」：有的 EPUB 把整节尾注包在一个 div 里（href 指向该 div），
     * 不截断就会把整章倒进面板。1000 字 ≈ 一屏多一点，保留省略号明确还有后续。
     */
    private fun truncateNoteText(text: String): String =
        if (text.length <= MAX_NOTE_CHARS) text
        else text.substring(0, MAX_NOTE_CHARS).trimEnd() + "…"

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
    internal fun readEntry(zip: ZipFile, path: String): ByteArray? {
        zip.getEntry(path)?.let { return readBytes(zip, it) }
        val decoded = runCatching { percentDecode(path) }.getOrNull()
        if (decoded != null && decoded != path) {
            zip.getEntry(decoded)?.let { return readBytes(zip, it) }
        }
        // 归一化兜底：只建一次索引，miss 时 O(1) 查表（P1-8），不再逐次全表扫描。
        val wanted = normalizeZipPath(path)
        val index = entryIndexFor(zip)
        index.normalized[wanted]?.let { return readBytes(zip, it) }
        index.lowercased[wanted.lowercase()]?.let { return readBytes(zip, it) }
        return null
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
        val images = ArrayList<RawImage>()
        var linkStart = -1
        var linkHref: String? = null
        /** 当前这条链接是不是脚注/尾注引用。 */
        var linkNoteRef = false
        /** `<sup>` 嵌套深度：常见脚注标记是 `<sup><a href="#fn1">1</a></sup>`。 */
        var supDepth = 0
        /** 当前链接里包的图（图标型脚注标记 `<a><img/></a>`）。 */
        var linkIcon: String? = null
        var linkIconAlt: String? = null
        /** 这张图自己带 footnote 标记（class 含 footnote），说明它是脚注图标而不是装饰图。 */
        var linkIconMarked = false
        /** `<figure>` 嵌套深度：只有 figure 里的图才认后面的 `<figcaption>`。 */
        var figureDepth = 0
        /** 本 figure 里最后一张插图在 [images] 里的下标（-1 = 还没有）。 */
        var figureImageIndex = -1
        /** `<figcaption>` 嵌套深度：>0 时文字只进图注缓冲，不进正文。 */
        var captionDepth = 0
        /** 正在收集的图注文字；null = 不在图注里。 */
        var captionBuilder: StringBuilder? = null
        /** 图注要挂到哪张图（-1 = 没有可挂的图，按普通正文处理）。 */
        var captionTargetImage = -1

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

        /** 图注文字：空白折成单空格（与正文 appendText 同一口径），段落块之间留一个空格。 */
        fun appendCaption(raw: String) {
            if (raw.isEmpty()) return
            val builder = captionBuilder ?: return
            val decoded = decodeEntities(raw.replace("\r\n", "\n").replace('\r', '\n'))
            for (ch in decoded) {
                when (ch) {
                    '\n', '\t', ' ', '\u00A0' ->
                        if (builder.isNotEmpty() && builder.last() != ' ') builder.append(' ')
                    else -> builder.append(ch)
                }
            }
        }

        /** 关闭当前 figcaption：把收集到的文字挂到 figure 里的那张图。 */
        fun finishCaption() {
            val text = captionBuilder?.toString()?.trim()
                ?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() }
            if (text != null && captionTargetImage in images.indices) {
                val image = images[captionTargetImage]
                // 同一 figure 出现多个 figcaption 时只认第一条非空的（多数书只有一个）。
                if (image.caption.isNullOrBlank()) {
                    images[captionTargetImage] = image.copy(caption = text)
                }
            }
            captionDepth = 0
            captionBuilder = null
            captionTargetImage = -1
        }

        fun appendText(raw: String) {
            if (raw.isEmpty()) return
            val decoded = decodeEntities(raw.replace("\r\n", "\n").replace('\r', '\n'))
            // 空白口径与 iOS 一致：文本里的换行/制表符/空格只是源码排版，一律折成 1 个
            // 空格；段落间距只由块级标签的 appendNewline() 产生。以前这里把 '\n' 当段落
            // 断行，同一章两端会多出若干换行，章内偏移分叉、跨端标注错位。
            for (ch in decoded) {
                when (ch) {
                    '\n', '\t', ' ', '\u00A0' ->
                        if (output.isNotEmpty() && output.last() != ' ' && output.last() != '\n') {
                            output.append(' ')
                        }
                    else -> output.append(ch)
                }
            }
        }

        fun closeLink() {
            // 图标型脚注标记（`<a> <img/></a>`）：链接里只有空白（或压根没字）时，把那段
            // 空白换成 **恰好 1 个** U+FFFC — 与 iOS 同一口径，图标在两端都占 1 个可点字符。
            // 以前这里有空白时 output 已吃掉空格、长度相等才补，于是「前面恰好是空格/换行」
            // 的图标补、其他的不补，同一本书两端章内偏移就分叉了。
            if (linkStart >= 0 && linkIcon != null) {
                if (output.length > linkStart && output.substring(linkStart).isBlank()) {
                    output.setLength(linkStart)
                }
                if (output.length == linkStart) output.append('\uFFFC')
            }
            if (linkStart >= 0 && output.length > linkStart) {
                links.add(
                    RawLink(
                        start = linkStart,
                        length = output.length - linkStart,
                        href = linkHref,
                        noteRef = linkNoteRef || (linkIcon != null && linkIconMarked),
                        sameDoc = linkHref?.trim()?.startsWith("#") == true,
                        icon = linkIcon,
                        iconAlt = linkIconAlt,
                    )
                )
            }
            linkStart = -1
            linkHref = null
            linkNoteRef = false
            linkIcon = null
            linkIconAlt = null
            linkIconMarked = false
        }

        var cursor = 0
        // 就地注释块（`aside[epub:type=footnote]` 等）不进正文：它的文字只应该出现在
        // 点开的注释面板里。块内的 id 仍然记成锚点，「跳到注释」和 noteref 的目标解析照常。
        var skipTag: String? = null
        var skipDepth = 0
        for (match in Regex("<[^>]*>").findAll(cleaned)) {
            val tag = match.value
            val lower = tag.lowercase()
            // 精确取标签名：`<a` 前缀会误吞 <aside>/<abbr>，`</a` 会误吞 </aside>。
            val name = TAG_NAME.find(lower)?.groupValues?.get(1)
            val closing = lower.startsWith("</")
            val selfClosing = tag.trimEnd().endsWith("/>")
            // 正在跳过注释块：块内文字、链接、图片一律不进正文，只记 id 锚点。
            if (skipDepth > 0) {
                if (!closing && name == skipTag && !selfClosing) {
                    skipDepth++
                } else if (closing && name == skipTag) {
                    skipDepth--
                    if (skipDepth == 0) skipTag = null
                }
                if (!closing) attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
                cursor = match.range.last + 1
                continue
            }
            // 正在收集图注：文字只进 captionBuilder，不进正文；标签本身不再参与链接/图片处理。
            if (captionDepth > 0) {
                if (match.range.first > cursor) appendCaption(cleaned.substring(cursor, match.range.first))
                when {
                    name == "figcaption" && closing && captionDepth > 1 -> captionDepth--
                    name == "figcaption" && closing -> finishCaption()
                    name == "figcaption" && !closing && !selfClosing -> captionDepth++
                    name == "figure" && closing -> {
                        // 缺 </figcaption> 的坏文档：在 figure 结束时也收口，别把后续正文吞进图注。
                        finishCaption()
                        if (figureDepth > 0) figureDepth--
                        figureImageIndex = -1
                    }
                    name == "br" -> appendCaption(" ")
                    closing && isBlockEndTag(lower) -> appendCaption(" ")
                    else -> Unit
                }
                cursor = match.range.last + 1
                continue
            }
            // 注释块开标签：从这里开始整块不进正文（判据与 iOS 逐字一致）。
            if (!closing && !selfClosing && isNoteBlockTag(tag)) {
                closeLink()
                skipTag = name
                skipDepth = 1
                attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
                cursor = match.range.last + 1
                continue
            }
            if (match.range.first > cursor) appendText(cleaned.substring(cursor, match.range.first))
            // 插图：<img src>、SVG <image xlink:href>、块级元素的 style="background-image:url(...)"。
            // 条目型插图在正文里占 1 个 U+FFFC（与 iOS 同一口径），渲染层原地画图；
            // data URI 图不插占位符（iOS 压根不收 data URI 图，插了会让两端偏移分叉）。
            imageSourceOf(name, tag)?.let { source ->
                if (linkStart >= 0) {
                    // 链接里包的图：图标型脚注标记。记下来给链接当可点标记，绝不单独成页。
                    if (linkIcon == null) linkIcon = source
                    if (linkIconAlt == null && name == "img") linkIconAlt = attrValue("alt", tag)
                    if (isFootnoteMarker(tag)) linkIconMarked = true
                } else if (!isFootnoteMarker(tag)) {
                    if (source.startsWith("data:", ignoreCase = true)) {
                        images.add(RawImage(output.length, source))
                        if (figureDepth > 0) figureImageIndex = images.lastIndex
                    } else {
                        appendNewline()
                        val offset = output.length
                        output.append('\uFFFC')
                        appendNewline()
                        images.add(RawImage(offset, source))
                        if (figureDepth > 0) figureImageIndex = images.lastIndex
                    }
                }
            }
            when {
                name == "figure" && closing -> {
                    if (figureDepth > 0) figureDepth--
                    figureImageIndex = -1
                    appendNewline()
                }
                name == "figure" && !selfClosing -> {
                    figureDepth++
                    figureImageIndex = -1
                }
                name == "figcaption" && !closing && !selfClosing -> {
                    // 图注只挂给同一 figure 里的图；没有图的 figcaption 仍按普通正文段落。
                    if (figureDepth > 0 && figureImageIndex >= 0) {
                        closeLink()
                        captionDepth = 1
                        captionBuilder = StringBuilder()
                        captionTargetImage = figureImageIndex
                    }
                }
                name == "a" && lower.startsWith("</") -> closeLink()
                name == "a" -> {
                    attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
                    // 自闭合锚点（InDesign 导出的 `<a id="page2"/>`）与没有 href 的 `<a id="fn1">`
                    // 只是「跳到这里的落点」，不是链接。旧实现只要看到 <a 就把 linkStart 挂上，
                    // 于是后面第一个真正的 </a> 被当成它的结束，夹在中间的脚注引用整条消失
                    // （真机表现：正文里只剩一个点不动的上标数字，点击既不弹注释也不翻页）。
                    val href = attrValue("href", tag)
                    val selfClosing = tag.trimEnd().endsWith("/>")
                    if (linkStart < 0 && href != null && !selfClosing) {
                        linkStart = output.length
                        linkHref = href
                        // 脚注标记识别：epub:type=noteref / role=doc-noteref / class 含 noteref /
                        // 被 <sup> 包裹。具体注释正文在解析完目标文件后才回填，识别错了也不会误弹窗。
                        linkNoteRef = isNoteReference(tag, insideSup = supDepth > 0)
                    }
                }
                name == "sup" && lower.startsWith("</") -> if (supDepth > 0) supDepth--
                name == "sup" -> {
                    // <a href="#fn1"><sup>1</sup></a> 与 <sup><a href="#fn1">1</a></sup> 都要认。
                    if (linkStart >= 0 && linkHref != null) linkNoteRef = true
                    supDepth++
                    attrValue("id", tag)?.let { id -> if (anchors[id] == null) anchors[id] = output.length }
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
            // noteRef 必须原样带过去：丢掉它，脚注就成了普通内链（点击跳页而不是弹注释）。
            else RawLink(
                clippedStart - start,
                clippedEnd - clippedStart,
                link.href,
                link.noteRef,
                link.sameDoc,
                link.icon,
                link.iconAlt,
            )
        }
        val adjustedAnchors = HashMap<String, Int>()
        for ((id, offset) in anchors) {
            val shifted = offset - start
            if (shifted in 0..text.length) adjustedAnchors[id] = shifted
        }
        // 插图位置同样平移：夹到 [0, text.length]（章末的尾随空白被裁掉时，
        // 图应该留在章末，而不是被当成越界丢掉）。图注已从正文摘掉，不在平移范围里。
        val adjustedImages = images.map { image ->
            RawImage((image.offset - start).coerceIn(0, text.length), image.href, image.caption)
        }
        return LinkedHtml(text, adjustedLinks, adjustedAnchors, adjustedImages)
    }

    /**
     * 标签 → 图片地址。`<img src>`、SVG `<image xlink:href|href>`、
     * 块级元素的 `style="background-image:url(...)"`（CSS 背景图）。
     */
    private fun imageSourceOf(name: String?, tag: String): String? {
        val source = when (name) {
            "img" -> attrValue("src", tag)
            "image" -> attrValue("xlink:href", tag) ?: attrValue("href", tag)
            else -> backgroundImageSource(tag)
        }
        return source?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun backgroundImageSource(tag: String): String? {
        val style = attrValue("style", tag) ?: return null
        if (!style.contains("background", ignoreCase = true)) return null
        val match = Regex(
            "url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)",
            RegexOption.IGNORE_CASE,
        ).find(style) ?: return null
        return match.groupValues[1]
    }

    /** 脚注引用图（72×72 的小箭头）不是正文插图：class 里标了 footnote 的一律跳过。 */
    private fun isFootnoteMarker(tag: String): Boolean =
        attrValue("class", tag)?.contains("footnote", ignoreCase = true) == true

    /**
     * 开标签是不是就地注释块（`aside/section/div/p[epub:type=footnote|endnote]`、
     * `role=doc-footnote|doc-endnote`）。判据必须与 iOS 逐字一致：注释块一旦进正文，
     * 同一章在两端的字符偏移就不同，跨设备写下的 `ep:` locator 会互相错位。
     */
    private fun isNoteBlockTag(tag: String): Boolean {
        val name = TAG_NAME.find(tag.lowercase())?.groupValues?.get(1) ?: return false
        if (name !in SKIP_NOTE_BLOCK_TAGS) return false
        val type = (attrValue("epub:type", tag) ?: attrValue("type", tag) ?: "").lowercase()
        val role = (attrValue("role", tag) ?: "").lowercase()
        return type.contains("footnote") || type.contains("endnote") ||
            role == "doc-footnote" || role == "doc-endnote"
    }

    /**
     * 脚注/尾注引用标记。标准写法是 `epub:type="noteref"` 与 `role="doc-noteref"`；
     * 大量 EPUB2 只用 `<sup><a href="#fn1">1</a></sup>` 或 `class="noteref"`。
     * 「返回正文」的 backlink 常长得很像，必须先排除，否则会把正文当注释弹出来。
     */
    private fun isNoteReference(tag: String, insideSup: Boolean): Boolean {
        val type = attrValue("epub:type", tag)?.lowercase().orEmpty()
        val role = attrValue("role", tag)?.lowercase().orEmpty()
        val classes = attrValue("class", tag)?.lowercase().orEmpty()
        if (type.contains("backlink") || role.contains("doc-backlink")) return false
        if (insideSup) return true
        val tokens = type.split(' ', '\t') + role.split(' ', '\t') + classes.split(' ', '\t')
        return tokens.any { it == "noteref" || it == "doc-noteref" || it == "footnoteref" }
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
