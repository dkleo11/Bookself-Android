package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import java.io.File

/** Real covers live in `filesDir/Covers/<bookID>.jpg`, like iOS Documents/Covers. */
object CoverStore {
    fun coversDir(context: Context): File = File(context.filesDir, "Covers").apply { mkdirs() }

    fun fileFor(context: Context, coverName: String): File = File(coversDir(context), coverName)

    fun coverFileExists(context: Context, coverName: String?): Boolean =
        coverName != null && coverName.isNotEmpty() && fileFor(context, coverName).isFile

    fun coverNameFor(book: Book): String = "${book.id}.jpg"

    /** Extract from the real file if present; returns the cover name on success. */
    fun makeCover(context: Context, book: Book, parser: BookFileParser): String? {
        val file = parser.fileFor(book) ?: return null
        val destination = fileFor(context, coverNameFor(book))
        if (destination.isFile && destination.length() > 0) return destination.name
        val ok = when (book.format) {
            BookFormat.epub -> runCatching { EpubParser.extractCover(file, destination) }.getOrDefault(false)
            BookFormat.pdf -> runCatching { PdfParser.extractCover(file, destination) }.getOrDefault(false)
        }
        return if (ok && destination.isFile) destination.name else null
    }
}
