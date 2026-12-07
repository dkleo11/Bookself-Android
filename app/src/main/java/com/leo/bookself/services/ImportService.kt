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

        // 固定临时名：原名可能带路径分隔符 / 非法字符，直接拼进路径会失败（iOS 同款）。
        val temp = File(booksDir, "import.tmp")
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { output -> input.copyTo(output) }
            temp.length()
        } ?: throw java.io.IOException("无法读取文件")
        // 0 字节文件明确失败并计入 failures，不再建一条打不开的书（iOS `byteCount > 0`）。
        if (bytes <= 0) {
            temp.delete()
            throw IllegalArgumentException("「$name」是空文件")
        }

        val id = Book.localFileID(name, bytes)
        val storedName = "${id.take(12)}-${storableName(name)}"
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

/**
 * 目标文件名清洗（对齐 iOS `ImportService.storableName`）：`/ \ :` 换成 `-`，
 * 去首尾空白，base 最多 80 字符，保留扩展名；空名回退 "book"。
 * 注意 id 仍用原文件名派生，清洗只影响落盘文件名。
 */
internal fun storableName(name: String): String {
    var cleaned = buildString {
        for (ch in name) append(if (ch == '/' || ch == '\\' || ch == ':') '-' else ch)
    }.trim()
    if (cleaned.isEmpty()) cleaned = "book"

    val ext = cleaned.substringAfterLast('.', "")
    var base = cleaned.substringBeforeLast('.', cleaned).take(80)
    if (base.isEmpty()) base = "book"
    return if (ext.isEmpty()) base else "$base.$ext"
}
