package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `SmbClient.normalizePath` must match iOS `SMBClient.normalizedPath` exactly:
 * backslashes become slashes, exactly one leading slash, `.`/`..`/duplicates
 * collapsed, no trailing slash. This is the input to stableRemoteID and the
 * sidecar bookKey, so a drift here splits records across platforms.
 */
class SmbPathTest {

    private fun normalized(raw: String): String = SmbClient.normalizePath(raw)

    @Test
    fun bareFileNameGetsLeadingSlash() {
        assertEquals("/book.epub", normalized("book.epub"))
        assertEquals("/书.epub", normalized("书.epub"))
    }

    @Test
    fun collapsesDuplicateAndDotSegments() {
        assertEquals("/a/c.epub", normalized("/a//b/../c.epub"))
        assertEquals("/a/b", normalized("/a/./b"))
        assertEquals("/a/b", normalized("a//b//"))
    }

    @Test
    fun backslashesBecomeSlashes() {
        assertEquals("/a/b.epub", normalized("""\a\b.epub"""))
        assertEquals("/a/b.epub", normalized("""\a\\b.epub"""))
    }

    @Test
    fun rootIsSingleSlash() {
        assertEquals("/", normalized("/"))
        assertEquals("/", normalized(""))
        assertEquals("/", normalized("   "))
        assertEquals("/", normalized("///"))
        assertEquals("/", normalized(".."))
    }

    @Test
    fun dotDotAtRootCannotEscape() {
        assertEquals("/a.epub", normalized("/../a.epub"))
        assertEquals("/", normalized("/a/.."))
    }

    @Test
    fun trailingSlashIsRemoved() {
        assertEquals("/a/b", normalized("/a/b/"))
        assertEquals("/a", normalized("/a/"))
        assertEquals("/book.epub", normalized("/book.epub/"))
    }

    @Test
    fun whitespaceIsTrimmed() {
        assertEquals("/a/b.epub", normalized("  /a/b.epub \n\t"))
    }

    @Test
    fun idempotentOnAlreadyNormalizedPaths() {
        val cases = listOf("/", "/a/b.epub", "/书/第一章.epub")
        for (path in cases) {
            assertEquals(path, normalized(normalized(path)))
        }
    }
}
