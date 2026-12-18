package com.leo.bookself.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AND-P1-16：首页阅读计划圆环不监听同行设备同步来的阅读时长（`bookself.readingTime.peerSeconds.`
 * 前缀）与跨零点日期变更。
 *
 * 监听器/广播注册在 Compose 组合体内，JVM 单测无法直接驱动；沿用 SyncGaps2FixTest 的源码文本断言。
 */
class HomeReadingPlanTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/leo/bookself/$relative"),
            File("app/src/main/java/com/leo/bookself/$relative"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("找不到源码 $relative（cwd=${File(".").absolutePath}）", file)
        return file!!.readText()
    }

    private val home: String by lazy { source("ui/screens/HomeScreen.kt") }

    @Test
    fun homeListensToPeerReadingSecondsWrittenBySync() {
        assertTrue(
            "prefs 监听必须同时响应 bookself.readingTime.peerSeconds. 前缀（同行设备同步时长）",
            home.contains("key.startsWith(\"bookself.readingTime.peerSeconds.\")"),
        )
        assertTrue(
            "本机写入的 bookself.readingPlan* 监听不能丢",
            home.contains("key.startsWith(\"bookself.readingPlan\")"),
        )
    }

    @Test
    fun homeRecomputesOnDayChangeAndResume() {
        assertTrue(
            "必须注册日期变更广播（ACTION_DATE_CHANGED）",
            home.contains("Intent.ACTION_DATE_CHANGED"),
        )
        assertTrue(
            "时间/时区变更也要重算（ACTION_TIME_CHANGED / ACTION_TIMEZONE_CHANGED）",
            home.contains("Intent.ACTION_TIME_CHANGED") && home.contains("Intent.ACTION_TIMEZONE_CHANGED"),
        )
        assertTrue(
            "ON_RESUME 时校验 LocalDate.now() 是否跨日",
            home.contains("Lifecycle.Event.ON_RESUME") && home.contains("java.time.LocalDate.now()"),
        )
        assertTrue(
            "today 必须作为 remember key，日期变化后分钟数/目标才会重算",
            home.contains("remember(planTick, today, readingPlan)"),
        )
        assertTrue(
            "广播要用 ContextCompat.registerReceiver(RECEIVER_NOT_EXPORTED) 注册（Android 14 兼容）",
            home.contains("ContextCompat.registerReceiver(context, dateReceiver, dateFilter, ContextCompat.RECEIVER_NOT_EXPORTED)"),
        )
        assertTrue(
            "onDispose 要反注册广播与生命周期观察者",
            home.contains("context.unregisterReceiver(dateReceiver)") && home.contains("lifecycle.removeObserver(observer)"),
        )
        assertFalse(
            "不得引用尚不存在的 LibraryRepository 新 API（cacheGeneration 等）",
            home.contains("library.cacheGeneration"),
        )
    }
}
