package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.data.serverIdentityFor
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.ServerSettingsStore

/**
 * Chooses where a book's record lives:
 *  - local books  → filesDir/Records (offline, never touches SMB)
 *  - server books → <books folder>/.bookself/records (shared across devices)
 *  - server book but server not configured → local fallback with a flag.
 *
 * 多服务器之后新增一条：服务器书的侧车**写在书自己所属的 profile**，而不是「当前选中的
 * 服务器」（P2-7）。书 id 与侧车 key 只由 `remoteShelfIdentity + remotePath` 派生，
 * 跨端契约不变；变的只是「哪个目录」——切到 B 服务器后翻开 A 服务器的书，记录仍写回
 * A 的 `.bookself/records/`，不会被误写到 B。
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

    /**
     * 书所属的服务器配置：按 `host/share/folder` 算出的身份匹配 `profiles`，不看当前选中项。
     * 老书没有 [Book.remoteShelfIdentity]（升级到多服务器之前写入）时退回当前配置——
     * 那时只有一台服务器，身份就是它。
     */
    fun profileFor(book: Book): ServerSettings =
        profileForBook(book, settingsStore.profiles, settingsStore.settings)

    /** 侧车读写都按书所属 profile 的地址 / 目录 / 密码（密码按 profile 分区存储）。 */
    private fun sidecarFor(profile: ServerSettings): SidecarStore =
        SidecarStore(smb, profile, settingsStore.passwordFor(profile))

    suspend fun load(book: Book): LoadResult {
        if (!isServerBook(book)) {
            return LoadResult(local.loadRecord(book.id), false)
        }
        val profile = profileFor(book)
        if (!bookProfileExists(book, settingsStore.profiles)) {
            // 书自称属于某台服务器、但那套配置已经不在了。绝不能拿「当前激活服务器」
            // 去读同路径的记录：侧车 key 只由 remotePath 派生，另一台服务器上的
            // 同名同路径书会把自己的进度读给这本书（串库）。退回本机副本。
            return LoadResult(local.loadRecord(book.id), true)
        }
        if (!profile.isConfigured) {
            return LoadResult(local.loadRecord(book.id), true)
        }
        val store = sidecarFor(profile)
        val path = book.remotePath!!
        val key = SidecarStore.bookKeyForRelativePath(path)
        var record = store.loadRecord(key)
        if (record == null) {
            // 升级回退：1.0.1 之前 Android 的 key 只 trim、不补前导 `/`，
            // 老记录在旧 key 名下。读回后按新 key 原样复制一份（不改 updatedAt），
            // 旧文件保留给尚未升级的版本读。
            for (legacy in SidecarStore.legacyBookKeysForPath(path)) {
                if (legacy == key) continue
                val found = store.loadRecord(legacy) ?: continue
                runCatching { store.restoreRecord(found.copy(bookKey = key, relativePath = path)) }
                    .onFailure { android.util.Log.w("Bookself", "旧记录迁移写回失败：${it.message}") }
                record = found
                break
            }
        }
        return LoadResult(record, false)
    }

    /** Returns true when written to the server, false when it fell back to local. */
    suspend fun save(book: Book, record: BookRecord): Boolean {
        if (!isServerBook(book)) {
            return local.saveRecord(record.copy(bookKey = book.id))
        }
        val profile = profileFor(book)
        if (!bookProfileExists(book, settingsStore.profiles)) {
            // 同上：身份对应的 profile 已被删除时不能把记录写进当前服务器的目录。
            local.saveRecord(record.copy(bookKey = book.id))
            return false
        }
        if (!profile.isConfigured) {
            local.saveRecord(record.copy(bookKey = book.id))
            return false
        }
        val store = sidecarFor(profile)
        val key = SidecarStore.bookKeyForRelativePath(book.remotePath!!)
        return try {
            store.saveRecord(record.copy(bookKey = key, relativePath = book.remotePath!!, title = book.title))
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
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

/**
 * 服务器书 → 应写入哪套 profile（纯函数，JVM 单测直接验证路由，不需要 SMB）。
 *
 * 判据是 `remoteShelfIdentity`（= `smb://host:port/share/folder` 归一化后的身份），
 * 与书 id / 侧车 key 派生用的是同一个身份；因此「书属于谁」和跨端契约永远同源。
 * 老书没有身份时用当前配置：升级到多服务器之前只有一台服务器。
 */
internal fun profileForBook(
    book: Book,
    profiles: List<ServerSettings>,
    active: ServerSettings,
): ServerSettings {
    val identity = book.remoteShelfIdentity ?: return active
    return profiles.firstOrNull { serverIdentityFor(it) == identity } ?: active
}

/**
 * 这本书的身份是否仍有一套 profile 可用（读/写远端的闸门）。
 *
 * [profileForBook] 在身份匹配不到时退回「当前激活配置」，这对老书（没有身份）是
 * 正确的；但**有身份**的书匹配不到，说明它所属的服务器配置已被删除，此时再用
 * active 去打远端就会串库：侧车 key 只由 remotePath 派生，另一台服务器上同路径
 * 的书会读到/写到同一份 `<bookKey>.json`。所以读/写前先过这一道，false 时退回
 * 本机副本（镜像 / 本机回退记录）。
 */
internal fun bookProfileExists(book: Book, profiles: List<ServerSettings>): Boolean {
    val identity = book.remoteShelfIdentity ?: return true
    return profiles.any { serverIdentityFor(it) == identity }
}
