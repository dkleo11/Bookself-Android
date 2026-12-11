package com.leo.bookself.services

import com.leo.bookself.data.LibrarySource
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.iso8601Now

/**
 * 「书库位置选中某台服务器时，导入的本地文件自动上传并登记为服务器书」的纯逻辑。
 *
 * 这里只做决策与数据改写，不碰 Android Context / SMB：仓库（LibraryRepository）负责
 * 真正的上传、侧车写入与刷新，JVM 单测则可以直接覆盖这些跨端契约（落点文件名、
 * remotePath、bookKey、初始记录字段）。
 */

/** 只有「书库位置 = 某台服务器」且该服务器配置完整时才上传；本机/未配置保持原行为。 */
internal fun shouldUploadImportToServer(source: LibrarySource, settings: ServerSettings): Boolean =
    source == LibrarySource.SERVER && settings.isConfigured

/**
 * 上传到服务器时用的文件名。
 *
 * 本机导入落盘名是 `<id 前 12 位>-<原文件名>`（见 [ImportService]）；服务器上应使用
 * 用户看得懂的原文件名，因此去掉这段 id 前缀。原文件名缺失（`DISPLAY_NAME` 拿不到）
 * 时用书名 + 格式扩展名兜底，保证服务器书仍有可读名字。
 */
internal fun serverFileNameForImportedBook(book: Book): String {
    val stored = book.fileName?.trim().orEmpty()
    val raw = if (stored.isBlank()) "${book.title}.${book.format.name}" else stored
    val stripped = raw.removePrefix("${book.id.take(12)}-")
    val sanitized = storableName(stripped)
    val extension = sanitized.substringAfterLast('.', "")
    return if (extension.isEmpty()) "$sanitized.${book.format.name}" else sanitized
}

/** 上传落点：当前服务器图书目录 + 原文件名（路径形态与刷新书库时一致）。 */
internal fun serverPathForImportedBook(settings: ServerSettings, book: Book): String =
    SidecarStore.join(settings.normalizedFolderPath(), serverFileNameForImportedBook(book))

/**
 * 上传成功后的书架记录：保留标题/作者/格式/封面/进度等所有元数据，只把来源改为
 * 服务器并补齐服务器侧字段。
 *
 * `id` 必须与刷新服务器书库（`refreshRemoteLibrary`）/ 另一台设备用同一个公式：
 * `Book.stableRemoteID(服务器身份 + "\0" + remotePath)`；否则同一本书在刷新后会
 * 变成两张卡片，进度/标注的 UI 状态也会断。`fileName` 置空：正文只从
 * `BookCache`（上传后立即写入）或 SMB 取，本机导入副本由调用方清理。
 */
internal fun bookAfterServerUpload(
    book: Book,
    remotePath: String,
    remoteSize: Long,
    shelfIdentity: String,
): Book {
    val normalizedPath = SmbClient.normalizePath(remotePath)
    return book.copy(
        id = Book.stableRemoteID("$shelfIdentity\u0000$normalizedPath"),
        origin = BookOrigin.server,
        remotePath = normalizedPath,
        remoteSize = remoteSize,
        remoteShelfIdentity = shelfIdentity,
        fileName = null,
    )
}

/**
 * 把「刚上传生成的服务器书」并入书架时的最终形态。
 *
 * 三条数据源按可信度取阅读状态：
 * 1. 并发刷新已经建过的同路径服务器书（可能已被读者打开过）；
 * 2. 上传前本机条目（重新导入一本读过一半的书时保住进度）；
 * 3. 刚生成的服务器书（新书：进度 0）。
 *
 * 无论选哪条，服务器侧字段（id / remotePath / remoteSize / identity / fileName=nil）
 * 都以 [server] 为准；封面/收藏/添加时间只补空，不覆盖已有值。
 */
internal fun mergeImportedServerBook(
    server: Book,
    existingServerBook: Book? = null,
    localImportedBook: Book? = null,
): Book {
    var merged = server
    val local = localImportedBook
    if (local != null && (local.progress > 0.0 || local.lastOpened != null || local.isFinished)) {
        merged = merged.copy(
            progress = local.progress,
            progressBeforeFinish = local.progressBeforeFinish,
            isFinished = local.isFinished,
            lastOpened = local.lastOpened,
            pageCount = local.pageCount,
            currentPage = local.currentPage,
            finishedUpdatedAt = local.finishedUpdatedAt,
            collection = local.collection ?: merged.collection,
            blurb = local.blurb.ifBlank { merged.blurb },
            coverName = merged.coverName ?: local.coverName,
        )
    }
    val existing = existingServerBook
    if (existing != null && (existing.progress > merged.progress || existing.lastOpened != null)) {
        merged = merged.copy(
            id = existing.id,
            progress = existing.progress,
            progressBeforeFinish = existing.progressBeforeFinish,
            isFinished = existing.isFinished,
            lastOpened = existing.lastOpened,
            pageCount = existing.pageCount,
            currentPage = existing.currentPage,
            finishedUpdatedAt = existing.finishedUpdatedAt,
            collection = existing.collection ?: merged.collection,
            blurb = existing.blurb.ifBlank { merged.blurb },
            coverName = merged.coverName ?: existing.coverName,
        )
    } else if (existing != null) {
        // 没有可继承的阅读状态也保留已有卡片 id，避免并发刷新后 id 抖动。
        merged = merged.copy(
            id = existing.id,
            collection = merged.collection ?: existing.collection,
            blurb = merged.blurb.ifBlank { existing.blurb },
            coverName = merged.coverName ?: existing.coverName,
        )
    }
    val dateAdded = listOfNotNull(local?.dateAdded, existing?.dateAdded, server.dateAdded).minOrNull()
    return merged.copy(dateAdded = dateAdded ?: merged.dateAdded)
}

/**
 * 服务器上的初始阅读记录（与既有侧车格式完全一致）：
 * - `bookKey` 按 [SidecarStore.bookKeyForRelativePath] 推导，跨端（iOS）一致；
 * - `relativePath` 是完整的共享内路径（刷新书库 / 记录同步都用这个口径）；
 * - 全新导入默认进度 0、页码 0，表示「书在服务器上但还没人读过」；
 *   重新导入一本本机已读过的书时，调用方可传 [progress] / [page] 沿用本机位置，
 *   否则服务器记录会把用户已有进度重置为 0（开书以服务器记录为权威）；
 * - `deviceName` / `updatedAt` 由调用方传入，生产用本机设备名与当前时间。
 *
 * 这样另一端（iOS / 另一台 Android）拉到这本书时，打开即能读到这条记录。
 */
internal fun initialServerRecord(
    book: Book,
    remotePath: String,
    deviceName: String,
    updatedAt: String = iso8601Now(),
    progress: Double = 0.0,
    page: Int = 0,
): BookRecord {
    val normalizedPath = SmbClient.normalizePath(remotePath)
    val safeProgress = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.0
    return BookRecord(
        bookKey = SidecarStore.bookKeyForRelativePath(normalizedPath),
        relativePath = normalizedPath,
        title = book.title,
        progress = safeProgress,
        locator = null,
        page = page.coerceAtLeast(0),
        updatedAt = updatedAt,
        deviceName = deviceName,
    )
}
