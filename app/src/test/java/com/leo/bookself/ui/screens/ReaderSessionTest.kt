package com.leo.bookself.ui.screens

import com.leo.bookself.data.chooseRecordOnOpen
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.services.SyncOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读器状态回归（纯 JVM，不依赖 Compose / 模拟器）。
 *
 * 覆盖四类会直接伤到阅读体验的问题：
 *  1. 转场中快速连点右/左，第二下被旧页索引吃掉（丢页）；
 *  2. 双页模式把同屏右页的内部链接当成一次跳转（多压返回栈、进度跑到右页）；
 *  3. 老书签只有 locator、`page` 为 null 时命中不到 → 重复添加、无法删除；
 *  4. 打开服务器书时同步结果里带着本机最新进度（Pending / Conflict.local），
 *     却被服务器的旧副本盖掉；退后台也只结算时长、不落进度。
 */
class ReaderSessionTest {
    @Test fun persistenceIgnoresUnchangedAndInvalidPage() {
        assertNull(readingPageChange(3, 3, 9))
        assertNull(readingPageChange(3, 9, 9))
        assertEquals(4, readingPageChange(3, 4, 9))
    }

    @Test fun restorePositionAcrossLayouts() {
        assertEquals(99, restoreReadingPage(300, 0.5, 200))
        assertEquals(119, restoreReadingPage(20, 0.6, 200))
        // progress 为 0 却记着第 30 页：新书 / 污染记录形态，落第 1 页（旧实现返回 29）。
        assertEquals(0, restoreReadingPage(30, 0.0, 100))
    }

    // ---------------------------------------------------------- 打开时落页判据

    @Test
    fun brandNewBookWithoutRecordStartsAtFirstPage() {
        assertEquals(0, restoreReadingPage(pageNumber = null, progress = 0.0, pageCount = 356))
    }

    @Test
    fun zeroProgressWithLastPageNumberDoesNotLandOnTheLastPage() {
        // 实测《社会的麦当劳化》：新下载 PDF 记录里 page=356 / progress=0，曾直接落 356/356。
        assertEquals(0, restoreReadingPage(pageNumber = 356, progress = 0.0, pageCount = 356))
        // 页码没到末页但 > 1，同样不自洽。
        assertEquals(0, restoreReadingPage(pageNumber = 2, progress = 0.0, pageCount = 356))
        // 真的停在开头的老记录仍落首段。
        assertEquals(0, restoreReadingPage(pageNumber = 1, progress = 0.0, pageCount = 356))
    }

    @Test
    fun pageNumberConsistentWithProgressIsTrusted() {
        // 0.5 × 400 = 200 → 第 200 页（下标 199）。
        assertEquals(199, restoreReadingPage(pageNumber = 200, progress = 0.5, pageCount = 400))
    }

    @Test
    fun outOfRangePageNumberFallsBackToProgress() {
        // 旧排版 500 页的记录配 356 页的书：越界 → 按 progress 0.25 落第 89 页（下标 88）。
        assertEquals(88, restoreReadingPage(pageNumber = 500, progress = 0.25, pageCount = 356))
    }

    // ---------------------------------------------------------- 打开书进度权威（跨端对齐）

    /**
     * 实测 bug：服务器 progress=0.6553 / page=154 / locator=章首偏移 3470。
     * locator 是章节级锚点，只能落到该章起始页（13/560 = 2%）；书库按 progress 显示 66%。
     * 打开书必须落在 progress 对应的页，而不是被 locator 拽回章首。
     */
    @Test
    fun serverProgressWinsOverLocalTwoPercentAndChapterAnchorLocator() {
        val remote = BookRecord(
            bookKey = "k",
            title = "t",
            progress = 0.6553,
            page = 154,
            locator = ReaderLocator.encode("OEBPS/text00012.html", 3470, 0, ""),
            updatedAt = "2026-01-02T00:00:00Z",
        )
        val local = BookRecord(
            bookKey = "k",
            title = "t",
            progress = 0.02,
            page = 11,
            locator = "page:11",
            updatedAt = "2026-01-03T00:00:00Z",
        )
        // 开书以服务器标量为底：本机 updatedAt 更新也不能把 2% 留下。
        val chosen = chooseRecordOnOpen(remote, local).record!!
        assertEquals(0.6553, chosen.progress, 0.0)

        // 13 = locator 落到的章首页；560 页 × 65.53% → 第 367 页（下标 366）。
        // 偏差 353 > max(2, 2% × 560 = 12) → 弃用 locator，按 progress 落页。
        assertEquals(366, resolveReadingPage(13, chosen.page, chosen.progress, 560))
        // 书库/详情页的百分比与落页一致（0.6553 → 66%）。
        assertEquals("66%", Book(title = "t", progress = chosen.progress).progressText)
    }

    @Test
    fun locatorAgreeingWithProgressRefinesTheLandingPage() {
        // 换排版差 1 页：locator 与 progress 说的是同一处，允许落到 locator 指的页。
        assertEquals(100, resolveReadingPage(100, pageNumber = null, progress = 0.5, pageCount = 200))
    }

    @Test
    fun locatorDeviatingBeyondToleranceFallsBackToProgress() {
        // progress 0.5 × 200 → 下标 99；容差 = max(2, ceil(2% × 200)) = 4：
        // 差 4 页仍信 locator，差 5 页弃用。
        assertEquals(103, resolveReadingPage(103, pageNumber = null, progress = 0.5, pageCount = 200))
        assertEquals(99, resolveReadingPage(104, pageNumber = null, progress = 0.5, pageCount = 200))
        // 小书至少留 2 页容差（progress 0.5 × 10 → 下标 4）。
        assertEquals(6, resolveReadingPage(6, pageNumber = null, progress = 0.5, pageCount = 10))
        assertEquals(4, resolveReadingPage(7, pageNumber = null, progress = 0.5, pageCount = 10))
    }

    @Test
    fun locatorIsTheOnlyClueWhenProgressIsMissing() {
        // progress 缺失（0 / null 页码）→ locator 兜底。
        assertEquals(300, resolveReadingPage(300, pageNumber = null, progress = 0.0, pageCount = 560))
        assertEquals(300, resolveReadingPage(300, pageNumber = 154, progress = Double.NaN, pageCount = 560))
        // 真正停在开头的老记录（progress=0 且 page<=1）：仍落首页，不被旧锚点拽到书中段。
        assertEquals(0, resolveReadingPage(300, pageNumber = 1, progress = 0.0, pageCount = 560))
        // 没有 locator → 仍按 progress/page。
        assertEquals(0, resolveReadingPage(null, pageNumber = 1, progress = 0.0, pageCount = 560))
    }


    private fun record(page: Int?, updatedAt: String, locator: String? = null) = BookRecord(
        bookKey = "k",
        title = "t",
        progress = if (page == null) 0.0 else page.toDouble() / 100.0,
        page = page,
        locator = locator ?: page?.let { "page:$it" },
        updatedAt = updatedAt,
    )

    // ---------------------------------------------------------- 页码翻页状态

    @Test
    fun rapidRightTapsAdvanceFromLatestPage() {
        // 转场还没结束时再点右：第二下必须从实时页 1 前进到 2，而不是被定格在旧页。
        val first = turnTarget(currentIndex = 0, pageCount = 10, direction = 1, spread = false)
        val second = turnTarget(currentIndex = first, pageCount = 10, direction = 1, spread = false)
        assertEquals(1, first)
        assertEquals(2, second)
    }

    @Test
    fun rapidLeftTapsGoBackFromLatestPage() {
        val first = turnTarget(currentIndex = 5, pageCount = 10, direction = -1, spread = false)
        val second = turnTarget(currentIndex = first, pageCount = 10, direction = -1, spread = false)
        assertEquals(3, second)
    }

    @Test
    fun spreadTurnStepsTwoPages() {
        assertEquals(2, turnTarget(currentIndex = 0, pageCount = 6, direction = 1, spread = true))
        assertEquals(4, turnTarget(currentIndex = 2, pageCount = 6, direction = 1, spread = true))
        assertEquals(0, turnTarget(currentIndex = 2, pageCount = 6, direction = -1, spread = true))
    }

    @Test
    fun turnsNeverLeavePageRange() {
        assertEquals(0, turnTarget(currentIndex = 0, pageCount = 0, direction = -1, spread = false))
        assertEquals(4, turnTarget(currentIndex = 4, pageCount = 5, direction = 1, spread = false))
        assertEquals(5, turnTarget(currentIndex = 5, pageCount = 6, direction = 1, spread = true))
    }

    // ---------------------------------------------------------- 双页可见性

    @Test
    fun spreadTreatsBothColumnsAsVisible() {
        assertTrue(isPageVisibleOnScreen(currentIndex = 0, targetIndex = 1, pageCount = 6, spread = true))
        assertTrue(isPageVisibleOnScreen(currentIndex = 2, targetIndex = 3, pageCount = 6, spread = true))
        // 记录恢复到奇数页（右栏）时，左栏同屏页同样算可见。
        assertTrue(isPageVisibleOnScreen(currentIndex = 3, targetIndex = 2, pageCount = 6, spread = true))
        assertTrue(isPageVisibleOnScreen(currentIndex = 3, targetIndex = 3, pageCount = 6, spread = true))
        assertFalse(isPageVisibleOnScreen(currentIndex = 0, targetIndex = 2, pageCount = 6, spread = true))
    }

    @Test
    fun singlePageOnlyMatchesItself() {
        assertTrue(isPageVisibleOnScreen(currentIndex = 3, targetIndex = 3, pageCount = 6, spread = false))
        assertFalse(isPageVisibleOnScreen(currentIndex = 3, targetIndex = 4, pageCount = 6, spread = false))
    }

    @Test
    fun outOfRangeTargetIsNeverVisible() {
        assertFalse(isPageVisibleOnScreen(currentIndex = 0, targetIndex = 6, pageCount = 6, spread = true))
    }

    // ---------------------------------------------------------- 书签 locator

    @Test
    fun legacyBookmarkWithoutPageMatchesByLocator() {
        val legacy = BookBookmark(locator = "page:7", page = null, label = "")
        assertTrue(isBookmarked(listOf(legacy), pageIndex = 6))
    }

    @Test
    fun togglingLegacyBookmarkRemovesItInsteadOfAddingDuplicate() {
        val legacy = BookBookmark(locator = "page:7", page = null, label = "")
        val result = toggleBookmark(listOf(legacy), pageIndex = 6)
        assertTrue(result.removed)
        assertTrue(result.bookmarks.isEmpty())
        assertEquals(listOf(legacy.id), result.removedIds)
    }

    @Test
    fun newBookmarkUsesIosOneBasedLocator() {
        val result = toggleBookmark(emptyList(), pageIndex = 9)
        val bookmark = result.bookmarks.single()
        assertEquals("page:10", bookmark.locator)
        assertEquals(10, bookmark.page)
        assertFalse(result.removed)
    }

    @Test
    fun highlightLocatorIsNotMistakenForABookmark() {
        val highlight = BookBookmark(locator = "page:7:0:5", page = null, label = "")
        assertNull(bookmarkPageNumber(highlight))
    }

    @Test
    fun togglingRemovesEveryDuplicateForTheSamePage() {
        val first = BookBookmark(locator = "page:7", page = 7, label = "")
        val second = BookBookmark(locator = "page:7", page = 7, label = "")
        val result = toggleBookmark(listOf(first, second), pageIndex = 6)
        assertTrue(result.removed)
        assertTrue(result.bookmarks.isEmpty())
        // 被删书签的 id 必须交回调用方，否则写不出删除墓碑（跨端会复活）。
        assertEquals(listOf(first.id, second.id), result.removedIds)
    }

    // ---------------------------------------------------------- 跨排版续读 / 书签

    private val chapterOne = com.leo.bookself.services.ParsedChapter(
        title = "第一章",
        text = buildString {
            append("　　第一章　桃花源记\n\n")
            repeat(90) { append("晋太元中，武陵人捕鱼为业。缘溪行，忘路之远近。") }
        },
        key = "OEBPS/Text/Chap 1.xhtml",
    )
    private val chapterTwo = com.leo.bookself.services.ParsedChapter(
        title = "第二章",
        text = "　　见渔人，乃大惊，问所从来。具答之。便要还家，设酒杀鸡作食。村中闻有此人，咸来问讯。",
        key = "OEBPS/Text/Chap 2.xhtml",
    )
    private val chapters = listOf(chapterOne, chapterTwo)

    private fun pageOf(chapter: com.leo.bookself.services.ParsedChapter, index: Int, start: Int, length: Int) =
        com.leo.bookself.services.ReaderPage(
            chapterIndex = index,
            chapterTitle = chapter.title,
            pageInChapter = start / 100,
            pagesInChapter = 10,
            text = chapter.text.substring(start, start + length),
            chapterKey = chapter.key,
            chapterStartOffset = start,
        )

    private fun layoutA() = listOf(
        pageOf(chapterOne, 0, 0, 400),
        pageOf(chapterOne, 0, 400, 500),
        pageOf(chapterOne, 0, 900, 600),
        pageOf(chapterTwo, 1, 0, chapterTwo.text.length),
    )

    private fun layoutB() = listOf(
        pageOf(chapterOne, 0, 0, 250),
        pageOf(chapterOne, 0, 250, 450),
        pageOf(chapterOne, 0, 700, 600),
        pageOf(chapterOne, 0, 1300, chapterOne.text.length - 1300),
        pageOf(chapterTwo, 1, 0, chapterTwo.text.length),
    )

    @Test
    fun recordLocatorFromLayoutALandsOnContainingPageInLayoutB() {
        val anchorsA = pageAnchorsOf(layoutA())
        val locator = pageStartLocator(layoutA()[2])!!
        assertEquals("OEBPS/Text/Chap 1.xhtml", (ReaderLocator.parse(locator) as ReaderLocator.Target.Chapter).key)
        assertEquals(2, pageForRecordLocator(locator, chapters, pageAnchorsOf(layoutB())))
        // 同一份记录在原排版里也原样落回同一页。
        assertEquals(2, pageForRecordLocator(locator, chapters, anchorsA))
    }

    @Test
    fun recordLocatorWithMismatchedSnippetFallsBackInsteadOfJumping() {
        val broken = ReaderLocator.encode("OEBPS/Text/Chap 1.xhtml", 900, 0, "正文已换成别的译本")
        assertNull(pageForRecordLocator(broken, chapters, pageAnchorsOf(layoutB())))
        // 章节 key 不存在（书被重新导入成别的 spine）同样回退。
        assertNull(pageForRecordLocator(ReaderLocator.encode("missing.xhtml", 0, 0, ""), chapters, pageAnchorsOf(layoutB())))
    }

    @Test
    fun selectionLocatorMapsToCorrectPageAfterFontChange() {
        val page = layoutB()[2] // 章内 700..1300
        val locator = selectionLocator(page, pageIndex = 2, start = 250, end = 270, quote = "桃花源记")
        val target = ReaderLocator.parse(locator) as ReaderLocator.Target.Chapter
        assertEquals(950, target.offset)
        assertEquals(20, target.length)
        // 同一标注在旧排版第 3 页（章内 900..1500）也要画在页内 50。
        assertEquals(
            ReaderLocator.LocalRange(50, 20),
            ReaderLocator.localRange(locator, 2, "OEBPS/Text/Chap 1.xhtml", 900, 600),
        )
        // 换到更小字号的第 2 页（章内 250..700）时不在本页，不能误画。
        assertNull(ReaderLocator.localRange(locator, 1, "OEBPS/Text/Chap 1.xhtml", 250, 450))
    }

    @Test
    fun bookmarkCreatedInOneLayoutResolvesInAnother() {
        val anchorsA = pageAnchorsOf(layoutA())
        val bookmark = BookBookmark(locator = pageStartLocator(layoutA()[3])!!, page = null, label = "")
        assertTrue(isPageBookmarked(listOf(bookmark), 3, chapters, anchorsA, layoutA().size))
        // B 排版里同一条书签落在第二章（B 的最后一页，下标 4）。
        val anchorsB = pageAnchorsOf(layoutB())
        assertEquals(4, bookmarkPageIndex(bookmark, chapters, anchorsB, layoutB().size))
        assertTrue(isPageBookmarked(listOf(bookmark), 4, chapters, anchorsB, layoutB().size))
        assertFalse(isPageBookmarked(listOf(bookmark), 2, chapters, anchorsB, layoutB().size))
    }

    @Test
    fun togglingBookmarkStoresCrossLayoutLocatorAndRemovesByResolvedPage() {
        val page = layoutB()[2]
        val locator = pageStartLocator(page)!!
        val added = toggleBookmark(emptyList(), 2, locator, pageOf = { bookmarkPageIndex(it, chapters, pageAnchorsOf(layoutB()), layoutB().size) })
        assertEquals(locator, added.bookmarks.single().locator)
        assertFalse(added.removed)
        val removed = toggleBookmark(added.bookmarks, 2, locator, pageOf = { bookmarkPageIndex(it, chapters, pageAnchorsOf(layoutB()), layoutB().size) })
        assertTrue(removed.removed)
        assertTrue(removed.bookmarks.isEmpty())
    }

    // ---------------------------------------------------------- 异步恢复进度

    @Test
    fun synchronisedRecordIsUsedVerbatim() {
        val synced = record(page = 42, updatedAt = "2026-01-02T00:00:00Z")
        assertSame(synced, recordFromSyncOutcome(SyncOutcome.Synchronized(synced, wroteRemote = true)))
    }

    @Test
    fun pendingUnsyncedProgressBeatsOlderServerCopy() {
        val local = record(page = 42, updatedAt = "2026-01-02T00:00:00Z")
        assertSame(
            local,
            recordFromSyncOutcome(SyncOutcome.Pending(local, reason = "offline")),
        )
    }

    @Test
    fun conflictKeepsThisDevicesLocalProgress() {
        val local = record(page = 42, updatedAt = "2026-01-02T00:00:00Z")
        val remote = record(page = 3, updatedAt = "2026-01-03T00:00:00Z")
        assertSame(local, recordFromSyncOutcome(SyncOutcome.Conflict(local, remote)))
    }

    @Test
    fun failedSyncHasNoRecordToOffer() {
        assertNull(recordFromSyncOutcome(SyncOutcome.Failed("boom")))
        assertNull(recordFromSyncOutcome(null))
    }

    @Test
    fun fallbackPrefersNewerMirrorOverStaleServerCopy() {
        val server = record(page = 3, updatedAt = "2026-01-01T00:00:00Z")
        val mirror = record(page = 9, updatedAt = "2026-01-02T00:00:00Z")
        assertEquals(9, preferFreshestRecord(server, mirror)?.page)
    }

    @Test
    fun fallbackKeepsServerCopyWhenItIsNewer() {
        val server = record(page = 9, updatedAt = "2026-01-02T00:00:00Z")
        val mirror = record(page = 3, updatedAt = "2026-01-01T00:00:00Z")
        assertEquals(9, preferFreshestRecord(server, mirror)?.page)
    }

    @Test
    fun fallbackUsesMirrorWhenServerCopyMissing() {
        val mirror = record(page = 9, updatedAt = "2026-01-02T00:00:00Z")
        assertSame(mirror, preferFreshestRecord(null, mirror))
    }

    @Test
    fun unparseableTimestampDoesNotJumpAheadOfServerCopy() {
        val server = record(page = 9, updatedAt = "2026-01-02T00:00:00Z")
        val mirror = record(page = 3, updatedAt = "not-a-date")
        assertSame(server, preferFreshestRecord(server, mirror))
    }

    // ---------------------------------------------------------- 生命周期

    @Test
    fun backgroundingSettlesClockAndFlushesProgress() {
        assertEquals(
            listOf(ReaderLifecycleAction.SettleReadingTime, ReaderLifecycleAction.FlushRecord),
            readerLifecycleActions("ON_STOP"),
        )
    }

    @Test
    fun returningToForegroundOnlyRestartsClock() {
        assertEquals(
            listOf(ReaderLifecycleAction.StartReadingClock),
            readerLifecycleActions("ON_START"),
        )
        assertTrue(readerLifecycleActions("ON_CREATE").isEmpty())
    }

    // ---------------------------------------------------------- 落页来源

    @Test
    fun programmaticLandingsNeverPersistRecord() {
        // 启动恢复 / 旋转重排 / 排版完成补落：写回记录会把旧排版的页号当成
        // 用户位置（最典型的是越界夹到最后一页 → 100% → 已读完）。
        assertTrue(!pageChangePersistsRecord(PageChangeOrigin.Programmatic))
    }

    @Test
    fun userTurnsAndJumpsPersistRecord() {
        assertTrue(pageChangePersistsRecord(PageChangeOrigin.UserTurn))
        assertTrue(pageChangePersistsRecord(PageChangeOrigin.UserJump))
    }

    @Test
    fun onlyUserTurnsCountTowardsRewindWindow() {
        assertTrue(pageChangeCountsForRewind(PageChangeOrigin.UserTurn))
        // 目录/内链/搜索/进度条/页码/回跳都不计入快速翻页窗口。
        assertTrue(!pageChangeCountsForRewind(PageChangeOrigin.UserJump))
        assertTrue(!pageChangeCountsForRewind(PageChangeOrigin.Programmatic))
    }

    // ---------------------------------------------------------- 落页闸门（P2-19）

    @Test
    fun repaginationLandingNeverDirtiesUserMovedPage() {
        // 改字号/旋转后的落页是程序化的：即使新排版页号变了，也不算用户动过页。
        // 以前重排后的滚动回调把「程序化清零偏移」当成用户滚动，退出时反而写进度。
        val landing = planPageLanding(
            current = 12,
            target = 9,
            pageCount = 40,
            origin = PageChangeOrigin.Programmatic,
            userMovedPage = false,
        )!!
        assertEquals(9, landing.index)
        assertFalse(landing.userMovedPage)
        assertFalse(landing.persistsRecord)
    }

    @Test
    fun repaginationKeepsEarlierUserMoveWithoutRefreshingProgress() {
        // 用户先翻了几页再改字号：闸门保持「动过页」，但这次落页本身不写记录。
        val landing = planPageLanding(
            current = 30,
            target = 24,
            pageCount = 60,
            origin = PageChangeOrigin.Programmatic,
            userMovedPage = true,
        )!!
        assertTrue(landing.userMovedPage)
        assertFalse(landing.persistsRecord)
    }

    @Test
    fun userTurnDirtyAndPersistsThroughTheSameGate() {
        val landing = planPageLanding(3, 4, 20, PageChangeOrigin.UserTurn)!!
        assertTrue(landing.userMovedPage)
        assertTrue(landing.persistsRecord)
    }

    @Test
    fun landingOnSamePageOrOutOfRangeIsANoOp() {
        // 同页/越界：不出计划，调用方据此跳过（不写记录、不压回跳栈）。
        assertNull(planPageLanding(5, 5, 20, PageChangeOrigin.UserTurn))
        assertNull(planPageLanding(5, -1, 20, PageChangeOrigin.UserTurn))
        assertNull(planPageLanding(5, 20, 20, PageChangeOrigin.UserTurn))
    }

    // ---------------------------------------------------------- 分页结果闸门（P2-17）

    @Test
    fun cancelledPaginationIsNotAcceptedEvenThoughItHasAResult() {
        val cancelled = com.leo.bookself.services.BookPaginator.Result(
            pages = emptyList(),
            chapterStartPage = emptyList(),
            lineHeightPx = 0f,
            cancelled = true,
        )
        assertFalse(acceptPaginationResult(cancelled))
        assertFalse(acceptPaginationResult(null))

        val usable = com.leo.bookself.services.BookPaginator.Result(
            pages = listOf(
                com.leo.bookself.services.ReaderPage(
                    chapterIndex = 0,
                    chapterTitle = "第一章",
                    pageInChapter = 0,
                    pagesInChapter = 1,
                    text = "正文",
                )
            ),
            chapterStartPage = listOf(0),
        )
        assertTrue(acceptPaginationResult(usable))
    }
}