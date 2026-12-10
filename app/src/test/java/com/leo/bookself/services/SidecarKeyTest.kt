package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Sidecar file naming contract:
 * `<folder>/.bookself/records/<bookKey>.json`,
 * bookKey = first 24 lowercase hex chars of SHA-256(**SMB-normalized** relative path).
 *
 * iOS derives the key from the leading-slash-normalized path (see
 * `SidecarStore.bookKey(forRelativePath:)`), so both platforms must land on the
 * same file for the same book. `书.epub`, `/书.epub`, `/a//b.epub` all describe
 * the same file and MUST hash to the same key.
 */
class SidecarKeyTest {

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun key(path: String): String = SidecarStore.bookKeyForRelativePath(path)

    @Test
    fun keyIs24LowercaseHexCharacters() {
        val value = key("/书.epub")
        assertEquals(24, value.length)
        assertTrue("expected lowercase hex, got '$value'", value.matches(Regex("[0-9a-f]{24}")))
    }

    @Test
    fun keyMatchesIndependentSha256OfNormalizedPath() {
        val cases = listOf("/书.epub", "/Books/2026/小说.pdf", "/dir with space/a.epub")
        for (path in cases) {
            assertEquals(
                "bookKey($path)",
                sha256Hex(SmbClient.normalizePath(path)).take(24),
                key(path),
            )
        }
    }

    @Test
    fun keyIsStableAcrossCalls() {
        assertEquals(key("/书.epub"), key("/书.epub"))
        assertEquals(key("/Books/a.epub"), key("/Books/a.epub"))
    }

    @Test
    fun leadingSlashDoesNotSplitRecords() {
        // 跨端契约：iOS 总是哈希补过前导 `/` 的路径。Android 也必须补，
        // 否则共享根目录的书会在两端落到不同侧车文件。
        assertEquals("/书.epub", SmbClient.normalizePath("书.epub"))
        assertEquals(key("/书.epub"), key("书.epub"))
        assertEquals(key("/Books/a.epub"), key("Books/a.epub"))
        assertEquals(sha256Hex("/书.epub").take(24), key("书.epub"))
    }

    @Test
    fun redundantSlashesAndDotSegmentsAreNormalized() {
        assertEquals(key("/a/b.epub"), key("/a//b.epub"))
        assertEquals(key("/a/b.epub"), key("/a/./b.epub"))
        assertEquals(key("/b.epub"), key("/a/../b.epub"))
        assertEquals(key("/a/b.epub"), key("a\\b.epub"))
        assertEquals(key("/a/b.epub"), key("/a/b.epub/"))
    }

    @Test
    fun emptyPathStaysEmpty() {
        // 本机书的 relativePath 为空：不能折成 "/" 去和共享根目录撞 key。
        assertEquals(sha256Hex("").take(24), key(""))
        assertEquals(sha256Hex("").take(24), key("   "))
    }

    @Test
    fun whitespaceIsTrimmedBeforeHashing() {
        assertEquals(key("/书.epub"), key("  /书.epub \t\n"))
        assertEquals(key("/Books/a.epub"), key("\t/Books/a.epub  "))
    }

    @Test
    fun differentPathsProduceDifferentKeys() {
        assertNotEquals(key("/书.epub"), key("/另一本.epub"))
        assertNotEquals(key("/a/book.epub"), key("/b/book.epub"))
    }

    @Test
    fun legacyKeyIsKeptForUpgradeReadback() {
        // 旧公式只 trim。升级时用它回读旧文件，但不能再用它写新记录。
        assertEquals(sha256Hex("书.epub").take(24), SidecarStore.legacyBookKeyForRelativePath(" 书.epub "))
        assertNotEquals("老 key 必须与新公式区分", key("书.epub"), SidecarStore.legacyBookKeyForRelativePath("书.epub"))
        assertEquals(
            listOf(sha256Hex("/书.epub").take(24), sha256Hex("书.epub").take(24)),
            SidecarStore.legacyBookKeysForPath("/书.epub"),
        )
    }
}
