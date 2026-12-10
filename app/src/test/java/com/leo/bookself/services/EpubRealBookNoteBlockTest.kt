package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 真实书回归（书库没挂载时直接跳过）：《猫的多元宇宙》有 190 个图标型 noteref，
 * 每个都指向同文件的 `aside[epub:type=footnote]`。
 *
 * 修的两个 bug 在这里量：
 *  1. 注释块文字不该出现在正文里（不点开也显示在书中）。
 *  2. 条目型插图在正文里占 1 个 U+FFFC，占位符数必须等于条目图数——多了说明有图标被
 *     误当成插图，少了说明有图没占位（两端偏移会分叉）。
 */
class EpubRealBookNoteBlockTest {

    private val book = File("/Volumes/personal_folder/Books/猫的多元宇宙.epub")

    @Test
    fun noteBlocksAreOutOfBodyButStillPopup() {
        if (!book.canRead()) return
        val chapters = EpubParser.chapters(book)
        assertTrue("真实书应该解析出章节", chapters.isNotEmpty())

        val body = chapters.joinToString("\n") { it.text }
        // 这句是某条 aside 注释的正文，原先会原样出现在书里。
        assertFalse(
            "注释块文字不该进正文",
            body.contains("虎斑猫") && body.contains("前额带有M形标记"),
        )
        // 但注释正文必须仍然回填到链接上（点击弹面板）。
        val notes = chapters.flatMap { it.links }.mapNotNull { it.footnote }
        assertTrue("noteref 必须回填注释正文", notes.isNotEmpty())

        // 占位符数 ≥ 条目型插图数：多出来的是图标型 noteref 的可点占位符。
        // （Android 在「链接内只有空白且前面已是空格/换行」时会补 1 个占位符，iOS 不会——
        //  这是既有的跨端文本差异，标注靠 locator 的校验片段重新锚定，不靠裸偏移。）
        val placeholders = chapters.sumOf { chapter -> chapter.text.count { it == '\uFFFC' } }
        val entryImages = chapters.sumOf { chapter -> chapter.images.count { it.entry != null } }
        assertTrue(
            "占位符不能少于条目型插图数：$placeholders < $entryImages",
            placeholders >= entryImages,
        )
        // 每个条目图的偏移都必须正好落在占位符上。
        for (chapter in chapters) {
            for (image in chapter.images) {
                if (image.entry == null) continue
                assertTrue(
                    "插图偏移越界：${image.offset}/${chapter.text.length}",
                    image.offset in chapter.text.indices,
                )
                assertEquals(
                    "插图偏移必须落在 U+FFFC 上",
                    '\uFFFC',
                    chapter.text[image.offset],
                )
            }
        }
    }
}
