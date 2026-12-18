package com.leo.bookself.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AND-P1-09（PdfReaderScreen 计时/兜底仲裁/外观/E-Ink）与 AND-P1-17（PdfReaderScreen 两处
 * 吞 CancellationException）的源码契约回归。
 *
 * 这些都是 Compose/Android 运行期行为，JVM 单测无法起 Activity 观察；沿用仓库既有
 * SyncGaps2FixTest 的源码文本断言方式锁定修复不被回退。
 */
class PdfReaderParityTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    private val pdfReader: String by lazy { source("ui/screens/PdfReaderScreen.kt") }

    // ---- AND-P1-09 ----

    @Test
    fun pdfReaderCountsReadingTimeLikeEpubReader() {
        assertTrue(
            "PDF 阅读器必须按秒累计阅读时长（repo.readingPlan.addSeconds）",
            pdfReader.contains("repo.readingPlan.addSeconds(seconds)"),
        )
        assertTrue(
            "阅读时长结算后必须立刻触发阅读计划同步",
            pdfReader.contains("repo.requestReadingPlanSync(force = true, delayMs = 0L)"),
        )
        assertTrue(
            "PDF 阅读器生命周期必须走与 EPUB 阅读器同一张 readerLifecycleActions 表",
            pdfReader.contains("readerLifecycleActions(event.name)"),
        )
        assertTrue(
            "退出（onDispose）时必须结算本次阅读时长",
            Regex("""onDispose \{[\s\S]*?settleReadingTime\(\)""").containsMatchIn(pdfReader),
        )
        assertTrue(
            "settleReadingTime 后要清空起表时间，避免退出/ON_STOP 重复上报",
            pdfReader.contains("readingStartedAt = null"),
        )
    }

    @Test
    fun pdfReaderUsesFreshestRecordWhenOfflineFallback() {
        assertTrue(
            "兜底开书必须识别 usedLocalFallback（对齐 ReaderScreen）",
            pdfReader.contains("loadAttempt?.usedLocalFallback == true"),
        )
        assertTrue(
            "退回本机副本时应按「较新一份」取记录，避免离线打开被旧镜像回退进度",
            pdfReader.contains("preferFreshestRecord(loadAttempt.record, repo.localRecordMirror(book))"),
        )
    }

    @Test
    fun pdfReaderHonoursAppearancePreferenceAndEInk() {
        assertTrue(
            "深色判定必须读 bookself.reader.appearance（与 EPUB 阅读器同键）",
            pdfReader.contains("prefs.getString(\"bookself.reader.appearance\", \"system\")"),
        )
        assertEquals(
            "外层加载/错误页与正文页都要用 pdfReaderDark(prefs)，不能只改一处",
            2,
            Regex("""val dark = pdfReaderDark\(prefs\)""").findAll(pdfReader).count(),
        )
        assertFalse(
            "不得再固定 val dark = isSystemInDarkTheme() 无视外观设置",
            pdfReader.contains("val dark = androidx.compose.foundation.isSystemInDarkTheme()"),
        )
        assertTrue(
            "工具栏动画必须读 E-Ink 开关",
            pdfReader.contains("val eInk = EinkMotion.enabled"),
        )
        assertEquals(
            "顶栏与底栏都要在 E-Ink 下直切（EnterTransition.None）",
            2,
            Regex("""enter = if \(eInk\) EnterTransition\.None else fadeIn\(\)""").findAll(pdfReader).count(),
        )
        assertEquals(
            "顶栏与底栏都要在 E-Ink 下直切（ExitTransition.None）",
            2,
            Regex("""exit = if \(eInk\) ExitTransition\.None else fadeOut\(\)""").findAll(pdfReader).count(),
        )
    }

    // ---- AND-P1-17（仅 PdfReaderScreen.kt 第 159、463 行两处） ----

    @Test
    fun pdfReaderRethrowsCancellationExceptionInsteadOfSwallowing() {
        assertFalse(
            "prepareRecordOnOpen 不得用 runCatching 把 CancellationException 吞成 null",
            Regex("""runCatching\s*\{\s*repo\.prepareRecordOnOpen""").containsMatchIn(pdfReader),
        )
        assertFalse(
            "PdfTextLayerLoader.open 不得用 runCatching 把 CancellationException 吞成 null",
            Regex("""runCatching\s*\{\s*PdfTextLayerLoader\.open""").containsMatchIn(pdfReader),
        )
        val rethrows = Regex(
            """catch \(e: kotlinx\.coroutines\.CancellationException\) \{\s*throw e\s*\}""",
        ).findAll(pdfReader).count()
        assertTrue("两处都必须显式重抛 CancellationException，实际 $rethrows 处", rethrows >= 2)
    }
}
