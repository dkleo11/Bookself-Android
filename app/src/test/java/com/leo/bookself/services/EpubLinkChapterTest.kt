package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * EPUB 解析层契约（对应 PARITY-AUDIT）：
 * - P2-27 spine 跳过 linear="no"（封面 / 脚注页不进正文与目录）；
 * - P2-26 非 UTF-8 章节按 GB18030 / GBK 回退，不出现 �；
 * - P2-28 保留章内链接 range、跨章相对 href（./ ../ #fragment）与锚点偏移。
 *
 * 需要构造最小合法 EPUB（container.xml → OPF → XHTML），纯 JVM 可跑。
 */
class EpubLinkChapterTest {

    private val utf8: Charset = Charsets.UTF_8

    private fun manifest(entries: List<Pair<String, String>>): String =
        entries.joinToString("") { (id, href) ->
            """<item id="$id" href="$href" media-type="application/xhtml+xml"/>"""
        }

    private fun xhtml(title: String, body: String, charset: Charset = utf8): ByteArray =
        "<html><head><title>$title</title></head><body>$body</body></html>".toByteArray(charset)

    private fun buildEpub(
        chapters: Map<String, ByteArray>,
        itemrefs: String,
        items: String,
    ): File {
        val file = File.createTempFile("epub-link-", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent().toByteArray(utf8),
            )
            put(
                "OEBPS/content.opf",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>链接测试</dc:title></metadata>
                  <manifest>$items</manifest>
                  <spine>$itemrefs</spine>
                </package>
                """.trimIndent().toByteArray(utf8),
            )
            for ((path, bytes) in chapters) put("OEBPS/$path", bytes)
        }
        return file
    }

    @Test
    fun spineSkipsLinearNoItems() {
        val file = buildEpub(
            chapters = mapOf(
                "Text/ch1.xhtml" to xhtml("第一章", "<p>正文一</p>"),
                "Text/cover.xhtml" to xhtml("封面", "<p>封面页</p>"),
                "Text/ch2.xhtml" to xhtml("第二章", "<p>正文二</p>"),
            ),
            itemrefs = """<itemref idref="ch1"/><itemref idref="cover" linear="no"/><itemref idref="ch2"/>""",
            items = manifest(
                listOf(
                    "ch1" to "Text/ch1.xhtml",
                    "cover" to "Text/cover.xhtml",
                    "ch2" to "Text/ch2.xhtml",
                )
            ),
        )
        try {
            val chapters = EpubParser.chapters(file)
            assertEquals(listOf("第一章", "第二章"), chapters.map { it.title })
            assertTrue(chapters.none { it.text.contains("封面页") })
        } finally {
            file.delete()
        }
    }

    @Test
    fun gbkChapterFallsBackWithoutMojibake() {
        val gbk = Charset.forName("GBK")
        val file = buildEpub(
            chapters = mapOf("Text/gbk.xhtml" to xhtml("国风", "<p>中文内容测试</p><p>第二段</p>", gbk)),
            itemrefs = """<itemref idref="gbk"/>""",
            items = manifest(listOf("gbk" to "Text/gbk.xhtml")),
        )
        try {
            val chapter = EpubParser.chapters(file).single()
            assertTrue(chapter.text, chapter.text.contains("中文内容测试"))
            assertFalse(chapter.text, chapter.text.contains('\uFFFD'))
        } finally {
            file.delete()
        }
    }

    @Test
    fun linksKeepRangesAndResolveAnchors() {
        val ch1Body = "<p id=\"top\">第一章正文</p>" +
            "<p><a href=\"./ch2.xhtml#note\">跳到脚注</a></p>" +
            "<p><a href=\"#local\">本章锚点</a></p>" +
            "<p><a href=\"missing.xhtml#nowhere\">坏链接</a></p>" +
            "<p><a href=\"https://example.com/x\">站外</a></p>" +
            "<p id=\"local\">本章目标</p>"
        val ch2Body = "<p>第二章正文</p><p id=\"note\">脚注内容</p>"
        val file = buildEpub(
            chapters = mapOf(
                "Text/ch1.xhtml" to xhtml("第一章", ch1Body),
                "Text/ch2.xhtml" to xhtml("第二章", ch2Body),
            ),
            itemrefs = """<itemref idref="ch1"/><itemref idref="ch2"/>""",
            items = manifest(listOf("ch1" to "Text/ch1.xhtml", "ch2" to "Text/ch2.xhtml")),
        )
        try {
            val chapters = EpubParser.chapters(file)
            assertEquals(2, chapters.size)
            val ch1 = chapters[0]
            val ch2 = chapters[1]
            // 站外链接不生成 span；其余三条（跨章 / 同章锚点 / 目标缺失）都保留。
            assertEquals(3, ch1.links.size)

            val cross = ch1.links[0]
            assertEquals(1, cross.targetChapter)
            assertEquals("note", cross.anchor)
            assertEquals("跳到脚注", ch1.text.substring(cross.start, cross.start + cross.length))

            val local = ch1.links[1]
            assertEquals(0, local.targetChapter)
            assertEquals("local", local.anchor)
            assertEquals("本章锚点", ch1.text.substring(local.start, local.start + local.length))

            val missing = ch1.links[2]
            assertEquals(-1, missing.targetChapter)
            assertEquals("nowhere", missing.anchor)

            assertEquals(ch2.text.indexOf("脚注内容"), ch2.anchors.getValue("note"))
            assertEquals(ch1.text.indexOf("本章目标"), ch1.anchors.getValue("local"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun parentRelativeHrefResolvesToSpineChapter() {
        val ch1Body = "<p>第一章</p><p><a href=\"../Text/ch2.xhtml#note\">跳到脚注</a></p>"
        val ch2Body = "<p>第二章</p><p id=\"note\">脚注内容</p>"
        val file = buildEpub(
            chapters = mapOf(
                "Text/ch1.xhtml" to xhtml("第一章", ch1Body),
                "Text/ch2.xhtml" to xhtml("第二章", ch2Body),
            ),
            itemrefs = """<itemref idref="ch1"/><itemref idref="ch2"/>""",
            items = manifest(listOf("ch1" to "Text/ch1.xhtml", "ch2" to "Text/ch2.xhtml")),
        )
        try {
            val link = EpubParser.chapters(file)[0].links.single()
            assertEquals(1, link.targetChapter)
            assertEquals("note", link.anchor)
        } finally {
            file.delete()
        }
    }

    /**
     * 回归：`lower.startsWith("<a")` 会把 <aside>/<abbr>/<article> 当成 <a> 开标签，
     * `</a` 前缀又会把它们当闭标签，导致正文出现假链接。TAG_NAME 正则按完整标签名匹配后只能剩真链接。
     */
    @Test
    fun nonAnchorATagsDoNotCreateFalseLinks() {
        val body = "<p>前文</p>" +
            "<aside>旁注文字</aside>" +
            "<abbr title=\"HyperText\">HTML</abbr>" +
            "<article>文章内容</article>" +
            "<p><a href=\"#real\">真链接</a></p>" +
            "<p id=\"real\">目标段落</p>"
        val file = buildEpub(
            chapters = mapOf("Text/ch1.xhtml" to xhtml("标签", body)),
            itemrefs = """<itemref idref="ch1"/>""",
            items = manifest(listOf("ch1" to "Text/ch1.xhtml")),
        )
        try {
            val chapter = EpubParser.chapters(file).single()
            assertEquals(1, chapter.links.size)
            val link = chapter.links.single()
            assertEquals("真链接", chapter.text.substring(link.start, link.start + link.length))
            // 三个近似标签的正文必须原样保留，且不被算进链接 range。
            assertTrue(chapter.text.contains("旁注文字"))
            assertTrue(chapter.text.contains("HTML"))
            assertTrue(chapter.text.contains("文章内容"))
        } finally {
            file.delete()
        }
    }
}
