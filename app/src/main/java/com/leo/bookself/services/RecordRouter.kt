package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettingsStore

/**
 * Chooses where a book's record lives:
 *  - local books  → filesDir/Records (offline, never touches SMB)
 *  - server books → <books folder>/.bookself/records (shared across devices)
 *  - server book but server not configured → local fallback with a flag.
 */
class RecordRouter(
    context: Context,
    private val settingsStore: ServerSettingsStore,
    private val smb: SmbClient,
    private val cache: BookCache,
) {
    private val local = LocalRecordStore(context)

    data class LoadResult(val record: BookRecord?, val usedLocalFallback: Boolean)

    fun isServerBook(book: Book): Boolean = book.originResolved == BookOrigin.server && book.remotePath != null

    private fun sidecar(): SidecarStore {
        val settings = settingsStore.settings
        return SidecarStore(smb, settings, settingsStore.password)
    }

    suspend fun load(book: Book): LoadResult {
        if (!isServerBook(book)) {
            return LoadResult(local.loadRecord(book.id), false)
        }
        val settings = settingsStore.settings
        if (!settings.isConfigured) {
            return LoadResult(local.loadRecord(book.id), true)
        }
        val store = sidecar()
        val key = SidecarStore.bookKeyForRelativePath(book.remotePath!!)
        val record = store.loadRecord(key)
        return LoadResult(record, false)
    }

    /** Returns true when written to the server, false when it fell back to local. */
    suspend fun save(book: Book, record: BookRecord): Boolean {
        if (!isServerBook(book)) {
            local.saveRecord(record.copy(bookKey = book.id))
            return true
        }
        val settings = settingsStore.settings
        if (!settings.isConfigured) {
            local.saveRecord(record.copy(bookKey = book.id))
            return false
        }
        val store = sidecar()
        val key = SidecarStore.bookKeyForRelativePath(book.remotePath!!)
        return try {
            store.saveRecord(record.copy(bookKey = key, relativePath = book.remotePath!!, title = book.title))
            true
        } catch (e: Exception) {
            android.util.Log.e("Bookself", "服务器记录写入失败，暂存本机", e)
            local.saveRecord(record.copy(bookKey = book.id))
            false
        }
    }

    fun saveLocalOnly(book: Book, record: BookRecord) {
        local.saveRecord(record.copy(bookKey = book.id))
    }
}
