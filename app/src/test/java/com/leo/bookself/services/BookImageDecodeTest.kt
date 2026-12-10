package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插图解码的内存策略（纯 JVM，不碰 android.graphics）：
 *  - inSampleSize 计算：小图不放大、大图按 2 的幂降采样、绝不超过目标 1.5 倍；
 *  - 解码像素格式：JPEG（字节头 FF D8 / .jpg 后缀）→ RGB_565；PNG/WebP 等 → ARGB_8888；
 *  - 缓存上限：4MB（按真实字节数）/ 2 张，先到者淘汰最久未用；
 *  - 邻页预取：与渲染共用一次解码结果，返回同一实例，缓存满才跳过。
 */
class BookImageDecodeTest {

    // ---- inSampleSize ----

    @Test
    fun smallImageKeepsSampleOne() {
        // 100×80 的脚注图标放进 600×400 的版心：不缩小、更不放大。
        assertEquals(1, imageSampleSize(100, 80, 600, 400))
    }

    @Test
    fun smallImageIsNotUpscaledEvenOnLargePage() {
        // 目标宽 >1200 触发的下限只作用于「需要缩小的图」，小图仍原样解码。
        assertEquals(1, imageSampleSize(200, 150, 1800, 1200))
    }

    @Test
    fun largeImageIsDownsampledToPowerOfTwo() {
        // 3000×2000 画到 600×400：3000/4=750 ≤ 900，2000/4=500 ≤ 600 → sample 4。
        assertEquals(4, imageSampleSize(3000, 2000, 600, 400))
    }

    @Test
    fun veryLargeImageKeepsDoublingUntilInsideOnePointFiveX() {
        // 12000×9000 画到 1000×800：sample 8 时 1500×1125 刚好 ≤ 1500×1200。
        assertEquals(8, imageSampleSize(12000, 9000, 1000, 800))
    }

    @Test
    fun widePageForcesAtLeastFour() {
        // 目标宽 1600 > 1200：即便只需 2 倍，也强制到 4（大页内存优先）。
        assertEquals(4, imageSampleSize(3000, 2000, 1600, 1000))
    }

    @Test
    fun narrowPageFloorsAtTwoWhenDownscaleIsNeeded() {
        // 800×600 只需轻微缩小就装进 500×400，但窄页下限 2 仍生效。
        assertEquals(2, imageSampleSize(800, 600, 500, 400))
    }

    @Test
    fun sampleSizeNeverDecodesAboveOnePointFiveXTarget() {
        val cases = listOf(
            listOf(4000, 3000, 600, 800),
            listOf(5000, 100, 600, 400),
            listOf(800, 600, 500, 400),
            listOf(1000, 1000, 700, 700),
            listOf(1536, 2048, 1024, 1400),
            listOf(320, 240, 400, 300), // 小图：原样
        )
        for ((sourceWidth, sourceHeight, targetWidth, targetHeight) in cases) {
            val sample = imageSampleSize(sourceWidth, sourceHeight, targetWidth, targetHeight)
            assertTrue("sample 必须是 2 的幂", sample == 1 || sample % 2 == 0)
            // 解码宽高按向上取整算，仍不得超过目标的 1.5 倍。
            val decodedWidth = (sourceWidth + sample - 1) / sample
            val decodedHeight = (sourceHeight + sample - 1) / sample
            assertTrue(
                "解码 ${decodedWidth}x$decodedHeight 超过目标 ${targetWidth}x$targetHeight 的 1.5 倍",
                decodedWidth <= targetWidth * 3 / 2 && decodedHeight <= targetHeight * 3 / 2,
            )
        }
    }

    @Test
    fun invalidDimensionsFallBackToNoDownscale() {
        assertEquals(1, imageSampleSize(0, 100, 600, 400))
        assertEquals(1, imageSampleSize(100, 0, 600, 400))
        assertEquals(1, imageSampleSize(100, 100, 0, 400))
        assertEquals(1, imageSampleSize(100, 100, 600, 0))
    }

    // ---- 缓存上限 ----

    @Test
    fun byteBudgetEvictsLeastRecentlyUsed() {
        // 字节预算 1000：a + b = 800；访问 a 后再放 c（1200 > 1000），淘汰最久未用的 b。
        val cache = ImageLruCache<ByteArray>(maxBytes = 1000, maxEntries = 10) { it.size }
        cache.put("a", ByteArray(400))
        cache.put("b", ByteArray(400))
        assertNotNull(cache.get("a"))
        cache.put("c", ByteArray(400))
        assertNull("最久未用的 b 应被字节上限淘汰", cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("c"))
        assertEquals(800, cache.sizeBytes)
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun entryBudgetEvictsLeastRecentlyUsed() {
        // 张数上限 2：a、b 之后访问 a，再放 c 时淘汰 b。
        val cache = ImageLruCache<ByteArray>(maxBytes = 1_000_000, maxEntries = 2) { it.size }
        cache.put("a", ByteArray(10))
        cache.put("b", ByteArray(10))
        assertNotNull(cache.get("a"))
        cache.put("c", ByteArray(10))
        assertNull("超过 2 张应按 LRU 淘汰 b", cache.get("b"))
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun byteAccountingIsExactAndReplacementAdjustsIt() {
        val cache = ImageLruCache<ByteArray>(maxBytes = 100_000, maxEntries = 10) { it.size }
        cache.put("a", ByteArray(400))
        cache.put("b", ByteArray(600))
        assertEquals(1000, cache.sizeBytes)
        cache.put("a", ByteArray(900))
        assertEquals(1500, cache.sizeBytes)
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun singleEntryOverByteBudgetIsNotCached() {
        // 单张 1500 > 1000 预算：放进缓存会立刻淘汰自己，索性不入缓存。
        val cache = ImageLruCache<ByteArray>(maxBytes = 1000, maxEntries = 10) { it.size }
        cache.put("huge", ByteArray(1500))
        assertNull(cache.get("huge"))
        assertEquals(0, cache.sizeBytes)
        assertEquals(0, cache.entryCount)
    }

    @Test
    fun isFullReflectsBothLimits() {
        val byCount = ImageLruCache<ByteArray>(maxBytes = 1_000_000, maxEntries = 2) { it.size }
        byCount.put("a", ByteArray(1))
        assertTrue(!byCount.isFull())
        byCount.put("b", ByteArray(1))
        assertTrue(byCount.isFull())

        val byBytes = ImageLruCache<ByteArray>(maxBytes = 1000, maxEntries = 10) { it.size }
        byBytes.put("a", ByteArray(1000))
        assertTrue(byBytes.isFull())
    }

    // ---- 预取复用 ----

    private class FakeBitmap(val bytes: Int)

    @Test
    fun prefetchThenRenderReusesSameInstanceAndDecodesOnce() {
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.bytes }
        var decodes = 0
        val prefetched = cache.prefetch("zip:OEBPS/ch1.png@600x400") {
            decodes++
            FakeBitmap(100_000)
        }
        assertNotNull(prefetched)
        val rendered = cache.getOrDecode("zip:OEBPS/ch1.png@600x400") {
            decodes++
            FakeBitmap(100_000)
        }
        assertSame("预取过的图渲染时必须复用同一实例", prefetched, rendered)
        assertEquals("预取 + 渲染只允许解码一次", 1, decodes)
        assertEquals(1, cache.entryCount)
    }

    @Test
    fun renderThenPrefetchReusesSameInstance() {
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.bytes }
        var decodes = 0
        val rendered = cache.getOrDecode("k") {
            decodes++
            FakeBitmap(100_000)
        }
        val prefetched = cache.prefetch("k") {
            decodes++
            FakeBitmap(100_000)
        }
        assertSame(rendered, prefetched)
        assertEquals(1, decodes)
    }

    @Test
    fun differentTargetSizeDecodesSeparately() {
        // 同一张图、不同显示尺寸（重排版后）不是同一个缓存条目，必须各自解码。
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.bytes }
        var decodes = 0
        cache.getOrDecode("img@600x400") { decodes++; FakeBitmap(100_000) }
        val other = cache.getOrDecode("img@900x600") { decodes++; FakeBitmap(200_000) }
        assertNotNull(other)
        assertEquals(2, decodes)
    }

    @Test
    fun prefetchSkipsOnlyWhenCacheIsFull() {
        // 2 张上限已满 → 预取直接跳过，不触发解码（内存压力是唯一允许跳过的条件）。
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 1_000_000, maxEntries = 2) { it.bytes }
        cache.getOrDecode("a") { FakeBitmap(100) }
        cache.getOrDecode("b") { FakeBitmap(100) }
        assertTrue(cache.isFull())
        var decodes = 0
        assertNull(cache.prefetch("c") { decodes++; FakeBitmap(100) })
        assertEquals("满缓存时预取不应解码新图", 0, decodes)
    }

    @Test
    fun prefetchStillWorksWhenOnlyOneSlotIsUsed() {
        // 只缓存了当前页（1 张、远未到 4MB）→ 邻页预取必须执行，且后续渲染命中。
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 4 * 1024 * 1024, maxEntries = 2) { it.bytes }
        cache.getOrDecode("current") { FakeBitmap(300_000) }
        assertTrue(!cache.isFull())
        var decodes = 0
        val next = cache.prefetch("next") { decodes++; FakeBitmap(300_000) }
        assertNotNull("非内存压力下预取不得被跳过", next)
        assertEquals(1, decodes)
        assertEquals(2, cache.entryCount)
    }

    @Test
    fun oversizedDecodedImageIsStillReturnedButNotCached() {
        // 单张超 4MB：渲染仍拿得到图，但不进缓存（硬上限优先），下次会重解。
        val cache = ImageDecodeCache<FakeBitmap>(maxBytes = 1000, maxEntries = 2) { it.bytes }
        val rendered = cache.getOrDecode("huge") { FakeBitmap(1500) }
        assertNotNull(rendered)
        assertEquals(0, cache.entryCount)
        assertEquals(0, cache.sizeBytes)
    }

    // ---- 解码像素格式：JPEG → RGB_565；PNG / WebP → ARGB_8888 ----

    private val jpegMagic = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
    )
    private val pngMagic = byteArrayOf(
        0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
        0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
    )
    private val webpMagic = byteArrayOf(
        'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        0x24, 0x00, 0x00, 0x00,
        'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte(),
    )

    @Test
    fun jpegImageDecodesToRgb565() {
        // JPEG 无透明通道：RGB_565（每像素 2 字节）内存直接减半。
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/images/plate.jpg", jpegMagic))
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/images/plate.jpeg", jpegMagic))
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/images/PLATE.JPG", jpegMagic))
        // 内联插图没有条目名：只靠字节头也要判定为 JPEG。
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat(null, jpegMagic))
    }

    @Test
    fun pngImageKeepsArgb8888() {
        // PNG 可能带透明：保持 ARGB_8888，避免透明区域解码成黑色。
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/images/figure.png", pngMagic))
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/images/figure.apng", pngMagic))
    }

    @Test
    fun webpImageKeepsArgb8888() {
        // WebP 可能带透明：同样保持 ARGB_8888（按扩展名与字节头各验一次）。
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/images/photo.webp", webpMagic))
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/images/photo.webp", byteArrayOf(1, 2, 3)))
    }

    @Test
    fun byteHeaderDetectsJpegMagicFfD8() {
        assertEquals(ImageFileFormat.JPEG, sniffImageFormat(jpegMagic))
        assertEquals(ImageFileFormat.UNKNOWN, sniffImageFormat(byteArrayOf(0xFF.toByte())))
    }

    @Test
    fun byteHeaderDetectsPngMagic89504E47() {
        assertEquals(ImageFileFormat.PNG, sniffImageFormat(pngMagic))
        assertEquals(ImageFileFormat.UNKNOWN, sniffImageFormat(byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte())))
    }

    @Test
    fun byteHeaderWinsOverMislabeledExtension() {
        // .jpg 里实际是 PNG（可能带透明）→ 以字节头为准，绝不 RGB_565。
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/images/mislabeled.jpg", pngMagic))
        // 反过来 .png 里实际是 JPEG：JPEG 本身无透明通道，按字节头用 RGB_565 安全。
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/images/mislabeled.png", jpegMagic))
    }

    @Test
    fun unknownHeaderFallsBackToEntryExtensionSafely() {
        val unknown = byteArrayOf(0x01, 0x02, 0x03)
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/a.jpg", unknown))
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/a.JPEG", unknown))
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/a.png", unknown))
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/a.webp", unknown))
        // 完全无法判定：保守用 ARGB_8888（宁可不省内存，也不能丢透明通道）。
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat("OEBPS/a.xyz", unknown))
        assertEquals(ImagePixelFormat.ARGB_8888, imageDecodeFormat(null, unknown))
    }

    @Test
    fun pixelFormatBytesPerPixelMatchesAndroidAccounting() {
        assertEquals(2, ImagePixelFormat.RGB_565.bytesPerPixel)
        assertEquals(4, ImagePixelFormat.ARGB_8888.bytesPerPixel)
    }

    @Test
    fun largeImageFitsCacheAfterRgb565Decode() {
        // 典型大页插图：900×1350（分页 1.5 倍上限内）共 1,215,000 像素。
        // ARGB_8888 ≈ 4.86MB > 4MB → 旧行为单张超预算、不进缓存；
        // RGB_565 ≈ 2.43MB < 4MB → 新行为 byteCount 减半后可入缓存，预取复用收益兑现。
        val width = 900
        val height = 1350
        val argbBytes = width * height * ImagePixelFormat.ARGB_8888.bytesPerPixel
        val rgb565Bytes = width * height * ImagePixelFormat.RGB_565.bytesPerPixel
        assertTrue("前提：ARGB_8888 版本应超过 4MB 上限", argbBytes > IMAGE_CACHE_MAX_BYTES)
        assertTrue("前提：RGB_565 版本应装得进 4MB 上限", rgb565Bytes <= IMAGE_CACHE_MAX_BYTES)

        val cache = ImageDecodeCache<FakeBitmap>(IMAGE_CACHE_MAX_BYTES, IMAGE_CACHE_MAX_ENTRIES) { it.bytes }
        // 旧行为：JPEG 按 ARGB_8888 解出 4.86MB，单张超预算，渲染仍返回但不入缓存。
        assertNotNull(cache.getOrDecode("plate@900x1350") { FakeBitmap(argbBytes) })
        assertEquals(0, cache.entryCount)

        // 新行为：JPEG 判定为 RGB_565，byteCount 减半后进入缓存。
        assertEquals(ImagePixelFormat.RGB_565, imageDecodeFormat("OEBPS/images/plate.jpg", jpegMagic))
        cache.evictAll()
        assertNotNull(cache.getOrDecode("plate@900x1350") { FakeBitmap(rgb565Bytes) })
        assertEquals(1, cache.entryCount)
        assertEquals(rgb565Bytes, cache.sizeBytes)
    }

    @Test
    fun stillOversizedAfterRgb565IsReturnedButNotCached() {
        // 2000×1200 的扫描页即使 RGB_565 也有 ~4.8MB > 4MB：保持原行为，不强行缓存。
        val rgb565Bytes = 2000 * 1200 * ImagePixelFormat.RGB_565.bytesPerPixel
        assertTrue(rgb565Bytes > IMAGE_CACHE_MAX_BYTES)
        val cache = ImageDecodeCache<FakeBitmap>(IMAGE_CACHE_MAX_BYTES, IMAGE_CACHE_MAX_ENTRIES) { it.bytes }
        assertNotNull(cache.getOrDecode("huge-scan") { FakeBitmap(rgb565Bytes) })
        assertEquals(0, cache.entryCount)
        assertEquals(0, cache.sizeBytes)
    }
}
