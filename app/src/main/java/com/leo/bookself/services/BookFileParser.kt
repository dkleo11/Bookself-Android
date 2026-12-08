package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MissingBookFile(message: String) : Exception(message)

/**
 * Locates the real book file (local copy or downloaded cache) and extracts
 * page texts. One page = one EPUB spine item / one PDF page, matching iOS.
 */
class BookFileParser(
    private val context: Context,
    private val cache: BookCache,
) {
    private val pageCache = ConcurrentHashMap<String, List<String>>()

    fun localFile(book: Book): File? =
        book.fileName?.let { File(context.filesDir, "Books/$it") }?.takeIf { it.isFile }

    fun cachedFile(book: Book, touch: Boolean = true): File? =
        book.remotePath?.let { cache.cachedFile(it, book.format.name, touch = touch) }

    fun fileFor(book: Book): File? = localFile(book) ?: cachedFile(book)

    fun invalidate(book: Book) {
        pageCache.remove(book.id)
    }

    @Throws(MissingBookFile::class)
    fun pages(book: Book): List<String> {
        pageCache[book.id]?.let { return it }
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
        pageCache[book.id] = pages
        return pages
    }

    fun metadata(file: File, format: BookFormat): Pair<String?, String?> = runCatching {
        when (format) {
            BookFormat.epub -> EpubParser.readMeta(file).let { it.title to it.author }
            BookFormat.pdf -> PdfParser.metadata(file)
        }
    }.getOrDefault(null to null)
}
