package com.leo.bookself.services

import com.leo.bookself.data.AtomicJsonFile
import com.leo.bookself.model.BookRecord
import kotlinx.serialization.json.Json
import java.io.File

/**
 * P1-1：打开书采纳服务器记录前的「本机覆盖前备份」。
 *
 * 单独一个存储，不实现 [SyncMetaStore]，也不放在 `base/`、`pending/`、`mirror/` 任何一个
 * 目录下：
 *  - [FileSyncMetaStore.readBaseline] / [FileSyncMetaStore.readPending] /
 *    `pendingBookKeys()` 不会枚举它；
 *  - `pushAllPending` / `retryPending` / `pullRecords` 只看 mirror / base / pending，
 *    永远看不到这份备份，因此**不会被任何自动或手动同步推回服务器**，服务器优先
 *    的语义不变；
 *  - 它只是「本机唯一副本即将被服务器值覆盖」时留给用户的手工恢复路径。
 *
 * 目录：`Records/SyncMeta/<namespace>/open-backup/<key>.open-backup.json`。
 * 每本书只有一份，较新的覆盖备份会替换旧的（保留最近一次被覆盖的本机进度）。
 */
internal class OpenRecordBackupStore(private val dir: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    fun fileFor(bookKey: String): File =
        File(dir, FileSyncMetaStore.fileName(bookKey) + ".open-backup.json")

    /** @return true 仅当备份真的落盘。失败只影响「能否手工恢复」，不阻断开书。 */
    fun write(bookKey: String, record: BookRecord): Boolean =
        runCatching {
            AtomicJsonFile.write(fileFor(bookKey), json.encodeToString(BookRecord.serializer(), record))
        }.isSuccess

    fun read(bookKey: String): BookRecord? {
        val file = fileFor(bookKey)
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) null else json.decodeFromString(BookRecord.serializer(), text)
        }.getOrNull()
    }

    companion object {
        /** 与 [FileSyncMetaStore] 同一层的独立目录，但从不参与同步枚举。 */
        fun forMetaRoot(metaRoot: File): OpenRecordBackupStore =
            OpenRecordBackupStore(File(metaRoot, "open-backup"))
    }
}
