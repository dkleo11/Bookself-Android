package com.leo.bookself.services

import com.leo.bookself.ui.screens.acceptPaginationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分页器协作取消（P2-17）。
 *
 * 真机症状：在「主题与设定」里把字号 14→32 拖一遍，每个刻度都会取消上一个重排协程并
 * 启动新的一次整本分页；`paginate` 是阻塞函数，旧协程不看取消就一路排完，600+ 页的书
 * 会连续堆叠多次全量排版（CPU 打满、发热、后续翻页卡顿）。
 *
 * 这里验证取消语义本身：取消后必须交出 `cancelled` 的空结果（一行页都不产出），
 * 且调用方不得把它当成可用排版（[acceptPaginationResult] 为 false → 不换页/不 memo）。
 */
class PaginationCancelTest {

    private fun style() = BookPaginator.PageTextStyle(
        textSizePx = 20f,
        typeface = null,
        letterSpacingEm = 0f,
        lineSpacingMultiplier = 2f,
        justify = false,
        captionTextSizePx = 30f,
    )

    private fun chapters(count: Int) = (0 until count).map { index ->
        ParsedChapter("第 ${index + 1} 章", "正文。", key = "ch/${index + 1}")
    }

    @Test
    fun alreadyCancelledPaginationProducesNoPages() {
        val result = BookPaginator.paginate(
            chapters = chapters(3),
            widthPx = 1000,
            heightPx = 1600,
            style = style(),
            isCancelled = { true },
        )

        assertTrue("取消必须单独标出来，不能和「排版失败」混在一起", result.cancelled)
        assertEquals(0, result.pages.size)
        assertEquals(0, result.chapterStartPage.size)
        assertFalse(acceptPaginationResult(result))
    }

    @Test
    fun cancellationArrivingAfterEntryStillAbortsBeforeMeasurement() {
        // 第一次检查（paginate 入口）放行，第二次（现算入口）取消：模拟「刚点开新字号，
        // 旧协程在进入 StaticLayout 之前被打断」，必须立刻退回，不允许排出一页。
        var checks = 0
        val result = BookPaginator.paginate(
            chapters = chapters(3),
            widthPx = 1000,
            heightPx = 1600,
            style = style(),
            isCancelled = { checks++ >= 1 },
        )

        assertTrue(result.cancelled)
        assertEquals(0, result.pages.size)
    }

    @Test
    fun cancelledResultIsNotWrittenToDisk() {
        val dir = java.nio.file.Files.createTempDirectory("bookself-cancel").toFile()
        BookPaginator.configurePaginationCache(dir)
        try {
            val cancellable = chapters(2)
            val result = BookPaginator.paginate(
                chapters = cancellable,
                widthPx = 1000,
                heightPx = 1600,
                style = style(),
                isCancelled = { true },
            )
            assertTrue(result.cancelled)
            // 缓存目录里不该出现任何页蓝图：取消的结果不是「可复用排版」。
            assertEquals(0, dir.walkTopDown().count { it.isFile })
        } finally {
            BookPaginator.resetPaginationCacheForTest()
            runCatching { dir.deleteRecursively() }
        }
    }
}
