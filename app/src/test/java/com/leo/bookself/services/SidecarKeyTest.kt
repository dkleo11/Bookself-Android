package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Sidecar file naming contract: `<folder>/.bookself/records/<bookKey>.json`
 * where bookKey = first 24 lowercase hex chars of SHA-256(trimmed relative path).
 * iOS derives the key from the leading-slash-normalized path, so both platforms
 * must land on the same file for the same book.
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
    fun keyMatchesIndependentSha256Prefix() {
        val cases = listOf("/书.epub", "/Books/2026/小说.pdf", "/dir with space/a.epub")
        for (path in cases) {
            assertEquals(
                "bookKey($path)",
                sha256Hex(path.trim()).take(24),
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
    fun leadingSlashChangesTheKey() {
        // P0 regression guard: iOS always hashes the leading "/" path. If
        // Android ever strips it, records for share-root books land in a
        // different file than iOS reads.
        assertNotEquals(key("/书.epub"), key("书.epub"))
        assertNotEquals(key("/Books/a.epub"), key("Books/a.epub"))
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
}
