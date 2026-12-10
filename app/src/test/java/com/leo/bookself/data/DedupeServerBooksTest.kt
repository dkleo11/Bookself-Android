package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 升级迁移的归并契约：同一 (服务器身份, remotePath) 只允许一条书架记录。
 *
 * 旧版本可能把 `x.epub` 与 `/x.epub` 各写过一次；路径归一化后两条 id 相同，
 * LazyColumn 的 key 重复会崩、`update(book)` 也只改第一条。
 */
class DedupeServerBooksTest {

    private fun serverBook(
        id: String,
        path: String,
        identity: String? = "smb://nas:445/Books/library",
        lastOpened: Double? = null,
        progress: Double = 0.0,
        currentPage: Int = 0,
        pageCount: Int = 0,
        isFinished: Boolean = false,
        coverName: String? = null,
    ) = Book(
        id = id,
        title = "书",
        format = BookFormat.epub,
        remotePath = path,
        remoteShelfIdentity = identity,
        lastOpened = lastOpened,
        progress = progress,
        currentPage = currentPage,
        pageCount = pageCount,
        isFinished = isFinished,
        coverName = coverName,
        origin = BookOrigin.server,
        dateAdded = 0.0,
    )

    @Test
    fun duplicatePathsCollapseIntoOneEntry() {
        val older = serverBook("id-old", "/书.epub", lastOpened = 100.0, progress = 0.3)
        val newer = serverBook("id-new", "/书.epub", lastOpened = 200.0, progress = 0.6)

        val deduped = dedupeServerBooks(listOf(older, newer), "smb://nas:445/Books/library")

        assertEquals(1, deduped.size)
        assertEquals("id-new", deduped.single().id)
        assertEquals(0.6, deduped.single().progress, 1e-9)
    }

    @Test
    fun newerEntryWithoutProgressInheritsTheOlderProgress() {
        val read = serverBook("id-old", "/书.epub", lastOpened = 100.0, progress = 0.4, currentPage = 7, pageCount = 20)
        val justOpened = serverBook("id-new", "/书.epub", lastOpened = 200.0, progress = 0.0)
        val deduped = dedupeServerBooks(listOf(read, justOpened), null)

        assertEquals(1, deduped.size)
        assertEquals(0.4, deduped.single().progress, 1e-9)
        assertEquals(7, deduped.single().currentPage)
        assertEquals(20, deduped.single().pageCount)
    }

    @Test
    fun finishedFlagIsOrAcrossBothCopies() {
        val finished = serverBook("id-old", "/书.epub", lastOpened = 100.0, isFinished = true)
        val unfinished = serverBook("id-new", "/书.epub", lastOpened = 200.0, isFinished = false)

        val deduped = dedupeServerBooks(listOf(finished, unfinished), null)

        assertTrue("任一条标记过已读完就不能退回未读", deduped.single().isFinished)
    }

    @Test
    fun localBooksAreNeverMergedAway() {
        val localA = Book(id = "l1", title = "A", format = BookFormat.epub, fileName = "a.epub")
        val localB = Book(id = "l2", title = "B", format = BookFormat.epub, fileName = "b.epub")

        val deduped = dedupeServerBooks(listOf(localA, localB), null)

        assertEquals(setOf("l1", "l2"), deduped.map { it.id }.toSet())
    }

    @Test
    fun differentPathsOrServersStaySeparate() {
        val a = serverBook("a", "/a.epub")
        val b = serverBook("b", "/b.epub")
        val otherServer = serverBook("c", "/a.epub", identity = "smb://other:445/Books")

        val deduped = dedupeServerBooks(listOf(a, b, otherServer), null)

        assertEquals(3, deduped.size)
    }

    @Test
    fun samePathOnTheSameServerCollapsesEvenWithDifferentIDs() {
        // 两条 id 不同（迁移前各自随机/旧公式派生），但身份 + 路径相同 → 归并。
        val one = serverBook("old", "/书.epub", lastOpened = 10.0)
        val two = serverBook("new", "/书.epub", lastOpened = 20.0)

        val deduped = dedupeServerBooks(listOf(one, two), null)

        assertEquals(1, deduped.size)
        assertEquals("new", deduped.single().id)
    }
}
