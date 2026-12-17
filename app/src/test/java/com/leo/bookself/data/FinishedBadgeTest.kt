package com.leo.bookself.data

import com.leo.bookself.design.RefDate
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookBookmark
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.PDFMark
import com.leo.bookself.model.RecordDeletion
import com.leo.bookself.model.normalizedFinished
import com.leo.bookself.model.homeShelfSections
import com.leo.bookself.model.pdfProgressForPage
import com.leo.bookself.services.BookRecordSyncPlanner
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.SyncPlan
import com.leo.bookself.services.isEmptyRecordBody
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
 * 8. 开书时本机取消 pending 优先于服务器还停在 100% 的旧标量（`preferCanceledPending`）；
 * 9. 同步 planner 不会把取消 pending `Pull` 掉（对齐 iOS `BookRecordSyncPlanner.plan`
 *    的 `isCancelFact` 短路），服务器更晚的真实完成仍能让服务器赢；
 * 10. 记录通道消费 `cancelled`：远端取消记录到达时翻掉徽标、清快照、状态时间取取消
 *    事件时间；没有 `cancelled` 的 0 进度记录不得误翻，更晚的真实完成不被迟到取消反杀；
 * 11. 开书时服务器空毒记录（标量全空）不得清掉本机有效位置；
 * 12. 空记录判定与 iOS 的 9 项对齐（含 PDF 划线 / 删除墓碑 / PDF 墓碑）。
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

    // MARK: - ⑦ 同步 planner：取消事实不可被 .pull 覆盖（对齐 iOS plan 的取消短路）

    /** 本机取消 pending：0 进度 + 取消标记 + 取消事件时间。 */
    private fun cancelPending(eventAt: String = "2026-12-12T10:00:00Z") = BookRecord(
        bookKey = "k", relativePath = "/c.epub", title = "c",
        progress = 0.0, page = null, locator = null,
        updatedAt = eventAt,
        finishedChangedAt = eventAt,
        cancelled = true,
    )

    /** 服务器上一条更早写出、但写入时刻更晚的旧 100%。 */
    private fun serverHundred(eventAt: String? = null, writtenAt: String = "2026-12-12T10:30:00Z") =
        BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100, locator = "ep:99:0",
            updatedAt = writtenAt,
            finishedChangedAt = eventAt,
        )

    @Test
    fun plannerPushesCancelFactInsteadOfPullingStaleServerHundred() {
        // P1-N：取消 pending 走 plan → saveRecordPreferScalars 这条主保存路径。
        // 旧实现没有任何 isCancelFact 裁决：服务器 1.0（写入时刻更晚）→ isBodyNewer 判
        // 远端新 → Pull → commitSynced 清掉取消 pending，取消事实从记录层消失。
        val local = cancelPending().copy(
            bookmarks = listOf(BookBookmark(locator = "ep:4:0", label = "本机书签")),
        )
        val remote = serverHundred().let {
            // 服务器也带一条书签：合并后必须两条都在（集合并集）。
            it.copy(bookmarks = listOf(BookBookmark(locator = "ep:7:0", label = "远端书签")))
        }

        val outcome = BookRecordSyncPlanner.plan(local = local, remote = remote, base = null)
        val pushed = outcome as SyncPlan.Push
        assertEquals("取消事实的 0 进度要推进服务器，而不是被服务器 1.0 拉掉", 0.0, pushed.record.progress, 0.0)
        assertTrue("取消标记必须写进推送的记录", pushed.record.isCancelFact)
        assertEquals("取消事件时间随标量走", "2026-12-12T10:00:00Z", pushed.record.finishedChangedAt)
        assertNull("取消前的末页页码不得带进服务器记录", pushed.record.page)
        assertNull(pushed.record.locator)
        assertEquals("集合仍按并集，两端的书签都不能丢", 2, pushed.record.bookmarks.size)
    }

    @Test
    fun plannerCancelFactBeatsConflictWithOldHundredBase() {
        // 有基线（上次同步的 1.0）时两端都改会判 Conflict；取消事实必须先裁决，
        // 否则用户在冲突面板里做出的选择才生效之前，取消已从记录层消失。
        val base = serverHundred(writtenAt = "2026-12-12T09:00:00Z")
        val outcome = BookRecordSyncPlanner.plan(
            local = cancelPending(), remote = serverHundred(), base = base,
        )
        assertTrue("取消事实应直接推送，不进入冲突", outcome is SyncPlan.Push)
        assertEquals(0.0, (outcome as SyncPlan.Push).record.progress, 0.0)
    }

    @Test
    fun plannerServerWithLaterFinishEventStillWins() {
        // 服务器带着**比取消更晚**的真实完成事件（另一台设备取消后又读完了）→
        // 短路不生效，按原规则收敛到服务器（此处 base=null、服务器更新 → Pull）。
        val local = cancelPending()
        val remote = serverHundred(eventAt = "2026-12-12T11:00:00Z")

        val outcome = BookRecordSyncPlanner.plan(local = local, remote = remote, base = null)
        assertTrue("服务器有更晚的真实完成 → 不能被本机取消推翻", outcome is SyncPlan.Pull)
        assertEquals(1.0, (outcome as SyncPlan.Pull).record.progress, 0.0)
    }

    @Test
    fun plannerLegacyRecordWithoutCancelFlagIsNotTreatedAsCancel() {
        // 旧记录（1.0 时代没有 cancelled 键）不能因为「进度不是 1.0」就被当成取消事实：
        // 仍走原来的合并路径（这里服务器更新 → Pull）。兼容口径：只认显式 cancelled。
        val local = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.42, page = 42,
            updatedAt = "2026-12-12T10:00:00Z",
        )
        val outcome = BookRecordSyncPlanner.plan(
            local = local, remote = serverHundred(), base = null,
        )
        assertTrue(outcome is SyncPlan.Pull)
        assertEquals("旧记录仍然收敛到服务器进度", 1.0, (outcome as SyncPlan.Pull).record.progress, 0.0)

        // 有取消事件时间但没有 cancelled 标记的旧记录同样不算取消事实。
        val legacyWithEvent = local.copy(finishedChangedAt = "2026-12-12T10:00:00Z")
        assertTrue(BookRecordSyncPlanner.plan(legacyWithEvent, serverHundred(), null) is SyncPlan.Pull)
    }

    // MARK: - ⑧ 记录通道消费 cancelled（对齐 iOS applyReadingRecord 的 recordCancelled 段）

    @Test
    fun remoteCancelRecordClearsFinishedBadge() {
        // P2-6：「已读完 42%」——服务器取消记录到达本机已读完的书，只改了进度却没翻徽标。
        val finished = serverBook(
            "c", "/c.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            isFinished = true, finishedAt = "2026-12-11T09:00:00Z",
        ).copy(progressBeforeFinish = 0.42)
        val cancelRecord = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.42, page = 42,
            updatedAt = "2026-12-12T10:00:00Z",
            finishedChangedAt = "2026-12-12T10:00:00Z",
            cancelled = true,
        )

        val after = shelfBookAfterRecord(finished, cancelRecord)
        assertFalse("远端取消必须翻掉徽标", after.isFinished)
        assertEquals(0.42, after.progress, 0.0)
        assertEquals("42%", after.progressText)
        assertEquals(42, after.currentPage)
        assertNull("取消后不再保留完成前快照", after.progressBeforeFinish)
        assertEquals(
            "状态时间取取消事件时间（不用同步时刻伪造）",
            refSeconds("2026-12-12T10:00:00Z"), after.finishedUpdatedAt!!, 0.0,
        )
    }

    @Test
    fun zeroProgressRecordWithoutCancelFlagDoesNotClearBadge() {
        // 历史空毒记录 / 旧客户端空侧车：progress 0、没有 cancelled。它不是取消证据，
        // 「0 进度」本身绝不能把已读完徽标翻掉。
        val finished = serverBook(
            "c", "/c.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            isFinished = true, finishedAt = "2026-12-11T09:00:00Z",
        ).copy(progressBeforeFinish = 0.42)
        val emptyRecord = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.0, page = null, locator = null,
            updatedAt = "2026-12-12T10:00:00Z",
        )

        val after = shelfBookAfterRecord(finished, emptyRecord)
        assertTrue("没有取消标记的 0 进度不是取消事实", after.isFinished)
        assertEquals("已读完", after.progressText)
        assertEquals(0.42, after.progressBeforeFinish!!, 0.0)
    }

    @Test
    fun staleRemoteCancelDoesNotReverseLaterFinish() {
        // 陈旧保护：取消事件早于本机已知完成状态（另一端后来真的读完了）→ 整条丢弃。
        val finishedLater = serverBook(
            "c", "/c.epub", progress = 1.0, lastOpened = "2026-12-12T11:00:00Z",
            isFinished = true, finishedAt = "2026-12-12T11:00:00Z",
        ).copy(progressBeforeFinish = 0.42)
        val oldCancel = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.42, page = 42,
            updatedAt = "2026-12-12T10:00:00Z",
            finishedChangedAt = "2026-12-12T10:00:00Z",
            cancelled = true,
        )

        val after = shelfBookAfterRecord(finishedLater, oldCancel)
        assertTrue("迟到的取消不能反杀更晚的真实完成", after.isFinished)
        assertEquals(1.0, after.progress, 0.0)
        assertEquals("整条丢弃：进度 / 页码都不写", finishedLater.currentPage, after.currentPage)

        // 取消记录没有事件时间时退回写入时间：晚于本机状态 → 采纳（与 iOS stateEventAt 同口径）。
        val noEventCancel = oldCancel.copy(
            finishedChangedAt = null,
            updatedAt = "2026-12-12T12:00:00Z",
        )
        val adopted = shelfBookAfterRecord(finishedLater, noEventCancel)
        assertFalse(adopted.isFinished)
        assertEquals(refSeconds("2026-12-12T12:00:00Z"), adopted.finishedUpdatedAt!!, 0.0)

        // 写入时间也不晚于本机状态 → 两个时间都证明不了更新，按陈旧丢弃。
        val earlierWrite = noEventCancel.copy(updatedAt = "2026-12-12T09:00:00Z")
        assertTrue(shelfBookAfterRecord(finishedLater, earlierWrite).isFinished)
    }

    @Test
    fun freshDeviceAdoptsRemoteCancelRecord() {
        // 本机从无完成状态（全新设备）→ 直接采纳，不需要陈旧比较。
        val fresh = serverBook("c", "/c.epub", progress = 0.5, lastOpened = "2026-12-12T09:00:00Z")
        val cancelRecord = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.1, page = 10,
            updatedAt = "2026-12-12T10:00:00Z",
            finishedChangedAt = "2026-12-12T10:00:00Z",
            cancelled = true,
        )

        val after = shelfBookAfterRecord(fresh, cancelRecord)
        assertFalse(after.isFinished)
        assertEquals(0.1, after.progress, 0.0)
        assertEquals(10, after.currentPage)
        assertEquals(refSeconds("2026-12-12T10:00:00Z"), after.finishedUpdatedAt!!, 0.0)
    }

    // MARK: - ⑨ 开书：服务器空毒记录不得清掉本机有效位置（对齐 iOS openingRecord）

    @Test
    fun scalarlessServerRecordDoesNotDropLocalPosition() {
        val remote = BookRecord(
            bookKey = "k", relativePath = "/p.epub", title = "p",
            progress = 0.0, page = null, locator = null,
            updatedAt = "2026-12-12T10:30:00Z",
            bookmarks = listOf(BookBookmark(locator = "ep:2:0", label = "服务器书签")),
        )
        val local = BookRecord(
            bookKey = "k", relativePath = "/p.epub", title = "p",
            progress = 0.42, page = 42, locator = "ep:ch4:120:0",
            updatedAt = "2026-12-12T10:00:00Z",
            bookmarks = listOf(BookBookmark(locator = "ep:4:0", label = "本机书签")),
        )

        val chosen = chooseRecordOnOpen(remote = remote, local = local).record!!
        assertEquals("空毒记录没有可信位置，不能把开书位置清成第 1 页", 0.42, chosen.progress, 0.0)
        assertEquals(42, chosen.page)
        assertEquals("ep:ch4:120:0", chosen.locator)
        assertEquals("集合仍按并集", 2, chosen.bookmarks.size)

        // 本机记录本身也标量全空 → 维持原路径（返回服务器的空标量），不制造新分支。
        val emptyLocal = local.copy(progress = 0.0, page = null, locator = null, bookmarks = emptyList())
        assertEquals(0.0, chooseRecordOnOpen(remote, emptyLocal).record!!.progress, 0.0)
    }

    @Test
    fun scalarlessServerRecordStillYieldsToLocalCancelFact() {
        // 本机取消事实（progress 0 但不是空记录）→ 仍取本机标量，不被服务器空记录换回。
        val remote = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 0.0, page = null, locator = null, updatedAt = "2026-12-12T10:30:00Z",
        )
        val chosen = chooseRecordOnOpen(remote = remote, local = cancelPending()).record!!
        assertEquals(0.0, chosen.progress, 0.0)
        assertTrue(chosen.isCancelFact)
        assertEquals("2026-12-12T10:00:00Z", chosen.finishedChangedAt)
    }

    // MARK: - ⑩ 空记录判定与 iOS 对齐（多集合项）

    @Test
    fun recordWithOnlyCollectionsIsNotEmptyBody() {
        // 旧实现只查书签 / 笔记 / 标注三项：一条只有 PDF 划线、删除墓碑或 PDF 墓碑的记录
        // 会被判成空记录，直写守卫据此直接把另一端刚画的线覆盖掉。
        val plain = BookRecord(bookKey = "k", progress = 0.0)
        assertTrue(isEmptyRecordBody(plain))
        assertFalse(
            isEmptyRecordBody(plain.copy(pdfMarks = listOf(PDFMark(page = 3)))),
        )
        assertFalse(
            isEmptyRecordBody(
                plain.copy(
                    deletions = listOf(
                        RecordDeletion(
                            id = "b1",
                            kind = RecordDeletion.Kind.bookmark,
                            deletedAt = "2026-12-12T10:00:00Z",
                        ),
                    ),
                ),
            ),
        )
        assertFalse(isEmptyRecordBody(plain.copy(pdfMarkDeletions = listOf("mark-1"))))
        // 取消事实（0 进度、无集合）不是空记录（iOS 用调用侧 isCancelFact 守卫同效）。
        assertFalse(isEmptyRecordBody(plain.copy(cancelled = true, finishedChangedAt = "2026-12-12T10:00:00Z")))
    }

    // MARK: - ⑪ 同步后进度显示（对齐 iOS 1.1.2：P1-7 闪回 / home 只增不退 / P2-A 取消同秒）

    @Test
    fun pulledBelowOneWithoutCancelDoesNotRegressFinishedProgress() {
        // P1-7：已读完 + 非取消的 <1 记录 = 别处写下的旧阅读位置。旧实现照写 progress/page，
        // 书架变成「50% + 已读完」（progressText 仍是已读完，内部进度/progressBeforeFinish
        // 恢复落点已经错位）。与 iOS applyReadingRecord 一致：这条记录连进度/页码都不写。
        val finished = serverBook(
            "f", "/f.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            isFinished = true, finishedAt = "2026-12-12T09:30:00Z",
        ).copy(progressBeforeFinish = 0.42, currentPage = 100)
        val staleBelowOne = BookRecord(
            bookKey = "k", relativePath = "/f.epub", title = "f",
            progress = 0.5, page = 50, locator = "page:50",
            updatedAt = "2026-12-12T10:00:00Z",
        )

        val after = shelfBookAfterRecord(finished, staleBelowOne)

        assertTrue(after.isFinished)
        assertEquals("非取消 <1 记录不得把已读完整改进度写回 50%", 1.0, after.progress, 0.0)
        assertEquals("页码也不能回退", 100, after.currentPage)
        assertEquals("已读完", after.progressText)
        assertEquals("完成前位置保持不变", 0.42, after.progressBeforeFinish!!, 0.0)
        assertTrue("对象保持不变，避免同步白落盘", after === finished)
    }

    @Test
    fun homeOlderProgressDoesNotRegressSidecarAuthority() {
        // 对齐 iOS applyHomeIndex「home 镜像不倒退本机已确定进度」：sidecar 已经把卡片
        // 推进到 66%，另一台设备/旧 home 条目只是更晚打开过（2% 或仅打开过的 0%），
        // 不能在新一轮 home 合并后把卡片打回 2% —— 这就是「同步后进度显示不对」的翻转。
        val book = serverBook("b", "/b.epub", progress = 0.66, lastOpened = "2026-12-12T10:00:00Z")
        val stale = entry(
            "/b.epub", progress = 0.02, lastOpened = "2026-12-12T10:05:00Z",
            updatedAt = "", isFinished = false,
        )

        val after = homeIndexBookAfter(book, stale)

        assertEquals("home 条目只能把本机未读（0）填上，不能倒退", 0.66, after.progress, 0.0)
        assertEquals("66%", after.progressText)
        assertEquals(
            "最近打开时间仍可前进",
            refSeconds("2026-12-12T10:05:00Z"), after.lastOpened!!, 0.0,
        )

        // 仅打开过（0 进度）的新条目同样不能把进度清零。
        val merelyOpened = stale.copy(progress = 0.0)
        assertEquals(0.66, homeIndexBookAfter(book, merelyOpened).progress, 0.0)

        // 正常向前的新进度仍必须采纳，且本机未读（0）时照旧填充。
        val ahead = entry("/b.epub", progress = 0.8, lastOpened = "2026-12-12T10:06:00Z")
        assertEquals(0.8, homeIndexBookAfter(book, ahead).progress, 0.0)
        val unread = serverBook("u", "/u.epub", progress = 0.0, lastOpened = null)
        val touched = entry("/u.epub", progress = 0.12, lastOpened = "2026-12-12T10:07:00Z")
        assertEquals(0.12, homeIndexBookAfter(unread, touched).progress, 0.0)
    }

    @Test
    fun homeNewerCancelStillBeatsLocalAuthority() {
        // 该守卫的例外：本机已读完、远端是「更晚的取消」且带真实 <1 进度 —— 必须让取消
        // 的进度落下来（不能被 100% 的 hasAuthority 挡掉）。与 iOS
        // testNewerUnfinishedEntryDoesNotLeaveHundredPercent 同口径。
        val finished = serverBook(
            "h", "/h.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z",
            isFinished = true, finishedAt = "2026-12-12T09:30:00Z",
        )
        val cancel = entry(
            "/h.epub", progress = 0.4, lastOpened = "2026-12-12T13:00:00Z",
            updatedAt = "2026-12-12T13:00:00Z", isFinished = false,
        )

        val after = homeIndexBookAfter(finished, cancel)

        assertFalse(after.isFinished)
        assertEquals(0.4, after.progress, 0.0)
        assertEquals("40%", after.progressText)
        assertNull(after.progressBeforeFinish)
    }

    @Test
    fun sameSecondCancelRecordBeatsFinishedState() {
        // P2-A（对齐 iOS cancelNotStale）：本机完成状态时间是带亚秒的 RefDate.now()
        // （如 05.6），取消记录的 finishedChangedAt 是整秒（05.0）。旧实现用严格 `<=`
        // 判陈旧 → 同一秒内的取消被判「不更新」静默输掉。取消侧整秒不早于即赢。
        val finishStamp = refSeconds("2026-12-12T10:00:05Z") + 0.6
        val finished = serverBook(
            "s", "/s.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:04Z",
            isFinished = true,
        ).copy(progressBeforeFinish = 0.42, currentPage = 100, finishedUpdatedAt = finishStamp)
        val cancel = BookRecord(
            bookKey = "k", relativePath = "/s.epub", title = "s",
            progress = 0.3, page = 30,
            updatedAt = "2026-12-12T10:00:06Z",
            finishedChangedAt = "2026-12-12T10:00:05Z",
            cancelled = true,
        )

        val after = shelfBookAfterRecord(finished, cancel)

        assertFalse("同一整秒的取消必须赢", after.isFinished)
        assertEquals(0.3, after.progress, 0.0)
        assertEquals("30%", after.progressText)
        assertEquals("同秒取消不把状态时间往回挪", finishStamp, after.finishedUpdatedAt!!, 0.0)

        // 同一份旧完成（100%）同秒到达侧必须判陈旧（整秒严格更晚才能反杀取消），
        // 否则同一份 1.0 记录每轮拉取都会重新反杀取消。
        val cancelled = finished.copy(isFinished = false, progress = 0.42, progressBeforeFinish = null)
        val sameSecondHundred = BookRecord(
            bookKey = "k", relativePath = "/s.epub", title = "s",
            progress = 1.0, page = 100,
            updatedAt = "2026-12-12T10:00:07Z",
            finishedChangedAt = "2026-12-12T10:00:05Z",
        )
        val afterHundred = shelfBookAfterRecord(cancelled, sameSecondHundred)
        assertFalse("同秒的 100% 记录不能反杀取消", afterHundred.isFinished)
        assertEquals(0.42, afterHundred.progress, 0.0)
    }

    @Test
    fun sameSecondCancelHomeEntryBeatsFinishedState() {
        // 同 P2-A 的 home 通道：完成状态 05.6（本机亚秒），取消条目 updatedAt=05:05（整秒）
        // —— 旧实现 stateStamp > knownState 为假，取消条目不生效，卡片一直显示已读完。
        val finishStamp = refSeconds("2026-12-12T10:00:05Z") + 0.6
        val finished = serverBook(
            "s", "/s.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:04Z",
            isFinished = true,
        ).copy(progressBeforeFinish = 0.42, finishedUpdatedAt = finishStamp)
        val cancel = entry(
            "/s.epub", progress = 0.42, lastOpened = "2026-12-12T10:00:06Z",
            updatedAt = "2026-12-12T10:00:05Z", isFinished = false,
        )

        val after = homeIndexBookAfter(finished, cancel)

        assertFalse("同一整秒的 home 取消条目必须生效", after.isFinished)
        assertEquals(0.42, after.progress, 0.0)
        assertEquals("42%", after.progressText)
        assertNull(after.progressBeforeFinish)

        // 反面：同秒的旧「已读完」条目仍不能反杀取消（完成侧必须严格更晚）。
        // lastOpened 用同刻（不晚于本机），避免位置块把 100% 条目进度写进来 ——
        // 这里只验证完成状态的同秒口径。
        val cancelled = finished.copy(isFinished = false, progress = 0.42, progressBeforeFinish = null)
        val sameSecondFinish = entry(
            "/s.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:04Z",
            updatedAt = "2026-12-12T10:00:05Z", isFinished = true,
        )
        val afterFinish = homeIndexBookAfter(cancelled, sameSecondFinish)
        assertFalse("同秒的旧完成条目不能把取消翻回已读完", afterFinish.isFinished)
        assertEquals(0.42, afterFinish.progress, 0.0)
    }

    @Test
    fun staleSameSecondFinishedHomeEntryWithNewerLastOpenedDoesNotRevertCancel() {
        // P1-1：本机已取消（进度 0.42 或无快照恢复 0），home 里同秒旧 100% 条目的
        // lastOpened 更晚。状态块正确判它陈旧，但位置块曾先把 progress 写成 1.0，
        // 随后 normalizedFinished / progressText 又把卡片显示成「已读完」。
        val finishStamp = refSeconds("2026-12-12T10:00:05Z") + 0.6
        val cancelled = serverBook(
            "s", "/s.epub", progress = 0.42, lastOpened = "2026-12-12T10:00:04Z",
            isFinished = false,
        ).copy(progressBeforeFinish = null, finishedUpdatedAt = finishStamp)
        val staleFinish = entry(
            "/s.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:06Z",
            updatedAt = "2026-12-12T10:00:05Z", isFinished = true,
        )

        val after = homeIndexBookAfter(cancelled, staleFinish)

        assertFalse("同秒旧完成条目不能把取消翻回已读完", after.isFinished)
        assertEquals("陈旧完成条目的进度不能覆盖取消后的位置", 0.42, after.progress, 0.0)
        assertEquals("42%", after.progressText)
        assertEquals(
            "陈旧完成条目仍可推进最近打开时间",
            refSeconds("2026-12-12T10:00:06Z"), after.lastOpened!!, 0.0,
        )
        assertEquals("状态时间不能被陈旧条目改写", finishStamp, after.finishedUpdatedAt!!, 0.0)

        // 从 100% 取消且无有效快照 → 恢复 0：同样不能被旧 100% 条目写回 1.0。
        val restoredZero = cancelled.copy(progress = 0.0)
        val afterZero = homeIndexBookAfter(restoredZero, staleFinish)
        assertFalse("恢复 0 的取消不能被旧 100% 条目翻回已读完", afterZero.isFinished)
        assertEquals("恢复 0 的取消进度不能被写成 100%", 0.0, afterZero.progress, 0.0)
    }

    @Test
    fun cancelRecordWithFullProgressStaysUnfinished() {
        // P2-1（对齐 iOS `LibraryStore.swift:805` 的 `!recordCancelled`）：异常输入
        // `cancelled=true` 且 `progress=1.0` 时，完成归一不得再把它翻回「已读完」。
        val fresh = serverBook("c", "/c.epub", progress = 0.5, lastOpened = "2026-12-12T09:00:00Z")
        val cancelAtFull = BookRecord(
            bookKey = "k", relativePath = "/c.epub", title = "c",
            progress = 1.0, page = 100,
            updatedAt = "2026-12-12T10:00:06Z",
            finishedChangedAt = "2026-12-12T10:00:05Z",
            cancelled = true,
        )

        val after = shelfBookAfterRecord(fresh, cancelAtFull)

        assertFalse("取消事实 + progress=1.0 不能被完成归一翻回已读完", after.isFinished)
        assertTrue("取消事实 + progress=1.0 必须恢复 <1 进度", after.progress < 1.0)
        assertEquals("无有效快照时回退到取消前进度", 0.5, after.progress, 0.0)
        assertFalse("取消事实不能被 isFinishedResolved 判成已读完", after.isFinishedResolved)
        assertNotEquals("取消事实的进度文案不能是已读完", "已读完", after.progressText)
        assertFalse(
            "载入归一后也不能翻回已读完",
            normalizeShelfFinished(listOf(after))[0].isFinished,
        )

        // 本机已有更早状态时间（已知状态非空）同样不能被这条取消记录翻成已读完。
        val earlierState = fresh.copy(finishedUpdatedAt = refSeconds("2026-12-12T10:00:02Z"))
        val afterKnown = shelfBookAfterRecord(earlierState, cancelAtFull)
        assertFalse("已知更早状态时取消记录仍必须保持未完成", afterKnown.isFinished)
        assertTrue("已知更早状态时必须恢复 <1 进度", afterKnown.progress < 1.0)
        assertFalse("已知更早状态时不能被 isFinishedResolved 判成已读完", afterKnown.isFinishedResolved)
        assertNotEquals("已知更早状态时进度文案不能是已读完", "已读完", afterKnown.progressText)
        assertFalse(
            "已知更早状态时载入归一后也不能翻回已读完",
            normalizeShelfFinished(listOf(afterKnown))[0].isFinished,
        )

        // 取消前本身就是 100% 且没有有效快照 / <1 回退值 → 恢复 0，而不是留在 1.0。
        val fullBook = serverBook("c2", "/c2.epub", progress = 1.0, lastOpened = "2026-12-12T09:00:00Z")
        val afterFull = shelfBookAfterRecord(fullBook, cancelAtFull)
        assertFalse(afterFull.isFinished)
        assertEquals("无合法 <1 位置时取消恢复 0", 0.0, afterFull.progress, 0.0)
        assertFalse(afterFull.isFinishedResolved)
        assertNotEquals("已读完", afterFull.progressText)
        assertFalse(normalizeShelfFinished(listOf(afterFull))[0].isFinished)
    }

    @Test
    fun combinedHomeIndexWithCancelAndStaleFullProgressStaysUnfinishedOnFreshDevice() {
        // P2-1：取消条目（updatedAt 同秒、progress 0.42）与陈旧完成条目（lastOpened
        // 更晚、progress 1.0）合并时，状态取取消，但位置块曾把 1.0 进度拼进来。
        // 全新设备（knownState=-inf）应用合并结果后会重新归一成「已读完」。
        val cancelEntry = entry(
            "/s.epub", progress = 0.42, lastOpened = "2026-12-12T10:00:04Z",
            updatedAt = "2026-12-12T10:00:05Z", isFinished = false,
        )
        val staleFinish = entry(
            "/s.epub", progress = 1.0, lastOpened = "2026-12-12T10:00:06Z",
            updatedAt = "2026-12-12T10:00:05Z", isFinished = true,
        )
        val merged = HomeIndex.merged(
            HomeIndex(1, listOf(cancelEntry), "a"),
            HomeIndex(1, listOf(staleFinish), "b"),
        ).books.single()
        val mergedReverse = HomeIndex.merged(
            HomeIndex(1, listOf(staleFinish), "b"),
            HomeIndex(1, listOf(cancelEntry), "a"),
        ).books.single()

        assertFalse("合并状态必须是取消", merged.isFinished)
        assertTrue("陈旧完成条目的 1.0 进度不能拼进合并结果", merged.progress < 1.0)
        assertEquals("取消条目的进度应保留", 0.42, merged.progress, 0.0)
        assertEquals("合并结果与参数顺序无关", merged.progress, mergedReverse.progress, 0.0)
        assertEquals(merged.isFinished, mergedReverse.isFinished)
        assertEquals("2026-12-12T10:00:06Z", merged.lastOpened)
        assertEquals("2026-12-12T10:00:05Z", merged.updatedAt)

        // 全新设备（没有本机状态时间）应用合并结果后仍必须是未读完。
        val freshBook = serverBook("s", "/s.epub", progress = 0.0, lastOpened = null)
        val applied = homeIndexBookAfter(freshBook, merged)
        assertFalse("全新设备应用合并结果后仍为未读完", applied.isFinished)
        assertFalse("全新设备不能显示已读完徽标", applied.isFinishedResolved)
        assertEquals("42%", applied.progressText)
        assertTrue("应用后进度必须 <1", applied.progress < 1.0)
    }
}
