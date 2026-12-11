package com.leo.bookself.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PDF 标注 schema 的线格式与合并/清洗契约（与 iOS `BookRecord.pdfMarks` 同字段）：
 *  - 旧记录（没有 pdfMarks）能解码，新记录多出来的字段旧端可忽略；
 *  - merge 按 id 并集，同 id 取 createdAt 较新、同刻按内容确定裁决；
 *  - cleanRecord 丢掉空 id/空几何，坐标夹到 0..1。
 */
class PdfMarkRecordTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private fun highlight(
        id: String = "h1",
        page: Int = 0,
        color: String = "#FFD54F",
        text: String? = "选中文字",
        createdAt: String = "2026-01-01T00:00:00Z",
        rects: List<PDFRect> = listOf(PDFRect(0.1, 0.2, 0.3, 0.05)),
    ) = PDFMark(
        id = id,
        page = page,
        type = PdfMarkType.highlight,
        color = color,
        text = text,
        rects = rects,
        createdAt = createdAt,
    )

    private fun ink(
        id: String = "i1",
        page: Int = 1,
        color: String = "#E53935",
        createdAt: String = "2026-01-01T00:00:00Z",
        points: List<PDFPoint> = listOf(PDFPoint(0.1, 0.2), PDFPoint(0.15, 0.25)),
    ) = PDFMark(
        id = id,
        page = page,
        type = PdfMarkType.ink,
        color = color,
        points = points,
        lineWidth = 0.004,
        createdAt = createdAt,
    )

    @Test
    fun schemaRoundTripsWithWireNames() {
        val mark = highlight()
        val encoded = json.encodeToString(PDFMark.serializer(), mark)
        assertTrue(encoded.contains("\"type\":\"highlight\""))
        assertTrue(encoded.contains("\"color\":\"#FFD54F\""))
        assertTrue(encoded.contains("\"createdAt\":\"2026-01-01T00:00:00Z\""))
        assertTrue(encoded.contains("\"rects\""))
        val decoded = json.decodeFromString(PDFMark.serializer(), encoded)
        assertEquals(mark, decoded)

        val inkMark = ink()
        val roundTrip = json.decodeFromString(
            PDFMark.serializer(),
            json.encodeToString(PDFMark.serializer(), inkMark),
        )
        assertEquals(PdfMarkType.ink, roundTrip.type)
        assertEquals(inkMark.points, roundTrip.points)
        assertNull(roundTrip.text)
    }

    @Test
    fun legacyRecordWithoutPdfMarksStillDecodes() {
        val legacy = """
            {"bookKey":"k","relativePath":"/b.pdf","title":"书","progress":0.5,
             "page":3,"bookmarks":[],"notes":[],"highlights":[],
             "updatedAt":"2026-01-01T00:00:00Z"}
        """.trimIndent()
        val record = json.decodeFromString(BookRecord.serializer(), legacy)
        assertTrue(record.pdfMarks.isEmpty())
    }

    @Test
    fun unknownFutureFieldIsIgnored() {
        val future = """
            {"bookKey":"k","relativePath":"/b.pdf","title":"书","pdfMarks":[],
             "futureReaderField":{"anything":true}}
        """.trimIndent()
        val record = json.decodeFromString(BookRecord.serializer(), future)
        assertTrue(record.pdfMarks.isEmpty())
    }

    @Test
    fun mergeUnionsMarksById() {
        val local = BookRecord(bookKey = "k", pdfMarks = listOf(highlight(id = "a")))
        val remote = BookRecord(bookKey = "k", pdfMarks = listOf(ink(id = "b")))
        val merged = mergeRecords(local, remote)
        assertEquals(listOf("b", "a"), merged.pdfMarks.map { it.id })

        val sameIdLocal = highlight(id = "same", text = "旧", createdAt = "2026-01-01T00:00:00Z")
        val sameIdRemote = highlight(id = "same", text = "新", createdAt = "2026-02-01T00:00:00Z")
        val picked = mergeRecords(
            BookRecord(bookKey = "k", pdfMarks = listOf(sameIdLocal)),
            BookRecord(bookKey = "k", pdfMarks = listOf(sameIdRemote)),
        ).pdfMarks.single()
        assertEquals("新", picked.text)
    }

    @Test
    fun mergeTreatsUppercaseIosIdsAsSameMark() {
        // iOS 用 UUID 写回（大写），Android 默认 UUID 字符串是小写；同一条划线
        // 不能因大小写被并集成两条，否则界面重复、删除后还会复活。
        val local = highlight(id = "89d79fa9-1111-2222-3333-444444444444", text = "同一划线")
        val remote = highlight(id = "89D79FA9-1111-2222-3333-444444444444", text = "同一划线")
        val merged = mergeRecords(
            BookRecord(bookKey = "k", pdfMarks = listOf(local)),
            BookRecord(bookKey = "k", pdfMarks = listOf(remote)),
        )
        assertEquals(1, merged.pdfMarks.size)
        assertEquals("同一划线", merged.pdfMarks.single().text)
    }

    @Test
    fun cleanRecordNormalizesMarkIdsToLowercase() {
        val cleaned = cleanRecord(
            BookRecord(bookKey = "k", pdfMarks = listOf(highlight(id = "89D79FA9-ABCD"))),
        )
        assertEquals("89d79fa9-abcd", cleaned.pdfMarks.single().id)
    }

    @Test
    fun mergeTieBreakIsOrderIndependent() {
        val a = highlight(id = "same", text = "甲", createdAt = "2026-01-01T00:00:00Z")
        val b = highlight(id = "same", text = "乙", createdAt = "2026-01-01T00:00:00Z")
        val ab = mergeRecords(
            BookRecord(bookKey = "k", pdfMarks = listOf(a)),
            BookRecord(bookKey = "k", pdfMarks = listOf(b)),
        ).pdfMarks.single()
        val ba = mergeRecords(
            BookRecord(bookKey = "k", pdfMarks = listOf(b)),
            BookRecord(bookKey = "k", pdfMarks = listOf(a)),
        ).pdfMarks.single()
        assertEquals(ab, ba)
    }

    @Test
    fun mergeKeepsMarksWhenRemoteReloadsWithoutThem() {
        // 服务器记录是旧副本（合并时以 remote 为底）不能把本机新增的划线洗掉。
        val local = BookRecord(bookKey = "k", pdfMarks = listOf(ink(id = "mine")))
        val remote = BookRecord(bookKey = "k")
        val merged = mergeRecords(local, remote)
        assertEquals(listOf("mine"), merged.pdfMarks.map { it.id })
    }

    @Test
    fun cleanRecordClampsAndDropsInvalidMarks() {
        val dirty = BookRecord(
            bookKey = "k",
            progress = Double.NaN,
            pdfMarks = listOf(
                highlight(
                    rects = listOf(
                        PDFRect(x = -0.2, y = 0.9, w = 0.5, h = 0.3), // 越界，应裁到 0..1
                        PDFRect(x = 0.2, y = 0.2, w = 0.0, h = 0.1), // 宽度 0，应丢
                        PDFRect(x = Double.NaN, y = 0.1, w = 0.1, h = 0.1), // 非法，应丢
                    ),
                ),
                highlight(id = "bad-color", color = "red"),
                ink(points = listOf(PDFPoint(x = -1.0, y = 2.0), PDFPoint(1.5, -0.5))),
                PDFMark(id = "no-geometry", type = PdfMarkType.highlight, rects = emptyList()),
                PDFMark(id = "  ", type = PdfMarkType.ink, points = listOf(PDFPoint(0.1, 0.1))),
            ),
        )
        val cleaned = cleanRecord(dirty)
        assertFalse(cleaned.pdfMarks.any { it.id.trim().isEmpty() })
        assertEquals(3, cleaned.pdfMarks.size)

        val clampedRect = cleaned.pdfMarks.first { it.id == "h1" }.rects.single()
        assertEquals(0.0, clampedRect.x, 1e-9)
        assertEquals(0.9, clampedRect.y, 1e-9)
        assertEquals(0.3, clampedRect.w, 1e-9)
        assertEquals(0.1, clampedRect.h, 1e-9)

        val colorFixed = cleaned.pdfMarks.first { it.id == "bad-color" }
        assertEquals(PDFMark.DEFAULT_HIGHLIGHT_COLOR, colorFixed.color)

        val cleanedInk = cleaned.pdfMarks.first { it.id == "i1" }
        assertEquals(listOf(PDFPoint(0.0, 1.0), PDFPoint(1.0, 0.0)), cleanedInk.points)
    }

    @Test
    fun markNotFoundIsNotNull() {
        // 防呆：cleanPdfMarks 不返回 null 元素，调用方不必判空。
        assertNotNull(cleanPdfMarks(listOf(highlight())))
        assertSame(emptyList<PDFMark>(), cleanPdfMarks(emptyList()))
    }
}
