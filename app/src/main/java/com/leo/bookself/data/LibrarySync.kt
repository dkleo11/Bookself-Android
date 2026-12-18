package com.leo.bookself.data

import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.SmbClient
import java.time.Instant
import kotlin.math.abs

/**
 * 一次「立即同步」/ 前台被动同步的结果。
 *
 * 字段与 iOS `FullSyncReport` 同名同义；设置页用 [summary] 显示「上次同步」结果，
 * 同时把时间戳与摘要持久化到 SharedPreferences（`bookself.sync.lastFullSyncAt` /
 * `bookself.sync.lastFullSyncSummary`），重启后仍显示。
 */
data class FullSyncReport(
    var startedAt: Long = System.currentTimeMillis(),
    var finishedAt: Long = 0L,
    var libraryCount: Int? = null,
    var libraryError: String? = null,
    var recordsPushed: Int = 0,
    var recordsPulled: Int = 0,
    var recordFailures: Int = 0,
    var recordConflicts: Int = 0,
    var recordsRemainingPending: Int = 0,
    var planSynced: Boolean = false,
    var planMessage: String = "",
    var homeSynced: Boolean = false,
    var collectionsCount: Int? = null,
    var collectionsError: String? = null,
) {
    val succeeded: Boolean
        get() = libraryError == null && planSynced && homeSynced &&
            recordFailures == 0 && collectionsError == null &&
            // AND-P2-04：还有待重试 / 有冲突时不算「同步成功」。旧实现只看 recordFailures，
            // 首轮写失败但已落 pending（recordFailures=0、remaining>0）会显示成同步成功，
            // 用户以为进度已上云，关掉 App 就再也没人重试。
            recordsRemainingPending == 0 && recordConflicts == 0

    /** 与 iOS `FullSyncReport.summary` 同口径的一行摘要。 */
    val summary: String
        get() {
            val parts = mutableListOf<String>()
            val count = libraryCount
            val error = libraryError
            when {
                count != null -> parts += "书库 $count 本"
                error != null -> parts += "书库刷新失败：$error"
            }
            parts += "记录推送 $recordsPushed"
            parts += "拉取 $recordsPulled"
            parts += if (planSynced) "阅读计划已同步" else "阅读计划未同步"
            val collections = collectionsCount
            val collectionsFailure = collectionsError
            when {
                collections != null -> parts += "收藏夹 $collections 个"
                collectionsFailure != null -> parts += "收藏夹读取失败：$collectionsFailure"
            }
            if (recordFailures > 0) parts += "记录失败 $recordFailures"
            if (recordConflicts > 0) parts += "冲突 $recordConflicts（点书库卡片处理）"
            if (recordsRemainingPending > 0) parts += "待重试 $recordsRemainingPending"
            if (!planSynced && planMessage.isNotBlank()) parts += planMessage
            return parts.joinToString(" · ")
        }
}

/** 设置页顶部同步区的实时状态。 */
data class SyncStatus(
    val running: Boolean = false,
    /** 最近一次「立即同步」完成时间（epoch 毫秒）；从未同步过为 null。 */
    val lastSyncAt: Long? = null,
    val lastSummary: String = "",
    val passiveRunning: Boolean = false,
)

/** 首页记录同步结果：`server` 是服务器上的原始 home（筛被动拉取候选），`completed` 为是否成功读回。 */
data class HomeSyncResult(
    val server: HomeIndex?,
    val completed: Boolean,
)

/** 本机待重试记录推送结果。 */
data class PushSummary(
    val pushed: Int,
    val conflicts: Int,
    val remaining: Int,
)

/** 服务器记录拉取结果。 */
data class PullSummary(
    val pulled: Int,
    val failed: Int,
)

/** 阅读计划同步结果（设置页「同步阅读计划」与「立即同步」共用）。 */
data class ReadingPlanSyncResult(
    val success: Boolean,
    val message: String,
    val wroteRemote: Boolean = false,
)

/**
 * 前台被动拉取的候选书：home.json 里「另一台设备刚读过 / 进度变了」的书。
 *
 * 与 iOS `ReaderSyncCoordinator.passiveCandidates` 逐条一致：
 * - 只看服务器书，按归一化路径匹配 home.json 条目；
 * - 服务器 `lastOpened` 比本机新，或进度差 > 0.0005 且条目有打开时间；
 * - 按打开时间倒序，最多 [limit] 本（一轮读太多会让 SMB 一直忙）。
 *
 * 纯函数，可 JVM 单测。
 */
internal fun passivePullCandidates(
    books: List<Book>,
    serverHome: HomeIndex?,
    limit: Int,
): List<Book> {
    if (serverHome == null || limit <= 0) return emptyList()
    val byPath = LinkedHashMap<String, HomeIndexEntry>()
    for (entry in serverHome.books) {
        if (entry.relativePath.isBlank()) continue
        byPath[SmbClient.normalizePath(entry.relativePath)] = entry
    }
    val candidates = mutableListOf<Pair<Book, Instant>>()
    for (book in books) {
        if (book.originResolved != BookOrigin.server) continue
        val path = book.remotePath?.takeIf { it.isNotBlank() } ?: continue
        val entry = byPath[SmbClient.normalizePath(path)] ?: continue
        val opened = iso8601Parse(entry.lastOpened) ?: continue
        val localOpened = book.lastOpened?.let { Instant.ofEpochMilli(RefDate.toMillis(it)) }
            ?: Instant.MIN
        val progress = if (entry.progress.isFinite()) entry.progress else 0.0
        val progressDiffers = abs(progress - book.progress) > 0.0005
        if (opened > localOpened || (progressDiffers && opened > Instant.MIN)) {
            candidates += book to opened
        }
    }
    return candidates.sortedByDescending { it.second }.take(limit).map { it.first }
}
