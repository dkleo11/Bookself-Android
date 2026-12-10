package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import java.io.File

class MissingBookFile(message: String) : Exception(message)

/**
 * 正文页缓存：只保留最近打开的少量书，且**同时**有「本数」与「总字节」两个硬上限。
 *
 * 以前只有 `LinkedHashMap(4, accessOrder=true)` 的 `size > 3` 一条判据：单本 5MB 的
 * EPUB 解出来是 10MB+ 的 UTF-16 字符串，连开三本长篇就能把 30MB 以上留在 Application
 * 生命周期里，低端机（目标设备 2GB RAM）容易被系统杀进程——而杀进程正是「未 flush 的
 * 记录丢失」的根源。现在按 [ChapterTextCache] 的「最多 3 本 / 12MB」淘汰最旧。
 *
 * 纯逻辑（java.util.LinkedHashMap），JVM 单测直接跑。
 */
internal class ChapterTextCache(
    private val maxEntries: Int = 3,
    private val maxBytes: Long = 12L * 1024 * 1024,
) {
    private class Entry(val pages: List<String>, val bytes: Long)

    /** accessOrder = true：读一次就提到最新，淘汰的是最久没读的。 */
    private val entries = LinkedHashMap<String, Entry>(4, 0.75f, true)
    private val lock = Any()

    fun get(bookId: String): List<String>? = synchronized(lock) { entries[bookId]?.pages }

    /**
     * 写入一本。单本就超过总上限时**不缓存**（否则它会立刻把其它书全挤掉，还占着上限不放）。
     * 返回是否真的缓存了。
     */
    fun put(bookId: String, pages: List<String>): Boolean {
        val bytes = byteCost(pages)
        synchronized(lock) {
            entries.remove(bookId)
            if (maxEntries <= 0 || bytes > maxBytes) {
                trim()
                return false
            }
            entries[bookId] = Entry(pages, bytes)
            trim()
            return true
        }
    }

    fun remove(bookId: String) {
        synchronized(lock) { entries.remove(bookId) }
    }

    internal fun sizeForTest(): Int = synchronized(lock) { entries.size }

    internal fun bytesForTest(): Long = synchronized(lock) { entries.values.sumOf { it.bytes } }

    internal fun containsForTest(bookId: String): Boolean = synchronized(lock) { entries.containsKey(bookId) }

    /** 超上限时按访问顺序（最久未用在前）淘汰，直到两条上限都满足。 */
    private fun trim() {
        var total = entries.values.sumOf { it.bytes }
        while (entries.isNotEmpty() && (entries.size > maxEntries || total > maxBytes)) {
            val eldest = entries.entries.iterator().next()
            entries.remove(eldest.key)
            total -= eldest.value.bytes
        }
    }

    companion object {
        /** UTF-16 常驻内存估算：每字符 2 字节（Java String 的 char 数组）。 */
        fun byteCost(pages: List<String>): Long = pages.sumOf { page -> page.length.toLong() * 2 }
    }
}

/**
 * Locates the real book file (local copy or downloaded cache) and extracts
 * page texts. One page = one EPUB spine item / one PDF page, matching iOS.
 */
class BookFileParser(
    private val context: Context,
    private val cache: BookCache,
) {
    private val pageCache = ChapterTextCache(PAGE_CACHE_BOOKS, PAGE_CACHE_BYTES)

    init {
        // 分页结果落盘缓存挂在 app 私有目录 pagination/（上限 20MB、LRU 淘汰）。
        // Repository 在 App 启动时就构造本类，早于第一次打开阅读器，所以这里配置一次即可。
        BookPaginator.configurePaginationCache(File(context.filesDir, "pagination"))
    }

    private fun cachedPages(bookID: String): List<String>? = pageCache.get(bookID)

    private fun storePages(bookID: String, pages: List<String>) {
        pageCache.put(bookID, pages)
    }

    fun localFile(book: Book): File? =
        book.fileName?.let { File(context.filesDir, "Books/$it") }?.takeIf { it.isFile }

    fun cachedFile(book: Book, touch: Boolean = true): File? =
        book.remotePath?.let { cache.cachedFile(it, book.format.name, touch = touch) }

    /**
     * `touch = false` 供补封面用：读缓存文件提封面不是「读过这本书」，
     * 不该把它的 LRU 时间推新（否则批量补封面会打乱淘汰顺序）。
     */
    fun fileFor(book: Book, touch: Boolean = true): File? = localFile(book) ?: cachedFile(book, touch)

    fun invalidate(book: Book) {
        pageCache.remove(book.id)
    }

    @Throws(MissingBookFile::class)
    fun pages(book: Book): List<String> {
        cachedPages(book.id)?.let { return it }
        val file = fileFor(book)
            ?: throw MissingBookFile(
                if (book.originResolved == com.leo.bookself.model.BookOrigin.server)
                    "这本书还没有下载到本机，请先在详情页下载。"
                else "找不到这本书的文件。"
            )
        val pages = try {
            when (book.format) {
                BookFormat.epub -> EpubParser.chapterTexts(file)
                BookFormat.pdf -> PdfParser.pageTexts(file)
            }.ifEmpty { listOf("（这本书没有可显示的正文）") }
        } catch (e: Exception) {
            throw MissingBookFile("解析失败：${e.message ?: e.javaClass.simpleName}")
        }
        storePages(book.id, pages)
        return pages
    }

    fun metadata(file: File, format: BookFormat): Pair<String?, String?> = runCatching {
        when (format) {
            BookFormat.epub -> EpubParser.readMeta(file).let { it.title to it.author }
            BookFormat.pdf -> PdfParser.metadata(file)
        }
    }.getOrDefault(null to null)

    internal companion object {
        /** 最多保留 3 本书的正文（够「来回切两本书」的体验）。 */
        const val PAGE_CACHE_BOOKS = 3

        /** 三本书的正文合计不超过 12MB UTF-16（约 6M 字符）。 */
        const val PAGE_CACHE_BYTES = 12L * 1024 * 1024
    }
}
