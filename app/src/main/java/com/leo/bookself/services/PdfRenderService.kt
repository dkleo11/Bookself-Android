package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.leo.bookself.model.PDFRect
import com.leo.bookself.model.PdfChar
import com.leo.bookself.model.normalizePdfCharRect
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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

    private val gate = PdfCloseGate()

    /** 已关闭（底层句柄已释放或正在释放）：新的渲染/提取请求一律返回 null。 */
    val isClosed: Boolean get() = gate.isClosed

    /** 按屏宽渲染；页面高度按原始宽高比换算。失败/关闭后返回 null。 */
    suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (pageIndex !in 0 until pageCount || targetWidthPx <= 0) return@withContext null
        // AND-P0-03：渲染必须和 close() 互斥——close 会排队等这次渲染跑完才关 renderer，
        // 旧实现在渲染中途关 PdfRenderer 会抛 IllegalStateException / native crash。
        gate.withResource {
            val shape = pageShapes.getOrNull(pageIndex) ?: return@withResource null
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

    /**
     * 关闭：先置 closed（新任务立刻被拒），再排队等当前渲染跑完，最后才释放底层句柄。
     * 可以重复调用，只有第一次真正释放。
     */
    suspend fun closeAsync() {
        gate.close {
            runCatching { renderer.close() }
            runCatching { descriptor.close() }
        }
    }

    /**
     * [Closeable] 不能挂起：用 `runBlocking` 排队等当前渲染结束再释放。
     * 渲染与文本提取都跑在 `Dispatchers.IO`，不会反过来等调用线程，因此不会自锁。
     */
    override fun close() {
        runBlocking { closeAsync() }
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
 * 页位图缓存（页码 + 渲染宽度为 key）。
 *
 * - 按字节数限额，超限淘汰离屏页（访问序 LRU，等价原 `LruCache` 语义）；
 * - 淘汰的位图不立刻回收，放进 `retired` 队列等 1.2 秒再 `recycle()`：
 *   翻页动画/快速滑动时页面可能还在绘制，立即回收会触发
 *   `Canvas: trying to use a recycled bitmap`；
 * - 正在屏幕上显示的位图被 `pin` 住，淘汰也不回收，等 UI dispose 后 `unpin` 再走宽限回收。
 *
 * 并发与加锁顺序见 [PdfPageCacheStore]（AND-P0-02）：所有缓存访问只能走 store，
 * 这里不再自己拿锁。
 */
class PdfPageBitmapCache(private val renderer: PdfRenderService) {
    private data class Key(val page: Int, val widthPx: Int)

    private val store = PdfPageCacheStore<Key, Bitmap>(
        maxBytes = run {
            val heap = Runtime.getRuntime().maxMemory()
            min(MAX_CACHE_BYTES, max(MIN_CACHE_BYTES, (heap / 5).toInt()))
        },
        sizeOf = { it.byteCount },
        isReleased = { it.isRecycled },
        release = { bitmap -> if (!bitmap.isRecycled) runCatching { bitmap.recycle() } },
        clock = { SystemClock.uptimeMillis() },
        maxRetired = MAX_RETIRED,
        retireGraceMs = RETIRE_GRACE_MS,
    )

    /** 取缓存；未命中就按目标宽度渲染一页。渲染失败返回 null。 */
    suspend fun bitmapFor(pageIndex: Int, widthPx: Int): Bitmap? {
        val key = Key(pageIndex, widthPx)
        store.get(key)?.let { return it }
        val rendered = renderer.renderPage(pageIndex, widthPx) ?: return null
        // 双线程同时渲染同一页时后写入者替换先写入者：被替换的进入 retired 宽限回收。
        store.put(key, rendered)
        return rendered
    }

    fun pin(bitmap: Bitmap) = store.pin(bitmap)

    fun unpin(bitmap: Bitmap) = store.unpin(bitmap)

    /** 提前缓存当前页相邻页（单页翻页时减少白屏；失败不影响主流程）。 */
    suspend fun prefetch(pageIndex: Int, widthPx: Int, pageCount: Int) {
        if (widthPx <= 0 || pageCount <= 0) return
        for (offset in 1..PREFETCH_EACH_SIDE) {
            for (target in intArrayOf(pageIndex + offset, pageIndex - offset)) {
                if (target !in 0 until pageCount) continue
                if (store.get(Key(target, widthPx)) != null) continue
                renderer.renderPage(target, widthPx)?.let { bitmap ->
                    store.put(Key(target, widthPx), bitmap)
                }
            }
        }
    }

    /** 清理已过宽限期的离屏位图（由阅读器定时调用）。 */
    fun purgeRetired() = store.purgeRetired()

    fun clear() = store.clear()

    companion object {
        private const val MIN_CACHE_BYTES = 32 * 1024 * 1024
        private const val MAX_CACHE_BYTES = 96 * 1024 * 1024
        private const val MAX_RETIRED = 8
        private const val RETIRE_GRACE_MS = 1200L
        private const val PREFETCH_EACH_SIDE = 1
    }
}

/**
 * 页位图缓存的存储核心（纯 JVM，可被 JVM 单测直接并发压测）。
 *
 * 加锁顺序契约（AND-P0-02 的修复要点）：**只允许 [indexLock] → [monitor]**。
 *  - [indexLock] 保护 LRU 索引 [entries]，淘汰标记也在 [indexLock] 内触发；
 *  - [monitor] 保护 pin 计数与 retired 宽限队列，淘汰回调里再取它（indexLock → monitor）；
 *  - 任何路径都不许「先拿 [monitor] 再动索引」。
 *
 * 旧实现 `bitmapFor`/`clear`/`unpin` 是 `synchronized(lock) { cache.get(...) }`（lock → LruCache），
 * 而 `prefetch` 不持锁直接 `cache.get/put` → `LruCache` 内部监视器 → 淘汰回调 `retire()` →
 * `synchronized(lock)`（LruCache → lock）。两条路径互等对方的锁，形成 AB-BA 死锁：
 * 大页面 + 快速滑动（预取与渲染并发）时必有线程永久卡住。
 */
internal class PdfPageCacheStore<K : Any, V : Any>(
    private val maxBytes: Int,
    private val sizeOf: (V) -> Int,
    private val isReleased: (V) -> Boolean,
    private val release: (V) -> Unit,
    private val clock: () -> Long,
    private val maxRetired: Int = 8,
    private val retireGraceMs: Long = 1200L,
) {
    private val indexLock = Any()
    private val monitor = Any()

    /** 访问序 LinkedHashMap：迭代靠前的就是最久未用的（等价 LruCache 的淘汰顺序）。 */
    private val entries = LinkedHashMap<K, V>(16, 0.75f, true)
    private val sizes = HashMap<K, Int>()
    private var bytes = 0

    /** 正在屏幕上显示的位图：被淘汰也不回收，等 UI dispose 后 unpin 再走宽限回收。 */
    private val pinned = java.util.IdentityHashMap<V, Int>()
    private val retiredAt = java.util.IdentityHashMap<V, Long>()

    /** 取缓存；已回收的条目顺手从索引里剔掉。 */
    fun get(key: K): V? = synchronized(indexLock) {
        val value = entries[key] ?: return@synchronized null
        if (isReleased(value)) {
            entries.remove(key)
            bytes -= sizes.remove(key) ?: 0
            null
        } else {
            value
        }
    }

    fun put(key: K, value: V) {
        synchronized(indexLock) {
            if (isReleased(value)) return
            val previous = entries[key]
            entries[key] = value
            if (previous != null) {
                bytes -= sizes.remove(key) ?: 0
                // 同对象重写不算淘汰；被替换的旧位图进宽限回收。
                if (previous !== value) retire(previous)
            }
            val size = sizeOf(value)
            sizes[key] = size
            bytes += size
            trimIndex()
        }
    }

    fun pin(value: V) {
        synchronized(monitor) {
            if (isReleased(value)) return
            pinned[value] = (pinned[value] ?: 0) + 1
            if (retiredAt.containsKey(value)) retiredAt[value] = Long.MAX_VALUE // 已进队列但又被显示：先保住
        }
    }

    fun unpin(value: V) {
        synchronized(monitor) {
            val refs = (pinned[value] ?: 0) - 1
            if (refs <= 0) {
                pinned.remove(value)
                if (retiredAt.containsKey(value)) retiredAt[value] = clock()
            } else {
                pinned[value] = refs
            }
            trimRetired(clock())
        }
    }

    fun purgeRetired() {
        synchronized(monitor) { trimRetired(clock()) }
    }

    fun clear() {
        // 先把索引清空并按 indexLock → monitor 的顺序送进 retired，再单独回收 retired。
        // 不能像旧实现那样「拿着 lock 去 evictAll」：那正是 AB-BA 的另一半。
        synchronized(indexLock) {
            val values = entries.values.toList()
            entries.clear()
            sizes.clear()
            bytes = 0
            for (value in values) retire(value)
        }
        synchronized(monitor) {
            val iterator = retiredAt.keys.iterator()
            while (iterator.hasNext()) {
                val value = iterator.next()
                iterator.remove()
                recycleValue(value)
            }
            pinned.clear()
        }
    }

    fun entryCount(): Int = synchronized(indexLock) { entries.size }

    fun sizeBytes(): Int = synchronized(indexLock) { bytes }

    fun retiredCount(): Int = synchronized(monitor) { retiredAt.size }

    fun pinnedCount(): Int = synchronized(monitor) { pinned.size }

    /** 已持有 [indexLock]：淘汰回调只按 indexLock → monitor 的顺序再取 monitor。 */
    private fun trimIndex() {
        if (bytes <= maxBytes) return
        val iterator = entries.entries.iterator()
        while (bytes > maxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            iterator.remove()
            bytes -= sizes.remove(eldest.key) ?: 0
            retire(eldest.value)
        }
    }

    private fun retire(value: V) {
        synchronized(monitor) {
            if (isReleased(value)) return
            retiredAt[value] = if (pinned.containsKey(value)) Long.MAX_VALUE else clock()
            trimRetired(clock())
        }
    }

    private fun trimRetired(now: Long) {
        val iterator = retiredAt.entries.iterator()
        var liveEntries = retiredAt.size
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val at = entry.value
            if (at == Long.MAX_VALUE) continue
            if (liveEntries <= maxRetired && now - at < retireGraceMs) continue
            val value = entry.key
            iterator.remove()
            liveEntries--
            recycleValue(value)
        }
    }

    private fun recycleValue(value: V) {
        if (!isReleased(value)) runCatching { release(value) }
    }
}

/**
 * 「渲染/文本提取」与 `close()` 的互斥闸门（纯 JVM，可单测）。
 *
 * AND-P0-03：旧 `close()` 只把 `closed = true` 就去关 `renderer` / `descriptor`，完全没拿
 * `renderMutex`；此刻若有一个 `renderPage` 正跑在 `renderer.openPage(...).render(...)` 里，
 * 底层 `PdfRenderer` 会被关在渲染中途 → `IllegalStateException` / native crash（快速退出阅读器
 * 即可复现）。「先拿 mutex 再判 closed」也不够：close 拿不到 mutex 就会等，但关句柄
 * 本身不需要等 mutex —— 那等于没保护。正确顺序是：
 *   1. 先置 `closed`（新请求立刻被拒，不会再有新工作进队列）；
 *   2. 再排队拿 [mutex]（等在跑的那一次渲染/提取跑完）；
 *   3. 拿到后才释放底层句柄。
 */
internal class PdfCloseGate {
    private val mutex = Mutex()

    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    /** 已关闭时返回 null 且不执行 [block]；否则独占执行（同一时刻只有一个任务在用资源）。 */
    suspend fun <T : Any> withResource(block: () -> T?): T? {
        if (closed) return null
        return mutex.withLock { if (closed) null else block() }
    }

    /** 只关一次：置 closed → 等在跑的任务结束 → 释放资源。重复调用直接返回。 */
    suspend fun close(releaseResources: () -> Unit) {
        val first = synchronized(this) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!first) return
        mutex.withLock { releaseResources() }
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
    private val gate = PdfCloseGate()
    private val cache = object : LinkedHashMap<Int, PdfPageText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PdfPageText>): Boolean =
            size > MAX_CACHED_PAGES
    }

    // cache 只在 gate 的互斥区内访问（与 close 互斥），所以不需要额外的锁。
    suspend fun pageText(pageIndex: Int): PdfPageText = withContext(Dispatchers.IO) {
        gate.withResource {
            cache[pageIndex]?.let { return@withResource it }
            val extracted = runCatching { extractPage(pageIndex) }
                .onFailure { Log.w(TAG, "PDF 文本层提取失败：page=$pageIndex", it) }
                .getOrElse { PdfPageText(emptyList()) }
            cache[pageIndex] = extracted
            extracted
        } ?: PdfPageText(emptyList())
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

    /**
     * 关闭文本层句柄。AND-P0-03：先置 closed 再排队等在跑的提取结束——
     * 旧实现在 `extractPage` 读 PDDocument 中途 `document.close()` 会抛 IOException / 崩溃。
     */
    suspend fun closeAsync() {
        gate.close { runCatching { document.close() } }
    }

    override fun close() {
        runBlocking { closeAsync() }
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
