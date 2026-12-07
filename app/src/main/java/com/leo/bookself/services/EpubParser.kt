package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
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

    fun readMeta(file: File): EpubMeta {
        ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip) ?: return EpubMeta(null, null, null, emptyList())
            val opfBytes = readEntry(zip, opfPath) ?: return EpubMeta(null, null, null, emptyList())
            val baseDir = opfPath.substringBeforeLast('/', "")
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }.newDocumentBuilder().parse(InputSource(ByteArrayInputStream(opfBytes)))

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

    data class Chapter(val title: String, val text: String)

    /** Chapters with titles (title tag → first line → 第 N 章), like iOS `chapterTitle`. */
    fun chapters(file: File): List<Chapter> {
        val meta = readMeta(file)
        ZipFile(file).use { zip ->
            val chapters = ArrayList<Chapter>()
            for (entry in meta.spineEntries) {
                val bytes = readEntry(zip, entry) ?: continue
                val html = bytes.decodeToString()
                val text = htmlToText(html)
                if (text.isBlank()) continue
                chapters.add(Chapter(chapterTitle(html, text, chapters.size), text))
            }
            if (chapters.isEmpty()) {
                zip.entries().asSequence()
                    .filter { it.name.endsWith(".xhtml") || it.name.endsWith(".html") || it.name.endsWith(".htm") }
                    .sortedBy { it.name }
                    .forEach { e ->
                        val html = zip.getInputStream(e).readBytes().decodeToString()
                        val text = htmlToText(html)
                        if (text.isNotBlank()) chapters.add(Chapter(chapterTitle(html, text, chapters.size), text))
                    }
            }
            return chapters
        }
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

    private fun findOpfPath(zip: ZipFile): String? {
        val bytes = readEntry(zip, containerPath) ?: return null
        return runCatching {
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder()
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

    private fun readEntry(zip: ZipFile, path: String): ByteArray? {
        val entry = zip.getEntry(path) ?: zip.getEntry(URLDecoder.decode(path, "UTF-8")) ?: return null
        return zip.getInputStream(entry).readBytes()
    }

    private fun resolve(baseDir: String, href: String): String {
        val decoded = URLDecoder.decode(href.substringBefore('#'), "UTF-8")
        return if (baseDir.isEmpty()) decoded else "$baseDir/$decoded"
    }

    /** XHTML → text with paragraph breaks. The iOS reader does the same strip. */
    fun htmlToText(html: String): String {
        var text = html
        text = Regex("<head[^>]*>.*?</head>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(text, "")
        text = Regex("<script[^>]*>.*?</script>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(text, "")
        text = Regex("<style[^>]*>.*?</style>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(text, "")
        text = Regex("<(br|/p|/div|/h[1-6]|/li|/tr)[^>]*>", RegexOption.IGNORE_CASE).replace(text, "\n")
        text = Regex("<[^>]+>").replace(text, "")
        text = decodeEntities(text)
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        text = Regex("[\\t ]+").replace(text, " ")
        text = Regex("\n{3,}").replace(text, "\n\n")
        return text.lines().joinToString("\n") { it.trim() }.trim()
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
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m ->
            runCatching { String(Character.toChars(m.groupValues[1].toInt(16))) }.getOrDefault("")
        }
        out = Regex("&#([0-9]+);").replace(out) { m ->
            runCatching { String(Character.toChars(m.groupValues[1].toInt())) }.getOrDefault("")
        }
        return out
    }
}
