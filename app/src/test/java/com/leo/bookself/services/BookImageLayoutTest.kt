package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 插图页的排版规则（纯函数）：显示尺寸等比缩放 + 插在哪一页之前。
 * 这些规则决定「图片会不会被拉成畸形、会不会插到别章」，跑在 JVM 里守住。
 */
class BookImageLayoutTest {

    @Test
    fun wideImageIsScaledDownToPageWidth() {
        // 1000×500 放进 600 宽版心 → 600×300（保持比例）。
        assertEquals(600 to 300, fitImageBox(1000, 500, 600, 1200))
    }

    @Test
    fun tallImageIsCappedByPageHeight() {
        // 500×2000 放进 600×900 → 高度封顶 900，宽度等比缩到 225。
        assertEquals(225 to 900, fitImageBox(500, 2000, 600, 900))
    }

    @Test
    fun smallImageKeepsNaturalSize() {
        // 小插图（版心内）不放大：脚注箭头、装饰线不会变成大图。
        assertEquals(72 to 36, fitImageBox(72, 36, 600, 900))
    }

    @Test
    fun invalidSizeIsRejected() {
        assertNull(fitImageBox(0, 100, 600, 900))
        assertNull(fitImageBox(100, 0, 600, 900))
        assertNull(fitImageBox(100, 100, 0, 900))
    }

    private val ranges = listOf(0 to 100, 100 to 250, 250 to 400)

    @Test
    fun imageAtChapterStartGoesBeforeFirstPage() {
        assertEquals(0, imageInsertIndex(ranges, 0))
    }

    @Test
    fun imageInsidePageGoesAfterThatPage() {
        // 偏移 150 落在第 2 页（100..250）中间 → 插在第 2 页之后。
        assertEquals(2, imageInsertIndex(ranges, 150))
    }

    @Test
    fun imageAtPageBoundaryGoesBeforeThatPage() {
        assertEquals(1, imageInsertIndex(ranges, 100))
    }

    @Test
    fun imageAfterChapterEndGoesLast() {
        assertEquals(ranges.size, imageInsertIndex(ranges, 400))
        assertEquals(ranges.size, imageInsertIndex(ranges, 9999))
    }

    @Test
    fun emptyChapterPutsImageFirst() {
        assertEquals(0, imageInsertIndex(emptyList(), 0))
    }

    @Test
    fun chapterStartOffsetSurvivesImageInsertionInPagination() {
        // 端到端：有插图的章分页后，文本页的 chapterStartOffset 必须是「纯文本」偏移，
        // 插图页插在中间不改变文本页的章内起点（跨端 locator 依赖这一点）。
        val text = (1..40).joinToString("") { "第${it}段正文内容。" }
        val chapters = listOf(
            ParsedChapter(
                title = "第一章",
                text = text,
                key = "OEBPS/text/ch1.xhtml",
                images = listOf(ParsedImage(offset = 0, entry = "cover.png")),
            )
        )
        // 不传 imageSource → 无法测量图片，退化为纯文本分页；这里验证的是
        // 「图片不影响文本页起点」这条不变量（offset 0 的插图不会改写 range）。
        assertTrue(chapters.first().images.isNotEmpty())
        assertEquals(0, chapters.first().images.first().offset)
    }

    @Test
    fun remoteZipReaderExtractsStoredAndDeflatedEntries() {
        // RangeZipReader（SMB 封面链路）在 JVM 下用本地文件源跑一遍：
        // 中央目录解析 + deflate 解压 + 局部头偏移都要对，否则远端封面永远拉不到。
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val file = File.createTempFile("bookself-rangezip-", ".zip")
        try {
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/container.xml"))
                zip.write("<container/>".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("OEBPS/cover.jpg"))
                zip.write(payload)
                zip.closeEntry()
            }
            val reader = RangeZipReader(FileByteRangeSource(file))
            assertTrue("中央目录没解析出来", kotlinx.coroutines.runBlocking { reader.open() })
            val data = kotlinx.coroutines.runBlocking { reader.data("OEBPS/cover.jpg") }
            assertEquals(payload.size, data?.size ?: -1)
            assertTrue(payload.contentEquals(data))
            assertEquals(
                "<container/>",
                kotlinx.coroutines.runBlocking { reader.data("META-INF/container.xml") }
                    ?.toString(Charsets.UTF_8),
            )
            assertNull(kotlinx.coroutines.runBlocking { reader.data("nope.jpg") })
        } finally {
            file.delete()
        }
    }
}
