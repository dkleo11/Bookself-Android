package com.leo.bookself.services

import com.leo.bookself.data.serverIdentityFor
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.ServerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读记录的服务器路由（P2-7）：侧车写在**书所属 profile**，不是当前选中的服务器。
 *
 * 以前 `RecordRouter.sidecar()` 永远用 `settingsStore.settings`：切到 B 服务器后
 * 打开 A 服务器的书，进度会被写进 B 的 `<图书文件夹>/.bookself/records/`——同一本书
 * 在 A 里的记录反而丢更新。判据必须是书自己的 `remoteShelfIdentity`，而它正是书 id
 * 与侧车 key 派生用的同一个身份，所以修法不触碰跨端契约（key 仍只由 remotePath 派生）。
 */
class RecordRouterProfileTest {

    private fun profile(id: String, host: String, folder: String = "library") = ServerSettings(
        profileID = id,
        name = id,
        host = host,
        port = 445,
        share = "Books",
        username = "leo",
        folderPath = folder,
    )

    private fun serverBook(identity: String?, path: String = "/novel.epub"): Book = Book(
        id = Book.stableRemoteID("${identity ?: "legacy"}\u0000$path"),
        title = "Novel",
        format = BookFormat.epub,
        remotePath = path,
        origin = BookOrigin.server,
        remoteShelfIdentity = identity,
    )

    @Test
    fun bookRoutesToItsOwnProfileInsteadOfTheActiveOne() {
        val serverA = profile("A", "nas-a.local")
        val serverB = profile("B", "nas-b.local")
        val book = serverBook(serverIdentityFor(serverA))

        // 当前选中 B，书属于 A：必须回路 A 的那套配置。
        val routed = profileForBook(book, listOf(serverA, serverB), active = serverB)

        assertSame(serverA, routed)
    }

    @Test
    fun sameHostButDifferentFolderIsADifferentProfile() {
        val library = profile("lib", "nas.local", folder = "library")
        val comics = profile("comics", "nas.local", folder = "comics")
        val book = serverBook(serverIdentityFor(comics))

        // 身份包含目录：同主机不同目录是两套独立记录空间，不能被当成同一台服务器。
        val routed = profileForBook(book, listOf(library, comics), active = library)

        assertSame(comics, routed)
    }

    @Test
    fun legacyBookWithoutIdentityKeepsUsingTheActiveProfile() {
        // 升级到多服务器之前写入的书没有 remoteShelfIdentity：那时只有一台服务器。
        val active = profile("only", "nas.local")
        val book = serverBook(identity = null)

        assertEquals(active, profileForBook(book, listOf(active), active))
    }

    @Test
    fun unknownOrDeletedProfileFallsBackToTheActiveProfile() {
        val active = profile("active", "nas.local")
        val book = serverBook(identity = "smb://gone.local:445/Books/library")

        // 书属于已删除的 profile：不能凭空造连接，退回当前配置（保存路径自带本机暂存兜底）。
        assertEquals(active, profileForBook(book, listOf(active), active))
    }

    @Test
    fun deletedProfileBlocksRemoteReadAndWriteEvenThoughRoutingFallsBack() {
        // profileForBook 的 active 回退只用于「老书 / 保存路径兜底」；真正读写远端前
        // 必须过 bookProfileExists：否则 active 服务器上同路径的侧车记录会被读给这本书。
        val active = profile("active", "nas.local")
        val book = serverBook(identity = "smb://gone.local:445/Books/library")

        assertEquals(false, bookProfileExists(book, listOf(active)))
        assertEquals("smb://gone.local:445/Books/library", book.remoteShelfIdentity)
    }

    @Test
    fun legacyBookWithoutIdentityMayUseTheActiveProfile() {
        // 升级前的书没有身份：那时只有一台服务器，active 就是它，读写都允许。
        val active = profile("only", "nas.local")
        assertTrue(bookProfileExists(serverBook(identity = null), listOf(active)))
    }

    @Test
    fun matchingIdentityAllowsRemoteAccess() {
        val serverA = profile("A", "nas-a.local")
        val serverB = profile("B", "nas-b.local")
        val book = serverBook(serverIdentityFor(serverA))

        assertTrue(bookProfileExists(book, listOf(serverA, serverB)))
        assertFalse(bookProfileExists(book, listOf(serverB)))
    }

    @Test
    fun routingIdentityIsTheSameContractAsBookIDAndSidecarKey() {
        val serverA = profile("A", "nas-a.local")
        val book = serverBook(serverIdentityFor(serverA))

        // 书 id 与侧车 key 只由（身份 + 相对路径）/ 相对路径派生 —— 路由修法不改这两者。
        assertEquals(serverIdentityFor(serverA), book.remoteShelfIdentity)
        assertEquals(
            Book.stableRemoteID("${serverIdentityFor(serverA)}\u0000/novel.epub"),
            book.id,
        )
        assertEquals(
            SidecarStore.bookKeyForRelativePath("/novel.epub"),
            SidecarStore.bookKeyForRelativePath(book.remotePath!!),
        )
    }
}
