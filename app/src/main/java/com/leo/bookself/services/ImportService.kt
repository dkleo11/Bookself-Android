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
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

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

            // `AND-P1-13`：id 必须带内容维度。只按「文件名 + 字节数」派生 id 时，两本同名
            // 同字节数的不同书会算出同一个 id、同一个落盘文件名，第二次导入把第一本的
            // 文件和元数据一起覆盖掉（对齐 iOS `Book.localFileID(fileName:byteCount:contentFingerprint:)`）。
            val fingerprint = contentFingerprint(temp)
            val storedBase = storedNameForImport(name, format)
            // 兼容老版本：升级前导入的书落在 `<旧 id 前 12 位>-<原名>`，前 12 位不足以还原
            // 完整 id，所以重算旧公式并核对那个文件的内容指纹——内容一致才认为「就是这一本」，
            // 复用它原来的 id，阅读进度等记录不会断。
            val legacyID = Book.localFileID(name, bytes)
            val legacyFingerprint = File(booksDir, "${legacyID.take(12)}-$storedBase")
                .takeIf { it.isFile }?.let { contentFingerprint(it) }
            val id = resolveImportID(name, bytes, fingerprint, legacyFingerprint)
            val storedName = "${id.take(12)}-$storedBase"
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

// ---------------------------------------------------------------------------
// 本机导入 id 的内容维度（`AND-P1-13`）
// ---------------------------------------------------------------------------

/** 抽样宽度：首 4KB + 尾 4KB，与 iOS `ImportService.contentFingerprint` 一致。 */
private const val FINGERPRINT_SAMPLE_BYTES = 4096

/**
 * 内容抽样摘要：首 4KB + 尾 4KB 的 SHA-256（取前 16 字节转小写 hex）。
 *
 * 对齐 iOS `ImportService.contentFingerprint`。整本哈希对 100MB+ 的 PDF 太贵（导入路径
 * 要读两遍全文），抽样已足够区分「同名同字节数的不同书」。读不到文件时返回空串，
 * 调用方退回旧公式——宁可算成新旧两种 id 里已知的那种，也不要造出一个读不回来的 id。
 */
internal fun contentFingerprint(file: File): String {
    if (!file.isFile) return ""
    val sample = runCatching {
        val size = file.length()
        val buffer = java.io.ByteArrayOutputStream()
        file.inputStream().use { input -> buffer.write(input.readNBytes(FINGERPRINT_SAMPLE_BYTES)) }
        if (size > FINGERPRINT_SAMPLE_BYTES) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(size - FINGERPRINT_SAMPLE_BYTES)
                val tail = ByteArray(FINGERPRINT_SAMPLE_BYTES)
                raf.readFully(tail)
                buffer.write(tail)
            }
        }
        buffer.toByteArray()
    }.getOrNull() ?: return ""
    if (sample.isEmpty()) return ""
    val digest = MessageDigest.getInstance("SHA-256").digest(sample)
    return digest.take(16).joinToString("") { "%02x".format(it) }
}

/**
 * 带内容维度的本机书 id，与 iOS `Book.localFileID(fileName:byteCount:contentFingerprint:)`
 * 同一公式（`SHA256("local|name|bytes|fingerprint")` 前 16 字节 → UUID 字符串），
 * 因此同一本书两端算出同一个 id。
 *
 * 注：`Book.kt` 不属本次可改范围（WS-A 白名单只到 `ImportService.kt`），所以这里的
 * UUID 格式化重复了 `Book.uuidFromPrefix` 的 16 字节 → UUID 逻辑，输出格式完全相同。
 */
internal fun localImportID(name: String, byteCount: Long, fingerprint: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest("local|$name|$byteCount|$fingerprint".toByteArray(Charsets.UTF_8))
    val buf = digest.copyOfRange(0, 16)
    return UUID.fromString(
        "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x".format(
            buf[0], buf[1], buf[2], buf[3], buf[4], buf[5], buf[6], buf[7],
            buf[8], buf[9], buf[10], buf[11], buf[12], buf[13], buf[14], buf[15],
        )
    ).toString()
}

/**
 * 决定这次导入用的 id：
 * 1. 抽不出指纹（权限 / 文件被清走）→ 旧公式，行为与升级前一致；
 * 2. 书库里已存在旧公式命名的文件且**内容指纹一致** → 复用旧 id（老书的阅读进度、
 *    页码、书签都不会断），文件路径也不变，等于原地更新；
 * 3. 其余 → 带内容维度的新 id，同名同字节数的另一本书不会再覆盖第一本。
 */
internal fun resolveImportID(
    name: String,
    byteCount: Long,
    fingerprint: String,
    legacyStoredFingerprint: String?,
): String {
    if (fingerprint.isEmpty()) return Book.localFileID(name, byteCount)
    if (legacyStoredFingerprint != null && legacyStoredFingerprint == fingerprint) {
        return Book.localFileID(name, byteCount)
    }
    return localImportID(name, byteCount, fingerprint)
}
