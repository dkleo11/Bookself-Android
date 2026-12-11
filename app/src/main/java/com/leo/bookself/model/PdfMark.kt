package com.leo.bookself.model

import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * PDF 阅读器的一条划线标注（与 iOS `BookRecord.pdfMarks` 同一线格式）。
 *
 * 坐标一律**归一化到页面宽高 0..1**，`page` 是 0 基页码：
 *  - `highlight`：用 [PDFMark.rects] 描述被选中的文本块（每行合并成一个矩形）；
 *  - `ink`：用 [PDFMark.points] 描述自由手划折线。
 *
 * 旧客户端（不认识 `pdfMarks` 的版本）解码时靠 `ignoreUnknownKeys` 忽略整个字段；
 * 反过来，这里所有字段都有默认值，旧侧车 JSON 也能正常解码。
 */
@Serializable
data class PDFMark(
    var id: String = UUID.randomUUID().toString(),
    var page: Int = 0,
    var type: PdfMarkType = PdfMarkType.highlight,
    var color: String = DEFAULT_HIGHLIGHT_COLOR,
    /** 文本层选中时的原文；手划为空。 */
    var text: String? = null,
    /** `highlight` 用：归一化矩形列表。 */
    var rects: List<PDFRect> = emptyList(),
    /** `ink` 用：归一化折线点序列。 */
    var points: List<PDFPoint> = emptyList(),
    /** 手划线宽，归一化到页面宽度。 */
    var lineWidth: Double = DEFAULT_LINE_WIDTH,
    var createdAt: String = iso8601Now(),
) {
    companion object {
        const val DEFAULT_HIGHLIGHT_COLOR = "#FFD54F"
        const val DEFAULT_INK_COLOR = "#E53935"
        const val DEFAULT_LINE_WIDTH = 0.004
    }
}

@Serializable
enum class PdfMarkType {
    highlight,
    ink,
}

@Serializable
data class PDFRect(
    var x: Double = 0.0,
    var y: Double = 0.0,
    var w: Double = 0.0,
    var h: Double = 0.0,
) {
    val right: Double get() = x + w
    val bottom: Double get() = y + h
}

@Serializable
data class PDFPoint(
    var x: Double = 0.0,
    var y: Double = 0.0,
)

/**
 * 落库/同步前的清洗（纯函数，可 JVM 单测）：
 *  - 丢掉空 id、没有矩形的 highlight、没有点的手划；
 *  - 页码归 0、矩形/点坐标夹到 0..1，越界矩形裁剪而不是整条丢弃；
 *  - 颜色必须是 `#RRGGBB` / `#AARRGGBB`，否则按类型回退到默认色。
 *
 * 只清洗各自类型要用的字段（highlight 清空 points，ink 清空 rects），
 * 避免另一端读到互相矛盾的坐标。
 */
fun cleanPdfMarks(input: List<PDFMark>): List<PDFMark> {
    if (input.isEmpty()) return emptyList()
    return input.mapNotNull { mark ->
        val id = mark.id.trim().lowercase()
        if (id.isEmpty()) return@mapNotNull null
        val page = mark.page.coerceAtLeast(0)
        val color = normalizedMarkColor(mark.color, mark.type)
        val lineWidth = mark.lineWidth.takeIf { it.isFinite() }
            ?.coerceIn(0.0005, 0.05) ?: PDFMark.DEFAULT_LINE_WIDTH
        when (mark.type) {
            PdfMarkType.highlight -> {
                val rects = mark.rects.mapNotNull { it.clampedOrNull() }
                if (rects.isEmpty()) null
                else mark.copy(
                    id = id,
                    page = page,
                    color = color,
                    text = mark.text?.let { normalizeMarkText(it) },
                    rects = rects,
                    points = emptyList(),
                    lineWidth = lineWidth,
                )
            }

            PdfMarkType.ink -> {
                val points = mark.points.mapNotNull { it.clampedOrNull() }
                if (points.isEmpty()) null
                else mark.copy(
                    id = id,
                    page = page,
                    color = color,
                    text = null,
                    rects = emptyList(),
                    points = points,
                    lineWidth = lineWidth,
                )
            }
        }
    }
}

private val markColorPattern = Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$")

private fun normalizedMarkColor(raw: String, type: PdfMarkType): String {
    val trimmed = raw.trim()
    if (markColorPattern.matches(trimmed)) return trimmed.uppercase()
    return when (type) {
        PdfMarkType.highlight -> PDFMark.DEFAULT_HIGHLIGHT_COLOR
        PdfMarkType.ink -> PDFMark.DEFAULT_INK_COLOR
    }
}

private fun normalizeMarkText(text: String): String? {
    // 选中文字只用于展示/复制：折叠每行首尾空白，保留换行分段。
    val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return null
    return lines.joinToString("\n").take(4096)
}

private fun PDFRect.clampedOrNull(): PDFRect? {
    if (!x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite()) return null
    if (w <= 0.0 || h <= 0.0) return null
    val left = x.coerceIn(0.0, 1.0)
    val top = y.coerceIn(0.0, 1.0)
    val right = (x + w).coerceIn(0.0, 1.0)
    val bottom = (y + h).coerceIn(0.0, 1.0)
    val cw = right - left
    val ch = bottom - top
    if (cw <= 1e-4 || ch <= 1e-4) return null
    return PDFRect(left, top, cw, ch)
}

private fun PDFPoint.clampedOrNull(): PDFPoint? {
    if (!x.isFinite() || !y.isFinite()) return null
    return PDFPoint(x.coerceIn(0.0, 1.0), y.coerceIn(0.0, 1.0))
}
