package com.leo.bookself.services

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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
            } catch (e: CancellationException) {
                // 页面关掉导致的取消不是「导入失败」：继续下一本会把取消后的活干完，
                // 还会给用户弹一串假失败提示。
                throw e
            } catch (e: Exception) {
                val name = displayName(uri) ?: uri.toString()
                failures.add("「$name」导入失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
        ImportResult(imported, failures)
    }

    private fun importOne(uri: Uri): Book {
        val name = displayName(uri) ?: "未命名书"
        // 每次导入用独立临时文件：固定名 `import.tmp` 在两本书同时导入时会互相覆盖。
        val temp = File(booksDir, "import-" + System.nanoTime() + ".tmp")
        try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }?.let { temp.length() } ?: throw IOException("无法读取文件")
            // 0 字节文件明确失败并计入 failures，不再建一条打不开的书（iOS `byteCount > 0`）。
            if (bytes <= 0) throw IllegalArgumentException("「$name」是空文件")

            // 扩展名 → MIME → 文件头：DocumentProvider 常常不返回 DISPLAY_NAME，
            // 只剩没有扩展名的 lastPathSegment，只按扩展名判会把正常 EPUB 拒掉。
            val format = resolveImportFormat(name, context.contentResolver.getType(uri), headBytes(temp))
                ?: throw IllegalArgumentException("「$name」不是 EPUB 或 PDF 文件")

            val id = Book.localFileID(name, bytes)
            val storedName = "${id.take(12)}-${storedNameForImport(name, format)}"
            val destination = File(booksDir, storedName)
            // 原子替换：重导失败时旧文件还在，不会出现「书没了」。
            Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)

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
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun headBytes(file: File): ByteArray? =
        runCatching { file.inputStream().use { it.readNBytes(4) } }.getOrNull()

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
 * 导入格式判定：`%PDF` 文件头优先（PDF 伪装成 .epub 是最常见的打不开原因），
 * 再认扩展名，最后认 MIME。ZIP 头本身不足以下结论（docx / mobi 也是 zip）。
 */
internal fun resolveImportFormat(displayName: String?, mimeType: String?, head: ByteArray?): BookFormat? {
    if (isPdfHeader(head)) return BookFormat.pdf
    when (displayName?.substringAfterLast('.', "")?.trim()?.lowercase()) {
        "epub" -> return BookFormat.epub
        "pdf" -> return BookFormat.pdf
    }
    when (mimeType?.trim()?.lowercase()) {
        "application/epub+zip", "application/x-epub+zip" -> return BookFormat.epub
        "application/pdf" -> return BookFormat.pdf
    }
    return null
}

private fun isPdfHeader(head: ByteArray?): Boolean {
    if (head == null || head.size < 4) return false
    return head[0] == 0x25.toByte() && head[1] == 0x50.toByte() &&
        head[2] == 0x44.toByte() && head[3] == 0x46.toByte()
}

/**
 * 落盘文件名清洗（对齐 iOS `ImportService.storableName`）：`/ \\ :` 换成 `-`，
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

/**
 * 原文件名没有扩展名（`DISPLAY_NAME` 缺失、只拿到编号）时补上判定出的扩展名，
 * 否则落盘文件名看不出格式，排障时也不好认。
 */
internal fun storedNameForImport(name: String, format: BookFormat): String {
    val sanitized = storableName(name)
    val ext = sanitized.substringAfterLast('.', "")
    return if (ext.isEmpty()) "$sanitized.${format.name}" else sanitized
}
