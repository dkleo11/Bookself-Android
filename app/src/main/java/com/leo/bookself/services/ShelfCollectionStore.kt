package com.leo.bookself.services

import android.content.Context
import android.content.SharedPreferences
import com.leo.bookself.model.ServerSettings
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.FileNotFoundException
import java.nio.file.NoSuchFileException
import java.util.UUID

@Serializable
data class ShelfCollection(val id: String, val name: String, val bookKeys: List<String> = emptyList()) {
    companion object {
        fun bookKey(bookId: String, remotePath: String?, folder: String?): String? {
            if (folder == null) return bookId.takeIf { remotePath == null }
            if (remotePath == null) return null
            val prefix = SmbClient.normalizePath(folder).trimEnd('/') + "/"
            val path = SmbClient.normalizePath(remotePath)
            return path.removePrefix(prefix).takeIf { path.startsWith(prefix) && it.isNotEmpty() }
        }
    }
}

/**
 * 收藏夹的纯规则：名称校验、删除、重命名。
 *
 * 抽成不依赖 Android / SMB 的对象，Store 与 JVM 单测共用同一份判据，
 * 避免「界面上看着能改名、写盘后才发现重名」这类只藏在持久化层的问题。
 */
internal object ShelfCollectionRules {
    const val MAX_NAME_CODE_POINTS = 80

    /** 校验并返回 trim 后的名称；重名只与**其它**收藏夹比较（改回本名是允许的）。 */
    fun validateName(name: String, collections: List<ShelfCollection>, excludingId: String? = null): String {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= MAX_NAME_CODE_POINTS) {
            "收藏夹名称需为 1 至 80 个字符。"
        }
        require(collections.none { it.id != excludingId && it.name == trimmed }) {
            "当前书库已有同名收藏夹，请换一个名称。"
        }
        return trimmed
    }

    fun delete(collections: List<ShelfCollection>, id: String): List<ShelfCollection> {
        require(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        return collections.filterNot { it.id == id }
    }

    fun rename(collections: List<ShelfCollection>, id: String, newName: String): List<ShelfCollection> {
        require(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        val trimmed = validateName(newName, collections, excludingId = id)
        return collections.map { collection ->
            if (collection.id == id) collection.copy(name = trimmed) else collection
        }
    }
}

/**
 * 一次写入的意图，与 iOS `ShelfCollectionEdit` 逐项对应。
 *
 * `save` 会先重读远端最新快照再按意图重放，所以这里必须描述「这次操作想做什么」，
 * 而不是直接给出一份本机算好的完整列表——否则会把另一台设备同时写进去的成员覆盖掉。
 */
internal sealed interface ShelfCollectionEdit {
    data class Create(val collectionId: String) : ShelfCollectionEdit
    data class Add(val bookKey: String, val collectionId: String) : ShelfCollectionEdit
    data class Remove(val bookKey: String, val collectionId: String) : ShelfCollectionEdit
    data class Delete(val collectionId: String) : ShelfCollectionEdit
    data class Rename(val collectionId: String, val newName: String) : ShelfCollectionEdit
}

/**
 * 写前合并（与 iOS `ShelfCollectionMerge.apply` 对称）：把意图作用在**远端最新**快照上。
 *
 * 只重放这次操作碰到的收藏夹，其余一律保留远端版本——两台设备各改一处时不会互相抹掉；
 * 重命名撞上远端同名收藏夹时成员取并集、移除原 id，收藏夹文件里不会留下两份同名。
 */
internal fun applyCollectionEdit(
    local: List<ShelfCollection>,
    remote: List<ShelfCollection>,
    edit: ShelfCollectionEdit,
): List<ShelfCollection> {
    val result = remote.toMutableList()

    fun appendLocalOnly() {
        for (item in local) {
            if (result.none { it.id == item.id }) result.add(item)
        }
    }

    fun unionKeys(index: Int, keys: List<String>) {
        val merged = result[index].bookKeys.toMutableList()
        for (key in keys) {
            if (key !in merged) merged.add(key)
        }
        result[index] = result[index].copy(bookKeys = merged)
    }

    when (edit) {
        is ShelfCollectionEdit.Create -> {
            val item = local.firstOrNull { it.id == edit.collectionId } ?: return result
            // 同 id 已在远端（另一台设备先同步了这一份）：成员取并集。
            val sameId = result.indexOfFirst { it.id == edit.collectionId }
            if (sameId >= 0) {
                unionKeys(sameId, item.bookKeys)
                return result
            }
            // 远端已有同名收藏夹：把成员并进去，不建第二份重名收藏夹。
            val sameName = result.indexOfFirst { it.name == item.name }
            if (sameName >= 0) {
                unionKeys(sameName, item.bookKeys)
                return result
            }
            result.add(item)
        }

        is ShelfCollectionEdit.Add -> {
            // 本机新建、远端快照里还没有的收藏夹：整份并入，不能因为「远端没有」就丢掉。
            appendLocalOnly()
            val index = result.indexOfFirst { it.id == edit.collectionId }
            if (index < 0) return result
            if (edit.bookKey !in result[index].bookKeys) {
                result[index] = result[index].copy(bookKeys = result[index].bookKeys + edit.bookKey)
            }
        }

        is ShelfCollectionEdit.Remove -> {
            appendLocalOnly()
            val index = result.indexOfFirst { it.id == edit.collectionId }
            if (index >= 0) {
                result[index] = result[index].copy(bookKeys = result[index].bookKeys - edit.bookKey)
            }
        }

        is ShelfCollectionEdit.Delete -> {
            // 意图是「这份收藏夹不存在了」：从远端最新快照移除；
            // 本机新建、远端还没有的收藏夹照常并入；被删的那份不能借并入复活。
            result.removeAll { it.id == edit.collectionId }
            for (item in local) {
                if (item.id != edit.collectionId && result.none { it.id == item.id }) result.add(item)
            }
        }

        is ShelfCollectionEdit.Rename -> {
            // 远端最新快照里找 id 改名；找不到就不动（另一台设备可能已删掉它）。
            val index = result.indexOfFirst { it.id == edit.collectionId }
            if (index < 0) return result
            val duplicate = result.indexOfFirst { it.id != edit.collectionId && it.name == edit.newName }
            if (duplicate >= 0) {
                // 改后与另一份重名：成员取并集并进同名那份，移除原 id。
                unionKeys(duplicate, result[index].bookKeys)
                result.removeAt(index)
                return result
            }
            result[index] = result[index].copy(name = edit.newName)
        }
    }
    return result
}

/** 收藏夹文件的最小存储端口：本机是 SharedPreferences，服务器是 SMB sidecar。 */
internal interface ShelfCollectionStorage {
    /** 返回文件原文；文件不存在时返回 null（读失败一律抛给调用方）。 */
    suspend fun read(): String?

    /** 原子写入整份文件；`backup` 是上一份可解码的内容，服务器侧会写成 `.bak`。 */
    suspend fun write(encoded: String, backup: String?)

    /**
     * 读上一份可解码的备份（`AND-P2-08`）：主文件解析不了时用它恢复。
     * 默认 null —— 没有备份能力的实现保持原样。
     */
    suspend fun readBackup(): String? = null
}

internal class LocalShelfCollectionStorage(
    private val prefs: SharedPreferences,
    private val key: String,
) : ShelfCollectionStorage {
    override suspend fun read(): String? = prefs.getString(key, null)

    override suspend fun write(encoded: String, backup: String?) {
        // `AND-P2-08`：本机以前压根没存备份（`backup` 参数被丢掉），主键被写坏就整份没了。
        val editor = prefs.edit().putString(key, encoded)
        if (backup != null) editor.putString(backupKey(), backup)
        check(editor.commit()) { "无法保存收藏夹。" }
    }

    override suspend fun readBackup(): String? = prefs.getString(backupKey(), null)

    private fun backupKey(): String = "$key.bak"
}

internal class ServerShelfCollectionStorage(
    private val fs: SidecarFileSystem,
    private val settings: ServerSettings,
    private val password: String,
    private val path: String,
) : ShelfCollectionStorage {
    override suspend fun read(): String? {
        val bytes = try {
            fs.readFile(settings, password, path)
        } catch (error: Exception) {
            // 文件不存在是正常态（第一次建收藏夹）；其它读失败要抛，不能当成空列表写回去。
            if (isMissingFile(error)) return null
            throw error
        }
        return bytes.decodeToString()
    }

    override suspend fun write(encoded: String, backup: String?) {
        // 原子写：截断的 collections-v1.json 会让收藏夹整份无法加载。
        fs.writeFileAtomically(
            settings = settings,
            password = password,
            path = path,
            bytes = encoded.encodeToByteArray(),
            backupBytes = backup?.encodeToByteArray(),
        )
    }

    override suspend fun readBackup(): String? = try {
        fs.readFile(settings, password, "$path.bak").decodeToString()
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (_: Exception) {
        // 备份只是兜底：读不到（不存在 / 权限 / 传输失败）就当没有，别让 load 更糟。
        null
    }

    private fun isMissingFile(error: Exception): Boolean {
        val chain = generateSequence<Throwable>(error) { it.cause }.toList()
        if (chain.any { it is FileNotFoundException || it is NoSuchFileException }) return true
        return chain.filterIsInstance<SMBApiException>().any {
            it.statusCode == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.value ||
                it.statusCode == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value ||
                it.statusCode == NtStatus.STATUS_NO_SUCH_FILE.value
        }
    }
}

/**
 * 收藏夹读写：`load` 读整份，`create/delete/rename/toggle` 都是「读 → 改 → 原子写」。
 *
 * 写入不是直接覆盖本机算好的列表，而是重读远端最新快照后按意图重放（见 [applyCollectionEdit]），
 * 这样两台设备同时改不同收藏夹时不会互相丢成员；重命名撞名也在这一层合并。
 * 同进程内的并发由 `LibraryRepository` 的单一 Mutex 串行（与 iOS 的写闸门等价）。
 */
class ShelfCollectionStore internal constructor(
    private val storage: ShelfCollectionStorage,
) {
    constructor(
        context: Context,
        smb: SmbClient,
        settings: ServerSettings? = null,
        password: String = "",
    ) : this(
        if (settings == null) {
            LocalShelfCollectionStorage(context.getSharedPreferences("bookself", Context.MODE_PRIVATE), LOCAL_KEY)
        } else {
            ServerShelfCollectionStorage(smb, settings, password, collectionPath(settings))
        },
    )

    /** 单测用：直接给一份服务器 sidecar 端口，不需要 Android `Context`。 */
    internal constructor(fs: SidecarFileSystem, settings: ServerSettings, password: String) : this(
        ServerShelfCollectionStorage(fs, settings, password, collectionPath(settings)),
    )

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun load(): List<ShelfCollection> = readSnapshot().collections

    /** 一份读出来的快照：原文（写入时当 `.bak`）+ 解析后的列表。 */
    private class Snapshot(val text: String?, val collections: List<ShelfCollection>)

    /**
     * 读快照（`AND-P2-08`）：**主文件解析不了 / 为空**时才回退 `.bak`，恢复成功后立刻把
     * 恢复内容回写主文件（同时刷新备份）。以前 `.bak` 只写不读，主文件被截断一次，
     * 收藏夹就静默变空、下一次写入再把空列表落盘，等于真把数据抹掉了。
     *
     * 两边都解析不了时保持旧行为：主文件存在就抛解析错误（让上层提示用户），
     * 只有主文件本来不存在才算首次运行、返回空列表。
     */
    private suspend fun readSnapshot(): Snapshot {
        val raw = storage.read()
        decodeOrNull(raw)?.let { return Snapshot(raw, it) }

        val backup = runCatching { storage.readBackup() }.getOrNull()
        val recovered = decodeOrNull(backup)
        if (recovered != null && backup != null) {
            runCatching { storage.write(backup, backup = backup) }
            return Snapshot(backup, recovered)
        }

        if (raw.isNullOrBlank()) return Snapshot(raw, emptyList())
        return Snapshot(raw, decode(raw))
    }

    suspend fun create(name: String, bookKey: String? = null): List<ShelfCollection> {
        val collections = load()
        val trimmed = ShelfCollectionRules.validateName(name, collections)
        val created = ShelfCollection(UUID.randomUUID().toString(), trimmed, listOfNotNull(bookKey))
        return persist(collections + created, ShelfCollectionEdit.Create(created.id))
    }

    suspend fun delete(id: String): List<ShelfCollection> {
        val collections = load()
        // 只删收藏夹本身，成员书目的文件留在书库。
        ShelfCollectionRules.delete(collections, id)
        return persist(collections, ShelfCollectionEdit.Delete(id))
    }

    suspend fun rename(id: String, newName: String): List<ShelfCollection> {
        val collections = load()
        val renamed = ShelfCollectionRules.rename(collections, id, newName)
        return persist(renamed, ShelfCollectionEdit.Rename(id, renamed.first { it.id == id }.name))
    }

    suspend fun toggle(bookKey: String, id: String): List<ShelfCollection> {
        val collections = load()
        check(collections.any { it.id == id }) { "这个收藏夹已不存在，请刷新书库后重试。" }
        val adding = bookKey !in collections.first { it.id == id }.bookKeys
        val local = collections.map { collection ->
            if (collection.id != id) collection else {
                val keys = collection.bookKeys
                collection.copy(bookKeys = if (adding) keys + bookKey else keys - bookKey)
            }
        }
        val edit = if (adding) {
            ShelfCollectionEdit.Add(bookKey, id)
        } else {
            ShelfCollectionEdit.Remove(bookKey, id)
        }
        return persist(local, edit)
    }

    /**
     * 写整份文件：先重读远端最新，按意图合并后再写回。
     *
     * 旧实现直接写本机快照：两台设备同时改、或本机另一条入口并发写时，后写的一方
     * 会基于旧快照覆盖前一次的成员。
     */
    private suspend fun persist(local: List<ShelfCollection>, edit: ShelfCollectionEdit): List<ShelfCollection> {
        val snapshot = readSnapshot()
        val merged = applyCollectionEdit(local, snapshot.collections, edit)
        storage.write(json.encodeToString(merged), backup = snapshot.text)
        return merged
    }

    private fun decode(source: String?): List<ShelfCollection> =
        if (source == null) emptyList() else json.decodeFromString(source)

    private fun decodeOrNull(source: String?): List<ShelfCollection>? {
        if (source.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<List<ShelfCollection>>(source) }.getOrNull()
    }

    companion object {
        const val LOCAL_KEY = "bookself.localShelfCollections.v1"

        fun collectionPath(settings: ServerSettings): String =
            SmbClient.normalizePath(settings.normalizedFolderPath() + "/.bookself/collections-v1.json")
    }
}
