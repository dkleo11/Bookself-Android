package com.leo.bookself.model

import com.leo.bookself.data.serverIdentityFor
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 详情页「位置」一行：本机 →「本机」；服务器按 `remoteShelfIdentity` 找回
 * profile 显示名，找不到 →「服务器」；origin 缺失（来源未知）→「—」。
 */
class BookLocationNameTest {

    private fun profile(name: String = "家庭服务器", folder: String = "/"): ServerSettings =
        ServerSettings(
            profileID = "p1",
            name = name,
            host = "nas.local",
            share = "Books",
            username = "leo",
            folderPath = folder,
        )

    @Test
    fun localBookShowsLocalMachine() {
        val book = Book(title = "围城", origin = BookOrigin.local)
        assertEquals("本机", bookLocationName(book, emptyList()))
    }

    @Test
    fun serverBookMatchesProfileDisplayNameByIdentity() {
        val profile = profile("家庭服务器", "/library")
        val book = Book(
            title = "围城",
            origin = BookOrigin.server,
            remoteShelfIdentity = serverIdentityFor(profile),
        )
        assertEquals("家庭服务器", bookLocationName(book, listOf(profile)))
    }

    @Test
    fun serverBookFallsBackToGenericLabelWhenIdentityMatchesNoProfile() {
        val profile = profile("书房 NAS", "/library")
        val book = Book(
            title = "围城",
            origin = BookOrigin.server,
            remoteShelfIdentity = "smb://other-nas:445/Books/library",
        )
        assertEquals("服务器", bookLocationName(book, listOf(profile)))
    }

    @Test
    fun legacyServerBookWithoutIdentityShowsGenericLabel() {
        val book = Book(title = "围城", origin = BookOrigin.server)
        assertEquals("服务器", bookLocationName(book, listOf(profile())))
    }

    @Test
    fun blankIdentityIsTreatedAsUnknownServer() {
        val book = Book(
            title = "围城",
            origin = BookOrigin.server,
            remoteShelfIdentity = "   ",
        )
        assertEquals("服务器", bookLocationName(book, listOf(profile())))
    }

    @Test
    fun bookWithoutOriginShowsDashInsteadOfGuessing() {
        // 既没有 origin，也没有可用的服务器身份：位置未知，不猜「本机」。
        val book = Book(title = "来源未知")
        assertEquals("—", bookLocationName(book, listOf(profile())))
    }
}
