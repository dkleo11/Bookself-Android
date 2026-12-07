package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import java.io.File

class RemoteLibrary(
    private val smb: SmbClient,
    private val settings: ServerSettings,
    private val password: String,
    private val folderPath: String,
) {
    /** EPUB/PDF files in the folder, one level deep, case-insensitive extension. */
    suspend fun listBooks(): List<RemoteEntry> =
        smb.list(settings, password, folderPath)
            .filter { it.isBookFile }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    suspend fun download(entry: RemoteEntry, cache: BookCache): File {
        if (!entry.isBookFile) throw SmbError("「${entry.name}」不是 EPUB 或 PDF 文件")
        val data = smb.readFile(settings, password, entry.path)
        if (data.isEmpty()) throw SmbError("服务器上的「${entry.name}」是空文件")
        return try {
            cache.store(data, entry.path, entry.fileExtension)
        } catch (e: Exception) {
            throw SmbError("写入设备缓存失败：${e.message}", e)
        }
    }
}
