package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 真实书黄金值（与 iOS `testCatBookTextContractMatchesAndroid` 同一组数字）。
 *
 * 双端解析同一本 EPUB 必须产出**逐字符相同**的章节正文：空白折叠、块级断行、图标
 * 占位符任何一项口径不同，同一章的 UTF-16 偏移就不同，跨端 `ep:` locator 会错位。
 *
 * Android 比 iOS 多一个 `titlepage.xhtml`（纯图版首页，iOS 不保留），所以总长多 1、
 * 占位符多 1；其余 23 章逐章长度必须与 iOS 完全一致。
 * 书库没挂载时跳过。
 */
class CatBookParityTest {

    private val book = File("/Volumes/personal_folder/Books/猫的多元宇宙.epub")

    @Test
    fun chapterTextsMatchTheCrossPlatformContract() {
        if (!book.canRead()) return
        val chapters = EpubParser.chapters(book)
        assertTrue("应该解析出章节", chapters.isNotEmpty())

        var totalLength = 0
        var totalPlaceholders = 0
        var totalLinks = 0
        for (chapter in chapters) {
            totalLength += chapter.text.length
            totalPlaceholders += chapter.text.count { it == '\uFFFC' }
            totalLinks += chapter.links.size
        }
        // titlepage（1 个字符的封面页）是 Android 独有的第 0 章。
        assertEquals("章节数（含 Android 独有的 titlepage）", 24, chapters.size)
        assertEquals("全书章节正文总长（UTF-16）", 234056, totalLength)
        assertEquals("U+FFFC 总数（190 图标 + 55 插图）", 245, totalPlaceholders)
        assertEquals("noteref 链接总数", 190, totalLinks)

        // 单章钉死：整本对齐后单章也必须对齐，不能只看总数。
        val byKey = chapters.associateBy { it.key }
        assertEquals(6863, byKey["EPUB/xhtml/Section0001_0002.xhtml"]?.text?.length)
        assertEquals(5688, byKey["EPUB/xhtml/Section0001_0003.xhtml"]?.text?.length)
        // 图标型 noteref 一律恰好占 1 个占位符：链接长度必须都是 1。
        val noteLinks = chapters.flatMap { it.links }.filter { it.footnote != null }
        assertEquals("带注释正文的链接数", 190, noteLinks.size)
        assertTrue(
            "图标型 noteref 必须恰好 1 个字符",
            noteLinks.all { it.length == 1 },
        )
    }
}
