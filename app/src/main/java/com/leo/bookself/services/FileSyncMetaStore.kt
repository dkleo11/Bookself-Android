package com.leo.bookself.services

import com.leo.bookself.data.AtomicJsonFile
import com.leo.bookself.model.BookRecord
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 删除这本书的全部本机同步副本：基线 + pending。
 *
 * 镜像由 `RecordSyncCoordinator.deleteRecord` 在同一把 bookLock 内清掉。只写远端墓碑
 * 不清本机，会让删除前最后一页留在 mirror/pending 里；墓碑 mtime 之后它会被当成
 * 「删除后又读出的新进度」覆盖重建，删除等于失效。
 *
 * 用扩展函数而不是改 `LocalRecordStore.kt` 里的类定义：实现只用两个公开清理方法，
 * 放在这个名字相符的文件里即可，避免把删除语义拆到无关的本机记录文件。
 */
fun FileSyncMetaStore.clearRecord(bookKey: String) {
    clearBaseline(bookKey)
    clearPending(bookKey)
}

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
