package com.leo.bookself.services

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import java.io.File
import java.io.FileOutputStream

class ImportService(
    private val context: Context,
    private val parser: BookFileParser,
    private val cache: BookCache,
) {
    data class ImportResult(val imported: List<Book>, val failures: List<String>)

    private val booksDir = File(context.filesDir, "Books").apply { mkdirs() }

    suspend fun importUris(uris: List<Uri>): ImportResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val imported = ArrayList<Book>()
        val failures = ArrayList<String>()
        for (uri in uris) {
            try {
                imported.add(importOne(uri))
            } catch (e: Exception) {
                val name = displayName(uri) ?: uri.toString()
                failures.add("「$name」导入失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
        ImportResult(imported, failures)
    }

    private fun importOne(uri: Uri): Book {
        val name = displayName(uri) ?: "未命名书"
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext != "epub" && ext != "pdf") throw IllegalArgumentException("只支持 EPUB 或 PDF")
        val format = if (ext == "pdf") BookFormat.pdf else BookFormat.epub

        val temp = File(booksDir, "import-$name")
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { output -> input.copyTo(output) }
            temp.length()
        } ?: throw java.io.IOException("无法读取文件")

        val id = Book.localFileID(name, bytes)
        val storedName = "${id.take(12)}-$name"
        val destination = File(booksDir, storedName)
        if (destination.exists()) destination.delete()
        if (!temp.renameTo(destination)) {
            // Cross-volume or race; fall back to copy.
            temp.copyTo(destination, overwrite = true)
            temp.delete()
        }

        val meta = parser.metadata(destination, format)
        val book = Book(
            id = id,
            title = meta.first?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.'),
            author = meta.second ?: "",
            format = format,
            fileName = storedName,
            remoteSize = bytes,
            dateAdded = RefDate.now(),
            origin = BookOrigin.local,
        )
        val cover = CoverStore.makeCover(context, book, parser)
        return book.copy(coverName = cover)
    }

    private fun displayName(uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
