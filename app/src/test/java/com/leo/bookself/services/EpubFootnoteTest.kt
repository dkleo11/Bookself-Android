package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * EPUB 脚注/尾注：识别 noteref 并**保留目标注释正文**（真机诉求是「轻点弹窗看注释」，
 * 而不是跳到章节、也不是弹高亮/笔记菜单）。
 *
 * 覆盖：
 *  - 标准 `epub:type="noteref"`、`role="doc-noteref"`、常见 `<sup>` 包裹的 href；
 *  - 同章 aside 注释、独立 notes.xhtml（spine 里 linear="no"，不在正文页序里）两种目标；
 *  - 多段尾注按目标内容块合理截取（不会把整章/整本书倒进弹窗）；
 *  - 普通内链不变成注释（仍按页跳转）；
 *  - 目标锚点找不到时优雅退回普通链接（不显示空弹窗）。
 */
class EpubFootnoteTest {

    private fun makeEpub(entries: List<Pair<String, ByteArray>>): File {
        val file = File.createTempFile("bookself-notes-", ".epub")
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
             <rootfiles><rootfile full-path="$opfPath" media-type="application/oebps-package+xml"/></rootfiles>
           </container>""".toByteArray()

    private fun opf(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
             <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>脚注测试</dc:title></metadata>
             <manifest>
               <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
               <item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
               <item id="n1" href="text/notes.xhtml" media-type="application/xhtml+xml"/>
             </manifest>
             <spine>
               <itemref idref="c1"/>
               <itemref idref="c2"/>
               <itemref idref="n1" linear="no"/>
             </spine>
           </package>""".toByteArray()

    private fun chapter1(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
           <body>
             <p>第一段正文<a epub:type="noteref" href="notes.xhtml#fn1">1</a>继续阅读。</p>
             <p>第二段正文<sup><a href="#fn2">2</a></sup>继续阅读。</p>
             <p>第三段正文<a role="doc-noteref" href="notes.xhtml#fn3">3</a>继续阅读。</p>
             <p>普通链接：<a href="ch2.xhtml">下一章</a>。</p>
             <aside epub:type="footnote" id="fn2"><p>章内注释：第二段的注解。</p><p>第二段注解的后续。</p></aside>
           </body></html>""".toByteArray()

    private fun chapter2(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml"><body><p>第二章正文。</p></body></html>""".toByteArray()

    /**
     * 真实书里的形态（InDesign 导出，K-Pop.epub 实测）：正文中间夹着自闭合的分页锚点
     * `<a id="page1"/>`，脚注引用是 `<sup><a href="…">1</a></sup>`。
     * 旧实现把自闭合锚点当成「一个链接开始了」，linkStart 永远挂着，后面的第一个 `</a>`
     * 被当成本链接的结束 —— 紧接着的脚注引用在解析结果里整条消失，正文只剩一个不能点的「1」。
     */
    private fun chapter1WithPageAnchors(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
           <body>
             <a id="page1"/>
             <p>第一段正文<sup><a href="notes.xhtml#fn1" id="src_fn1">1</a></sup>继续阅读。</p>
             <p>第二段正文<a id="page2"/><a role="doc-noteref" href="notes.xhtml#fn2">2</a>继续阅读。</p>
             <p>第三段正文<a epub:type="noteref" href="notes.xhtml#fn1">1</a>继续阅读。</p>
           </body></html>""".toByteArray()

    /** 注释正文是锚点的兄弟文本（K-Pop.epub 的 bm01.xhtml 就是这种写法）。 */
    private fun notesWithSiblingText(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml"><body>
             <h2>PRELUDE</h2>
             <p class="BN"><a href="ch1.xhtml#src_fn1" id="fn1">1</a>. James Boswell, <span class="ital">The Life of Samuel Johnson,</span> orig. 1791, p. 244.</p>
             <p class="BN"><a href="ch1.xhtml#src_fn2" id="fn2">2</a>. 第二条注释正文，不能被拼进第一条。</p>
           </body></html>""".toByteArray()

    private fun pageAnchorEpub(): File = makeEpub(
        listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to opf(),
            "OEBPS/text/ch1.xhtml" to chapter1WithPageAnchors(),
            "OEBPS/text/ch2.xhtml" to chapter2(),
            "OEBPS/text/notes.xhtml" to notesWithSiblingText(),
        )
    )

    private fun notes(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml"><body>
             <div id="fn1"><p>第一条注释。</p><p>第一条注释的第二段。</p></div>
             <div id="fn3"><p>第三条注释。</p></div>
           </body></html>""".toByteArray()

    private fun epub(): File = makeEpub(
        listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to opf(),
            "OEBPS/text/ch1.xhtml" to chapter1(),
            "OEBPS/text/ch2.xhtml" to chapter2(),
            "OEBPS/text/notes.xhtml" to notes(),
        )
    )

    @Test
    fun noterefMarkersCarryNoteTextAndLeaveBodyTextUntouched() {
        val file = epub()
        try {
            val chapters = EpubParser.chapters(file)
            // spine 里笔记文件是 linear="no"，不占正文页序：页数与章节不能因脚注变化。
            assertEquals(2, chapters.size)
            val ch = chapters.first()
            assertTrue(ch.text.contains("第一段正文"))
            assertTrue("标记文字必须留在正文里", ch.text.contains("继续阅读"))

            assertEquals("三个 noteref + 一个普通内链", 4, ch.links.size)
            val notesLinks = ch.links.filter { it.footnote != null }
            assertEquals(3, notesLinks.size)
            assertTrue(notesLinks.all { it.length > 0 })
            assertTrue("脚注标记的文字不能是空", ch.text.substring(
                notesLinks.first().start, notesLinks.first().start + notesLinks.first().length,
            ).isNotEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun separateNotesFileIsReadEvenThoughItIsNotInSpine() {
        val file = epub()
        try {
            val ch = EpubParser.chapters(file).first()
            val fn1 = ch.links.first { it.footnote?.contains("第一条注释") == true }
            assertEquals("第一条注释。\n\n第一条注释的第二段。", fn1.footnote)
            // 目标文件不在 spine（linear="no"）→ 没有可跳页的章节，只能弹窗。
            assertEquals(-1, fn1.targetChapter)
        } finally {
            file.delete()
        }
    }

    @Test
    fun inChapterAsideNoteResolvesWithJumpTarget() {
        val file = epub()
        try {
            val ch = EpubParser.chapters(file).first()
            val fn2 = ch.links.first { link -> link.footnote?.startsWith("章内注释") == true }
            assertEquals("章内注释：第二段的注解。\n\n第二段注解的后续。", fn2.footnote)
            assertEquals("章内注释要能继续跳转", 0, fn2.targetChapter)
            assertEquals("fn2", fn2.anchor)
        } finally {
            file.delete()
        }
    }

    @Test
    fun ordinaryInternalLinkStaysNavigable() {
        val file = epub()
        try {
            val ch = EpubParser.chapters(file).first()
            val next = ch.links.first { ch.text.substring(it.start, it.start + it.length) == "下一章" }
            assertNull("普通内链不能被当成脚注", next.footnote)
            assertEquals(1, next.targetChapter)
        } finally {
            file.delete()
        }
    }

    @Test
    fun multiParagraphEndnoteIsTruncatedAtBlockBoundary() {
        // 「尾注」页里一条超长注释：弹窗只要合理的一段，不能把整章倒进去。
        val longNote = buildString {
            append("<div id=\"big\">")
            repeat(60) { i -> append("<p>第${i + 1}段尾注内容，用来验证按内容块截取。</p>") }
            append("</div>")
        }
        val html = "<html><body>$longNote</body></html>"
        val text = EpubParser.extractNoteText(html, "big")!!
        assertTrue("过长尾注必须截断", text.length <= 1001)
        assertTrue("截断要有明确省略号", text.endsWith("…"))
        assertTrue(text.startsWith("第1段尾注内容"))
    }

    @Test
    fun emptyAnchorTakesFollowingParagraphText() {
        // EPUB2 常见写法：空锚点挂在段落里，注释正文跟在后面。
        val html = "<html><body><p>正文片段<a id=\"fn1\"></a>注释正文在这里。</p></body></html>"
        assertEquals("注释正文在这里。", EpubParser.extractNoteText(html, "fn1"))
    }

    @Test
    fun invalidXmlStillFindsNoteByRegexFallback() {
        // 真实 EPUB 常带 &nbsp;（XML 未定义实体），DOM 解析会失败；必须退回正则切片。
        val html = "<html><body><div id=\"n1\"><p>前&nbsp;后&#8212;破折号</p></div></body></html>"
        val text = EpubParser.extractNoteText(html, "n1")
        assertNotNull(text)
        assertEquals("前 后—破折号", text)
    }

    @Test
    fun missingAnchorYieldsNoFootnoteSoLinkStillNavigates() {
        val file = epub()
        try {
            val ch = EpubParser.chapters(file).first()
            assertTrue(ch.links.size >= 4)
            // 目标锚点不存在时，extractNoteText 返回 null：调用方退回普通链接，不弹空窗。
            assertNull(EpubParser.extractNoteText("<html><body><p>没有锚点</p></body></html>", "fnX"))
            assertNull(EpubParser.extractNoteText("<html><body><p>x</p></body></html>", ""))
        } finally {
            file.delete()
        }
    }

    @Test
    fun noteBodyIsCappedSoPopupStaysReadable() {
        // 目标指向整节尾注（div 包住全部注释）时，弹窗里只取开头一段，不整章倒。
        val section = buildString {
            append("<div id=\"notes\">")
            repeat(200) { i -> append("<p>注释 ${i + 1}</p>") }
            append("</div>")
        }
        val text = EpubParser.extractNoteText("<html><body>$section</body></html>", "notes")!!
        assertTrue(text.length <= 1001)
        assertTrue(text.contains("注释 1"))
        assertTrue("不能包含被截断之外的远端注释", !text.contains("注释 200"))
    }

    @Test
    fun footnoteSurvivesTheReaderChapterMapping() {
        // 阅读器读的是 BookPaginator.chaptersFor 映射后的 ParsedChapter：脚注正文必须
        // 原样带过去（缺这一跳，解析层认对了脚注，渲染层拿到的仍是普通内链 → 点击跳页）。
        val file = epub()
        try {
            val chapters = BookPaginator.chaptersFor(file, com.leo.bookself.model.BookFormat.epub)
            assertEquals(2, chapters.size)
            val footnotes = chapters.first().links.filter { it.footnote != null }
            assertEquals(3, footnotes.size)
            assertTrue(footnotes.any { it.footnote!!.contains("第一条注释") })
            // 普通内链在映射后仍然是普通内链（可跳转）。
            assertTrue(chapters.first().links.any { it.footnote == null && it.targetChapter == 1 })
        } finally {
            file.delete()
        }
    }

    @Test
    fun noteTextComesFromSiblingTextInsideTheSameParagraph() {
        // 真机书籍（K-Pop.epub bm01.xhtml）的写法：注释正文是锚点的兄弟文本，
        // 锚点自身 textContent 只有序号 “1”。只取锚点自身 → 弹窗里只有一个“1”。
        val html = """
            <html><body>
              <h2>PRELUDE</h2>
              <p class="BN"><a href="ch1.xhtml#src_fn1" id="pre_fn1">1</a>. James Boswell, <span class="ital">The Life of Samuel Johnson,</span> orig. 1791, p. 244.</p>
              <p class="BN"><a href="ch1.xhtml#src_fn2" id="pre_fn2">2</a>. 第二条注释正文，不能被拼进第一条。</p>
            </body></html>
        """.trimIndent()
        val text = EpubParser.extractNoteText(html, "pre_fn1")
        assertNotNull("兄弟文本形态必须能取到注释正文", text)
        assertTrue("注释正文必须包含书目信息，实际=$text", text!!.contains("James Boswell"))
        assertTrue("必须取到完整条目，实际=$text", text.contains("p. 244."))
        assertFalse("开头的回跳标记/序号必须去掉，实际=$text", text.startsWith("1"))
        assertFalse("点号不能留在注释开头，实际=$text", text.startsWith("."))
        assertFalse("不能把下一条注释拼进来，实际=$text", text.contains("第二条注释正文"))
    }

    @Test
    fun selfClosingPageAnchorDoesNotSwallowFollowingNoteref() {
        // 根因（b）：正文里的自闭合分页锚点 `<a id="page1"/>` 被当成「链接开始」，
        // 后面的第一个 </a> 结束它，紧跟着的脚注引用整条从解析结果里消失。
        val file = pageAnchorEpub()
        try {
            val ch = EpubParser.chapters(file).first()
            val footnoteLinks = ch.links.filter { it.footnote != null }
            assertEquals("三个脚注引用都必须保留（两个在分页锚点后面）", 3, footnoteLinks.size)
            assertTrue(footnoteLinks.all { link -> link.footnote!!.isNotBlank() })
            assertTrue(
                "分页锚点后面的脚注也要拿到真正的注释正文，而不是只剩序号",
                footnoteLinks.any { it.footnote!!.contains("James Boswell") },
            )
            assertEquals(
                "脚注标记文字必须仍在正文里",
                setOf("1", "2"),
                ch.links.filter { it.footnote != null }
                    .map { ch.text.substring(it.start, it.start + it.length) }.toSet(),
            )
            // 自闭合锚点仍然要作为锚点存在（跳页定位靠它）。
            assertTrue(ch.anchors.containsKey("page1"))
            assertTrue(ch.anchors.containsKey("page2"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun backlinkGlyphIsStrippedFromNoteText() {
        // <li id="fn1">注释正文 <a href="#ref1">↩</a></li>：回跳箭头不属于注释正文。
        val html = "<html><body><ol><li id=\"fn1\">注释正文在这里。<a href=\"ch1.xhtml#src_fn1\" epub:type=\"backlink\" xmlns:epub=\"http://www.idpf.org/2007/ops\">↩</a></li></ol></body></html>"
        assertEquals("注释正文在这里。", EpubParser.extractNoteText(html, "fn1"))
    }

    /**
     * 注释的两种点击行为（用户明确要求，Apple Books 同款）：
     *  · 弹出型：同文件锚点 / `aside[epub:type=footnote]` / 图标型标记 → 点了直接弹面板；
     *  · 跳转型：跨文档的尾注页（K-Pop 的 bm01.xhtml）→ 直接跳过去，不弹面板、不询问。
     * 《猫的多元宇宙》就是「同文件 aside + 图标型标记 + alt 兜底」这一类的真实样本。
     */
    private fun opfWithNotesInSpine(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <package version="3.0" xmlns="http://www.idpf.org/2007/opf" unique-identifier="id">
             <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>注释行为</dc:title></metadata>
             <manifest>
               <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
               <item id="c2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
               <item id="n1" href="text/notes.xhtml" media-type="application/xhtml+xml"/>
             </manifest>
             <spine><itemref idref="c1"/><itemref idref="c2"/><itemref idref="n1"/></spine>
           </package>""".toByteArray()

    private fun catChapter1(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
           <body>
             <p>同文件注释<sup><a epub:type="noteref" href="#in1">1</a></sup>正文。</p>
             <aside epub:type="footnote" id="in1">同文件 aside 注释正文。</aside>
             <p>图标标记<sup class="calibre13"><a epub:type="noteref" href="#in2"> <img src="../images/marker.png" alt="图标标记的注释全文" class="epub-footnote"/></a></sup>继续。</p>
             <p>跨文档标注<sup><a href="notes.xhtml#end1">3</a></sup>继续。</p>
           </body></html>""".toByteArray()

    private fun catNotes(): ByteArray =
        """<?xml version="1.0" encoding="UTF-8"?>
           <html xmlns="http://www.w3.org/1999/xhtml"><body>
             <p class="BN"><a href="ch1.xhtml#src3" id="end1">3</a>. 尾注正文：跨文件跳转。</p>
           </body></html>""".toByteArray()

    private fun catEpub(): File = makeEpub(
        listOf(
            "META-INF/container.xml" to container("OEBPS/content.opf"),
            "OEBPS/content.opf" to opfWithNotesInSpine(),
            "OEBPS/text/ch1.xhtml" to catChapter1(),
            "OEBPS/text/ch2.xhtml" to chapter2(),
            "OEBPS/text/notes.xhtml" to catNotes(),
        )
    )

    @Test
    fun sameFileAsideFootnoteOpensPopup() {
        val file = catEpub()
        try {
            val ch = BookPaginator.chaptersFor(file, com.leo.bookself.model.BookFormat.epub).first()
            val link = ch.links.first { ch.text.substring(it.start, it.start + it.length) == "1" }
            assertEquals("同文件 aside 注释必须弹出面板", "同文件 aside 注释正文。", link.footnote)
            assertEquals("同文件：目标就在本章，面板里可以「跳到注释」", 0, link.targetChapter)
        } finally {
            file.delete()
        }
    }

    @Test
    fun iconNoterefIsClickableAndFallsBackToAltText() {
        val file = catEpub()
        try {
            val ch = BookPaginator.chaptersFor(file, com.leo.bookself.model.BookFormat.epub).first()
            val link = ch.links.first { it.icon != null }
            assertEquals("图标标记的注释全文", link.footnote)
            assertEquals("图标必须能被渲染出来", "OEBPS/images/marker.png", link.icon)
            assertEquals("图标型标记也要占 1 个可点字符", 1, link.length)
            assertTrue("图标不能被分页器当成插图单独成页", ch.images.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun crossDocumentNoterefNavigatesWithoutPopup() {
        val file = catEpub()
        try {
            val ch = BookPaginator.chaptersFor(file, com.leo.bookself.model.BookFormat.epub).first()
            val link = ch.links.first { ch.text.substring(it.start, it.start + it.length) == "3" }
            assertNull("跨文档尾注不弹面板：点击直接跳过去", link.footnote)
            assertEquals("目标尾注页在正文页序里", 2, link.targetChapter)
        } finally {
            file.delete()
        }
    }
}
