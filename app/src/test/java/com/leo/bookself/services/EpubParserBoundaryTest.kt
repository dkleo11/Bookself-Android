package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 导入数据边界：EPUB 的 zip 条目名解析、XML 解析失败、外部实体、实体解码。
 * 这些用例都在纯 JVM 下跑（不碰 android.graphics / Bitmap）。
 */
class EpubParserBoundaryTest {

    // MARK: 合成 EPUB

    private fun makeEpub(entries: List<Pair<String, String>>): File {
        val file = File.createTempFile("bookself-import-", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    private fun container(opfPath: String): String =
        """<?xml version="1.0" encoding="UTF-8"?>
           <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
             <rootfiles>
               <rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/>
             </rootfiles>
           </container>"""

    private fun opf(
        title: String? = "测试书",
        items: String,
        spine: String,
        doctype: String = "",
    ): String {
        val titleTag = title?.let { "<dc:title>$it</dc:title>" } ?: ""
        return """<?xml version="1.0" encoding="UTF-8"?>
            $doctype
            <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                $titleTag
                <dc:identifier id="id">urn:uuid:1</dc:identifier>
              </metadata>
              <manifest>
                $items
              </manifest>
              <spine>
                $spine
              </spine>
            </package>"""
    }

    private class TempFiles {
        private val created = ArrayList<File>()

        fun track(file: File): File {
            created.add(file)
            return file
        }

        fun deleteAll() {
            created.forEach { runCatching { it.delete() } }
        }
    }

    // MARK: 用例

    /**
     * 有些 EPUB 的 zip 条目名本身带百分号转义（`Chap%201.xhtml`），OPF 的 href 也是同一串。
     * `resolve` 会把 href 解码成 `Chap 1.xhtml`，于是精确查找 zip 条目必然失败，
     * 整章正文被跳过（书看起来「没有正文」）。修复后按归一化条目名兜底命中。
     */
    @Test
    fun encodedZipEntryNamesStillResolve() {
        val files = TempFiles()
        val epub = files.track(makeEpub(listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to opf(
                items = """<item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                          <item id="c2" href="Chap%201.xhtml" media-type="application/xhtml+xml"/>""",
                spine = """<itemref idref="c1"/><itemref idref="c2"/>""",
            ),
            "OEBPS/ch1.xhtml" to "<html><body><p>First chapter</p></body></html>",
            "OEBPS/Chap%201.xhtml" to "<html><body><p>Hello boundary</p></body></html>",
        )))

        try {
            val meta = EpubParser.readMeta(epub)
            assertEquals("spine 少了一章", 2, meta.spineEntries.size)
            val chapters = EpubParser.chapters(epub)
            assertEquals("转义条目名那一章被静默跳过了", 2, chapters.size)
            assertTrue(chapters[0].text.contains("First chapter"))
            assertTrue(chapters[1].text.contains("Hello boundary"))
        } finally {
            files.deleteAll()
        }
    }

    /**
     * 越界数字实体（`&#x110000;`）不能静默消失：iOS 保留原始实体文本，
     * Android 之前 `Character.toChars` 抛异常后 getOrDefault("")，直接吞掉这几个字符。
     */
    @Test
    fun outOfRangeNumericEntityIsKeptVerbatim() {
        val text = EpubParser.htmlToText("<p>前 &#x110000; 后</p>")
        assertTrue("越界实体被吞掉了：$text", text.contains("&#x110000;"))
        assertTrue(text.contains("前"))
        assertTrue(text.contains("后"))
    }

    /**
     * OPF 是坏 XML（少闭合标签）时不能把整个导入判为失败：
     * 元数据退化为空、正文退到「manifest 里所有 HTML」兜底路径。
     */
    @Test
    fun malformedOpfDoesNotThrowAndFallsBackToHtmlEntries() {
        val files = TempFiles()
        val epub = files.track(makeEpub(listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to """<?xml version="1.0"?>
                <package><metadata><dc:title>坏书</metadata></package>""",
            "OEBPS/ch1.xhtml" to "<html><body><p>Fallback text</p></body></html>",
        )))

        try {
            val meta = EpubParser.readMeta(epub)
            assertNull("坏 OPF 不该给出标题", meta.title)
            val chapters = EpubParser.chapters(epub)
            assertEquals(1, chapters.size)
            assertTrue(chapters.first().text.contains("Fallback text"))
        } finally {
            files.deleteAll()
        }
    }

    /**
     * XXE：OPF 里声明外部实体指向本地文件时，解析器不许把本地文件内容读进书名。
     */
    @Test
    fun externalEntityInOpfIsNotExpanded() {
        val files = TempFiles()
        val secret = files.track(File.createTempFile("bookself-secret-", ".txt"))
        secret.writeText("TOPSECRET-CONTENT")

        val epub = files.track(makeEpub(listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to opf(
                title = "&xxe;",
                doctype = """<!DOCTYPE package [<!ENTITY xxe SYSTEM "file://${secret.absolutePath}">]>""",
                items = """<item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>""",
                spine = """<itemref idref="c1"/>""",
            ),
            "OEBPS/ch1.xhtml" to "<html><body><p>Body</p></body></html>",
        )))

        try {
            val meta = EpubParser.readMeta(epub)
            assertTrue(
                "外部实体被展开了：${meta.title}",
                meta.title == null || !meta.title!!.contains("TOPSECRET")
            )
        } finally {
            files.deleteAll()
        }
    }
}
