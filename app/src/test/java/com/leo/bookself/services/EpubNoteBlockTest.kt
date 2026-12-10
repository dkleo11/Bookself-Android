package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 就地注释块（`aside[epub:type=footnote]` 等）不进正文：注释文字只出现在点开的注释面板里。
 * 判据必须与 iOS `ImportService.isNoteBlockTag` 逐字一致，否则同一章两端字符偏移不同，
 * 跨设备写下的 `ep:` locator 会互相错位。纯 JVM。
 */
class EpubNoteBlockTest {

    private fun makeEpub(chapter: String): File {
        val file = File.createTempFile("bookself-noteblock-", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
                   <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                     <rootfiles>
                       <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                     </rootfiles>
                   </container>""",
            )
            put(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
                   <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
                     <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>注释块</dc:title></metadata>
                     <manifest>
                       <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                     </manifest>
                     <spine><itemref idref="c1"/></spine>
                   </package>""",
            )
            put("OEBPS/text/ch1.xhtml", chapter)
        }
        return file
    }

    @Test
    fun asideFootnoteTextIsNotInBodyButAnchorSurvives() {
        val chapter = """
            <html><body>
              <p>正文第一段<a epub:type="noteref" href="#footnote-1">1</a>继续。</p>
              <aside epub:type="footnote" id="footnote-1">注释正文不该出现在书里。</aside>
              <p>正文第二段。</p>
            </body></html>
        """.trimIndent()
        val epub = makeEpub(chapter)
        try {
            val ch = EpubParser.chapters(epub).first()
            assertFalse("注释块文字不该进正文", ch.text.contains("注释正文不该出现在书里"))
            assertTrue(ch.text.contains("正文第一段"))
            assertTrue(ch.text.contains("正文第二段"))
            // 锚点必须保留：「跳到注释」和 noteref 的目标解析都靠它。
            assertTrue("注释块 id 必须仍是锚点", ch.anchors.containsKey("footnote-1"))
            // noteref 链接本身照常解析，并且回填了注释正文（点击弹注释）。
            assertEquals(1, ch.links.size)
            assertTrue(
                "同文件 aside 注释必须回填成可弹出的注释正文",
                ch.links.first().footnote?.contains("注释正文不该出现在书里") == true,
            )
        } finally {
            epub.delete()
        }
    }

    @Test
    fun roleDocFootnoteBlockIsAlsoSkipped() {
        val chapter = """
            <html><body>
              <p>正文。</p>
              <div role="doc-endnote" id="en1"><p>尾注文字不该出现在书里。</p></div>
              <p>块后正文。</p>
            </body></html>
        """.trimIndent()
        val epub = makeEpub(chapter)
        try {
            val ch = EpubParser.chapters(epub).first()
            assertFalse(ch.text.contains("尾注文字不该出现在书里"))
            // 注意：注释块若正好在章末，它的锚点会落在被裁掉的尾随空白里而被丢弃——
            // 这是两端一致的既有边界（iOS `adjustedAnchors` 同样处理），所以这里块后还有正文。
            assertTrue(ch.anchors.containsKey("en1"))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun ordinaryBlocksAreUntouched() {
        val chapter = """
            <html><body>
              <p>普通段落。</p>
              <div class="note"><p>没有 epub:type 的普通 div 仍算正文。</p></div>
            </body></html>
        """.trimIndent()
        val epub = makeEpub(chapter)
        try {
            val ch = EpubParser.chapters(epub).first()
            assertTrue("普通 div 必须仍是正文", ch.text.contains("没有 epub:type 的普通 div 仍算正文"))
        } finally {
            epub.delete()
        }
    }
}
