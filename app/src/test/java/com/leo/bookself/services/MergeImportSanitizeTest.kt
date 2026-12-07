package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-18 contract: imported file names are cleaned like iOS `storableName`
 * (`/ \ :` → `-`, trimmed, base capped at 80 chars, extension kept), so a
 * display name containing a path separator can no longer break `File(...)`.
 */
class MergeImportSanitizeTest {

    @Test
    fun replacesPathSeparatorsAndColons() {
        assertEquals("a-b-c.epub", storableName("a/b\\c.epub"))
        assertEquals("a-b-c.epub", storableName("a:b:c.epub"))
    }

    @Test
    fun keepsExtension() {
        assertEquals("书.epub", storableName("书.epub"))
        assertEquals("书.pdf", storableName("书.pdf"))
    }

    @Test
    fun trimsWhitespace() {
        assertEquals("书.epub", storableName("  书.epub  "))
    }

    @Test
    fun emptyNameFallsBackToBook() {
        assertEquals("book", storableName(""))
        assertEquals("book", storableName("   "))
        // 只含分隔符时与 iOS 一致：替换成 "-" 后不再是空串。
        assertEquals("---", storableName("///"))
    }

    @Test
    fun capsBaseAt80CharactersButKeepsExtension() {
        val longBase = "a".repeat(120)
        val result = storableName("$longBase.epub")

        assertEquals(80 + ".epub".length, result.length)
        assertEquals("a".repeat(80) + ".epub", result)
    }

    @Test
    fun nameWithoutExtensionIsKept() {
        assertEquals("书", storableName("书"))
    }

    @Test
    fun sanitizedNamesNeverContainPathSeparators() {
        val cases = listOf(
            "/root/书.epub",
            "C:\\Users\\leo\\书.pdf",
            "a:b:c.epub",
            "..\\..\\逃逸.epub",
        )
        for (name in cases) {
            val cleaned = storableName(name)
            assertFalse("'$cleaned' still has a slash", cleaned.contains('/'))
            assertFalse("'$cleaned' still has a backslash", cleaned.contains('\\'))
            assertFalse("'$cleaned' still has a colon", cleaned.contains(':'))
            assertTrue("extension lost for '$name'", cleaned.endsWith(".epub") || cleaned.endsWith(".pdf"))
        }
    }
}
