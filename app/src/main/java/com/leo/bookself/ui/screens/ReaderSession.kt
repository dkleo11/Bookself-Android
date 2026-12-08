package com.leo.bookself.ui.screens


import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.services.SyncOutcome
import java.time.Instant

internal fun readingPageChange(current: Int, target: Int, pageCount: Int): Int? =
    target.takeIf { it != current && it in 0 until pageCount }

internal fun restoreReadingPage(pageNumber: Int?, progress: Double, pageCount: Int): Int {
    val count = pageCount.coerceAtLeast(1)
    val fraction = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.0
    if (pageNumber != null && pageNumber > 0) {
        if (fraction == 0.0) return (pageNumber - 1).coerceAtMost(count - 1)
        if (pageNumber <= count && kotlin.math.abs(pageNumber.toDouble() - fraction * count) <= 1.5) {
            return pageNumber - 1
        }
    }
    return (kotlin.math.ceil(fraction * count).toInt() - 1).coerceIn(0, count - 1)
}

/**
 * 阅读页里不依赖 Compose / Android 的状态规则，单独抽出来给 JVM 单测。
 *
 * 这些函数刻意只吃纯数据（页号、记录、同步结果），阅读器只负责把 UI 状态传进来、
 * 把结果写回去；这样「快速翻页」「书签命中」「打开时该用哪份记录」「退后台 flush」
 * 都能在没有模拟器的情况下回归。
 */
internal enum class ReaderLifecycleAction {
    SettleReadingTime,
    FlushRecord,
    StartReadingClock,
}

/**
 * 生命周期事件 → 阅读器动作。退到后台要先把阅读时长结算并停止计时，同时立刻
 * flush 阅读进度（iOS 在 `scenePhase == .background` 里同样落盘），否则刚翻的
 * 那一页要等下一次前台/退出才写入。
 */
internal fun readerLifecycleActions(eventName: String): List<ReaderLifecycleAction> = when (eventName) {
    "ON_STOP" -> listOf(ReaderLifecycleAction.SettleReadingTime, ReaderLifecycleAction.FlushRecord)
    "ON_START" -> listOf(ReaderLifecycleAction.StartReadingClock)
    else -> emptyList()
}

/** 0 基页号 → 记录 / 书签里的 1 基页码（与 iOS `currentPageNumber` 同口径）。 */
internal fun pageNumberForIndex(pageIndex: Int): Int = pageIndex + 1

internal fun clampPageIndex(index: Int, pageCount: Int): Int =
    if (pageCount <= 0) 0 else index.coerceIn(0, pageCount - 1)

/** 双页模式永远以偶数页（左页）为一张跨页的起点；右栏在奇数总页时留白。 */
internal fun spreadDisplayIndex(pageIndex: Int): Int {
    val safe = pageIndex.coerceAtLeast(0)
    return safe - safe % 2
}

/**
 * 翻页目标页。
 *
 * 只以实时 `pageIndex`（[currentIndex]）为基准。`AnimatedContent` 回调里那张页的
 * 索引在转场未结束时可能还是上一页（甚至几页之前）；以前用它当基准，转场中再点
 * 一下会「原地重设」到已经显示的那一页，快速连点丢页。
 */
internal fun turnTarget(
    currentIndex: Int,
    pageCount: Int,
    direction: Int,
    spread: Boolean,
): Int {
    val step = if (spread) 2 else 1
    return clampPageIndex(currentIndex + direction * step, pageCount)
}

/**
 * 目标页是否已经在屏幕上。双页模式下左右两栏都算「当前」：正文内部链接跳到
 * 同屏的右页时不能算一次跳转（否则会压一条无意义的返回栈，并把进度挪到右页）。
 */
internal fun isPageVisibleOnScreen(
    currentIndex: Int,
    targetIndex: Int,
    pageCount: Int,
    spread: Boolean,
): Boolean {
    if (targetIndex !in 0 until pageCount) return false
    if (!spread) return targetIndex == currentIndex
    val left = spreadDisplayIndex(currentIndex)
    return targetIndex == left || targetIndex == left + 1
}

/**
 * 书签命中的页码。书签 locator 与 iOS 一致是 2 段式 `page:<1 基页号>`；
 * 老记录（旧版 iOS / 迁移数据）可能只留下 locator、`page` 为 null，仍要算命中，
 * 否则图标显示「未加书签」，点一下就会给同一页再加一条重复书签。
 */
internal fun bookmarkPageNumber(bookmark: BookBookmark): Int? {
    bookmark.page?.let { return it }
    // 只认 2 段式书签 locator；高亮 locator 是 `page:<0基页号>:<start>:<length>`，不能误判。
    val parts = bookmark.locator.trim().split(":")
    if (parts.size != 2 || parts[0] != "page") return null
    return parts[1].toIntOrNull()?.takeIf { it > 0 }
}

internal fun isBookmarked(bookmarks: List<BookBookmark>, pageIndex: Int): Boolean =
    bookmarks.any { bookmarkPageNumber(it) == pageNumberForIndex(pageIndex) }

internal data class BookmarkToggle(val bookmarks: List<BookBookmark>, val removed: Boolean)

/** 切换当前页书签；同一页的重复书签一并清掉（老数据会留下 page 为 null 的同页项）。 */
internal fun toggleBookmark(bookmarks: List<BookBookmark>, pageIndex: Int): BookmarkToggle =
    toggleBookmark(
        bookmarks,
        pageIndex,
        locator = null,
        pageOf = { bookmarkPageNumber(it)?.let { page -> page - 1 } },
    )

/**
 * 切换当前页书签（跨排版版）：`locator` 是新书签的 `ep:` 定位串；`pageOf` 负责把
 * 已有书签解析成当前排版的页（新旧 locator 都认），这样换字号后图标仍亮在同一句上。
 */
internal fun toggleBookmark(
    bookmarks: List<BookBookmark>,
    pageIndex: Int,
    locator: String?,
    pageOf: (BookBookmark) -> Int?,
): BookmarkToggle {
    val page = pageNumberForIndex(pageIndex)
    val matches = bookmarks.filter { pageOf(it) == pageIndex }
    return if (matches.isNotEmpty()) {
        BookmarkToggle(bookmarks.filterNot { pageOf(it) == pageIndex }, removed = true)
    } else {
        BookmarkToggle(
            bookmarks + BookBookmark(locator = locator ?: "page:$page", page = page, label = "第 $page 页"),
            removed = false,
        )
    }
}

// MARK: - 跨排版定位（章节 key + 章内字符偏移）

/** 章节在书里的稳定标识；空 key（示例文本 / 老解析器）退化成下标，与 BookPaginator 同口径。 */
internal fun stableChapterKey(index: Int, chapter: com.leo.bookself.services.ParsedChapter): String =
    chapter.key.ifBlank { "idx/$index" }

internal fun chapterForKey(
    key: String,
    chapters: List<com.leo.bookself.services.ParsedChapter>,
): com.leo.bookself.services.ParsedChapter? =
    chapters.withIndex().firstOrNull { stableChapterKey(it.index, it.value) == key }?.value

/** 当前排版的页锚点表：只依赖章节 key / 章内起点 / 页长，便于纯函数测试。 */
internal fun pageAnchorsOf(pages: List<com.leo.bookself.services.ReaderPage>): List<ReaderLocator.PageAnchor> =
    pages.map { ReaderLocator.PageAnchor(it.chapterKey, it.chapterStartOffset, it.text.length) }

/** 记录里的跨排版定位串 → 当前排版的页；章节 key 缺失或片段校验失败返回 null（调用方回退页码/进度）。 */
internal fun pageForRecordLocator(
    locator: String?,
    chapters: List<com.leo.bookself.services.ParsedChapter>,
    anchors: List<ReaderLocator.PageAnchor>,
): Int? {
    val target = ReaderLocator.parse(locator) as? ReaderLocator.Target.Chapter ?: return null
    val chapter = chapterForKey(target.key, chapters) ?: return null
    val resolved = ReaderLocator.resolveOffset(chapter.text, target.offset, target.quote) ?: return null
    return ReaderLocator.pageIndex(target.key, resolved, anchors)
}

/** 页首 → 新定位串；没有真实章节 key（示例文本）返回 null，调用方继续写 `page:`。 */
internal fun pageStartLocator(page: com.leo.bookself.services.ReaderPage?): String? {
    if (page == null || page.chapterKey.isBlank()) return null
    return ReaderLocator.encode(
        chapterKey = page.chapterKey,
        offset = page.chapterStartOffset,
        length = 0,
        quote = ReaderLocator.snippet(page.text, 0, limit = 32),
    )
}

/** 选区 → 新定位串；页没有章节 key 时退回旧的四段式，保证存量兼容。 */
internal fun selectionLocator(
    page: com.leo.bookself.services.ReaderPage?,
    pageIndex: Int,
    start: Int,
    end: Int,
    quote: String,
): String {
    if (page == null || page.chapterKey.isBlank()) return "page:$pageIndex:$start:${end - start}"
    return ReaderLocator.encode(
        chapterKey = page.chapterKey,
        offset = page.chapterStartOffset + start,
        length = end - start,
        quote = quote,
    )
}

/** 书签 → 当前排版的页下标。新书签按章节偏移解析；旧书签保留 1 基页号口径。 */
internal fun bookmarkPageIndex(
    bookmark: BookBookmark,
    chapters: List<com.leo.bookself.services.ParsedChapter>,
    anchors: List<ReaderLocator.PageAnchor>,
    pageCount: Int,
): Int? {
    when (val target = ReaderLocator.parse(bookmark.locator)) {
        is ReaderLocator.Target.Chapter -> {
            val chapter = chapterForKey(target.key, chapters) ?: return bookmark.pageFallback(pageCount)
            val resolved = ReaderLocator.resolveOffset(chapter.text, target.offset, target.quote) ?: target.offset
            return ReaderLocator.pageIndex(target.key, resolved, anchors) ?: bookmark.pageFallback(pageCount)
        }
        is ReaderLocator.Target.LegacyPage ->
            return target.page.takeIf { it > 0 }?.let { clampPageIndex(it - 1, pageCount) }
        null -> Unit
    }
    return bookmark.pageFallback(pageCount)
}

private fun BookBookmark.pageFallback(pageCount: Int): Int? =
    page?.takeIf { it > 0 }?.let { clampPageIndex(it - 1, pageCount) }

internal fun isPageBookmarked(
    bookmarks: List<BookBookmark>,
    pageIndex: Int,
    chapters: List<com.leo.bookself.services.ParsedChapter>,
    anchors: List<ReaderLocator.PageAnchor>,
    pageCount: Int,
): Boolean = bookmarks.any { bookmarkPageIndex(it, chapters, anchors, pageCount) == pageIndex }

/**
 * 打开服务器书时优先采用的记录。
 *
 * 同步结果里本来就带着「本机最新那一份」：`Pending`（写远端失败、已暂存本机）
 * 和 `Conflict.local`。这两份才是用户在本机读到的最新进度；如果丢掉它们去读
 * 服务器上的旧副本，书会跳回旧页，翻一页后连本机镜像也被旧进度覆盖。
 */
internal fun recordFromSyncOutcome(outcome: SyncOutcome?): BookRecord? = when (outcome) {
    is SyncOutcome.Synchronized -> outcome.record
    is SyncOutcome.Pending -> outcome.record
    is SyncOutcome.Stale -> outcome.record
    is SyncOutcome.Conflict -> outcome.local
    else -> null
}

/**
 * 没有同步结果可用时：服务器副本与它失败/缺失，才用本机镜像。两份都在时取较新
 * 的一份（`updatedAt` 更大），避免服务器慢写或本机断网时把新进度降级成旧页。
 */
internal fun preferFreshestRecord(loaded: BookRecord?, mirror: BookRecord?): BookRecord? = when {
    loaded == null -> mirror
    mirror == null -> loaded
    recordedAt(mirror) > recordedAt(loaded) -> mirror
    else -> loaded
}

internal fun recordedAt(record: BookRecord): Instant =
    iso8601Parse(record.updatedAt) ?: Instant.MIN
