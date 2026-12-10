package com.leo.bookself.services

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile

/**
 * 插图缓存上限：4MB（按解码后位图的 [Bitmap.byteCount] 精确计）或 2 张，先到者生效。
 * 2 张刚好容纳「当前页 + 预取的下 1 页」。
 */
internal const val IMAGE_CACHE_MAX_BYTES: Int = 4 * 1024 * 1024
internal const val IMAGE_CACHE_MAX_ENTRIES: Int = 2

/** 目标显示宽超过这个值（大屏 / 高密度折算后的页宽）时，inSampleSize 下限为 4；否则为 2。 */
internal const val LARGE_PAGE_WIDTH_PX: Int = 1200

/**
 * inSampleSize 计算（纯函数，可在 JVM 单测里直接跑）。
 *
 * 规则（与任务书一致）：
 * - `targetWidthPx` 是调用方算好的目标显示宽（px）——分页层已按屏幕密度折算，直接拿来比；
 * - 原图宽高都装得进目标框（≤ 目标）→ 返回 1：小图不缩小、也绝不放大；
 * - 需要缩小时，把「所需缩小倍数」按 2 的幂向上取整，并且保证解码宽高（向上取整）都
 *   不超过目标的 1.5 倍——绝不解码超过目标显示尺寸 1.5 倍的位图；
 * - 下限：目标宽 > [LARGE_PAGE_WIDTH_PX] 时至少 4，否则至少 2（只对需要缩小的图生效，
 *   小图仍是 1，避免把脚注图标、装饰线缩小后再放大）。
 */
internal fun imageSampleSize(
    sourceWidth: Int,
    sourceHeight: Int,
    targetWidthPx: Int,
    targetHeightPx: Int,
): Int {
    if (sourceWidth <= 0 || sourceHeight <= 0 || targetWidthPx <= 0 || targetHeightPx <= 0) return 1
    // 小图：原图比目标还小 → 原样解码（inSampleSize 只会缩小，这里也绝不放大）。
    if (sourceWidth <= targetWidthPx && sourceHeight <= targetHeightPx) return 1
    val maxWidth = targetWidthPx.toLong() * 3 / 2
    val maxHeight = targetHeightPx.toLong() * 3 / 2
    var sample = 1
    while (ceilDiv(sourceWidth, sample) > maxWidth || ceilDiv(sourceHeight, sample) > maxHeight) {
        sample *= 2
    }
    val floor = if (targetWidthPx > LARGE_PAGE_WIDTH_PX) 4 else 2
    return maxOf(sample, floor)
}

private fun ceilDiv(value: Int, divisor: Int): Long = (value.toLong() + divisor - 1) / divisor

// ---- 解码像素格式：JPEG 无透明通道 → RGB_565（内存减半），其余保守用 ARGB_8888 ----

/** 插图真实容器格式（只用于决定解码像素格式，不参与展示逻辑）。 */
internal enum class ImageFileFormat { JPEG, PNG, WEBP, GIF, BMP, UNKNOWN }

/**
 * 解码像素格式。纯 Kotlin 枚举（不引用 [Bitmap.Config]），本地 JVM 单测可直接断言。
 * [bytesPerPixel] 与 Android 位图内存口径一致：RGB_565 = 2 字节/像素，ARGB_8888 = 4 字节/像素。
 */
internal enum class ImagePixelFormat(val bytesPerPixel: Int) {
    /** JPEG 没有透明通道：RGB_565 解码，解码后内存直接减半。 */
    RGB_565(2),

    /** PNG / WebP / GIF 等可能带透明：保持 ARGB_8888，避免透明区域被解码成黑色。 */
    ARGB_8888(4),
}

private fun ByteArray.hasAscii(at: Int, value: String): Boolean {
    if (at < 0 || at + value.length > size) return false
    for (i in value.indices) {
        if (this[at + i] != value[i].code.toByte()) return false
    }
    return true
}

/**
 * 按字节头（魔数）判断真实格式，只读最前面的 12 字节，纯函数：
 * - JPEG  `FF D8`（SOI）；
 * - PNG   `89 50 4E 47`（0x89 'P' 'N' 'G'）；
 * - WebP  `RIFF....WEBP`（RIFF 容器 + WEBP 标识）；
 * - GIF   `GIF8`；BMP `BM`；其余 [ImageFileFormat.UNKNOWN]。
 *
 * `inJustDecodeBounds` 只能拿到宽高，拿不到可靠格式；字节头才是解码器真正看到的内容。
 */
internal fun sniffImageFormat(data: ByteArray): ImageFileFormat = when {
    data.size >= 2 && data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() -> ImageFileFormat.JPEG
    data.size >= 4 && data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
        data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() -> ImageFileFormat.PNG
    data.hasAscii(0, "RIFF") && data.hasAscii(8, "WEBP") -> ImageFileFormat.WEBP
    data.hasAscii(0, "GIF8") -> ImageFileFormat.GIF
    data.hasAscii(0, "BM") -> ImageFileFormat.BMP
    else -> ImageFileFormat.UNKNOWN
}

/** 按 zip 条目扩展名判断格式（仅在没有可用字节头时兜底），纯函数。 */
internal fun imageExtensionFormat(entry: String?): ImageFileFormat {
    val name = entry?.substringAfterLast('/')?.trim().orEmpty()
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return ImageFileFormat.UNKNOWN
    return when (name.substring(dot + 1).lowercase()) {
        "jpg", "jpeg", "jpe", "jfif" -> ImageFileFormat.JPEG
        "png", "apng" -> ImageFileFormat.PNG
        "webp" -> ImageFileFormat.WEBP
        "gif" -> ImageFileFormat.GIF
        "bmp", "dib" -> ImageFileFormat.BMP
        else -> ImageFileFormat.UNKNOWN
    }
}

/**
 * 解码像素格式判定（纯函数，便于单测）：
 * - 字节头可识别时以字节头为准——即使条目名写成 `.jpg`，内容实际是 PNG/WebP 也按 ARGB_8888，
 *   绝不把带透明通道的图解成 RGB_565；
 * - 字节头不可识别（内联字节 / 截断 / 奇异格式）时退回 zip 条目扩展名；
 * - 只有最终判定为 [ImageFileFormat.JPEG] 才用 RGB_565，其余一律 ARGB_8888（保守、安全）。
 */
internal fun imageDecodeFormat(entry: String?, data: ByteArray): ImagePixelFormat {
    val headerFormat = sniffImageFormat(data)
    val format = if (headerFormat != ImageFileFormat.UNKNOWN) headerFormat else imageExtensionFormat(entry)
    return if (format == ImageFileFormat.JPEG) ImagePixelFormat.RGB_565 else ImagePixelFormat.ARGB_8888
}

/**
 * 双上限 LRU：字节预算 + 条数上限，谁先到就按谁淘汰最久未用（LRU）的条目。
 *
 * `sizeOf` 必须给出条目真实占用的字节数（生产路径传 `Bitmap.byteCount`），这样 4MB
 * 上限才是精确的内存上限，而不是「按张数瞎猜」。
 * 纯 Kotlin：`android.util.LruCache` 在本地 JVM 单测里不可用，而缓存上限必须有测试守住。
 * 非线程安全，调用方（[BookImageSource]）用同一把锁串行化。
 */
internal class ImageLruCache<V>(
    private val maxBytes: Int = IMAGE_CACHE_MAX_BYTES,
    private val maxEntries: Int = IMAGE_CACHE_MAX_ENTRIES,
    private val sizeOf: (V) -> Int,
) {
    private val entries = object : LinkedHashMap<String, V>(4, 0.75f, true) {}
    private var bytes = 0

    val sizeBytes: Int get() = bytes
    val entryCount: Int get() = entries.size

    fun get(key: String): V? = entries[key]

    fun put(key: String, value: V) {
        val valueBytes = sizeOf(value).coerceAtLeast(0)
        // 单张就超过字节预算：不进缓存（放进去会立刻把自己淘汰，等于白算一遍 byteCount）。
        if (valueBytes > maxBytes) return
        entries.remove(key)?.let { bytes -= sizeOf(it).coerceAtLeast(0) }
        entries[key] = value
        bytes += valueBytes
        trim()
    }

    /** 已达任一上限：再放新图就会挤掉别的条目（预取据此判断「内存压力」）。 */
    fun isFull(): Boolean = entries.size >= maxEntries || bytes >= maxBytes

    fun evictAll() {
        entries.clear()
        bytes = 0
    }

    private fun trim() {
        val iterator = entries.entries.iterator()
        while ((bytes > maxBytes || entries.size > maxEntries) && iterator.hasNext()) {
            val eldest = iterator.next()
            bytes -= sizeOf(eldest.value).coerceAtLeast(0)
            iterator.remove()
        }
    }
}

/**
 * 解码缓存：命中直接返回**同一实例**；未命中才调用 `decode` 一次并放入 LRU。
 * 预取与渲染共用这条路径，所以预取过的位图在渲染时必然命中、不会重复解码。
 * 非线程安全，由 [BookImageSource] 的锁保护。
 */
internal class ImageDecodeCache<V>(
    maxBytes: Int = IMAGE_CACHE_MAX_BYTES,
    maxEntries: Int = IMAGE_CACHE_MAX_ENTRIES,
    sizeOf: (V) -> Int,
) {
    private val lru = ImageLruCache(maxBytes, maxEntries, sizeOf)

    val sizeBytes: Int get() = lru.sizeBytes
    val entryCount: Int get() = lru.entryCount

    fun get(key: String): V? = lru.get(key)

    fun isFull(): Boolean = lru.isFull()

    /** 渲染路径：必须拿到图；单张超预算无法缓存时也直接返回，只是下次要重解。 */
    fun getOrDecode(key: String, decode: () -> V?): V? {
        lru.get(key)?.let { return it }
        val decoded = decode() ?: return null
        lru.put(key, decoded)
        // put 可能因超预算 / 被更近的条目挤出而没有落缓存；无论如何都把这次解码结果交出去。
        return lru.get(key) ?: decoded
    }

    /**
     * 预取路径：命中直接复用同一实例；只有在缓存已满（内存压力）时才跳过。
     * 其余情况与渲染走完全相同的解码 → 落缓存，后续渲染不会二次解码。
     */
    fun prefetch(key: String, decode: () -> V?): V? {
        lru.get(key)?.let { return it }
        if (lru.isFull()) return null
        return getOrDecode(key, decode)
    }

    fun evictAll() = lru.evictAll()
}

/**
 * 正文字体排版用的插图读取器：按 zip 条目名从这本书的真实文件里取图。
 *
 * 背景：解析层以前把 `<img>` 直接当标签丢掉，阅读器又只渲染纯文本，所以 EPUB 里的
 * 插图/图版一页都看不到。这里负责「绝对路径已由 EpubParser 归一化后的条目名 → 字节 →
 * Bitmap」，并缓存解码结果（翻页反复取同一张图时不重复解压、不重复解码）。
 *
 * 线程：分页跑在 Dispatchers.Default、渲染在主线程，所以内部用锁串行化 `ZipFile`
 * 与 LRU 访问；`ZipFile` 只开一次，避免每页都重新解析中央目录。
 *
 * 解码：每张图只做一次 `inJustDecodeBounds` 读头（结果按条目缓存，分页量尺寸时已经
 * 探过）+ 一次带 `inSampleSize` 的真正解码；降采样后如需精确显示尺寸再 `createScaledBitmap`
 * 一次。不会先整张解码再缩。像素格式按「字节头 + 条目扩展名」判定：JPEG（无透明通道）
 * 用 `RGB_565`（每像素 2 字节，byteCount 减半，大尺寸扫描页更可能进 4MB 缓存）；
 * PNG/WebP 等可能带透明的格式保持 `ARGB_8888`，绝不丢透明通道。
 */
class BookImageSource(private val file: File) : Closeable {
    private val lock = Any()
    private var zip: ZipFile? = null
    private var closed = false

    /** 解码后的位图：4MB 或 2 张上限，`sizeOf` = byteCount（精确到行间填充）。 */
    private val images = ImageDecodeCache<Bitmap>(
        maxBytes = IMAGE_CACHE_MAX_BYTES,
        maxEntries = IMAGE_CACHE_MAX_ENTRIES,
        sizeOf = { it.byteCount },
    )

    /** 原始像素尺寸（只解头部，几十字节），整本书也就几十项。 */
    private val bounds = HashMap<String, IntArray?>()

    private fun zipFile(): ZipFile? = synchronized(lock) {
        if (closed) return null
        zip?.let { return it }
        val opened = runCatching { ZipFile(file) }.getOrNull() ?: return null
        zip = opened
        return opened
    }

    fun bytes(entry: String?, inline: ByteArray?): ByteArray? {
        inline?.let { return it }
        val path = entry?.takeIf { it.isNotEmpty() } ?: return null
        val archive = zipFile() ?: return null
        return synchronized(lock) {
            runCatching { EpubParser.readEntry(archive, path) }.getOrNull()
        }
    }

    /** 原始像素尺寸；读不到（损坏 / 条目不存在 / 非位图）返回 null。 */
    fun intrinsicSize(entry: String?, inline: ByteArray?): Pair<Int, Int>? {
        val key = cacheKey(entry, inline)
        synchronized(lock) {
            bounds[key]?.let { return it[0] to it[1] }
            if (bounds.containsKey(key)) return null
            val data = bytes(entry, inline) ?: run {
                bounds[key] = null
                return null
            }
            val size = readBounds(key, data) ?: return null
            return size[0] to size[1]
        }
    }

    /**
     * 按目标显示尺寸解码，供渲染使用。
     *
     * 命中缓存直接返回同一 Bitmap 实例；未命中才解码：一次读头（沿用分页阶段缓存的
     * bounds，通常零额外 probe）+ 一次带 `inSampleSize` 的解码。`widthPx`/`heightPx`
     * 是分页算好的显示像素尺寸（已按屏幕密度折算），也是缓存 key 的一部分。
     */
    fun bitmap(entry: String?, inline: ByteArray?, widthPx: Int, heightPx: Int): Bitmap? {
        if (widthPx <= 0 || heightPx <= 0) return null
        val key = renderKey(entry, inline, widthPx, heightPx)
        synchronized(lock) {
            return images.getOrDecode(key) { decode(entry, inline, widthPx, heightPx) }
        }
    }

    /**
     * 预取**相邻 1 页**的插图（用户明确要求保留）。调用方传入下一页的 [PageImage] 即可：
     * key 与渲染完全一致（`imageWidthPx/imageHeightPx` 优先，退回 `widthPx/heightPx`），
     * 所以预取落缓存的位图在真正翻到那一页时会被原样复用，不会二次解码。
     *
     * 只有缓存已满（4MB 或 2 张任一先到）才跳过预取；其余失败（坏图、条目不存在）返回 null。
     * 不会枚举/解码正文之外的图：只处理调用方点名的这一张（封面走 CoverStore）。
     */
    fun prefetch(page: PageImage): Bitmap? = prefetch(
        page.entry,
        page.inline,
        page.imageWidthPx.takeIf { it > 0 } ?: page.widthPx,
        page.imageHeightPx.takeIf { it > 0 } ?: page.heightPx,
    )

    /** [prefetch] 的底层重载；尺寸语义与 [bitmap] 相同。 */
    fun prefetch(entry: String?, inline: ByteArray?, widthPx: Int, heightPx: Int): Bitmap? {
        if (widthPx <= 0 || heightPx <= 0) return null
        val key = renderKey(entry, inline, widthPx, heightPx)
        synchronized(lock) {
            return images.prefetch(key) { decode(entry, inline, widthPx, heightPx) }
        }
    }

    /** 调用方需持锁。 */
    private fun decode(entry: String?, inline: ByteArray?, widthPx: Int, heightPx: Int): Bitmap? {
        val key = cacheKey(entry, inline)
        val data = bytes(entry, inline) ?: return null
        val size = readBounds(key, data) ?: return null
        val sample = imageSampleSize(size[0], size[1], widthPx, heightPx)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            // JPEG 无透明通道 → RGB_565，每像素 2 字节（byteCount 减半，大图更可能进 4MB 缓存）；
            // PNG/WebP 等可能带透明 → ARGB_8888，避免透明区域变黑。
            inPreferredConfig = when (imageDecodeFormat(entry, data)) {
                ImagePixelFormat.RGB_565 -> Bitmap.Config.RGB_565
                ImagePixelFormat.ARGB_8888 -> Bitmap.Config.ARGB_8888
            }
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(data, 0, data.size, options) }.getOrNull()
            ?: return null
        val scaled = if (decoded.width == widthPx && decoded.height == heightPx) {
            decoded
        } else {
            runCatching { Bitmap.createScaledBitmap(decoded, widthPx, heightPx, true) }.getOrNull() ?: decoded
        }
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    /** 读头部尺寸并按条目缓存（null 表示坏图，避免每次重试都再解一遍头）。调用方需持锁。 */
    private fun readBounds(key: String, data: ByteArray): IntArray? {
        bounds[key]?.let { return it }
        if (bounds.containsKey(key)) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeByteArray(data, 0, data.size, options) }
        val result = if (options.outWidth > 0 && options.outHeight > 0) {
            intArrayOf(options.outWidth, options.outHeight)
        } else {
            null
        }
        bounds[key] = result
        return result
    }

    private fun cacheKey(entry: String?, inline: ByteArray?): String =
        if (inline != null) "inline:${inline.size}:${inline.contentHashCode()}" else "zip:${entry.orEmpty()}"

    /** 渲染 / 预取共用的 key：条目身份 + 目标显示尺寸；两者一致才会复用同一张位图。 */
    private fun renderKey(entry: String?, inline: ByteArray?, widthPx: Int, heightPx: Int): String =
        "${cacheKey(entry, inline)}@${widthPx}x$heightPx"

    override fun close() {
        synchronized(lock) {
            closed = true
            runCatching { zip?.close() }
            zip = null
            images.evictAll()
        }
    }
}
