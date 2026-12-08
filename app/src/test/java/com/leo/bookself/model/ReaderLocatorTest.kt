package com.leo.bookself.model

import com.leo.bookself.services.EpubParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 跨排版定位串的 RED/GREEN 回归：
 * - 与 iOS `ReaderLogicVerify/main.swift` 共用同一组向量（两端字符串逐字一致）；
 * - 合成 EPUB 验证「章节稳定标识」取自 spine 归一化路径；
 * - 用两套页锚点模拟「字号 A 写的记录 → 字号 B 打开」的续读与标注落页。
 */
class ReaderLocatorTest {

    // MARK: - 编解码（与 iOS 同向量）

    @Test
    fun encodeUsesSamePercentRulesAsIOS() {
        assertEquals(
            "ep:OEBPS/Text/Chap%201.xhtml:0:0:第一章 桃花源记",
            ReaderLocator.encode("OEBPS/Text/Chap 1.xhtml", 0, 0, "第一章 桃花源记"),
        )
        assertEquals(
            "ep:OEBPS/Text/100%25.xhtml:12:5:甲:乙",
            ReaderLocator.encode("OEBPS/Text/100%.xhtml", 12, 5, "甲:乙"),
        )
    }

    @Test
    fun parseRoundTripsNewLocator() {
        assertEquals(
            ReaderLocator.Target.Chapter("OEBPS/Text/Chap 1.xhtml", 0, 0, "第一章 桃花源记"),
            ReaderLocator.parse("ep:OEBPS/Text/Chap%201.xhtml:0:0:第一章 桃花源记"),
        )
        assertEquals(
            ReaderLocator.Target.Chapter("OEBPS/Text/100%.xhtml", 12, 5, "甲:乙"),
            ReaderLocator.parse("ep:OEBPS/Text/100%25.xhtml:12:5:甲:乙"),
        )
        // 片段允许为空（末尾少一个冒号）。
        assertEquals(
            ReaderLocator.Target.Chapter("c1", 10, 0, ""),
            ReaderLocator.parse("ep:c1:10:0"),
        )
        // 片段为空但末尾保留了分隔符（两种写法等价）。
        assertEquals(
            ReaderLocator.Target.Chapter("c1", 10, 0, ""),
            ReaderLocator.parse("ep:c1:10:0:"),
        )
    }

    @Test
    fun parseKeepsLegacyPageLocators() {
        assertEquals(ReaderLocator.Target.LegacyPage(3, null, null), ReaderLocator.parse("page:3"))
        assertEquals(ReaderLocator.Target.LegacyPage(0, 12, 8), ReaderLocator.parse("page:0:12:8"))
        assertEquals(ReaderLocator.Target.LegacyPage(3, 0, null), ReaderLocator.parse("page:3:0"))
        assertNull(ReaderLocator.parse(""))
        assertNull(ReaderLocator.parse("ep:broken"))
        assertNull(ReaderLocator.parse("banana"))
    }

    // MARK: - 片段

    @Test
    fun normalizeSnippetCollapsesWhitespace() {
        assertEquals("第一章 桃花源记", ReaderLocator.normalizeSnippet("  第一章\n\n　桃花源记\t  "))
    }

    private val chapterText =
        "　　第一章　桃花源记\n\n晋太元中，武陵人捕鱼为业。缘溪行，忘路之远近。忽逢桃花林，夹岸数百步，中无杂树，芳草鲜美，落英缤纷。\n\n" +
            "渔人甚异之。复前行，欲穷其林。林尽水源，便得一山，山有小口，仿佛若有光。便舍船，从口入。初极狭，才通人。复行数十步，豁然开朗。土地平旷，屋舍俨然，有良田、美池、桑竹之属。阡陌交通，鸡犬相闻。其中往来种作，男女衣着，悉如外人。黄发垂髫，并怡然自乐。\n\n" +
            "见渔人，乃大惊，问所从来。具答之。便要还家，设酒杀鸡作食。村中闻有此人，咸来问讯。自云先世避秦时乱，率妻子邑人来此绝境，不复出焉，遂与外人间隔。"

    @Test
    fun snippetMatchesIOSVectorAndVerifiesOffset() {
        val snippet = ReaderLocator.snippet(chapterText, 0, limit = 20)
        assertEquals("第一章 桃花源记 晋太元中，武陵人捕鱼为", snippet)
        assertEquals(2, ReaderLocator.resolveOffset(chapterText, 2, snippet))

        // 另一端解析器在章首多留了两个空格：偏移漂了 2，片段仍能纠正。
        assertEquals(4, ReaderLocator.resolveOffset("  $chapterText", 2, snippet))

        // 章节换成本地化译本：片段对不上时不能瞎跳。
        assertNull(ReaderLocator.resolveOffset("完全不同的正文内容，没有任何可校验片段。", 0, snippet))
    }

    // MARK: - 跨排版页锚点

    private val layoutA = listOf(
        ReaderLocator.PageAnchor("c1", 0, 400),
        ReaderLocator.PageAnchor("c1", 400, 500),
        ReaderLocator.PageAnchor("c1", 900, 600),
        ReaderLocator.PageAnchor("c1", 1500, 700),
        ReaderLocator.PageAnchor("c1", 2200, 800),
    )

    private val layoutB = listOf(
        ReaderLocator.PageAnchor("c1", 0, 250),
        ReaderLocator.PageAnchor("c1", 250, 450),
        ReaderLocator.PageAnchor("c1", 700, 600),
        ReaderLocator.PageAnchor("c1", 1300, 600),
        ReaderLocator.PageAnchor("c1", 1900, 800),
        ReaderLocator.PageAnchor("c1", 2700, 300),
    )

    @Test
    fun chapterOffsetLandsOnContainingPageInOtherLayout() {
        assertEquals(2, ReaderLocator.pageIndex("c1", 900, layoutB))
        assertEquals(3, ReaderLocator.pageIndex("c1", 1500, layoutB))
        assertEquals(5, ReaderLocator.pageIndex("c1", 3000, layoutB))
        assertEquals(0, ReaderLocator.pageIndex("c1", 0, layoutA))
        assertNull(ReaderLocator.pageIndex("missing", 100, layoutA))
        // 同名偏移在另一章不能被串到本章。
        assertEquals(
            5,
            ReaderLocator.pageIndex("c2", 100, layoutA + ReaderLocator.PageAnchor("c2", 0, 999)),
        )
    }

    @Test
    fun annotationMapsToPageLocalRangeAcrossLayouts() {
        val locator = ReaderLocator.encode("c1", 950, 20, "片段")
        assertEquals(
            ReaderLocator.LocalRange(250, 20),
            ReaderLocator.localRange(locator, 2, "c1", 700, 600),
        )
        assertNull(ReaderLocator.localRange(locator, 1, "c1", 250, 450))
        // 跨页区间只取本页交集。
        assertEquals(
            ReaderLocator.LocalRange(0, 20),
            ReaderLocator.localRange(ReaderLocator.encode("c1", 680, 40, "跨页"), 2, "c1", 700, 600),
        )
        // 存量 page locator 仍按原页渲染，新格式不能把旧标注全丢掉。
        assertEquals(
            ReaderLocator.LocalRange(10, 8),
            ReaderLocator.localRange("page:2:10:8", 2, "c1", 700, 600),
        )
        assertNull(ReaderLocator.localRange("page:1:10:8", 2, "c1", 700, 600))
    }

    // MARK: - 合成 EPUB：章节稳定标识来自 spine 归一化路径

    @Test
    fun syntheticEpubProvidesStableChapterKeys() {
        val epub = writeSyntheticEpub()
        val chapters = EpubParser.chapters(epub)
        assertEquals(2, chapters.size)
        assertEquals("OEBPS/Text/Chap 1.xhtml", chapters[0].key)
        assertEquals("OEBPS/Text/Chap 2.xhtml", chapters[1].key)
        assertEquals("第一章", chapters[0].title)

        // 页首定位串能带回正确的章 key 与偏移；片段来自该章正文。
        val snippet = ReaderLocator.snippet(chapters[1].text, 0, limit = 16)
        val locator = ReaderLocator.encode(chapters[1].key, 0, 0, snippet)
        val parsed = ReaderLocator.parse(locator) as ReaderLocator.Target.Chapter
        assertEquals("OEBPS/Text/Chap 2.xhtml", parsed.key)
        assertEquals(0, parsed.offset)
        assertEquals(snippet, parsed.quote)
        assertEquals(0, ReaderLocator.resolveOffset(chapters[1].text, parsed.offset, parsed.quote))
    }

    /** 两章、其中一章 href 带 `%20`、zip 条目名带真实空格：两端都必须按归一化路径对上。 */
    private fun writeSyntheticEpub(): File {
        val file = File.createTempFile("bookself-locator-", ".epub").apply { deleteOnExit() }
        ZipOutputStream(file.outputStream()).use { zip ->
            fun entry(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry(
                "META-INF/container.xml",
                """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>""",
            )
            entry(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="bookid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>合成书</dc:title>
    <dc:creator>测试</dc:creator>
  </metadata>
  <manifest>
    <item id="c1" href="Text/Chap%201.xhtml" media-type="application/xhtml+xml"/>
    <item id="c2" href="Text/Chap 2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine>
    <itemref idref="c1"/>
    <itemref idref="c2"/>
  </spine>
</package>""",
            )
            entry(
                "OEBPS/Text/Chap 1.xhtml",
                "<html><head><title>第一章</title></head><body><h1>第一章</h1><p>　　山有小口，仿佛若有光。便舍船，从口入。初极狭，才通人。</p><p>复行数十步，豁然开朗。</p></body></html>",
            )
            entry(
                "OEBPS/Text/Chap 2.xhtml",
                "<html><head><title>第二章</title></head><body><h1>第二章</h1><p>　　见渔人，乃大惊，问所从来。具答之。便要还家，设酒杀鸡作食。</p><p>村中闻有此人，咸来问讯。</p></body></html>",
            )
        }
        return file
    }
}
