package com.leo.bookself.data

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.LEGACY_PLACEHOLDER_AUTHOR
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 服务器书刷新时不再写死作者「家庭服务器」：新书先空、旧占位视为空，
 * 等后台 OPF 补全；已有真实作者原样保留。
 */
class ServerBookAuthorTest {

    @Test
    fun newServerBookGetsEmptyAuthor() {
        assertEquals("", serverBookAuthorForRefresh(null))
    }

    @Test
    fun legacyPlaceholderIsClearedInsteadOfRewritten() {
        val old = Book(
            title = "围城",
            author = LEGACY_PLACEHOLDER_AUTHOR,
            origin = BookOrigin.server,
            remotePath = "/小说/围城.epub",
        )
        assertEquals("", serverBookAuthorForRefresh(old))
    }

    @Test
    fun realAuthorSurvivesRefresh() {
        val old = Book(
            title = "围城",
            author = "钱钟书",
            origin = BookOrigin.server,
            remotePath = "/小说/围城.epub",
        )
        assertEquals("钱钟书", serverBookAuthorForRefresh(old))
    }
}
