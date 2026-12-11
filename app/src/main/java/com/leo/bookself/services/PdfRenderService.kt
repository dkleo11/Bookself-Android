package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import com.leo.bookself.model.PDFRect
import com.leo.bookself.model.PdfChar
import com.leo.bookself.model.normalizePdfCharRect
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 单页尺寸（PDF 点，1/72 英寸）。用于按屏宽计算位图高度与占位比例。 */
data class PdfPageShape(val widthPt: Int, val heightPt: Int) {
    /** 高 / 宽；异常页按 A4 比例兜底。 */
    val aspectRatio: Float
        get() = if (widthPt > 0) heightPt.toFloat() / widthPt.toFloat() else 1.414f
}

/**
 * 真正的 PDF 页面渲染器（`android.graphics.pdf.PdfRenderer`）。
 *
 * 只负责：打开文档、查询页尺寸、按目标宽度渲染一页。`PdfRenderer` 不是线程安全的，
 * 且同一时刻只能 open 一页，所以所有渲染调用都过同一把 [renderMutex]，并在 IO 线程执行。
 */
class PdfRenderService private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
) : Closeable {
    val pageCount: Int = renderer.pageCount
    val pageShapes: List<PdfPageShape> = run {
        val shapes = ArrayList<PdfPageShape>(pageCount)
        for (index in 0 until pageCount) {
            renderer.openPage(index).use { page ->
                shapes.add(PdfPageShape(page.width, page.height))
            }
        }
        shapes
    }

    private val renderMutex = Mutex()
    private var closed = false

    /** 按屏宽渲染；页面高度按原始宽高比换算。失败/关闭后返回 null。 */
    suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (pageIndex !in 0 until pageCount || targetWidthPx <= 0) return@withContext null
        renderMutex.withLock {
            if (closed) return@withLock null
            val shape = pageShapes.getOrNull(pageIndex) ?: return@withLock null
            val width = min(targetWidthPx, MAX_RENDER_WIDTH).coerceAtLeast(64)
            val height = (width * shape.aspectRatio).roundToInt().coerceIn(64, MAX_RENDER_HEIGHT)
            var created: Bitmap? = null
            try {
                val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                created = target
                target.eraseColor(Color.WHITE)
                renderer.openPage(pageIndex).use { page ->
                    page.render(target, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
                target
            } catch (e: Exception) {
                runCatching { created?.recycle() }
                Log.w(TAG, "PDF 页面渲染失败：page=$pageIndex", e)
                null
            } catch (e: OutOfMemoryError) {
                runCatching { created?.recycle() }
                Log.e(TAG, "PDF 页面渲染内存不足：page=$pageIndex width=$width height=$height", e)
                null
            }
        }
    }

    override fun close() {
        val wasClosed = synchronized(this) {
            if (closed) true else {
                closed = true
                false
            }
        }
        if (wasClosed) return
        runCatching { renderer.close() }
        runCatching { descriptor.close() }
    }

    companion object {
        private const val TAG = "PdfRenderService"
        private const val MAX_RENDER_WIDTH = 2048
        private const val MAX_RENDER_HEIGHT = 4096

        /**
         * 打开 PDF。密码保护 / 文件损坏会抛异常（PdfRenderer 构造时抛 SecurityException），
         * 由调用方转成「无法打开」提示，不静默吞掉。
         */
        suspend fun open(file: File): PdfRenderService = withContext(Dispatchers.IO) {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                val renderer = PdfRenderer(descriptor)
                PdfRenderService(descriptor, renderer)
            } catch (e: Throwable) {
                runCatching { descriptor.close() }
                throw e
            }
        }
    }
}

/**
 * 页位图 LRU 缓存。
 *
 * - 以「页码 + 渲染宽度」为 key（旋转后屏宽变了，旧位图自动失效）；
 * - `LruCache` 按字节数限额，超限淘汰离屏页；
 * - 淘汰的位图不立刻回收，放进 `retired` 队列等 1.2 秒再 `recycle()`：
 *   翻页动画/快速滑动时页面可能还在绘制，立即回收会触发
 *   `Canvas: trying to use a recycled bitmap`。宽限期后的离屏位图确定不会被
 *   当前帧使用，此时回收既能省内存，也不会和 Compose 抢生命周期。
 */
class PdfPageBitmapCache(private val renderer: PdfRenderService) {
    private data class Key(val page: Int, val widthPx: Int)

    private val maxBytes: Int = run {
        val heap = Runtime.getRuntime().maxMemory()
        min(MAX_CACHE_BYTES, max(MIN_CACHE_BYTES, (heap / 5).toInt()))
    }

    private val cache = object : LruCache<Key, Bitmap>(maxBytes) {
        override fun sizeOf(key: Key, value: Bitmap): Int = value.byteCount

        override fun entryRemoved(evicted: Boolean, key: Key, oldValue: Bitmap, newValue: Bitmap?) {
            retire(oldValue)
        }
    }

    private val lock = Any()
    /** 正在屏幕上显示的位图：被淘汰也不回收，等 UI dispose 后 unpin 再走宽限回收。 */
    private val pinned = java.util.IdentityHashMap<Bitmap, Int>()
    private class Retired(var at: Long)
    private val retired = java.util.IdentityHashMap<Bitmap, Retired>()

    /** 取缓存；未命中就按目标宽度渲染一页。渲染失败返回 null。 */
    suspend fun bitmapFor(pageIndex: Int, widthPx: Int): Bitmap? {
        val key = Key(pageIndex, widthPx)
        synchronized(lock) {
            cache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        }
        val rendered = renderer.renderPage(pageIndex, widthPx) ?: return null
        synchronized(lock) {
            // 双线程同时渲染同一页时后写入者替换先写入者：被替换的进入 retired 宽限回收。
            cache.put(key, rendered)
        }
        return rendered
    }

    fun pin(bitmap: Bitmap) {
        synchronized(lock) {
            if (bitmap.isRecycled) return
            pinned[bitmap] = (pinned[bitmap] ?: 0) + 1
            retired[bitmap]?.at = Long.MAX_VALUE // 已进入回收队列但又被显示：先保住
        }
    }

    fun unpin(bitmap: Bitmap) {
        synchronized(lock) {
            val refs = (pinned[bitmap] ?: 0) - 1
            if (refs <= 0) {
                pinned.remove(bitmap)
                retired[bitmap]?.at = SystemClock.uptimeMillis()
            } else {
                pinned[bitmap] = refs
            }
            trimRetired(SystemClock.uptimeMillis())
        }
    }

    /** 提前缓存当前页相邻页（单页翻页时减少白屏；失败不影响主流程）。 */
    suspend fun prefetch(pageIndex: Int, widthPx: Int, pageCount: Int) {
        if (widthPx <= 0 || pageCount <= 0) return
        for (offset in 1..PREFETCH_EACH_SIDE) {
            for (target in intArrayOf(pageIndex + offset, pageIndex - offset)) {
                if (target !in 0 until pageCount) continue
                if (cache.get(Key(target, widthPx)) != null) continue
                renderer.renderPage(target, widthPx)?.let { bitmap ->
                    cache.put(Key(target, widthPx), bitmap)
                }
            }
        }
    }

    /** 清理已过宽限期的离屏位图（由阅读器定时调用）。 */
    fun purgeRetired() {
        synchronized(lock) { trimRetired(SystemClock.uptimeMillis()) }
    }

    fun clear() {
        synchronized(lock) {
            cache.evictAll()
            val iterator = retired.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val bitmap = entry.key
                iterator.remove()
                recycle(bitmap)
            }
            pinned.clear()
        }
    }

    private fun retire(bitmap: Bitmap) {
        synchronized(lock) {
            if (bitmap.isRecycled) return
            val stillPinned = pinned.containsKey(bitmap)
            retired[bitmap] = Retired(if (stillPinned) Long.MAX_VALUE else SystemClock.uptimeMillis())
            trimRetired(SystemClock.uptimeMillis())
        }
    }

    private fun trimRetired(now: Long) {
        val iterator = retired.entries.iterator()
        var liveEntries = retired.size
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val at = entry.value.at
            if (at == Long.MAX_VALUE) continue
            if (liveEntries <= MAX_RETIRED && now - at < RETIRE_GRACE_MS) continue
            val bitmap = entry.key
            iterator.remove()
            liveEntries--
            recycle(bitmap)
        }
    }

    private fun recycle(bitmap: Bitmap) {
        if (!bitmap.isRecycled) runCatching { bitmap.recycle() }
    }

    companion object {
        private const val MIN_CACHE_BYTES = 32 * 1024 * 1024
        private const val MAX_CACHE_BYTES = 96 * 1024 * 1024
        private const val MAX_RETIRED = 8
        private const val RETIRE_GRACE_MS = 1200L
        private const val PREFETCH_EACH_SIDE = 1
    }
}

/** 一页文本层：按阅读顺序排列的字符（空列表 = 扫描件/无文本层）。 */
data class PdfPageText(val chars: List<PdfChar>) {
    val isEmpty: Boolean get() = chars.isEmpty()
}

/**
 * 文本层加载器（PdfBox-Android）。只在用户第一次用「文本高亮」时打开，
 * 避免打开普通 PDF 时白付整本解析成本。
 *
 * 一页一页提取：收集 `TextPosition`（字符级坐标），按显示坐标重排成「先上后下、
 * 同一行从左到右」的阅读顺序，再按 y 聚成行——长按选词/拖动扩选都基于这份序列。
 * 扫描页通常没有字符，也有的只用图片没有文本层，上层据此提示改用手划。
 */
class PdfTextLayerLoader private constructor(private val document: PDDocument) : Closeable {
    private val mutex = Mutex()
    private var closed = false
    private val cache = object : LinkedHashMap<Int, PdfPageText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PdfPageText>): Boolean =
            size > MAX_CACHED_PAGES
    }

    suspend fun pageText(pageIndex: Int): PdfPageText = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed) return@withLock PdfPageText(emptyList())
            cache[pageIndex]?.let { return@withLock it }
            val extracted = runCatching { extractPage(pageIndex) }
                .onFailure { Log.w(TAG, "PDF 文本层提取失败：page=$pageIndex", it) }
                .getOrElse { PdfPageText(emptyList()) }
            cache[pageIndex] = extracted
            extracted
        }
    }

    private fun extractPage(pageIndex: Int): PdfPageText {
        val collector = PositionCollector()
        collector.startPage = pageIndex + 1
        collector.endPage = pageIndex + 1
        collector.sortByPosition = true
        // getText 会驱动位置回调；返回值本身不重要，字符数据在 collector.positions。
        collector.getText(document)
        val positions = collector.positions

        data class Entry(val text: String, val rect: PDFRect, val x: Float, val y: Float, val h: Float)

        val entries = ArrayList<Entry>(positions.size)
        for (position in positions) {
            val text = position.unicode
            if (text.isNullOrEmpty() || text.isBlank()) continue
            val rect = normalizePdfCharRect(
                xDirAdj = position.xDirAdj,
                yDirAdj = position.yDirAdj,
                widthDirAdj = position.widthDirAdj,
                heightDir = position.heightDir,
                pageWidth = position.pageWidth,
                pageHeight = position.pageHeight,
                dirDegrees = position.dir,
            ) ?: continue
            // xDirAdj/yDirAdj 是排序用的原始显示坐标；矩形已归一化，按页宽高再换算回来。
            entries.add(
                Entry(
                    text = text,
                    rect = rect,
                    x = if (position.pageWidth > 0f) position.xDirAdj else rect.x.toFloat(),
                    y = if (position.pageHeight > 0f) position.yDirAdj else rect.y.toFloat(),
                    h = position.heightDir,
                ),
            )
        }
        if (entries.isEmpty()) return PdfPageText(emptyList())

        // 内容流顺序不是阅读顺序：按「先上后下、同一行从左到右」重排，再按 y 聚成行。
        entries.sortWith(compareBy<Entry> { it.y }.thenBy { it.x })
        val chars = ArrayList<PdfChar>(entries.size)
        var lineIndex = -1
        var lineY = Float.NaN
        var lineTolerance = 0f
        for (entry in entries) {
            if (lineY.isNaN() || kotlin.math.abs(entry.y - lineY) > lineTolerance) {
                lineIndex++
                lineY = entry.y
                lineTolerance = kotlin.math.max(2f, entry.h * 0.6f)
            }
            chars.add(PdfChar(text = entry.text, rect = entry.rect, line = lineIndex))
        }
        return PdfPageText(chars)
    }

    override fun close() {
        val wasClosed = synchronized(this) {
            if (closed) true else {
                closed = true
                false
            }
        }
        if (wasClosed) return
        runCatching { document.close() }
    }

    private class PositionCollector : PDFTextStripper() {
        val positions = ArrayList<TextPosition>()

        override fun processTextPosition(text: TextPosition) {
            // 不调用 super：这里只要字符位置，不需要构造整页文本（省时间/内存）。
            positions.add(text)
        }
    }

    companion object {
        private const val TAG = "PdfTextLayer"
        private const val MAX_CACHED_PAGES = 24

        suspend fun open(file: File): PdfTextLayerLoader = withContext(Dispatchers.IO) {
            PdfTextLayerLoader(PDDocument.load(file))
        }
    }
}
