package com.leo.bookself.model

import com.leo.bookself.design.RefDate
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.SidecarStore
import com.leo.bookself.services.SmbClient
import java.time.Instant

/**
 * 首页四个分区的纯数据快照（可 JVM 单测，不依赖 Android）。
 *
 * 用户口径：首页显示的内容由「当前激活服务器」决定，服务器上的
 * `<图书文件夹>/.bookself/home.json` 是首页应有内容的记录文件。
 *
 * 数据源规则（与 docs/PARITY.md 保持一致）：
 * 1. 三个服务器分区只用「当前激活服务器」的书单 + 该服务器 home.json：
 *    - 继续阅读 = home.json 进度 > 0 且未读完（按 lastOpened 倒序）；
 *    - 待读（想读）= 进度为 0 且未读完，包含从未打开过的书；
 *    - 已读完 = home.json 标记 isFinished（按完成状态 updatedAt 倒序）。
 * 2. home.json 里没有条目的书视为「从未打开」（进度 0、未读完）。
 * 3. home.json 缺失（首次启动 / 还没读到镜像）时，改用书架快照里的
 *    progress/isFinished/lastOpened 回退，绝不因为记录文件缺失就假装没书。
 * 4. 本机书永远不进服务器三个分区，单独落在 [local] 分区；书库页的
 *    「来源」按钮只是书库列表筛选，不影响首页（见 docs/PARITY.md）。
 *
 * home.json 里存在、但已经不在这台服务器书架上的条目会被跳过——它们无法打开，
 * 只保留能定位到书的记录。
 */
data class HomeShelfSections(
    val continueReading: List<Book> = emptyList(),
    val wantToRead: List<Book> = emptyList(),
    val finished: List<Book> = emptyList(),
    val local: List<Book> = emptyList(),
) {
    /** 服务器三个分区是否都为空（本机分区不算）。 */
    val serverIsEmpty: Boolean
        get() = continueReading.isEmpty() && wantToRead.isEmpty() && finished.isEmpty()

    val isEmpty: Boolean
        get() = serverIsEmpty && local.isEmpty()

    /** 首页当前展示的全部书（按分区顺序），用于按需拉封面。 */
    val allBooks: List<Book>
        get() = continueReading + wantToRead + finished + local
}

/**
 * 从当前激活服务器的 home.json 记录派生首页分区。
 *
 * @param serverBooks 当前激活服务器的书架（调用方已按服务器身份过滤）
 * @param homeIndex 当前激活服务器的首页记录（服务器 home.json 与本机离线镜像的合并结果）；
 *                  null 表示记录文件尚不可用，此时按书架快照回退
 * @param localBooks 本机书（单独「本机」分区）
 */
fun homeShelfSections(
    serverBooks: List<Book>,
    homeIndex: HomeIndex?,
    localBooks: List<Book>,
): HomeShelfSections {
    val byPath = LinkedHashMap<String, HomeIndexEntry>()
    val byKey = LinkedHashMap<String, HomeIndexEntry>()
    for (entry in homeIndex?.books.orEmpty()) {
        if (entry.bookKey.isBlank() && entry.relativePath.isBlank()) continue
        if (entry.relativePath.isNotBlank()) {
            byPath[SmbClient.normalizePath(entry.relativePath)] = entry
        }
        if (entry.bookKey.isNotBlank()) byKey[entry.bookKey] = entry
    }

    val classified = serverBooks.map { book -> classify(book, homeIndex, byPath, byKey) }
    val continueReading = classified
        .filter { it.progress > 0.0 && !it.isFinished }
        .sortedWith(
            compareByDescending<Classified> { it.openedAt ?: Instant.MIN }
                .thenBy { it.book.id }
        )
    val wantToRead = classified.filter { it.progress <= 0.0 && !it.isFinished }
    val finished = classified
        .filter { it.isFinished }
        .sortedWith(
            compareByDescending<Classified> { it.stateAt ?: Instant.MIN }
                .thenByDescending { it.openedAt ?: Instant.MIN }
                .thenBy { it.book.id }
        )

    return HomeShelfSections(
        continueReading = continueReading.map { it.book },
        wantToRead = wantToRead.map { it.book },
        finished = finished.map { it.book },
        local = localBooks,
    )
}

private data class Classified(
    val book: Book,
    val progress: Double,
    val isFinished: Boolean,
    val openedAt: Instant?,
    val stateAt: Instant?,
)

/** Instant → RefDate 秒数（只用于 [normalizedFinished] 的「打开过」证据）。 */
private fun refSecondsOf(instant: Instant): Double =
    instant.epochSecond + instant.nano / 1_000_000_000.0 - RefDate.toMillis(0.0) / 1000.0

private fun classify(
    book: Book,
    index: HomeIndex?,
    byPath: Map<String, HomeIndexEntry>,
    byKey: Map<String, HomeIndexEntry>,
): Classified {
    val path = book.remotePath?.takeIf { it.isNotBlank() }?.let { SmbClient.normalizePath(it) }
    val entry = path?.let { byPath[it] ?: byKey[SidecarStore.bookKeyForRelativePath(it)] }
    if (entry != null) {
        val progress = if (entry.progress.isFinite()) entry.progress.coerceIn(0.0, 1.0) else 0.0
        val openedAt = iso8601Parse(entry.lastOpened)
        // 100% 一律已读完：旧 home.json / 旧记录里大量 progress=1.0、
        // isFinished=false 的条目（真实书库 186 本，pageCount 全是 0）不能继续
        // 落在「继续阅读 · 100%」。唯一排除 0 页且从未打开的纯占位。
        val finished = normalizedFinished(
            isFinished = entry.isFinished,
            progress = progress,
            pageCount = book.pageCount,
            lastOpened = book.lastOpened ?: openedAt?.let { refSecondsOf(it) },
        )
        return Classified(
            book = if (finished != book.isFinished) book.copy(isFinished = finished) else book,
            progress = progress,
            isFinished = finished,
            openedAt = openedAt,
            stateAt = iso8601Parse(entry.updatedAt),
        )
    }
    // 记录文件缺失（首次启动 / 离线且还没有镜像）：用书架快照回退。
    if (index == null) {
        val progress = if (book.progress.isFinite()) book.progress.coerceIn(0.0, 1.0) else 0.0
        val openedAt = book.lastOpened?.let { Instant.ofEpochMilli(RefDate.toMillis(it)) }
        val stateAt = book.finishedUpdatedAt?.let { Instant.ofEpochMilli(RefDate.toMillis(it)) }
            ?: book.lastOpened?.takeIf { book.isFinished }?.let { Instant.ofEpochMilli(RefDate.toMillis(it)) }
        val finished = normalizedFinished(book.isFinished, progress, book.pageCount, book.lastOpened)
        return Classified(
            book = if (finished != book.isFinished) book.copy(isFinished = finished) else book,
            progress = progress,
            isFinished = finished,
            openedAt = openedAt,
            stateAt = stateAt,
        )
    }
    // 记录存在但这本书没有条目：从未打开过，留在「待读」。
    return Classified(book, 0.0, false, null, null)
}
