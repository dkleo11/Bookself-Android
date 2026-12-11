package com.leo.bookself.model

import com.leo.bookself.data.serverIdentityFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 作者栏「作者-来源」纯函数：服务器书不再只显示来源，也不把旧占位
 * 「家庭服务器」当作者；来源名按书的服务器身份匹配 profile。
 */
class AuthorLineTest {

    @Test
    fun authorAndSourceAreJoinedWithHyphen() {
        assertEquals("钱钟书-家庭服务器", authorLine("钱钟书", "家庭服务器"))
        assertEquals("钱钟书-本机", authorLine("钱钟书", "本机"))
        assertEquals("钱钟书-书房 NAS", authorLine("钱钟书", "书房 NAS"))
    }

    @Test
    fun emptyAuthorShowsSourceOnly() {
        // 不再出现「未知作者-服务器」；空作者时只显示来源。
        assertEquals("本机", authorLine("", "本机"))
        assertEquals("服务器", authorLine("   ", "服务器"))
        assertEquals("家庭服务器", authorLine("", "家庭服务器"))
    }

    @Test
    fun legacyPlaceholderIsNotShownAsAuthor() {
        // 旧数据里作者还是建书时写死的「家庭服务器」：不能拼成
        // 「家庭服务器-家庭服务器」，只显示来源。
        assertEquals("家庭服务器", authorLine(LEGACY_PLACEHOLDER_AUTHOR, "家庭服务器"))
        assertEquals("本机", authorLine(LEGACY_PLACEHOLDER_AUTHOR, "本机"))
    }

    @Test
    fun needsRealAuthorRecognisesBlankAndPlaceholder() {
        assertTrue(needsRealAuthor(""))
        assertTrue(needsRealAuthor("   "))
        assertTrue(needsRealAuthor(LEGACY_PLACEHOLDER_AUTHOR))
        assertFalse(needsRealAuthor("钱钟书"))
    }

    @Test
    fun localBookSourceIsLocalMachine() {
        val book = Book(title = "围城", origin = BookOrigin.local)
        assertEquals("本机", bookSourceName(book, emptyList()))
    }

    @Test
    fun serverBookSourceMatchesProfileByIdentity() {
        val profile = ServerSettings(
            profileID = "p1",
            name = "书房 NAS",
            host = "nas.local",
            share = "Books",
            username = "leo",
            folderPath = "/library",
        )
        val book = Book(
            title = "围城",
            origin = BookOrigin.server,
            remoteShelfIdentity = serverIdentityFor(profile),
        )
        assertEquals("书房 NAS", bookSourceName(book, listOf(profile)))
    }

    @Test
    fun serverBookFallsBackToGenericLabelWhenProfileIsUnknown() {
        val profile = ServerSettings(
            profileID = "p1",
            name = "书房 NAS",
            host = "nas.local",
            share = "Books",
            username = "leo",
            folderPath = "/library",
        )
        // 另一台服务器（或已被删除的 profile）：身份对不上 → 「服务器」。
        val book = Book(
            title = "围城",
            origin = BookOrigin.server,
            remoteShelfIdentity = "smb://other-nas:445/Books/library",
        )
        assertEquals("服务器", bookSourceName(book, listOf(profile)))

        // 旧数据完全没有身份 → 同样回退「服务器」，不误标成当前服务器。
        val legacy = Book(title = "围城", origin = BookOrigin.server)
        assertEquals("服务器", bookSourceName(legacy, listOf(profile)))
    }
}
