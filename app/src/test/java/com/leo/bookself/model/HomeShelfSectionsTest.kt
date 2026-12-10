package com.leo.bookself.model

import com.leo.bookself.design.RefDate
import com.leo.bookself.services.HomeIndex
import com.leo.bookself.services.HomeIndexEntry
import com.leo.bookself.services.SidecarStore
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页数据源契约（对齐用户需求「首页显示的内容跟随所选择书库的服务器」）：
 *
 * - 三个服务器分区只由「当前激活服务器的 home.json 记录」派生：
 *   继续阅读 = 进度 > 0 且未读完；待读 = 进度 0 且未读完；已读完 = isFinished；
 * - 记录文件缺失（首次启动 / 离线且无镜像）→ 用书架快照回退，不假装没书；
 * - 离线镜像里有记录、书架快照的进度却是旧的 → 镜像记录获胜（继续阅读不丢书）；
 * - 切换激活服务器 → 三个服务器分区整组换成新服务器的一组，本机分区不变；
 * - 本机书永远不进服务器分区，单独「本机」分区；
 * - home.json 的旧路径写法（无前导 `/`）与书架的归一化路径能匹配；
 * - 服务器 home.json 里已删除书的残留条目不会出现在首页。
 */
class HomeShelfSectionsTest {

    private val identityA = "smb://nas-a:445/Books/library"
    private val identityB = "smb://nas-b:445/Books/comics"

    private fun refSeconds(iso: String): Double {
        val instant = Instant.parse(iso)
        return instant.epochSecond + instant.nano / 1_000_000_000.0 - RefDate.toMillis(0.0) / 1000.0
    }

    private fun serverBook(
        id: String,
        path: String,
        identity: String = identityA,
        progress: Double = 0.0,
        lastOpened: String? = null,
        isFinished: Boolean = false,
        finishedAt: String? = null,
    ) = Book(
        id = id,
        title = "书-$id",
        format = BookFormat.epub,
        remotePath = path,
        remoteShelfIdentity = identity,
        progress = progress,
        lastOpened = lastOpened?.let(::refSeconds),
        isFinished = isFinished,
        finishedUpdatedAt = finishedAt?.let(::refSeconds),
        origin = BookOrigin.server,
        dateAdded = 0.0,
    )

    private fun localBook(id: String, progress: Double = 0.0) = Book(
        id = id,
        title = "本机-$id",
        format = BookFormat.epub,
        fileName = "$id.epub",
        progress = progress,
        origin = BookOrigin.local,
        dateAdded = 0.0,
    )

    private fun entry(
        path: String,
        progress: Double = 0.0,
        lastOpened: String = "2026-01-01T10:00:00Z",
        updatedAt: String = lastOpened,
        isFinished: Boolean = false,
        title: String = "书",
    ) = HomeIndexEntry(
        bookKey = SidecarStore.bookKeyForRelativePath(path),
        relativePath = path,
        title = title,
        lastOpened = lastOpened,
        progress = progress,
        updatedAt = updatedAt,
        deviceName = "device",
        isFinished = isFinished,
    )

    private fun index(vararg entries: HomeIndexEntry) = HomeIndex(1, entries.toList(), "2026-01-02T00:00:00Z")

    // MARK: - 三个分区由 home.json 派生

    @Test
    fun sectionsAreDerivedFromHomeRecord() {
        val read = serverBook("read", "/读完一半.epub", progress = 0.0) // 书架快照是旧的
        val unread = serverBook("unread", "/从未打开.epub")
        val done = serverBook("done", "/已读完.epub", isFinished = false)

        val sections = homeShelfSections(
            serverBooks = listOf(read, unread, done),
            homeIndex = index(
                entry("/读完一半.epub", progress = 0.4, lastOpened = "2026-01-01T10:00:00Z"),
                entry("/已读完.epub", progress = 1.0, lastOpened = "2026-01-01T09:00:00Z",
                    updatedAt = "2026-01-01T11:00:00Z", isFinished = true),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("read"), sections.continueReading.map { it.id })
        assertEquals(listOf("unread"), sections.wantToRead.map { it.id })
        assertEquals(listOf("done"), sections.finished.map { it.id })
    }

    @Test
    fun continueReadingSortsByHomeLastOpened() {
        val older = serverBook("older", "/旧.epub")
        val newer = serverBook("newer", "/新.epub")

        val sections = homeShelfSections(
            serverBooks = listOf(older, newer),
            homeIndex = index(
                entry("/旧.epub", progress = 0.3, lastOpened = "2026-01-01T08:00:00Z"),
                entry("/新.epub", progress = 0.5, lastOpened = "2026-01-01T12:00:00Z"),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("newer", "older"), sections.continueReading.map { it.id })
    }

    @Test
    fun finishedSortsByStateTimestamp() {
        val old = serverBook("old", "/先完成.epub")
        val recent = serverBook("recent", "/后完成.epub")

        val sections = homeShelfSections(
            serverBooks = listOf(old, recent),
            homeIndex = index(
                entry("/先完成.epub", progress = 1.0, lastOpened = "2026-01-01T08:00:00Z",
                    updatedAt = "2026-01-01T09:00:00Z", isFinished = true),
                entry("/后完成.epub", progress = 1.0, lastOpened = "2026-01-01T07:00:00Z",
                    updatedAt = "2026-01-01T13:00:00Z", isFinished = true),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("recent", "old"), sections.finished.map { it.id })
    }

    @Test
    fun finishedEntryWithoutLastOpenedStillShowsInFinished() {
        // 从未打开、只在书库页标记「已读完」的书：home.json 里 lastOpened 为空。
        val done = serverBook("done", "/直接标记.epub", isFinished = true, finishedAt = "2026-01-01T11:00:00Z")

        val sections = homeShelfSections(
            serverBooks = listOf(done),
            homeIndex = index(
                entry("/直接标记.epub", progress = 1.0, lastOpened = "",
                    updatedAt = "2026-01-01T11:00:00Z", isFinished = true),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("done"), sections.finished.map { it.id })
        assertTrue(sections.continueReading.isEmpty())
        assertTrue(sections.wantToRead.isEmpty())
    }

    @Test
    fun bookWithoutEntryIsTreatedAsNeverOpenedEvenIfShelfSnapshotHasProgress() {
        val stale = serverBook("stale", "/旧进度.epub", progress = 0.7, lastOpened = "2026-01-01T06:00:00Z")

        val sections = homeShelfSections(
            serverBooks = listOf(stale),
            homeIndex = index(entry("/别的书.epub")),
            localBooks = emptyList(),
        )

        assertEquals(listOf("stale"), sections.wantToRead.map { it.id })
        assertTrue(sections.continueReading.isEmpty())
    }

    // MARK: - home.json 缺失 / 离线镜像回退

    @Test
    fun nullIndexFallsBackToShelfSnapshotInsteadOfEmptyShelf() {
        val reading = serverBook("reading", "/在读.epub", progress = 0.4, lastOpened = "2026-01-01T10:00:00Z")
        val want = serverBook("want", "/想读.epub")
        val done = serverBook("done", "/已读.epub", progress = 1.0, isFinished = true,
            finishedAt = "2026-01-01T11:00:00Z")

        val sections = homeShelfSections(listOf(reading, want, done), null, emptyList())

        assertEquals(listOf("reading"), sections.continueReading.map { it.id })
        assertEquals(listOf("want"), sections.wantToRead.map { it.id })
        assertEquals(listOf("done"), sections.finished.map { it.id })
        assertFalse(sections.isEmpty)
    }

    @Test
    fun offlineMirrorRestoresReadingStateWhenShelfSnapshotIsStale() {
        // 断网重启：library.json 里的进度还是 0（没来得及回写），离线镜像已有 0.55。
        val book = serverBook("book", "/书.epub", progress = 0.0)

        val sections = homeShelfSections(
            serverBooks = listOf(book),
            homeIndex = index(
                entry("/书.epub", progress = 0.55, lastOpened = "2026-01-01T10:00:00Z"),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("book"), sections.continueReading.map { it.id })
        assertTrue(sections.wantToRead.isEmpty())
    }

    @Test
    fun legacyEntryPathWithoutLeadingSlashMatchesNormalizedShelfPath() {
        val book = serverBook("book", "/子目录/书.epub", progress = 0.0)

        val sections = homeShelfSections(
            serverBooks = listOf(book),
            homeIndex = index(
                entry("子目录\\书.epub", progress = 0.6),
            ),
            localBooks = emptyList(),
        )

        assertEquals(listOf("book"), sections.continueReading.map { it.id })
    }

    @Test
    fun staleEntryForBookNoLongerOnShelfIsIgnored() {
        val present = serverBook("present", "/还在.epub")

        val sections = homeShelfSections(
            serverBooks = listOf(present),
            homeIndex = index(
                entry("/还在.epub", progress = 0.2),
                entry("/已删除.epub", progress = 0.9, isFinished = true),
            ),
            localBooks = emptyList(),
        )

        assertTrue(sections.finished.isEmpty())
        assertEquals(listOf("present"), sections.continueReading.map { it.id })
    }

    // MARK: - 切换服务器整组变化 + 本机分区

    @Test
    fun switchingServersRegroupsEverySectionButKeepsLocalShelf() {
        val aReading = serverBook("a-reading", "/A在读.epub", identity = identityA, progress = 0.3)
        val aDone = serverBook("a-done", "/A读完.epub", identity = identityA, isFinished = true)
        val bWant = serverBook("b-want", "/B想读.epub", identity = identityB)
        val bReading = serverBook("b-reading", "/B在读.epub", identity = identityB, progress = 0.6, lastOpened = "2026-01-01T12:00:00Z")
        val local = localBook("local", progress = 0.8)

        val indexA = index(
            entry("/A在读.epub", progress = 0.3, lastOpened = "2026-01-01T10:00:00Z"),
            entry("/A读完.epub", progress = 1.0, isFinished = true, updatedAt = "2026-01-01T11:00:00Z"),
        )
        val indexB = index(
            entry("/B在读.epub", progress = 0.6, lastOpened = "2026-01-01T12:00:00Z"),
        )

        // 服务器 A：继续阅读 A在读、已读完 A读完；本机只在本机分区。
        val onA = homeShelfSections(
            serverBooks = listOf(aReading, aDone),
            homeIndex = indexA,
            localBooks = listOf(local),
        )
        // 服务器 B：三个服务器分区整组换掉，A 的书一本都不出现。
        val onB = homeShelfSections(
            serverBooks = listOf(bWant, bReading),
            homeIndex = indexB,
            localBooks = listOf(local),
        )

        assertEquals(listOf("a-reading"), onA.continueReading.map { it.id })
        assertTrue(onA.wantToRead.isEmpty())
        assertEquals(listOf("a-done"), onA.finished.map { it.id })

        assertEquals(listOf("b-reading"), onB.continueReading.map { it.id })
        assertEquals(listOf("b-want"), onB.wantToRead.map { it.id })
        assertTrue(onB.finished.isEmpty())

        // 整组变化：两台服务器的分区没有任何交集。
        val aIDs = onA.continueReading + onA.wantToRead + onA.finished
        val bIDs = onB.continueReading + onB.wantToRead + onB.finished
        assertTrue((aIDs.map { it.id }.toSet() intersect bIDs.map { it.id }.toSet()).isEmpty())

        // 本机书不随服务器切换：不进服务器分区，两个视图里都在「本机」。
        assertEquals(listOf("local"), onA.local.map { it.id })
        assertEquals(listOf("local"), onB.local.map { it.id })
        assertFalse(aIDs.any { it.id == "local" } || bIDs.any { it.id == "local" })
    }

    @Test
    fun localBooksNeverEnterServerSections() {
        val localReading = localBook("local", progress = 0.5)
        val serverWant = serverBook("server", "/服务器书.epub")

        val sections = homeShelfSections(listOf(serverWant), index(), listOf(localReading))

        assertEquals(listOf("server"), sections.wantToRead.map { it.id })
        assertTrue(sections.continueReading.isEmpty())
        assertEquals(listOf("local"), sections.local.map { it.id })
        assertFalse(sections.isEmpty)
    }
}
