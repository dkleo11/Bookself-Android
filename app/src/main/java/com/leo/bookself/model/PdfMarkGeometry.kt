package com.leo.bookself.model

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 文本层里的一个字符：归一化矩形 + 行号（按 PDFTextStripper 的阅读顺序）。
 *
 * 由 `PdfTextLayerLoader` 从 `TextPosition` 生成；这里只保留纯数据，便于 JVM 单测。
 */
data class PdfChar(
    val text: String,
    val rect: PDFRect,
    val line: Int,
)

/**
 * `TextPosition` 的显示坐标 → 归一化矩形（0..1）。
 *
 * PdfBox 的 `xDirAdj/yDirAdj` 已经转到「以页面左上角为原点、y 向下」的显示空间：
 *  - 横排文字（dir 0/180）：x 用页宽归一化，y 用页高归一化；
 *  - 竖排文字（dir 90/270，含被页面旋转矩阵转过的文本）：x 用页高、y 用页宽。
 *    这与 `TextPosition.getXDirAdj()/getYDirAdj()` 的分母口径一致。
 *
 * 注意：`yDirAdj` 是文字的**基线**（PDFBox 源码里等于 `pageHeight - translateY`，
 * 参见 StackOverflow「TextPosition.getX()/getY() return the baseline」），不是字框
 * 上沿。正常横排（dir=0）的字框在基线上方，所以 top = yDirAdj - heightDir；
 * 直接拿基线当 top 会让高亮整体偏下半个字（实测「论持久战」高亮压到下一行）。
 * dir=180 的倒排文字字框在基线下方，保持 top = yDirAdj；竖排字的身宽沿 x 轴
 * （yDirAdj 即列左边界），维持原口径。
 *
 * 参数都按 PDF 点（pt）传入；结果夹在 0..1，越界部分裁掉而不是整条丢弃。
 */
fun normalizePdfCharRect(
    xDirAdj: Float,
    yDirAdj: Float,
    widthDirAdj: Float,
    heightDir: Float,
    pageWidth: Float,
    pageHeight: Float,
    dirDegrees: Float,
): PDFRect? {
    if (!pageWidth.isFinite() || !pageHeight.isFinite() || pageWidth <= 0f || pageHeight <= 0f) return null
    if (!xDirAdj.isFinite() || !yDirAdj.isFinite()) return null
    if (!widthDirAdj.isFinite() || !heightDir.isFinite()) return null

    val dir = ((dirDegrees % 360f) + 360f) % 360f
    val vertical = (dir >= 45f && dir <= 135f) || (dir >= 225f && dir <= 315f)
    val widthBasis = if (vertical) pageHeight else pageWidth
    val heightBasis = if (vertical) pageWidth else pageHeight

    val rawW = abs(widthDirAdj) / widthBasis
    val rawH = abs(heightDir) / heightBasis
    if (rawW <= 1e-5f || rawH <= 1e-5f) return null

    // yDirAdj 是基线：只有正排横排字（dir=0）的字框在基线上方，top 要减去字高。
    val upsideDown = dir > 135f && dir < 225f
    val baselineToTop = if (!vertical && !upsideDown) abs(heightDir) else 0f
    val left = (xDirAdj / widthBasis)
    val top = ((yDirAdj - baselineToTop) / heightBasis)
    val clippedLeft = left.coerceIn(0.0f, 1.0f)
    val clippedTop = top.coerceIn(0.0f, 1.0f)
    val right = (left + rawW).coerceIn(0.0f, 1.0f)
    val bottom = (top + rawH).coerceIn(0.0f, 1.0f)
    val w = right - clippedLeft
    val h = bottom - clippedTop
    if (w <= 1e-4f || h <= 1e-4f) return null
    return PDFRect(
        x = clippedLeft.toDouble(),
        y = clippedTop.toDouble(),
        w = w.toDouble(),
        h = h.toDouble(),
    )
}

/** 归一化点 → 页面像素坐标。 */
fun PDFPoint.toPx(pageWidthPx: Float, pageHeightPx: Float): Pair<Float, Float> =
    (x * pageWidthPx).toFloat() to (y * pageHeightPx).toFloat()

fun PDFRect.toPx(pageWidthPx: Float, pageHeightPx: Float): FloatArray =
    floatArrayOf(
        (x * pageWidthPx).toFloat(),
        (y * pageHeightPx).toFloat(),
        (w * pageWidthPx).toFloat(),
        (h * pageHeightPx).toFloat(),
    )

/**
 * 点按命中：highlight 用矩形（带容差外扩），ink 用折线距离。
 * 像素空间里计算，避免归一化坐标 x/y 纵横尺度不同导致触摸判定偏窄。
 */
fun hitTestPdfMark(
    mark: PDFMark,
    tapXNorm: Double,
    tapYNorm: Double,
    pageWidthPx: Float,
    pageHeightPx: Float,
    tolerancePx: Float,
): Boolean {
    if (pageWidthPx <= 0f || pageHeightPx <= 0f) return false
    val tapX = (tapXNorm * pageWidthPx).toFloat()
    val tapY = (tapYNorm * pageHeightPx).toFloat()
    return when (mark.type) {
        PdfMarkType.highlight -> mark.rects.any { rect ->
            val r = rect.toPx(pageWidthPx, pageHeightPx)
            val pad = tolerancePx
            tapX >= r[0] - pad && tapX <= r[0] + r[2] + pad &&
                tapY >= r[1] - pad && tapY <= r[1] + r[3] + pad
        }

        PdfMarkType.ink -> {
            val points = mark.points.map { point ->
                (point.x * pageWidthPx).toFloat() to (point.y * pageHeightPx).toFloat()
            }
            val threshold = max(tolerancePx, (mark.lineWidth * pageWidthPx).toFloat() / 2f + tolerancePx / 2f)
            if (points.size == 1) {
                distance(points[0].first, points[0].second, tapX, tapY) <= threshold
            } else {
                points.zipWithNext().any { (a, b) ->
                    distanceToSegment(tapX, tapY, a.first, a.second, b.first, b.second) <= threshold
                }
            }
        }
    }
}

private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float {
    val dx = x1 - x2
    val dy = y1 - y2
    return sqrt(dx * dx + dy * dy)
}

private fun distanceToSegment(
    px: Float,
    py: Float,
    ax: Float,
    ay: Float,
    bx: Float,
    by: Float,
): Float {
    val abx = bx - ax
    val aby = by - ay
    val lengthSquared = abx * abx + aby * aby
    if (lengthSquared <= 1e-6f) return distance(px, py, ax, ay)
    val t = (((px - ax) * abx + (py - ay) * aby) / lengthSquared).coerceIn(0f, 1f)
    return distance(px, py, ax + abx * t, ay + aby * t)
}

/**
 * 手指位置附近最近的字符下标（像素距离）；超过 [maxDistancePx] 返回 null，
 * 避免长按在空白处也选中很远的字。
 */
fun nearestPdfCharIndex(
    chars: List<PdfChar>,
    xNorm: Double,
    yNorm: Double,
    pageWidthPx: Float,
    pageHeightPx: Float,
    maxDistancePx: Float,
): Int? {
    if (chars.isEmpty() || pageWidthPx <= 0f || pageHeightPx <= 0f) return null
    val px = (xNorm * pageWidthPx).toFloat()
    val py = (yNorm * pageHeightPx).toFloat()
    var best = -1
    var bestDistance = Float.MAX_VALUE
    for (index in chars.indices) {
        val rect = chars[index].rect.toPx(pageWidthPx, pageHeightPx)
        val cx = rect[0] + rect[2] / 2f
        val cy = rect[1] + rect[3] / 2f
        // 点落在字符框内直接算距离 0，避免大字或宽字被中心点距离误判为「太远」。
        val distance = if (px >= rect[0] && px <= rect[0] + rect[2] &&
            py >= rect[1] && py <= rect[1] + rect[3]
        ) {
            0f
        } else {
            distance(px, py, cx, cy)
        }
        if (distance < bestDistance) {
            bestDistance = distance
            best = index
        }
    }
    if (best < 0 || bestDistance > maxDistancePx) return null
    return best
}

private val selectionPunctuation = setOf(
    '，', '。', '！', '？', '；', '：', '、', '“', '”', '‘', '’', '（', '）', '《', '》', '…', '—',
    ',', '.', '!', '?', ';', ':', '(', ')', '[', ']', '{', '}', '<', '>', '"', '\'', '·', '/', '\\',
)

/**
 * 长按选词：从 [index] 向左右扩到同一行、相邻且不含标点的连续字符。
 * 中文没有空格，用「相邻字符空隙不超过约一个字宽」作为边界；拉丁文遇空格/标点停。
 * 最长 40 字符，避免长按空白处选中整段。
 */
fun pdfWordRangeAt(chars: List<PdfChar>, index: Int): IntRange {
    if (index !in chars.indices) return 0..-1
    val anchor = chars[index]
    var start = index
    var end = index
    fun continues(from: PdfChar, to: PdfChar): Boolean {
        if (from.line != to.line) return false
        if (from.text.isEmpty() || to.text.isEmpty()) return false
        if (to.text.first() in selectionPunctuation) return false
        if (from.text.last() in selectionPunctuation) return false
        // to 在 from 右侧；空隙按两者高度中较小的那个折算，太远说明是分栏/表格。
        val gap = to.rect.x - from.rect.right
        val maxGap = max(0.012, min(from.rect.h, to.rect.h) * 0.9)
        return gap <= maxGap && to.rect.x >= from.rect.x
    }
    while (start > 0 && continues(chars[start - 1], chars[start]) && index - start < 20) start--
    while (end + 1 < chars.size && continues(chars[end], chars[end + 1]) && end - index < 20) end++
    return start..end
}

/** 拖动扩选：锚点字符与当前字符之间的阅读顺序区间（含两端）。 */
fun pdfSelectionRange(anchorIndex: Int, focusIndex: Int): IntRange {
    val start = min(anchorIndex, focusIndex)
    val end = max(anchorIndex, focusIndex)
    return start..end
}

/**
 * 选中字符 → 按行合并的高亮矩形（同一行取并集，跨行各一行一个矩形）。
 * 顺序固定（行号升序），保证落库 JSON 稳定。
 */
fun pdfSelectionRects(chars: List<PdfChar>, range: IntRange): List<PDFRect> {
    if (range.isEmpty()) return emptyList()
    val groups = LinkedHashMap<Int, PDFRect>()
    for (index in range) {
        val char = chars.getOrNull(index) ?: continue
        val rect = char.rect
        val existing = groups[char.line]
        groups[char.line] = if (existing == null) {
            rect
        } else {
            val left = min(existing.x, rect.x)
            val top = min(existing.y, rect.y)
            val right = max(existing.right, rect.right)
            val bottom = max(existing.bottom, rect.bottom)
            PDFRect(left, top, right - left, bottom - top)
        }
    }
    return groups.values.toList()
}

/** 选中字符 → 文本（按行拼接，行间换行；用于 PDFMark.text 与弹窗预览）。 */
fun pdfSelectionText(chars: List<PdfChar>, range: IntRange): String {
    if (range.isEmpty()) return ""
    val builder = StringBuilder()
    var lastLine = -1
    for (index in range) {
        val char = chars.getOrNull(index) ?: continue
        if (lastLine >= 0 && char.line != lastLine) builder.append('\n')
        builder.append(char.text)
        lastLine = char.line
    }
    return builder.toString().trim()
}

/** 当前页 → 记录里的 1 基页码。 */
fun pdfRecordPage(pageIndex: Int): Int = pageIndex.coerceAtLeast(0) + 1

/** 当前页 → 记录进度 `(page+1)/pageCount`。 */
fun pdfProgressForPage(pageIndex: Int, pageCount: Int): Double {
    if (pageCount <= 0) return 0.0
    return (pageIndex.coerceIn(0, pageCount - 1) + 1).toDouble() / pageCount
}

/** 记录进度 → 0 基页（进度条拖动 / 打开落页共用；1.0 落在最后一页）。
 *
 * 每页的进度是 `(page+1)/count`，页内区间按该值居中：`floor(p*count - 0.5)`。
 * 这样 `pageForProgress(progressForPage(i)) == i` 能精确往返（进度条拖到 .5 也落在第 5 页，
 * 与 0.5 这个分界点在该页的中心一致）。
 */
fun pdfPageForProgress(progress: Double, pageCount: Int): Int {
    if (pageCount <= 0) return 0
    if (!progress.isFinite()) return 0
    val p = progress.coerceIn(0.0, 1.0)
    return floor(p * pageCount - 0.5).toInt().coerceIn(0, pageCount - 1)
}

/** 打开书时按记录恢复 0 基页（与 iOS `PDFReaderProgress.pageIndex` 同判据）。
 *
 * `page` 是 1 基当前页，但只有「落在本 PDF 页数内**且**与 progress 自洽（±1.5 页）」
 * 才可信：旧版把 PDF 当文本流分页/EPUB 记录混入时，页号属于另一套排版，必须按
 * progress 兜底。越界页号绝不能夹到末页——那会把「读到一半」变成「已读完」，
 * 退出时再把 100% 推回服务器。`progress == 0` 且 `page > 1` 同样视为污染，落第 1 页。
 */
fun pdfPageIndexForRecord(recordPage: Int?, progress: Double, pageCount: Int): Int {
    if (pageCount <= 0) return 0
    val fraction = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.0
    val progressIndex = if (fraction > 0) pdfPageForProgress(fraction, pageCount) else 0
    val page = recordPage?.takeIf { it >= 1 } ?: return progressIndex
    val candidate = page - 1
    if (candidate >= pageCount) return progressIndex
    if (fraction <= 0) return 0
    val expected = fraction * pageCount - 1.0
    return if (kotlin.math.abs(candidate - expected) <= 1.5) candidate else progressIndex
}

/** 拖动进度条时 x 在轨道内的位置 → 0 基页（局部坐标，clamp 0..1）。 */
fun pdfPageForTrackX(x: Float, trackWidth: Float, pageCount: Int): Int {
    if (trackWidth <= 0f || pageCount <= 0) return 0
    val fraction = (x / trackWidth).coerceIn(0f, 1f)
    return floor(fraction.toDouble() * pageCount).toInt().coerceIn(0, pageCount - 1)
}
