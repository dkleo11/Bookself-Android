package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/**
 * Cross-platform identity contract: book ids must be exactly the first 16 bytes
 * of a SHA-256 digest rendered as a UUID, so iOS and Android agree on
 * library.json / cache keys.
 */
class BookIdentityTest {

    /** Expected UUID derived independently of the production implementation. */
    private fun expectedUuid(digestInput: String): UUID {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(digestInput.toByteArray(Charsets.UTF_8))
        val buffer = ByteBuffer.wrap(digest)
        return UUID(buffer.long, buffer.long)
    }

    private fun expectedLocalID(fileName: String, byteCount: Long): UUID =
        expectedUuid("local|$fileName|$byteCount")

    private fun assertCanonicalUuid(value: String) {
        assertEquals("UUID string must be canonical 36-char form", 36, value.length)
        // Throws IllegalArgumentException if formatting is malformed.
        UUID.fromString(value)
    }

    @Test
    fun localFileID_isStableForSameInput() {
        val first = Book.localFileID("书.epub", 4096L)
        val second = Book.localFileID("书.epub", 4096L)
        assertEquals(first, second)
        assertEquals(first, Book.localFileID("书.epub", 4096L))
        assertCanonicalUuid(first)
    }

    @Test
    fun localFileID_differsForDifferentInputs() {
        val base = Book.localFileID("书.epub", 4096L)
        assertNotEquals(base, Book.localFileID("另一本.epub", 4096L))
        assertNotEquals(base, Book.localFileID("书.epub", 4097L))
        assertNotEquals(base, Book.localFileID("书.pdf", 4096L))
    }

    @Test
    fun localFileID_matchesIndependentSha256Uuid() {
        val cases = listOf(
            "书.epub" to 0L,
            "书.epub" to 1L,
            "a b (1).epub" to 123456789L,
            "The Nightingale.pdf" to 987654321L,
            "📚.epub" to 42L,
        )
        for ((name, size) in cases) {
            val expected = expectedLocalID(name, size)
            val actual = Book.localFileID(name, size)
            assertEquals("localFileID($name, $size) string", expected.toString(), actual)
            assertEquals("localFileID($name, $size) UUID", expected, UUID.fromString(actual))
        }
    }

    @Test
    fun stableRemoteID_isStableForSamePath() {
        val first = Book.stableRemoteID("/书.epub")
        assertEquals(first, Book.stableRemoteID("/书.epub"))
        assertCanonicalUuid(first)
    }

    @Test
    fun stableRemoteID_matchesIndependentSha256Uuid() {
        val paths = listOf(
            "/书.epub",
            "/Books/2026/小说.pdf",
            "/dir with space/a.epub",
            "/📚/book.epub",
        )
        for (path in paths) {
            val expected = expectedUuid(path)
            val actual = Book.stableRemoteID(path)
            assertEquals("stableRemoteID($path) string", expected.toString(), actual)
            assertEquals("stableRemoteID($path) UUID", expected, UUID.fromString(actual))
        }
    }

    @Test
    fun stableRemoteID_keepsLeadingSlashSignificant() {
        // Both platforms normalize SMB paths with a leading "/"; dropping it
        // would silently split records for books at the share root.
        assertNotEquals(
            Book.stableRemoteID("/书.epub"),
            Book.stableRemoteID("书.epub"),
        )
    }

    @Test
    fun localAndRemoteIDsUseDifferentDomains() {
        assertNotEquals(
            Book.localFileID("书.epub", 0L),
            Book.stableRemoteID("/书.epub"),
        )
    }

    @Test
    fun remoteIDIgnoresWhitespaceOnlyIfPathDoes() {
        // stableRemoteID hashes the path verbatim (iOS parity); it must not trim.
        assertNotEquals(
            Book.stableRemoteID(" /书.epub "),
            Book.stableRemoteID("/书.epub"),
        )
        assertTrue(Book.stableRemoteID("/书.epub").isNotEmpty())
    }
}
