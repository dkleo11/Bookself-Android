package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import java.io.File
import java.io.IOException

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
        val temp = cache.newTempFile(entry.name)
        try {
            // 流式落盘：大 PDF 整本读成 ByteArray 会 OOM（实测 128MB 分配直接失败）。
            val written = smb.downloadToFile(settings, password, entry.path, temp)
            if (written <= 0L) throw SmbError("服务器上的「${entry.name}」是空文件")
            return cache.storeFromFile(temp, entry.path, entry.fileExtension)
        } catch (e: SmbError) {
            throw e
        } catch (e: IOException) {
            throw SmbError("写入设备缓存失败：${e.message}", e)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
