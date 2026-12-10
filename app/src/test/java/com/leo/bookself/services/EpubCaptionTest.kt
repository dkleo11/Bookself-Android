package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `<figure>` 里的 `<figcaption>`：图注必须从正文移除并挂到图片上（与 iOS `ImportService` 同口径）。
 *
 * 图注留在正文里会让同一本书两端章内字符偏移分叉，跨端 `ep:` locator 整体错位；
 * 图注并进图片 attachment 后，图片与图注共享同一个 glyph，分页不可能拆到两页。
 * 纯 JVM（不碰 android.graphics）。
 */
class EpubCaptionTest {

    /** 1×1 PNG。 */
    private val pngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    private fun makeEpub(entries: List<Pair<String, ByteArray>>): File {
        val file = File.createTempFile("bookself-caption-", ".epub")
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
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray()

    private fun opf(): ByteArray =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
          <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:title>图注测试</dc:title>
          </metadata>
          <manifest>
            <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
            <item id="pic" href="images/pic.png" media-type="image/png"/>
            <item id="cover" href="images/cover.png" media-type="image/png" properties="cover-image"/>
          </manifest>
          <spine><itemref idref="c1"/></spine>
        </package>
        """.trimIndent().toByteArray()

    private fun parseChapter(chapterHtml: String): EpubParser.Chapter {
        val epub = makeEpub(
            listOf(
                "META-INF/container.xml" to container("OEBPS/content.opf"),
                "OEBPS/content.opf" to opf(),
                "OEBPS/text/ch1.xhtml" to chapterHtml.trimIndent().toByteArray(),
                "OEBPS/images/pic.png" to pngBytes,
                "OEBPS/images/cover.png" to pngBytes,
            )
        )
        return try {
            val chapters = EpubParser.chapters(epub)
            assertEquals(1, chapters.size)
            chapters.first()
        } finally {
            epub.delete()
        }
    }

    @Test
    fun figcaptionIsAttachedToImageAndRemovedFromBodyText() {
        val chapter = parseChapter(
            """
            <html><body>
              <p>图前正文</p>
              <figure><img src="../images/pic.png" alt=""/><figcaption>图注文字</figcaption></figure>
              <p>图后正文</p>
            </body></html>
            """
        )
        // 图注不能再出现在正文里（否则两端章内偏移分叉）。
        assertFalse("图注不得留在正文", chapter.text.contains("图注文字"))
        assertTrue(chapter.text.contains("图前正文"))
        assertTrue(chapter.text.contains("图后正文"))

        assertEquals(1, chapter.images.size)
        val image = chapter.images.first()
        assertNotNull(image.entry)
        // 图注挂在图片上，而不是单独一段。
        assertEquals("图注文字", image.caption)
        // 条目型插图在正文里恰好占 1 个 U+FFFC；图注移除后偏移必须仍指向这个占位符。
        assertTrue("占位符偏移必须落在正文内", image.offset in chapter.text.indices)
        assertEquals('\uFFFC', chapter.text[image.offset])
    }

    @Test
    fun emptyFigcaptionDoesNotCreateCaptionOrDrift() {
        val chapter = parseChapter(
            """
            <html><body>
              <figure><img src="../images/pic.png" alt=""/><figcaption>   </figcaption></figure>
              <p>正文</p>
            </body></html>
            """
        )
        assertEquals(1, chapter.images.size)
        assertTrue(chapter.images.first().caption.isNullOrBlank())
        assertTrue(chapter.text.contains("正文"))
    }
}
