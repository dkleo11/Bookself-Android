package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * iOS `Dictionary(_:uniquingKeysWith:)` parity: a duplicated `remotePath` in the
 * shelf must keep the first occurrence, never throw and never produce a second
 * server book with the same id from one entry.
 */
class MergeRemoteIndexTest {

    private fun book(title: String, remotePath: String, origin: BookOrigin = BookOrigin.server) =
        Book(title = title, remotePath = remotePath, origin = origin)

    @Test
    fun duplicateRemotePathKeepsFirstOccurrence() {
        val first = book("先出现", "/b.epub")
        val second = book("后出现", "/b.epub")

        val index = indexServerBooksByPath(listOf(first, second))

        assertEquals(1, index.size)
        assertEquals("先出现", index["/b.epub"]?.title)
    }

    @Test
    fun localBooksWithoutRemotePathAreSkipped() {
        val local = book("本机书", "/only-in-index.epub").copy(remotePath = null)
        val server = book("服务器书", "/server.epub")

        val index = indexServerBooksByPath(listOf(local, server))

        assertEquals(setOf("/server.epub"), index.keys)
    }

    @Test
    fun uniquePathsKeepTheirOwnBooks() {
        val a = book("A", "/a.epub")
        val b = book("B", "/b.epub")

        val index = indexServerBooksByPath(listOf(a, b))

        assertEquals("A", index["/a.epub"]?.title)
        assertEquals("B", index["/b.epub"]?.title)
    }
}
