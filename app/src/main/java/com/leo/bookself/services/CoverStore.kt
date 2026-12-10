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

    /**
     * 把已经解码/压缩好的封面字节落盘（远端封面走这里：SMB 上抽到的图 → JPEG → Covers）。
     * 先写临时文件再原子替换，半截文件不会变成「有封面但打不开」。
     */
    fun saveCoverBytes(context: Context, bookId: String, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val destination = fileFor(context, "$bookId.jpg")
        return runCatching {
            destination.parentFile?.mkdirs()
            // 唯一临时名：并发给同一本书写封面（详情页 + 首页按需拉取）时，固定 `x.jpg.tmp`
            // 会被另一路截断，rename 后得到半张图。
            val temp = File.createTempFile(destination.name + ".", ".tmp", destination.parentFile)
            temp.writeBytes(bytes)
            try {
                java.nio.file.Files.move(
                    temp.toPath(), destination.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: java.io.IOException) {
                // 移动失败不删旧封面：删了再移，再把移失败就什么都没了。
                java.nio.file.Files.move(
                    temp.toPath(), destination.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            destination.name
        }.getOrNull()
    }

    /**
     * 该不该给这本书补封面：没有可用封面文件，并且正文文件在本机
     * （本机 `filesDir/Books` 或 `BookCache` 里已下载的副本）。
     *
     * 刻意不按来源 / 服务端身份过滤：封面由本机文件决定。以前 `ensureCovers` 会跳过
     * 「属于另一台 profile」或「当前没配服务器」的服务器书，于是已下载到本机的 PDF
     * 永远停在渐变封面。
     */
    internal fun needsCoverExtraction(
        coverName: String?,
        coverFileExists: Boolean,
        hasLocalFile: Boolean,
    ): Boolean = hasLocalFile && (coverName == null || !coverFileExists)

    /**
     * B：未下载 / 未提取封面的 PDF 在列表与详情显示「PDF」占位。
     * 判据与 iOS `GeneratedCover.showsPDFBadge` 一致：PDF 且没有可用封面名。
     * 封面名指向的文件被清掉时调用方传 null，同样算占位。
     */
    internal fun showsPDFPlaceholder(format: BookFormat, coverName: String?): Boolean =
        format == BookFormat.pdf && coverName.isNullOrBlank()

    /**
     * C：用户打开未下载的服务器 PDF 时自动整本下载（只下载真正打开的这一本）。
     * 失败过一次（[LibraryRepository.DownloadState.FAILED]）后不再自动重试，
     * 只能由用户点「下载到本机」/「重试」显式发起。
     */
    internal fun shouldAutoDownloadOnOpen(
        format: BookFormat,
        cached: Boolean,
        configured: Boolean,
        previouslyFailed: Boolean,
    ): Boolean = format == BookFormat.pdf && !cached && configured && !previouslyFailed

    /**
     * C：下载完成后只有真的提取出封面才写回 `coverName`；提取失败返回 null，
     * 界面继续显示 PDF 占位，不触发重试。与现有封面相同也不重复写。
     */
    internal fun coverNameAfterDownload(extracted: String?, current: String?): String? =
        extracted?.takeIf { it.isNotBlank() && it != current }

    /** Extract from the real file if present; returns the cover name on success. */
    fun makeCover(context: Context, book: Book, parser: BookFileParser): String? {
        // 提封面不算「读过这本书」：缓存命中去读时不要刷新 LRU 时间，
        // 否则启动时的批量补封面会把所有已缓存书的 mtime 一起推新，淘汰顺序失真。
        val file = parser.fileFor(book, touch = false) ?: return null
        val destination = fileFor(context, coverNameFor(book))
        if (destination.isFile && destination.length() > 0) return destination.name
        val ok = when (book.format) {
            BookFormat.epub -> runCatching { EpubParser.extractCover(file, destination) }.getOrDefault(false)
            BookFormat.pdf -> runCatching { PdfParser.extractCover(file, destination) }.getOrDefault(false)
        }
        return if (ok && destination.isFile) destination.name else null
    }
}
