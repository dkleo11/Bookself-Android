package com.leo.bookself.services

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页记录里「已读完」状态的跨端契约（与 iOS `BookselfTests/HomeIndexSyncTests.swift`
 * 逐条对应）：
 *
 * - 旧 home.json（没有 `isFinished`）解码为未读完，新格式旧端也能忽略未知键；
 * - 冲突口径：`updatedAt` 更晚的完成状态获胜，时间相同未读完获胜（可以取消已读）；
 * - 普通翻页只刷新 `lastOpened`/`progress`，另一台设备更晚的完成状态及其
 *   `updatedAt` 必须保留；
 * - 最近阅读排序只看 `lastOpened`，与完成状态、`updatedAt` 无关。
 */
class HomeIndexSyncTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private fun entry(
        key: String = "k1",
        path: String = "/书.epub",
        lastOpened: String = "2026-01-01T10:00:00Z",
        updatedAt: String = lastOpened,
        progress: Double = 0.4,
        isFinished: Boolean = false,
    ) = HomeIndexEntry(
        bookKey = key,
        relativePath = path,
        title = "书",
        lastOpened = lastOpened,
        progress = progress,
        updatedAt = updatedAt,
        deviceName = "device",
        isFinished = isFinished,
    )

    // MARK: - 兼容格式

    @Test
    fun oldRecordWithoutIsFinishedDecodesAsUnfinished() {
        // 旧端（1.0）写出的真实形状：没有 isFinished 键，更新时间和打开时间相同。
        val oldJson = """
            {"version":1,"books":[{"bookKey":"k1","relativePath":"/书.epub","title":"书",
            "lastOpened":"2026-01-01T10:00:00Z","progress":0.4,
            "updatedAt":"2026-01-01T10:00:00Z","deviceName":"old"}],
            "updatedAt":"2026-01-01T10:00:00Z"}
        """.trimIndent()

        val index = json.decodeFromString(HomeIndex.serializer(), oldJson)

        assertEquals(1, index.books.size)
        val decoded = index.books.single()
        assertFalse(decoded.isFinished)
        assertEquals("2026-01-01T10:00:00Z", decoded.updatedAt)
        assertEquals(0.4, decoded.progress, 0.0)
    }

    @Test
    fun newRecordRoundTripsWithStableWireKeys() {
        val index = HomeIndex(
            1,
            listOf(
                entry(updatedAt = "2026-01-02T09:30:00Z", isFinished = true, progress = 1.0),
                entry(key = "k2", path = "/另一本.epub"),
            ),
            "2026-01-02T10:00:00Z",
        )

        val encoded = json.encodeToString(HomeIndex.serializer(), index)
        // 旧端按 key 名读取；新增字段名必须与 iOS JSON key 完全一致。
        assertTrue(encoded.contains("\"isFinished\":true"))
        assertTrue(encoded.contains("\"isFinished\":false"))
        assertTrue(encoded.contains("\"updatedAt\""))

        val decoded = json.decodeFromString(HomeIndex.serializer(), encoded)
        assertEquals(index, decoded)
    }

    @Test
    fun unknownKeysFromFutureClientsAreIgnored() {
        val futureJson = """
            {"version":1,"books":[{"bookKey":"k1","relativePath":"/书.epub","title":"书",
            "lastOpened":"2026-01-01T10:00:00Z","progress":0.4,"updatedAt":"2026-01-01T10:00:00Z",
            "deviceName":"d","isFinished":true,"finishedAt":"2026-01-01T11:00:00Z"}],
            "updatedAt":"2026-01-01T10:00:00Z"}
        """.trimIndent()

        val index = json.decodeFromString(HomeIndex.serializer(), futureJson)

        assertTrue(index.books.single().isFinished)
    }

    // MARK: - 完成状态冲突

    @Test
    fun newerStateWinsAcrossDevicesEvenWithOlderLastOpened() {
        // A 设备 11:00 标记已读完；B 设备 12:00 又打开过（lastOpened 更新）。
        val local = entry(lastOpened = "2026-01-01T10:00:00Z", updatedAt = "2026-01-01T11:00:00Z", isFinished = true, progress = 1.0)
        val remote = entry(lastOpened = "2026-01-01T12:00:00Z", updatedAt = "2026-01-01T11:00:00Z", isFinished = true, progress = 0.4)

        val merged = HomeIndex.merged(HomeIndex(1, listOf(local), "x"), HomeIndex(1, listOf(remote), "y"))

        val out = merged.books.single()
        assertTrue(out.isFinished)
        // 最近阅读位置来自更晚打开的那条，完成状态时间保留 11:00。
        assertEquals("2026-01-01T12:00:00Z", out.lastOpened)
        assertEquals("2026-01-01T11:00:00Z", out.updatedAt)
        assertEquals(0.4, out.progress, 0.0)
    }

    @Test
    fun newerUnfinishedStateCancelsFinishedOnOtherDevice() {
        val finishedEarlier = entry(updatedAt = "2026-01-01T11:00:00Z", isFinished = true, progress = 1.0)
        val cancelledLater = entry(updatedAt = "2026-01-01T13:00:00Z", isFinished = false, lastOpened = "2026-01-01T09:00:00Z", progress = 0.55)

        val merged = HomeIndex.merged(
            HomeIndex(1, listOf(finishedEarlier), "x"),
            HomeIndex(1, listOf(cancelledLater), "y"),
        )

        val out = merged.books.single()
        assertFalse(out.isFinished)
        assertEquals("2026-01-01T13:00:00Z", out.updatedAt)
        // 阅读位置仍取更晚打开的那条（11:00 那条没打开过，10:00 的 lastOpened 更新）。
        assertEquals("2026-01-01T10:00:00Z", out.lastOpened)
    }

    @Test
    fun sameStateTimestampPrefersUnfinished() {
        val finished = entry(updatedAt = "2026-01-01T11:00:00Z", isFinished = true)
        val unfinished = entry(updatedAt = "2026-01-01T11:00:00Z", isFinished = false)

        val out = HomeIndex.merged(
            HomeIndex(1, listOf(finished), "x"),
            HomeIndex(1, listOf(unfinished), "y"),
        ).books.single()

        assertFalse(out.isFinished)
        assertEquals("2026-01-01T11:00:00Z", out.updatedAt)
    }

    @Test
    fun pageTurnRefreshKeepsNewerFinishedStateAndItsTimestamp() {
        // 本机刚翻页：lastOpened 更晚，但完成状态与其时间都来自 10:00 的另一条。
        val pagedHere = entry(lastOpened = "2026-01-01T14:00:00Z", updatedAt = "2026-01-01T08:00:00Z", isFinished = false, progress = 0.7)
        val finishedThere = entry(lastOpened = "2026-01-01T09:00:00Z", updatedAt = "2026-01-01T10:00:00Z", isFinished = true, progress = 1.0)

        val out = HomeIndex.merged(
            HomeIndex(1, listOf(pagedHere), "x"),
            HomeIndex(1, listOf(finishedThere), "y"),
        ).books.single()

        assertTrue(out.isFinished)
        assertEquals("2026-01-01T10:00:00Z", out.updatedAt)
        assertEquals("2026-01-01T14:00:00Z", out.lastOpened)
        assertEquals(0.7, out.progress, 0.0)
    }

    @Test
    fun mergeIsCommutativeForFinishedState() {
        val a = entry(updatedAt = "2026-01-01T11:00:00Z", isFinished = true)
        val b = entry(updatedAt = "2026-01-01T13:00:00Z", isFinished = false)

        val forward = HomeIndex.merged(HomeIndex(1, listOf(a), "x"), HomeIndex(1, listOf(b), "y")).books.single()
        val backward = HomeIndex.merged(HomeIndex(1, listOf(b), "x"), HomeIndex(1, listOf(a), "y")).books.single()

        assertEquals(forward.isFinished, backward.isFinished)
        assertEquals(forward.updatedAt, backward.updatedAt)
        assertFalse(forward.isFinished)
    }

    // MARK: - 最近打开排序

    @Test
    fun recentOrderIgnoresFinishState() {
        val recentlyFinishedOldOpen = entry(
            key = "finished", lastOpened = "2026-01-01T08:00:00Z", updatedAt = "2026-01-01T16:00:00Z", isFinished = true,
        )
        val openedLater = entry(
            key = "opened", lastOpened = "2026-01-01T09:00:00Z", updatedAt = "2026-01-01T09:00:00Z",
        )

        val merged = HomeIndex.merged(
            HomeIndex(1, listOf(recentlyFinishedOldOpen), "x"),
            HomeIndex(1, listOf(openedLater), "y"),
        )

        assertEquals(listOf("opened", "finished"), merged.books.map { it.bookKey })
    }

    @Test
    fun progressIsClampedAndNegativeBecomesZeroBoundary() {
        val out = HomeIndex.merged(
            HomeIndex(1, listOf(entry(progress = 1.7)), "x"),
            HomeIndex(1, listOf(entry(progress = -0.5)), "y"),
        ).books.single()

        assertEquals(1.0, out.progress, 0.0)
    }

    @Test
    fun blankBookKeyAndNullIndexesAreIgnored() {
        val blank = entry(key = "")
        val merged = HomeIndex.merged(HomeIndex(1, listOf(blank), "x"), null)
        assertTrue(merged.books.isEmpty())

        val onlyRemote = HomeIndex.merged(null, HomeIndex(1, listOf(entry()), "y"))
        assertEquals("k1", onlyRemote.books.single().bookKey)
    }
}
