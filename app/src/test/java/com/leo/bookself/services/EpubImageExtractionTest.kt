package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 书内插图：EPUB 的 `<img>`/SVG `<image>`/data URI 必须被解析成「章内偏移 + zip 条目」。
 *
 * 占位符口径与 iOS 逐字一致：**条目型插图在正文里占 1 个 U+FFFC**（渲染层原地画图，
 * 分页按图片真实高度排）；data URI 图不插占位符（iOS 压根不收 data URI 图，两端都插
 * 会让同一章的字符偏移分叉，跨端 `ep:` locator 互相错位）。
 * 纯 JVM（不碰 android.graphics）。
 */
class EpubImageExtractionTest {

    /** 1×1 PNG（真实字节，BitmapFactory 之外只当二进制载荷）。 */
    private val pngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    private fun makeEpub(entries: List<Pair<String, ByteArray>>): File {
        val file = File.createTempFile("bookself-images-", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun container(opfPath: String): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
             <rootfiles>
               <rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/>
             </rootfiles>
           </container>""".toByteArray()

    private fun opf(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
             <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
               <dc:title>插图测试</dc:title>
             </metadata>
             <manifest>
               <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
               <item id="cover" href="images/cover.png" media-type="image/png" properties="cover-image"/>
             </manifest>
             <spine><itemref idref="c1"/></spine>
           </package>""".toByteArray()

    @Test
    fun relativeImagePathResolvesAgainstChapterDirectory() {
        val dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(pngBytes)
        val chapter = """
            <html><body>
              <p>正文开始</p>
              <div><img src="../images/pic.png" alt=""/></div>
              <p>图后正文</p>
              <div><img src="$dataUri"/></div>
            </body></html>
        """.trimIndent()

        val epub = makeEpub(
            listOf(
                "META-INF/container.xml" to container("OEBPS/content.opf"),
                "OEBPS/content.opf" to opf(),
                "OEBPS/text/ch1.xhtml" to chapter.toByteArray(),
                "OEBPS/images/pic.png" to pngBytes,
                "OEBPS/images/cover.png" to pngBytes,
            )
        )
        try {
            val parsed = EpubParser.chapters(epub)
            assertEquals(1, parsed.size)
            val ch = parsed.first()

            assertTrue(ch.text.contains("正文开始"))
            assertTrue(ch.text.contains("图后正文"))

            assertEquals("应该解析出 2 张插图（相对路径 + data URI）", 2, ch.images.size)

            val relative = ch.images[0]
            assertEquals("OEBPS/images/pic.png", relative.entry)
            assertNull(relative.inline)
            // 条目型插图：正文该处必须是 1 个占位符（与 iOS 同口径），渲染层原地画图。
            assertEquals(
                "条目型插图必须占 1 个 U+FFFC",
                '\uFFFC',
                ch.text[relative.offset],
            )
            assertTrue("图片偏移越界：${relative.offset}", relative.offset in 4..ch.text.length)

            val inline = ch.images[1]
            assertNull(inline.entry)
            assertNotNull("data URI 应该被解码成字节", inline.inline)
            assertEquals(pngBytes.size, inline.inline!!.size)
            assertTrue(inline.offset >= relative.offset)
            // data URI 图不插占位符：整章只应该有 1 个占位符（就是上面那张条目图）。
            assertEquals("data URI 图不能插占位符", 1, ch.text.count { it == '\uFFFC' })
        } finally {
            epub.delete()
        }
    }

    @Test
    fun footnoteMarkerImagesAreSkipped() {
        val chapter = """
            <html><body>
              <p>正文<sup><a href="#fn1"><img src="../images/marker.png" class="epub-footnote"/></a></sup>续</p>
              <div><img src="../images/pic.png"/></div>
            </body></html>
        """.trimIndent()
        val epub = makeEpub(
            listOf(
                "META-INF/container.xml" to container("OEBPS/content.opf"),
                "OEBPS/content.opf" to opf(),
                "OEBPS/text/ch1.xhtml" to chapter.toByteArray(),
                "OEBPS/images/marker.png" to pngBytes,
                "OEBPS/images/pic.png" to pngBytes,
            )
        )
        try {
            val ch = EpubParser.chapters(epub).first()
            assertEquals("脚注小图不该变成整页插图", 1, ch.images.size)
            assertEquals("OEBPS/images/pic.png", ch.images.first().entry)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun svgImageReferenceIsRecognised() {
        val chapter = """
            <html><body>
              <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"
                   viewBox="0 0 100 150"><image xlink:href="../images/pic.png" width="100" height="150"/></svg>
              <p>图版之后</p>
            </body></html>
        """.trimIndent()
        val epub = makeEpub(
            listOf(
                "META-INF/container.xml" to container("OEBPS/content.opf"),
                "OEBPS/content.opf" to opf(),
                "OEBPS/text/ch1.xhtml" to chapter.toByteArray(),
                "OEBPS/images/pic.png" to pngBytes,
            )
        )
        try {
            val ch = EpubParser.chapters(epub).first()
            assertEquals(1, ch.images.size)
            assertEquals("OEBPS/images/pic.png", ch.images.first().entry)
        } finally {
            epub.delete()
        }
    }

    @Test
    fun imageOnlyChapterIsKept() {
        val chapter = """<html><body><div><img src="../images/pic.png"/></div></body></html>"""
        val epub = makeEpub(
            listOf(
                "META-INF/container.xml" to container("OEBPS/content.opf"),
                "OEBPS/content.opf" to opf(),
                "OEBPS/text/ch1.xhtml" to chapter.toByteArray(),
                "OEBPS/images/pic.png" to pngBytes,
            )
        )
        try {
            val parsed = EpubParser.chapters(epub)
            assertEquals("只有图版的章节不能被当成空章丢掉", 1, parsed.size)
            // 现在图版章的正文就是那 1 个占位符（原先是空串 + 单独成页）。
            assertEquals("\uFFFC", parsed.first().text)
            assertEquals(1, parsed.first().images.size)
            assertEquals(0, parsed.first().images.first().offset)
        } finally {
            epub.delete()
        }
    }
}
