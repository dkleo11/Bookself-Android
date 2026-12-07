package com.leo.bookself.services

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

class SmbError(message: String, cause: Throwable? = null) : IOException(message, cause)

data class RemoteEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    /** 服务器文件的最后写入时间（epoch 毫秒）；服务器未提供时为 null。
     *  对应 iOS `RemoteEntry.modified`（contentModificationDate），P2-20 用作新书 dateAdded。 */
    val modified: Long? = null,
) {
    val fileExtension: String get() = name.substringAfterLast('.', "").lowercase()
    val isBookFile: Boolean get() = !isDirectory && (fileExtension == "epub" || fileExtension == "pdf")
}

/**
 * Single-connection SMB client, semantics identical to iOS `SMBClient`:
 * one reusable connection per (host, port, share, user, password), reconnect
 * on failure, serialize all operations, map "not found" to null.
 */
class SmbClient {
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var share: DiskShare? = null
    private var connectionKey: String? = null
    private val mutex = Mutex()

    private fun smbPath(path: String): String = path.trim('/').replace('/', '\\')

    companion object {
        /** Mirrors iOS SMBClient.normalizedPath: backslashes → slashes, one
         *  leading slash, collapse . / .. / duplicates, no trailing slash. */
        fun normalizePath(raw: String): String {
            val replaced = raw.trim().replace('\\', '/')
            val parts = ArrayDeque<String>()
            for (part in replaced.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.add(part)
                }
            }
            return "/" + parts.joinToString("/")
        }
    }

    private fun fileAttributesOf(entry: FileIdBothDirectoryInformation): Boolean =
        (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L

    private suspend fun <T> withShare(
        settings: ServerSettings,
        password: String,
        block: (DiskShare) -> T,
    ): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val target = ensureConnected(settings, password)
                try {
                    block(target)
                } catch (e: Exception) {
                    // A dropped socket surfaces as a generic IOException/transport
                    // error; drop the connection so the next call reconnects.
                    if (isConnectionError(e)) disconnectInternal()
                    throw e
                }
            } catch (e: SmbError) {
                throw e
            } catch (e: Exception) {
                throw SmbError("SMB 操作失败：${e.message ?: e.javaClass.simpleName}", e)
            }
        }
    }

    private fun ensureConnected(settings: ServerSettings, password: String): DiskShare {
        val key = listOf(settings.host, settings.port, settings.share, settings.username, password).joinToString("|")
        share?.let { if (connectionKey == key && connection?.isConnected == true) return it }
        disconnectInternal()

        val config = SmbConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .build()
        val newClient = SMBClient(config)
        val newConnection = newClient.connect(settings.host, settings.port)
        val auth = AuthenticationContext(settings.username, password.toCharArray(), null)
        val newSession = newConnection.authenticate(auth)
        val newShare = newSession.connectShare(settings.share) as? DiskShare
            ?: throw SmbError("「${settings.share}」不是可访问的共享文件夹")

        client = newClient
        connection = newConnection
        session = newSession
        share = newShare
        connectionKey = key
        return newShare
    }

    fun disconnect() {
        disconnectInternal()
    }

    private fun disconnectInternal() {
        runCatching { share?.close() }
        runCatching { session?.close() }
        runCatching { connection?.close() }
        runCatching { client?.close() }
        share = null
        session = null
        connection = null
        client = null
        connectionKey = null
    }

    private fun isConnectionError(e: Exception): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val name = t.javaClass.simpleName
            if (name.contains("Transport", true) ||
                name.contains("SMBApi", true) ||
                name.contains("BrokenPipe", true) ||
                name.contains("Socket", true) ||
                name.contains("EOF", true)
            ) return true
            t = t.cause
        }
        return false
    }

    suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
        withShare(settings, password) { share ->
            val entries = share.list(path.trim('/').ifEmpty { "" })
            entries
                // iOS 跳过所有点开头项（.bookself / .DS_Store / Spotlight 索引目录），
                // 否则用户能在文件夹浏览器里点进隐藏的记录目录。
                .filter { it.fileName != "." && !it.fileName.startsWith(".") }
                .map { entry ->
                    val childPath = normalizePath(
                        if (path == "/" || path.isEmpty()) entry.fileName
                        else path.trimEnd('/') + "/" + entry.fileName
                    )
                    RemoteEntry(
                        name = entry.fileName,
                        path = childPath,
                        isDirectory = fileAttributesOf(entry),
                        size = entry.endOfFile,
                        // P2-20：iOS 用 contentModificationDate（≈ 最后写入时间）作新书 dateAdded；
                        // smbj 对应 FileIdBothDirectoryInformation.lastWriteTime。
                        modified = entry.lastWriteTime?.toEpochMillis(),
                    )
                }
        }

    suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
        withShare(settings, password) { share ->
            val file = share.openFile(
                smbPath(path),
                setOf(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
            file.use { f -> f.inputStream.readBytes() }
        }

    suspend fun writeFile(settings: ServerSettings, password: String, path: String, bytes: ByteArray) =
        withShare(settings, password) { share ->
            mkdirsInternal(share, path.substringBeforeLast('/', "").trim('/'))
            val file = share.openFile(
                smbPath(path),
                setOf(AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                null,
            )
            file.use { f ->
                f.outputStream.use { out -> out.write(bytes) }
            }
        }

    suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean =
        withShare(settings, password) { share ->
            runCatching { share.fileExists(smbPath(path)) }.getOrElse { false }
        }

    suspend fun mkdirs(settings: ServerSettings, password: String, path: String) =
        withShare(settings, password) { share -> mkdirsInternal(share, path.trim('/')) }

    private fun mkdirsInternal(share: DiskShare, path: String) {
        if (path.isEmpty() || path == ".") return
        var current = ""
        for (part in path.split('/')) {
            if (part.isBlank()) continue
            current = if (current.isEmpty()) part else "$current/$part"
            if (!share.folderExists(smbPath(current))) {
                runCatching { share.mkdir(smbPath(current)) }
            }
        }
    }

    suspend fun delete(settings: ServerSettings, password: String, path: String) =
        withShare(settings, password) { share ->
            runCatching { share.rm(smbPath(path)) }
            Unit
        }
}
