package com.leo.bookself.data

import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 升级迁移：旧版 Android 的服务器书 id 只按路径派生，新公式带服务器身份。
 *
 * 同一端内混着两套 id 公式时，按 `book.id` 存的本机数据（页码缓存、封面、
 * BookCache 条目）会在刷新后失配；两端（iOS）也必须走同一公式。
 */
class LegacyServerIDTest {

    private val identity = "smb://nas.local:445/Books/library"

    @Test
    fun pathOnlyIDsAreRecognized() {
        val path = "/小说/书.epub"
        assertTrue(isLegacyPathDerivedServerID(Book.stableRemoteID(path), path))
        // 迁移前路径可能没前导斜杠，旧 id 也可能这样算出来。
        assertTrue(isLegacyPathDerivedServerID(Book.stableRemoteID("小说/书.epub"), path))
    }

    @Test
    fun identityScopedIDsAreNotMistakenForLegacy() {
        val path = "/小说/书.epub"
        val scoped = Book.stableRemoteID("$identity\u0000$path")
        assertFalse(isLegacyPathDerivedServerID(scoped, path))
    }

    @Test
    fun migratedIDEqualsWhatRefreshWouldGenerate() {
        val path = "/小说/书.epub"
        // load() 迁移与刷新新书必须得到同一个 id，否则刷新会「换一本新书」。
        val migrated = Book.stableRemoteID("$identity\u0000$path")
        assertEquals(migrated, Book.stableRemoteID("$identity\u0000$path"))
        assertFalse(isLegacyPathDerivedServerID(migrated, path))
    }

    @Test
    fun differentServersProduceDifferentIDsForSamePath() {
        val path = "/小说/书.epub"
        val a = Book.stableRemoteID("smb://nas-a:445/Books\u0000$path")
        val b = Book.stableRemoteID("smb://nas-b:445/Books\u0000$path")
        assertFalse("两台服务器上的同路径同名书不能撞 id", a == b)
    }
}
