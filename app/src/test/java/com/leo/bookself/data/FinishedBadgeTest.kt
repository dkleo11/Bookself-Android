package com.leo.bookself.data

import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.normalizedFinished
import com.leo.bookself.model.homeShelfSections
import com.leo.bookself.model.pdfProgressForPage
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.ui.screens.readingStartForOpen
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android「已读完徽标」六处缺陷的回归契约（对应 iOS `HomeShelfSections.normalizedFinished`
 * 与 `LibraryStore.restoredProgress` 的口径）：
 *
 * 1. 完成前快照只接受 `0..<1`（末页自动完成不能把 1.0 存成快照）；
 * 2. 取消已读完不回到 1.0 / 100%（快照无效 → 取消前进度 → 兜底 0，与 iOS 同口径）；
 * 3. 迟到的 100% 记录不反杀取消（只认记录自身的完成事件时间；缺事件时间一律陈旧）；
 * 4. `homeIndexFromBooks` 不再拿 `lastOpened` 冒充 `updatedAt`；
 * 5. 首页 / 卡片按「progress >= 1 = 已读完」归一，真实 186 本不再落在
 *    「继续阅读 · 100%」；
 * 6. 取消落进记录时带独立 `cancelled` 事实 + 取消事件时间，空进度也不会被清掉；
 * 7. 取消记录的页码对齐 iOS `ceil` 且 `progress < 1` 不落末页（否则 PDF 重开
 *    保存一次就自动重新完成）；
 * 8. 开书时本机取消 pending 优先于服务器还停在 100% 的旧标量（`preferCanceledPending`）。
 */
class FinishedBadgeTest {

    private val identity = "smb://nas:445/Books/library"

    private fun refSeconds(iso: String): Double =
        Instant.parse(iso).epochSecond - RefDate.toMillis(0.0) / 1000.0

    private fun iso(refSeconds: Double): String =
        Instant.ofEpochMilli(RefDate.toMillis(refSeconds)).toString()

    private fun serverBook(
        id: String,
        path: String,
        progress: Double,
        lastOpened: String?,
        isFinished: Boolean = false,
        pageCount: Int = 0,
        finishedAt: String? = null,
    ) = Book(
        id = id,
        title = "书-$id",
        format = BookFormat.epub,
        remotePath = path,
        remoteShelfIdentity = identity,
        progress = progress,
        pageCount = pageCount,
        lastOpened = lastOpened?.let(::refSeconds),
        isFinished = isFinished,
        finishedUpdatedAt = finishedAt?.let(::refSeconds),
        origin = BookOrigin.server,
        dateAdded = 0.0,
    )

    private fun entry(
        path: String,
        progress: Double,
        lastOpened: String,
        updatedAt: String = lastOpened,
        isFinished: Boolean = false,
    ) = HomeIndexEntry(
        bookKey = com.leo.bookself.services.SidecarStore.bookKeyForRelativePath(path),
        relativePath = path,
        title = "书",
        lastOpened = lastOpened,
        progress = progress,
        updatedAt = updatedAt,
        deviceName = "device",
        isFinished = isFinished,
    )

    // MARK: - ① 真实 186 本同形夹具

    /**
     * 真实书库 280 本里 `progress == 1.0 && isFinished == false` 共 186 本
     * （132 EPUB + 54 PDF），`pageCount` 全 0、`lastOpened` 186/186 有值。
     * 它们必须全部归入「已读完」，且「继续阅读」分区不能出现「100%」卡片。
     */
    @Test
    fun realOneHundredEightySixBooksProgressOneAreAllFinished() {
        // 真实书库：132 EPUB + 54 PDF；全部 progress=1.0 / isFinished=false /
        // pageCount=0 / lastOpened 有值。
        val books = (0 until 186).map { index ->
            val pdf = index >= 132
            val path = if (pdf) "/book-$index.pdf" else "/book-$index.epub"
            serverBook("book-$index", path, progress = 1.0, lastOpened = "2026-01-01T10:00:00Z")
                .copy(format = if (pdf) BookFormat.pdf else BookFormat.epub)
        }
        val index = HomeIndex(
            1,
            books.map { book ->
                entry(
                    book.remotePath!!,
                    progress = 1.0,
                    lastOpened = "2026-01-01T10:00:00Z",
                    isFinished = false,
                )
            },
            "2026-01-02T00:00:00Z",
        )

        val sections = homeShelfSections(serverBooks = books, homeIndex = index, localBooks = emptyList())

        assertEquals("132 EPUB", 132, books.count { it.format == BookFormat.epub })
        assertEquals("54 PDF", 54, books.count { it.format == BookFormat.pdf })
        assertEquals("186 本全部归入已读完", 186, sections.finished.size)
        assertTrue("继续阅读不能还留着 100% 的书", sections.continueReading.isEmpty())
        assertTrue("待读也不能有 100% 的书", sections.wantToRead.isEmpty())
        sections.finished.forEach { book ->
            assertEquals("《${book.title}》卡片要显示已读完", "已读完", book.progressText)
            assertEquals("《${book.title}》分类结果要落成 isFinished", true, book.isFinished)
            assertNotEquals("100% 不能出现在已读完卡片上", "100%", book.progressText)
        }
    }

    @Test
    fun progressOneBookIsFinishedTextEvenBeforeRepositoryNormalization() {
        // 仓库载入前的原始书（library.json 仍是 isFinished=false）：UI 文案已经归一。
        val raw = serverBook("raw", "/raw.epub", 1.0, "2026-01-01T10:00:00Z")
        assertEquals("已读完", raw.progressText)
        assertTrue(raw.isFinishedResolved)
        // 唯一排除：0 页且从未打开过的纯占位 100% 不冒充已读完。
        val placeholder = Book(title = "占位", progress = 1.0, pageCount = 0, lastOpened = null)
        assertFalse(placeholder.isFinishedResolved)
        assertEquals("100%", placeholder.progressText)
    }

    @Test
    fun normalizeShelfFinishedOnlySkipsZeroPageNeverOpenedPlaceholder() {
        val opened = serverBook("a", "/a.epub", 1.0, "2026-01-01T10:00:00Z")
        val withPages = serverBook("b", "/b.epub", 1.0, null, pageCount = 10)
        val placeholder = serverBook("c", "/c.epub", 1.0, null, pageCount = 0)
        val half = serverBook("d", "/d.epub", 0.5, "2026-01-01T10:00:00Z")

        val normalized = normalizeShelfFinished(listOf(opened, withPages, placeholder, half))

        assertEquals(true, normalized[0].isFinished)
        assertEquals(true, normalized[1].isFinished)
        assertEquals(false, normalized[2].isFinished)
        assertEquals(false, normalized[3].isFinished)
        // 100% 归一同时清掉无效的 1.0 快照。
        val staleSnapshot = opened.copy(progressBeforeFinish = 1.0).let { normalizeShelfFinished(listOf(it))[0] }
        assertNull(staleSnapshot.progressBeforeFinish)
    }

    @Test
    fun normalizedFinishedMatchesIosTable() {
        assertTrue(normalizedFinished(true, 0.3, 0, null))
        assertTrue(normalizedFinished(false, 1.0, 0, 745_000_000.0))
        assertTrue(normalizedFinished(false, 1.0, 12, null))
        assertFalse(normalizedFinished(false, 1.0, 0, null))
        assertFalse(normalizedFinished(false, 0.999, 12, 745_000_000.0))
        assertFalse(normalizedFinished(false, Double.NaN, 12, 745_000_000.0))
    }

    // MARK: - ② 取消已读完不回到 100%

    @Test
    fun finishSnapshotNeverStoresOne() {
        // 末页自动完成：进度已经是 1.0，不能把它存成「完成前快照」。
        val atEnd = serverBook("end", "/end.epub", 1.0, "2026-01-01T10:00:00Z")
        val finished = finishedBookState(atEnd, stamp = 745_000_100.0)
        assertNull("1.0 不是可恢复位置", finished.progressBeforeFinish)
        assertEquals(1.0, finished.progress, 0.0)

        // 手动标记：真实 <1 进度仍要留作快照。
        val half = serverBook("half", "/half.epub", 0.86, "2026-01-01T10:00:00Z")
        assertEquals(0.86, finishedBookState(half, 745_000_100.0).progressBeforeFinish!!, 0.0)
    }

    @Test
    fun autoFinishCanUsePreviousPageProgressExplicitly() {
        // 阅读器先 markOpened(1.0) 再 markFinished：必须显式传上一页进度，快照才是真位置。
        val alreadyWrittenToEnd = serverBook("end", "/end.epub", 1.0, "2026-01-01T10:00:00Z")
        val finished = finishedBookState(alreadyWrittenToEnd, 745_000_100.0, previousProgress = 0.42)
        assertEquals(0.42, finished.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun cancelNeverRestoresOne() {
        val invalidSnapshot = serverBook(
            "bad", "/bad.epub", progress = 1.0, lastOpened = "2026-01-01T10:00:00Z",
            isFinished = true, finishedAt = "2026-01-01T11:00:00Z",
        ).copy(progressBeforeFinish = 1.0)
        val cancelled = cancelFinishedBookState(invalidSnapshot, stamp = 745_000_200.0)

        assertFalse(cancelled.isFinished)
        assertEquals("1.0 快照无效 → 兜底 0（回到第 1 页），绝不回到 100%", 0.0, cancelled.progress, 0.0)
        assertNotEquals(1.0, cancelled.progress, 0.0)
        assertNull(cancelled.progressBeforeFinish)
        assertEquals("取消时间戳必须独立落盘", 745_000_200.0, cancelled.finishedUpdatedAt!!, 0.0)
        assertEquals("未读", cancelled.progressText)

        // 有效快照优先恢复。
        val valid = cancelFinishedBookState(invalidSnapshot.copy(progressBeforeFinish = 0.42), 745_000_300.0)
        assertEquals(0.42, valid.progress, 0.0)

        // 快照无效时退回取消前的真实 <1 进度。
        val inconsistent = cancelFinishedBookState(
            serverBook("x", "/x.epub", progress = 0.6, lastOpened = "2026-01-01T10:00:00Z",
                isFinished = true, finishedAt = "2026-01-01T11:00:00Z").copy(progressBeforeFinish = 1.0),
            745_000_400.0,
        )
        assertEquals(0.6, inconsistent.progress, 0.0)
    }

    @Test
    fun homeIndexCancelRestoresBelowOneInsteadOfOne() {
        // 远端取消：本机快照是无效 1.0，远端条目带来真实 0.4 进度 → 取消后不能 100%。
        val finishedBook = serverBook(
            "f", "/f.epub", progress = 1.0, lastOpened = "2026-01-01T09:00:00Z",
            isFinished = true, finishedAt = "2026-01-01T10:00:00Z",
        ).copy(progressBeforeFinish = 1.0)
        val cancelEntry = entry(
            "/f.epub", progress = 0.4, lastOpened = "2026-01-01T12:00:00Z",
            updatedAt = "2026-01-01T12:00:00Z", isFinished = false,
        )

        val after = homeIndexBookAfter(finishedBook, cancelEntry)

        assertFalse(after.isFinished)
        assertEquals("取消恢复取消前的真实位置", 0.4, after.progress, 0.0)
        assertNotEquals(1.0, after.progress, 0.0)
        assertNull(after.progressBeforeFinish)
        assertEquals(refSeconds("2026-01-01T12:00:00Z"), after.finishedUpdatedAt!!, 0.0)
    }

    @Test
    fun cancelFallbackIsZeroNotNinetyNine() {
        // 快照 1.0 / 取消前进度 1.0 都无效 → 兜底 0（iOS `restoredProgress` 已废弃 99%
        // 兜底：点「标记为未读」反而比直接打开更接近书末，还会污染 home.json 对端）。
        assertEquals(0.0, restoredProgressAfterCancel(null, 1.0), 0.0)
        assertEquals(0.0, restoredProgressAfterCancel(1.0, 1.0), 0.0)
        // 远端取消条目自带的真实 <1 位置优先，不被本机旧快照 / 旧进度盖掉（remoteProgress）。
        assertEquals(0.4, restoredProgressAfterCancel(0.42, 1.0, remoteProgress = 0.4), 0.0)
        assertEquals(
            "另一端取消后落在 0，就跟着 0（不能再显示本机旧 42%）",
            0.0,
            restoredProgressAfterCancel(0.42, 0.6, remoteProgress = 0.0),
            0.0,
        )
        // 远端 1.0 不是可恢复位置，退回本机有效快照。
        assertEquals(0.42, restoredProgressAfterCancel(0.42, 1.0, remoteProgress = 1.0), 0.0)
        // 有效快照 > 取消前真实 <1 进度 > 兜底。
        assertEquals(0.42, restoredProgressAfterCancel(0.42, 0.9), 0.0)
        assertEquals(0.4, restoredProgressAfterCancel(null, 0.4), 0.0)
        assertEquals(0.0, restoredProgressAfterCancel(0.0, 1.0), 0.0)
    }

    @Test
    fun reopeningCanceledBookDoesNotLandAtStaleHundredRecord() {
        // 取消已读完 → 记录里仍残留取消前的 100%：重开不能按它落末页。
        val cancelled = cancelFinishedBookState(
            serverBook("r", "/r.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
                isFinished = true, finishedAt = "2026-12-11T09:00:00Z").copy(progressBeforeFinish = 0.42),
            stamp = refSeconds("2026-12-12T10:00:00Z"),
        )
        val start = readingStartForOpen(
            isFinished = cancelled.isFinished,
            progressBeforeFinish = cancelled.progressBeforeFinish,
            recordPage = 100,
            recordProgress = 1.0,
            recordLocator = "ep:ch9:9999:0:末页",
            bookProgress = cancelled.progress,
        )

        assertEquals(0.42, start.progress, 0.0)
        assertNull("取消前的末页页码不能用", start.page)
        assertNull("取消前的末页 locator 不能用", start.locator)
    }

    // MARK: - ③ 迟到 100% 记录不反杀取消

    @Test
    fun lateHundredRecordCannotReverseCancel() {
        val cancelStamp = refSeconds("2026-12-12T10:00:00Z")
        val cancelled = cancelFinishedBookState(
            serverBook("c", "/c.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
                isFinished = true, finishedAt = "2026-12-11T09:00:00Z").copy(progressBeforeFinish = 0.42),
            cancelStamp,
        )

        // 旧 100% 记录（事件时间早于取消）晚到：不写进度 / 页码 / 完成状态。
        val stale = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100,
            updatedAt = "2026-12-12T09:30:00Z",
        )
        val afterStale = shelfBookAfterRecord(cancelled, stale)
        assertEquals(0.42, afterStale.progress, 0.0)
        assertFalse(afterStale.isFinished)
        assertEquals("取消后不回到 100%", "42%", afterStale.progressText)
        assertEquals("取消前的页码也不能写回", cancelled.currentPage, afterStale.currentPage)

        // 延迟推送：队列写入时刻晚了，但完成事件时间仍早于取消 → 仍然丢弃。
        val delayed = stale.copy(
            updatedAt = "2026-12-12T10:05:00Z",
            finishedChangedAt = "2026-12-12T09:00:00Z",
        )
        val afterDelayed = shelfBookAfterRecord(cancelled, delayed)
        assertEquals(0.42, afterDelayed.progress, 0.0)
        assertFalse(afterDelayed.isFinished)

        // 另一台设备在取消之后真的读完了：更晚的完成事件允许补 isFinished。
        val genuinelyLater = stale.copy(
            updatedAt = "2026-12-12T11:00:00Z",
            finishedChangedAt = "2026-12-12T11:00:00Z",
        )
        val afterLater = shelfBookAfterRecord(cancelled, genuinelyLater)
        assertTrue(afterLater.isFinished)
        assertEquals(1.0, afterLater.progress, 0.0)
        assertEquals("完成前位置留给取消恢复", 0.42, afterLater.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun lateHundredWithoutEventTimeCannotReverseCancel() {
        val cancelStamp = refSeconds("2026-12-12T10:00:00Z")
        val cancelled = cancelFinishedBookState(
            serverBook("c", "/c.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
                isFinished = true, finishedAt = "2026-12-11T09:00:00Z").copy(progressBeforeFinish = 0.42),
            cancelStamp,
        )

        // P0：旧客户端（1.1 之前没有 finishedChangedAt）在取消之后才推送它的 1.0。
        // 记录写入时刻晚于取消（10:05 > 10:00），但写入时刻不是完成事件时刻 ——
        // 缺事件时间的 1.0 一律按陈旧丢弃，不能把徽标翻回「已读完」。
        val legacyLate = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100,
            updatedAt = "2026-12-12T10:05:00Z",
        )
        val afterLegacy = shelfBookAfterRecord(cancelled, legacyLate)
        assertFalse("缺事件时间的 1.0 不许反杀取消", afterLegacy.isFinished)
        assertEquals(0.42, afterLegacy.progress, 0.0)
        assertEquals("取消前的页码也不能写回", cancelled.currentPage, afterLegacy.currentPage)

        // 同一形态的旧 PDF 侧车（没有事件时间、写入时刻更晚）同样不能反杀。
        val legacyPdf = legacyLate.copy(page = 30)
        val afterPdf = shelfBookAfterRecord(cancelled, legacyPdf)
        assertFalse(afterPdf.isFinished)
        assertEquals(0.42, afterPdf.progress, 0.0)
    }

    @Test
    fun hundredRecordMarksFinishedWhenNoKnownFinishState() {
        // 拉取到 progress=1.0 的记录，本机从没完成/取消过 → 补 isFinished（修复卡片 100%）。
        val neverFinished = serverBook("n", "/n.epub", progress = 0.3, lastOpened = "2026-12-12T09:00:00Z")
        val record = BookRecord(
            bookKey = "k", relativePath = "/n.epub", title = "n",
            progress = 1.0, page = 50,
            updatedAt = "2026-12-12T10:00:00Z",
        )
        val after = shelfBookAfterRecord(neverFinished, record)

        assertTrue(after.isFinished)
        assertEquals(1.0, after.progress, 0.0)
        assertEquals(0.3, after.progressBeforeFinish!!, 0.0)
        assertEquals(refSeconds("2026-12-12T10:00:00Z"), after.finishedUpdatedAt!!, 0.0)
        assertEquals("已读完", after.progressText)
    }

    // MARK: - ④ homeIndexFromBooks 不再拿 lastOpened 冒充 updatedAt

    @Test
    fun homeIndexUpdatedAtIsNeverLastOpenedForUnfinishedBooks() {
        val opened = serverBook("u", "/u.epub", progress = 0.4, lastOpened = "2026-12-12T10:00:00Z")
        val entries = homeIndexEntriesFromBooks(listOf(opened), identity)

        assertEquals(1, entries.size)
        assertEquals("普通阅读时间不能冒充完成状态修改时间", "", entries.single().updatedAt)
        assertEquals("2026-12-12T10:00:00Z", entries.single().lastOpened)
        assertEquals(0.4, entries.single().progress, 0.0)
        assertFalse(entries.single().isFinished)
    }

    @Test
    fun homeIndexUpdatedAtUsesFinishedTimestampOrLegacyLastOpened() {
        val explicit = serverBook(
            "e", "/e.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            isFinished = true, finishedAt = "2026-12-12T11:00:00Z",
        )
        // 旧数据：isFinished=true 但没有 finishedUpdatedAt → 状态时间退回 lastOpened（旧格式）。
        val legacy = serverBook(
            "l", "/l.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:00Z", isFinished = true,
        )
        // 100% 但 isFinished=false 的旧书：归一成已读完，状态时间同样按旧格式退回 lastOpened。
        val normalized = serverBook("n", "/n.epub", progress = 1.0, lastOpened = "2026-12-12T08:00:00Z")
        val entries = homeIndexEntriesFromBooks(listOf(explicit, legacy, normalized), identity)

        assertEquals(3, entries.size)
        val byPath = entries.associateBy { it.relativePath }
        assertEquals("2026-12-12T11:00:00Z", byPath["/e.epub"]!!.updatedAt)
        assertEquals("2026-12-12T09:00:00Z", byPath["/e.epub"]!!.lastOpened)
        assertEquals("2026-12-12T10:00:00Z", byPath["/l.epub"]!!.updatedAt)
        assertEquals("2026-12-12T08:00:00Z", byPath["/n.epub"]!!.updatedAt)
        assertTrue(byPath["/n.epub"]!!.isFinished)
    }

    @Test
    fun newDeviceFinishStillWinsOverLocalOrdinaryReading() {
        // 本机普通阅读（updatedAt 空）不能让另一台设备更晚的“已读完”输掉：
        // 远端完成条目的打开时间也晚于本机最后一次打开，本机不是在重读。
        val local = serverBook("b", "/b.epub", progress = 0.3, lastOpened = "2026-12-12T10:00:00Z")
        val remote = entry(
            "/b.epub", progress = 1.0, lastOpened = "2026-12-12T12:00:00Z",
            updatedAt = "2026-12-12T12:00:00Z", isFinished = true,
        )
        val after = homeIndexBookAfter(local, remote)
        assertTrue(after.isFinished)
        assertEquals("已读完", after.progressText)

        // 另一端更晚的取消条目带着 1.0（旧客户端会把 100% 原样写回）：按统一口径
        // 100% 一律已读完，条目会被归一成完成，而不是制造「已读完 0%」的矛盾状态。
        val finishedHere = serverBook(
            "h", "/h.epub", 1.0, "2026-12-12T09:00:00Z", isFinished = true,
            finishedAt = "2026-12-12T09:30:00Z",
        )
        val remoteHundredCancelEntry = entry(
            "/h.epub", progress = 1.0, lastOpened = "2026-12-12T13:00:00Z",
            updatedAt = "2026-12-12T13:00:00Z", isFinished = false,
        )
        val afterHundred = homeIndexBookAfter(finishedHere, remoteHundredCancelEntry)
        assertTrue(afterHundred.isFinished)
        assertEquals(1.0, afterHundred.progress, 0.0)

        // 真正带 <1 进度的取消才恢复位置并取消完成状态。
        val realCancelEntry = remoteHundredCancelEntry.copy(progress = 0.5)
        val cancelled = homeIndexBookAfter(finishedHere, realCancelEntry)
        assertFalse(cancelled.isFinished)
        assertEquals(0.5, cancelled.progress, 0.0)
    }

    @Test
    fun localRereadingIsNotForcedFinishedByOlderRemoteFinish() {
        // 本机正在重读（0<progress<1，最后一次打开晚于远端条目）：另一台设备更早的
        // 已读完不能把本机打回 100%；本机状态时间被抬到远端记录之后。
        val local = serverBook("l", "/l.epub", progress = 0.42, lastOpened = "2026-12-12T12:00:00Z")
        val remoteFinish = entry(
            "/l.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            updatedAt = "2026-12-12T11:00:00Z", isFinished = true,
        )

        val after = homeIndexBookAfter(local, remoteFinish)

        assertFalse(after.isFinished)
        assertEquals(0.42, after.progress, 0.0)
        assertEquals("本机状态时间抬到远端记录之后", refSeconds("2026-12-12T11:00:00Z") + 1.0, after.finishedUpdatedAt!!, 0.0)
        assertEquals("42%", after.progressText)
    }

    // MARK: - ⑥ 取消是记录侧的独立持久事实

    @Test
    fun cancelRecordCarriesIndependentCancelFact() {
        val base = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100, locator = "ep:99", updatedAt = "2026-12-12T09:00:00Z",
        )
        val record = cancelRecordFrom(base, restoredProgress = 0.0, page = null, changedAt = "2026-12-12T10:00:00Z")

        assertEquals(0.0, record.progress, 0.0)
        assertNull("旧 locator 指向末页，必须清掉", record.locator)
        assertEquals("2026-12-12T10:00:00Z", record.finishedChangedAt)
        assertTrue(record.isCancelFact)
        // 进度为 0 的取消记录不是“空记录”：retry / push 扫描不能把它丢掉。
        assertTrue(mirrorNeedsPush(record, base = null))
        assertFalse(mirrorNeedsPush(base.copy(progress = 0.0, page = null, locator = null), base = null))
    }

    @Test
    fun cancelRecordPageFollowsRestoredProgress() {
        val book = serverBook("p", "/p.epub", progress = 0.5, lastOpened = null, pageCount = 100)
        // iOS `recordPage(for:)` 口径：ceil(progress * pageCount)，0.42/100 → 42（不是 43）。
        assertEquals(42, recordPageForProgress(book, 0.42))
        assertNull("总页数未知时不能沿用旧末页", recordPageForProgress(book.copy(pageCount = 0), 0.42))
        assertNull("0 进度没有可落的位置", recordPageForProgress(book, 0.0))
        assertEquals("真读到 100% 才落末页", 100, recordPageForProgress(book, 1.0))
    }

    @Test
    fun canceledPageNeverLandsOnLastPage() {
        // P1-3：取消记录落末页 → PDF 重开停在最后一页 → 一次标注 / 跳页就把
        // progress 写成 1.0 → shouldAutoFinish → 刚取消的「已读完」又被翻回去。
        for (pages in listOf(100, 50, 10)) {
            val book = serverBook(
                "p$pages", "/p$pages.pdf", progress = 0.99, lastOpened = null, pageCount = pages,
            ).copy(format = BookFormat.pdf)
            val page = recordPageForProgress(book, 0.99)!!
            assertTrue("pages=$pages：0.99 的页码必须小于总页数（实际 $page）", page < pages)
            // 重开落在这页：0 基第 page-1 页算出的进度仍 < 1，不会自动重新完成。
            val reopenedProgress = pdfProgressForPage(page - 1, pages)
            assertFalse(
                "pages=$pages：落末页后保存会重新完成（progress=$reopenedProgress）",
                shouldAutoFinish(reopenedProgress, isFinished = false),
            )
        }
        // 只有一页的 PDF 没有「非末页」可写 → 不写页码，交给 progress 落页。
        assertNull(recordPageForProgress(
            serverBook("one", "/one.pdf", progress = 0.5, lastOpened = null, pageCount = 1),
            0.5,
        ))
    }

    @Test
    fun openingRecordKeepsLocalCancelAgainstStaleServerHundred() {
        // P1-2：本机刚点「标记为未读」，服务器记录还停在 100%（旧客户端 / 延迟推送）。
        // 开书时服务器标量不能无条件优先，否则取消事实在本次读取结果里就没了。
        val remote = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100, locator = "ep:99:0",
            updatedAt = "2026-12-12T10:30:00Z",
        )
        val pending = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.0, page = null, locator = null,
            updatedAt = "2026-12-12T10:00:00Z",
            finishedChangedAt = "2026-12-12T10:00:00Z",
            cancelled = true,
            bookmarks = listOf(BookBookmark(locator = "ep:4:0", label = "书签")),
        )

        val chosen = chooseRecordOnOpen(remote = remote, local = pending).record!!
        assertEquals("取消事实优先于服务器旧 1.0", 0.0, chosen.progress, 0.0)
        assertNull("旧末页页码不能带进本次阅读", chosen.page)
        assertNull(chosen.locator)
        assertTrue(chosen.isCancelFact)
        assertEquals("2026-12-12T10:00:00Z", chosen.finishedChangedAt)
        assertEquals("服务器集合仍要并集进来", 1, chosen.bookmarks.size)

        // 服务器带着比本机取消更晚的真实完成事件（另一端取消后又读完了）→ 服务器赢。
        val serverWins = chooseRecordOnOpen(remote.copy(finishedChangedAt = "2026-12-12T11:00:00Z"), pending).record!!
        assertEquals(1.0, serverWins.progress, 0.0)
        assertNull(serverWins.cancelled)

        // 普通 pending（没有取消事实）→ 维持「服务器标量优先」，不能被本机旧进度盖掉。
        val plainPending = pending.copy(cancelled = null, finishedChangedAt = null, progress = 0.42)
        val plainChosen = chooseRecordOnOpen(remote, plainPending).record!!
        assertEquals(1.0, plainChosen.progress, 0.0)

        // 服务器不在 100%（已经记下取消）→ 不需要这套优先规则。
        val alreadyCancelledRemote = remote.copy(progress = 0.42, page = 42, cancelled = true)
        val merged = chooseRecordOnOpen(alreadyCancelledRemote, pending).record!!
        assertEquals(0.42, merged.progress, 0.0)
    }

    @Test
    fun recordEventTimeIsWireCompatibleWithIos() {
        // 事件时间是 ISO-8601 无小数秒字符串；旧侧车缺键解码为 null（可回退 updatedAt）。
        val record = BookRecord(
            bookKey = "k",
            progress = 0.42,
            finishedChangedAt = "2026-12-12T10:00:00Z",
            cancelled = true,
        )
        assertNotNull(record.finishedChangedAt)
        assertTrue(record.isCancelFact)
        assertEquals("2026-12-12T10:00:00Z", iso(refSeconds(record.finishedChangedAt!!)))
    }
}
