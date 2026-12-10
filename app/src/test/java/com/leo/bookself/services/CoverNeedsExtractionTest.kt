package com.leo.bookself.services

import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 补封面的候选判据（`LibraryRepository.ensureCovers` 用的是
 * [CoverStore.needsCoverExtraction]）。
 *
 * 背景：以前 `ensureCovers` 先按来源 / 服务端身份过滤
 * （`origin == server && remoteShelfIdentity != 当前身份 → skip`）。服务器 PDF
 * 下载到本机缓存后，切 profile、清空服务器配置或离线都会命中这条 skip，
 * 于是这本书永远停在渐变封面。封面只由「本机有没有正文文件」决定。
 */
class CoverNeedsExtractionTest {
    @Test
    fun downloadedServerPdfWithoutCoverNeedsExtraction() {
        // server 书、coverName 为空、缓存里已有文件 → 必须补。
        assertTrue(CoverStore.needsCoverExtraction(coverName = null, coverFileExists = false, hasLocalFile = true))
    }

    @Test
    fun serverBookFromAnotherProfileStillNeedsExtraction() {
        // 判据里没有来源 / 身份参数：属于别的 profile 的已下载书同样要补。
        val book = serverBook(remotePath = "/Books/other-profile.pdf", fileName = null)
        val candidate = CoverStore.needsCoverExtraction(
            coverName = book.coverName,
            coverFileExists = false,
            hasLocalFile = true,
        )
        assertTrue(candidate)
    }

    @Test
    fun bookWithUsableCoverIsSkipped() {
        assertFalse(CoverStore.needsCoverExtraction(coverName = "abc.jpg", coverFileExists = true, hasLocalFile = true))
    }

    @Test
    fun staleCoverNameWithMissingFileIsRegenerated() {
        // coverName 还在但文件被清掉了（换机/清缓存/写失败）→ 自愈重提。
        assertTrue(CoverStore.needsCoverExtraction(coverName = "gone.jpg", coverFileExists = false, hasLocalFile = true))
    }

    @Test
    fun undownloadedServerBookIsSkipped() {
        // 未下载（缓存里没有文件）的服务器书保持渐变封面，符合产品口径。
        assertFalse(CoverStore.needsCoverExtraction(coverName = null, coverFileExists = false, hasLocalFile = false))
    }

    @Test
    fun localPdfWithExistingFileNeedsExtraction() {
        val book = Book(title = "本机 PDF", format = BookFormat.pdf, fileName = "x.pdf", origin = BookOrigin.local)
        assertTrue(
            CoverStore.needsCoverExtraction(book.coverName, coverFileExists = false, hasLocalFile = true)
        )
    }

    @Test
    fun coverFileNameKeepsBookIDContract() {
        val book = Book(id = "0f8fad5b-d9cb-469f-a165-70867728950e", title = "契约")
        assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e.jpg", CoverStore.coverNameFor(book))
    }

    private fun serverBook(remotePath: String, fileName: String?): Book = Book(
        title = "服务器书",
        format = BookFormat.pdf,
        fileName = fileName,
        remotePath = remotePath,
        coverName = null,
        origin = BookOrigin.server,
        remoteShelfIdentity = "smb://other.local:445/share/Books",
    )
}
