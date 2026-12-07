package com.leo.bookself.services

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.cleanRecord
import com.leo.bookself.model.iso8601Now
import com.leo.bookself.model.mergeRecords
import kotlinx.serialization.json.Json
import android.os.Build

/**
 * Reads/writes per-book records over SMB: `<folderPath>/.bookself/records/<bookKey>.json`.
 * bookKey = SHA256(relativePath) first 24 hex chars — identical to iOS, so the
 * same server folder is shared by both platforms.
 */
class SidecarStore(
    private val smb: SmbClient,
    private val settings: ServerSettings,
    private val password: String,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    companion object {
        const val CONTAINER = ".bookself"
        const val RECORDS = "records"

        fun bookKeyForRelativePath(path: String): String =
            Hashing.sha256Hex(path.trim()).take(24)

        fun deviceName(): String = Build.MODEL ?: "Android"

        /** Join share-relative path: "/" and "" both mean share root. */
        fun join(base: String, component: String): String {
            var head = base.trim()
            while (head.length > 1 && head.endsWith("/")) head = head.dropLast(1)
            if (head == "/") head = ""
            return "$head/$component"
        }
    }

    val folderPath: String get() = settings.normalizedFolderPath()
    val containerPath: String get() = join(folderPath, CONTAINER)
    val recordsPath: String get() = join(containerPath, RECORDS)

    suspend fun ensureContainer() {
        if (smb.exists(settings, password, containerPath)) return
        smb.mkdirs(settings, password, containerPath)
        if (!smb.exists(settings, password, containerPath)) {
            // Retry once: another device may have created it concurrently.
            smb.mkdirs(settings, password, containerPath)
        }
        smb.mkdirs(settings, password, recordsPath)
    }

    private fun recordPath(bookKey: String): String =
        join(recordsPath, fileNameFor(bookKey))

    private fun fileNameFor(bookKey: String): String {
        val safe = bookKey.trim().filter { ch ->
            ch.code < 128 && (ch.isLetterOrDigit() || ch == '-' || ch == '_')
        }
        val base = safe.ifEmpty { bookKeyForRelativePath(bookKey.trim()) }
        return "$base.json"
    }

    /** Missing file / empty tombstone / broken JSON → null (iOS semantics). */
    suspend fun loadRecord(bookKey: String): BookRecord? {
        val path = recordPath(bookKey)
        val data = try {
            smb.readFile(settings, password, path)
        } catch (e: Exception) {
            if (isNotFound(e)) return null
            throw e
        }
        if (data.isEmpty()) return null
        return runCatching { json.decodeFromString<BookRecord>(data.decodeToString()) }.getOrNull()
    }

    suspend fun saveRecord(input: BookRecord) {
        var record = input
        if (record.bookKey.isEmpty()) record.bookKey = bookKeyForRelativePath(record.relativePath)
        if (record.deviceName.isEmpty()) record.deviceName = deviceName()
        record = cleanRecord(record)

        ensureContainer()

        val remote = runCatching { loadRecord(record.bookKey) }.getOrNull()
        if (remote != null && remote.updatedAt > record.updatedAt) {
            record = mergeRecords(record, remote)
        }

        record = record.copy(updatedAt = iso8601Now(), deviceName = deviceName())
        smb.writeFile(settings, password, recordPath(record.bookKey), json.encodeToString(record).toByteArray())
    }

    /** Tombstone: an empty file reads back as "no record". Best effort. */
    suspend fun deleteRecord(bookKey: String) {
        runCatching {
            smb.writeFile(settings, password, recordPath(bookKey), ByteArray(0))
        }
    }

    private fun isNotFound(e: Exception): Boolean {
        var t: Throwable? = e
        while (t != null) {
            val text = (t.message ?: "") + t.javaClass.name
            if (text.contains("not exist", true) ||
                text.contains("not found", true) ||
                text.contains("NoSuchFile", true) ||
                text.contains("OBJECT_NAME_NOT_FOUND", true) ||
                text.contains("STATUS_OBJECT_PATH_NOT_FOUND", true) ||
                text.contains("BKID", true)
            ) return true
            t = t.cause
        }
        return false
    }
}
