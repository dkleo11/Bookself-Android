package com.leo.bookself.services

import com.leo.bookself.model.Book
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `AND-P1-13` 回归：本机导入 id 必须带内容维度。
 *
 * 旧实现 `Book.localFileID(name, bytes)` 只看文件名 + 字节数；两本同名同字节数的不同书
 * 会算出同一个 id、同一个落盘文件名，后导入的把先导入的文件和元数据一起覆盖。
 */
class ImportIdentityTest {

    private fun tempDir(): File = Files.createTempDirectory("import-id").toFile().also { it.deleteOnExit() }

    private fun fileOf(dir: File, name: String, bytes: ByteArray): File =
        File(dir, name).apply { writeBytes(bytes) }

    /** 6000 字节：改尾部即改 hash，但字节数不变。 */
    private fun payload(tailByte: Byte): ByteArray = ByteArray(6000) { i ->
        if (i >= 5000) tailByte else (i % 251).toByte()
    }

    @Test
    fun sameNameSameSizeDifferentContentGetsDifferentID() {
        // 必须落在不同目录：同名同目录会互相覆盖，夹具就成了同一份文件。
        val a = fileOf(tempDir(), "book.epub", payload(0x11))
        val b = fileOf(tempDir(), "book.epub", payload(0x22))
        assertEquals("夹具必须同字节数，否则测不到这个 bug", a.length(), b.length())

        val idA = resolveImportID("book.epub", a.length(), contentFingerprint(a), null)
        val idB = resolveImportID("book.epub", b.length(), contentFingerprint(b), null)

        assertNotEquals("同名同字节数的不同书必须得到不同 id（AND-P1-13）", idA, idB)
        assertNotEquals(
            "新 id 不能等于旧公式的 id，否则仍然会互相覆盖",
            Book.localFileID("book.epub", a.length()),
            idA,
        )
        // 落盘文件名取 id 前 12 位，必须也不同，否则还是同一个文件。
        assertNotEquals(idA.take(12), idB.take(12))
    }

    @Test
    fun sameContentIsStableAcrossRepeatedImports() {
        val a = fileOf(tempDir(), "book.epub", payload(0x33))
        val b = fileOf(tempDir(), "book.epub", payload(0x33))

        val first = resolveImportID("book.epub", a.length(), contentFingerprint(a), null)
        val second = resolveImportID("book.epub", b.length(), contentFingerprint(b), null)

        assertEquals("同一份文件重导必须幂等（否则每次导入都多一条书）", first, second)
    }

    /** 老版本导入过的书：旧公式命名的文件内容与这次一致 → 复用旧 id，阅读记录不断。 */
    @Test
    fun legacyStoredFileWithSameContentKeepsOldID() {
        val dir = tempDir()
        val incoming = fileOf(dir, "book.epub", payload(0x44))
        val fingerprint = contentFingerprint(incoming)
        val legacyID = Book.localFileID("book.epub", incoming.length())

        val resolved = resolveImportID("book.epub", incoming.length(), fingerprint, fingerprint)

        assertEquals("内容相同的老文件必须复用旧 id（兼容升级前导入的书）", legacyID, resolved)
    }

    /** 旧公式命名的文件内容不同 → 不复用旧 id，避免把另一本书再覆盖一遍。 */
    @Test
    fun legacyStoredFileWithDifferentContentDoesNotReuseOldID() {
        val dir = tempDir()
        val incoming = fileOf(dir, "book.epub", payload(0x55))
        val legacyID = Book.localFileID("book.epub", incoming.length())

        val resolved = resolveImportID("book.epub", incoming.length(), contentFingerprint(incoming), "deadbeefdeadbeefdeadbeefdeadbeef")

        assertNotEquals("同名同大小但内容不同的老文件不能复用旧 id", legacyID, resolved)
    }

    /** 指纹读不出来（文件被清走 / 权限问题）→ 退回旧公式，而不是造一个新 id。 */
    @Test
    fun unreadableFileFallsBackToLegacyID() {
        val missing = File(tempDir(), "gone.epub")
        assertEquals("", contentFingerprint(missing))

        val resolved = resolveImportID("gone.epub", 1234L, "", null)
        assertEquals(Book.localFileID("gone.epub", 1234L), resolved)
    }

    /** 抽样口径：头部相同、只有中段不同的小文件（尾部同样不同）必须区分开。 */
    @Test
    fun fingerprintSamplesHeadAndTail() {
        val dir = tempDir()
        val a = fileOf(dir, "a.epub", payload(0x66))
        val b = fileOf(dir, "b.epub", payload(0x77))
        assertNotEquals(contentFingerprint(a), contentFingerprint(b))
        assertEquals("同一文件两次摘要必须一致", contentFingerprint(a), contentFingerprint(a))
        assertTrue("摘要应是 32 位 hex（16 字节）", contentFingerprint(a).matches(Regex("[0-9a-f]{32}")))
    }
}