package com.leo.bookself.ui.screens


import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.iso8601Parse
import com.leo.bookself.services.ParsedChapter
import com.leo.bookself.services.ReaderPage
import com.leo.bookself.services.SyncOutcome
import java.time.Instant

internal fun readingPageChange(current: Int, target: Int, pageCount: Int): Int? =
    target.takeIf { it != current && it in 0 until pageCount }

/**
 * 这次落页是否应写阅读记录：只有用户主动翻页 / 跳转（UserTurn / UserJump）才写；
 * 启动恢复、旋转重排、排版完成补落一律不写（iOS `ReaderPageLogic.canWriteProgress`
 * 的 userMovedPage 口径）。
 */
internal fun pageChangePersistsRecord(origin: PageChangeOrigin): Boolean =
    origin != PageChangeOrigin.Programmatic

/**
 * 一次落页的完整决定：落哪一页、算不算「用户动过页」、要不要写进度。
 *
 * 把三件事收成一个纯函数，是为了让「恢复记录 / 重排 / 排版完成补落」与「用户翻页」
 * 走同一条闸门，不给程序化落页留下单独置位 `userMovedPage` 的机会（P2-19：
 * 以前重排后的 scroll 回调把 0 偏移当成用户滚动，退出时反而把新排版页号写进记录）。
 */
internal data class PageLanding(
    val index: Int,
    val userMovedPage: Boolean,
    val persistsRecord: Boolean,
)

/**
 * 落页计划；目标与当前页相同或越界返回 null（调用方据此跳过，不写记录、不挪页）。
 * [userMovedPage] 是「这次之前用户是否已经动过页」——程序化落页即使之前动过，
 * 也只保留原值，不会因为重排本身再刷新一次进度。
 */
internal fun planPageLanding(
    current: Int,
    target: Int,
    pageCount: Int,
    origin: PageChangeOrigin,
    userMovedPage: Boolean = false,
): PageLanding? {
    val next = readingPageChange(current, target, pageCount) ?: return null
    val persists = pageChangePersistsRecord(origin)
    return PageLanding(
        index = next,
        userMovedPage = userMovedPage || persists,
        persistsRecord = persists,
    )
}

/**
 * 这次分页结果能不能接到 UI 上（换页 / 进备忘 / 落盘）。
 *
 * 不要把「取消」当成「排版失败」：取消是被新参数主动打断（P2-17），结果里 pages 为空，
 * 接上去会让阅读器白白清页再等下一次重排；而失败（null / 空页）要保留上一份可读的页。
 */
internal fun acceptPaginationResult(result: com.leo.bookself.services.BookPaginator.Result?): Boolean =
    result != null && !result.cancelled && result.pages.isNotEmpty()

/** 只有用户自己翻页才计入 10 秒快速翻页窗口；跳转 / 程序化落页都不计。 */
internal fun pageChangeCountsForRewind(origin: PageChangeOrigin): Boolean =
    origin == PageChangeOrigin.UserTurn

/**
 * 记录 → 打开时的页下标（0 基）。
 *
 * `BookRecord.page` 是 `Int?`、`progress` 是 `Double = 0.0`（不可空），所以「老记录没有
 * 进度字段」与「新书进度就是 0」在数据上不可区分。判据只能取一致性：
 *
 *  - `progress == 0` 且 `page > 1` → **不自洽**。新下载的书刚建记录（只有页码、没有进度）、
 *    服务器/迁移写坏记录（页码写满但进度留 0）都是这个形态；此时信页码会把新书直接
 *    落在末页（实测 356/356）。一律落第 1 页。
 *  - `progress == 0` 且 `page <= 1` → 真的停在开头的老记录，按页码落首段（等价第 1 页）。
 *  - `progress > 0` → 页码越界，或页码与进度算出的页相差超过 1.5 页（排版变了、记录被
 *    别的设备写过），都不自洽，退回进度。
 */
internal fun restoreReadingPage(pageNumber: Int?, progress: Double, pageCount: Int): Int {
    val count = pageCount.coerceAtLeast(1)
    val fraction = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.0
    if (pageNumber != null && pageNumber > 0) {
        if (fraction == 0.0) {
            // 只有「进度 0 且就停在第 1 页」才认页码；page > 1 一律视为新书/污染记录。
            if (pageNumber <= 1) return 0
        } else if (pageNumber <= count &&
            kotlin.math.abs(pageNumber.toDouble() - fraction * count) <= 1.5
        ) {
            return pageNumber - 1
        }
    }
    return (kotlin.math.ceil(fraction * count).toInt() - 1).coerceIn(0, count - 1)
}

/**
 * locator 与 progress 换算页允许的最大偏差：`max(2 页, 2% × 总页数)`。
 *
 * 两端排版引擎的断页位置天然有差异，同一位置换排版后差一两页是正常的；但服务器上的
 * `ep:` locator 可能只是「章节级锚点」（章首字符偏移），按它落页会直接跳到这一章开头
 * （实测 560 页的书落到第 13 页 = 2%），与书库显示的 66% 严重不一致。2% 的容差既能
 * 容纳换字号/换设备的正常漂移，又能在 locator 与 progress 明显矛盾时判定 locator 不可用。
 */
internal fun locatorProgressTolerance(pageCount: Int): Int =
    maxOf(2, kotlin.math.ceil(pageCount.coerceAtLeast(0) * 0.02).toInt())

/**
 * 打开书首次排版完成后落哪一页。
 *
 * 跨端一致的位置权威是 `progress`（书库/详情页显示的百分比也由它派生），`page` 只在
 * 与 progress 自洽时被 [restoreReadingPage] 采纳。locator 只在两种情况下参与：
 *
 *  1. `progress` 缺失（<= 0 / NaN）：locator 是唯一的位置线索，用它兜底；但
 *     「progress=0 且 page<=1」是真正停在开头的老记录，仍按页码落首页，避免被一条
 *     旧锚点拽到书中段。
 *  2. `progress` 存在且 locator 换算页与 progress 页相差不超过
 *     [locatorProgressTolerance]：两者说的是同一处，用 locator 落到更精确的页。
 *
 * 偏差更大 → locator 来自旧排版或只是章节级锚点，弃用它，按 progress 落页。
 */
internal fun resolveReadingPage(
    locatorPage: Int?,
    pageNumber: Int?,
    progress: Double,
    pageCount: Int,
): Int {
    val count = pageCount.coerceAtLeast(1)
    val fraction = if (progress.isFinite()) progress.coerceIn(0.0, 1.0) else 0.0
    val progressPage = restoreReadingPage(pageNumber, fraction, count)
    val page = locatorPage?.takeIf { it in 0 until count } ?: return progressPage
    if (fraction <= 0.0) {
        if (pageNumber != null && pageNumber <= 1) return progressPage
        return page
    }
    return if (kotlin.math.abs(page - progressPage) <= locatorProgressTolerance(count)) {
        page
    } else {
        progressPage
    }
}

/**
 * 打开一本书时的落页起点（纯数据，JVM 单测）。
 *
 * 已读完的书重开时优先回到 [progressBeforeFinish]（标记完成前的位置），而不是
 * 记录里的 100% / 末页：这样「重新阅读」从上次读到的地方继续，不会一开书就
 * 停在最后一页。已读完但没有快照（旧数据）时退回记录本身。
 *
 * 未读完但记录仍是 100%（刚取消已读完、服务器/队列里还留着取消前的旧副本）时，
 * 不能再按记录落末页：有 [progressBeforeFinish] 或书架进度 [bookProgress] 就用它，
 * 否则保持旧行为。取消本身仍由 `LibraryRepository.markOpened` 在用户真正翻页时做。
 */
internal data class ReaderStartPosition(
    val page: Int?,
    val progress: Double,
    val locator: String?,
)

internal fun readingStartForOpen(
    isFinished: Boolean,
    progressBeforeFinish: Double?,
    recordPage: Int?,
    recordProgress: Double,
    recordLocator: String?,
    bookProgress: Double? = null,
): ReaderStartPosition {
    val valid = { value: Double? ->
        value?.takeIf { it.isFinite() && it >= 0.0 && it < 1.0 }
    }
    val resume = progressBeforeFinish
        ?.takeIf { isFinished && it.isFinite() && it >= 0.0 && it < 1.0 }
    if (resume != null) {
        // 旧记录里的 page / locator 指向「读完」的位置（末页），重读时一并弃用。
        return ReaderStartPosition(page = null, progress = resume, locator = null)
    }
    // 记录 100% 但书未读完：这是取消前的旧副本（取消已把书架进度恢复到 <1）。
    // 按书架/快照进度落页，避免重开又回到「100% / 末页」。
    if (!isFinished && recordProgress.isFinite() && recordProgress >= 1.0) {
        val restored = valid(progressBeforeFinish) ?: valid(bookProgress)
        if (restored != null) {
            return ReaderStartPosition(page = null, progress = restored, locator = null)
        }
    }
    return ReaderStartPosition(page = recordPage, progress = recordProgress, locator = recordLocator)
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

internal data class BookmarkToggle(
    val bookmarks: List<BookBookmark>,
    val removed: Boolean,
    /** 被删掉的书签 id：调用方据此写删除墓碑，否则另一台设备会把它们并集回来（删除复活）。 */
    val removedIds: List<String> = emptyList(),
)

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
        BookmarkToggle(
            bookmarks.filterNot { pageOf(it) == pageIndex },
            removed = true,
            removedIds = matches.map { it.id },
        )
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

// MARK: - 跳转返回栈（来路按跨排版定位存）

/**
 * 返回栈里的一条来路。
 *
 * [locator] 是压栈那一页的页首定位串（`ep:<章节 key>:<章内偏移>:0:<片段>`）。栈里存它而
 * 不是裸页号：改字号 / 旋转重排之后，旧页号属于旧排版，按新排版解释会落到别的正文，还会
 * 被 `goToReadingPage` 当成用户主动跳转写进阅读进度。没有章节 key（示例文本 / 老解析器）
 * 时 [locator] 为 null，退回 [pageIndex]，重排时按旧页锚点重映射。
 */
internal data class JumpBackMark(
    val pageIndex: Int,
    val locator: String?,
)

/** 压栈用的来路：页首定位串优先；拿不到（无章节 key）时只留页号。 */
internal fun jumpBackMarkFor(pageIndex: Int, page: ReaderPage?, locator: String?): JumpBackMark =
    JumpBackMark(
        pageIndex = pageIndex.coerceAtLeast(0),
        locator = locator?.takeIf { it.isNotBlank() && page != null },
    )

/**
 * 压一条来路。栈顶已经是同一个位置就不重复压——以前是 `lastOrNull() != pageIndex`，
 * 现在优先按 locator 判等，重排后页号变了也不会把同一段文字压成两条。
 */
internal fun pushJumpBackMark(stack: List<JumpBackMark>, mark: JumpBackMark): List<JumpBackMark> {
    val last = stack.lastOrNull() ?: return stack + mark
    val same = if (last.locator != null && mark.locator != null) {
        last.locator == mark.locator
    } else {
        last.pageIndex == mark.pageIndex
    }
    return if (same) stack else stack + mark
}

/**
 * 来路 → 当前排版的页号：按 locator 里的「章节 key + 章内偏移」重解析（片段校验会纠正
 * 跨端空白漂移），解析不出来才退回压栈时的页号并夹进范围。页数为空时无页可落，返回 null。
 */
internal fun resolveJumpBackPage(
    mark: JumpBackMark,
    chapters: List<ParsedChapter>,
    anchors: List<ReaderLocator.PageAnchor>,
    pageCount: Int,
): Int? {
    if (pageCount <= 0) return null
    val byLocator = pageForRecordLocator(mark.locator, chapters, anchors)
    if (byLocator != null && byLocator in 0 until pageCount) return byLocator
    return clampPageIndex(mark.pageIndex, pageCount)
}

/**
 * 重排后把整条返回栈挪到新排版：有 locator 的条目按章节偏移重解析，没有的按旧页
 * 「章节 key + 章内起点 / 同章同页码」重映射（[restoreAfterRepagination] 同一口径），
 * 最后夹进新页范围。这样「跳转 → 改字号 → 返回」回到的是原文字附近，而不是旧页号。
 */
internal fun remapJumpBackStack(
    stack: List<JumpBackMark>,
    previousPages: List<ReaderPage>,
    newPages: List<ReaderPage>,
    chapters: List<ParsedChapter>,
    anchors: List<ReaderLocator.PageAnchor> = pageAnchorsOf(newPages),
): List<JumpBackMark> {
    if (stack.isEmpty()) return stack
    if (newPages.isEmpty()) return emptyList()
    return stack.map { mark ->
        val resolved = pageForRecordLocator(mark.locator, chapters, anchors)
            ?: previousPages.getOrNull(mark.pageIndex)
                ?.let { restoreAfterRepagination(it, newPages, mark.pageIndex) }
            ?: clampPageIndex(mark.pageIndex, newPages.size)
        JumpBackMark(pageIndex = clampPageIndex(resolved, newPages.size), locator = mark.locator)
    }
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
