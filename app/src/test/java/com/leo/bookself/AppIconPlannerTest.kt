package com.leo.bookself

import com.leo.bookself.services.AppIconCatalog
import com.leo.bookself.services.AppIconPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图标切换的纯逻辑回归：alias 目录、当前图标判定、切换步骤顺序、旧状态迁移。
 * 只测 AppIconPlanner，不碰 PackageManager（那部分要靠装机验收）。
 */
class AppIconPlannerTest {
    private val ids = listOf("", "blue", "01_black_bg_brown", "02_black_bg_blue",
        "03_brown_bg_brown", "04_blue_bg_blue")
    private val titles = listOf("棕色", "蓝色", "黑底棕色", "黑底蓝色", "棕底棕色", "蓝底蓝色")
    private val aliases = listOf(
        "com.leo.bookself.IconDefault",
        "com.leo.bookself.IconBlue",
        "com.leo.bookself.Icon01BlackBgBrown",
        "com.leo.bookself.Icon02BlackBgBlue",
        "com.leo.bookself.Icon03BrownBgBrown",
        "com.leo.bookself.Icon04BlueBgBlue",
    )

    @Test
    fun catalogHasSixStableIcons() {
        assertEquals(ids, AppIconCatalog.options.map { it.id })
        assertEquals(titles, AppIconCatalog.options.map { it.title })
        assertEquals(aliases, AppIconCatalog.options.map { it.alias })
        assertEquals(6, AppIconCatalog.options.size)
        assertTrue(AppIconCatalog.options.first().enabledByDefault)
        assertTrue(AppIconCatalog.options.drop(1).none { it.enabledByDefault })
    }

    @Test
    fun brownReusesLegacyDefaultComponentIdentity() {
        // 已安装用户的桌面入口是 .IconDefault，棕色必须沿用它而不是换新组件。
        assertEquals("com.leo.bookself.IconDefault", AppIconCatalog.option("").alias)
        assertEquals("com.leo.bookself.IconDefault", AppIconCatalog.option("brown").alias)
        assertEquals("com.leo.bookself.IconDefault", AppIconCatalog.option("IconBrown").alias)
    }

    @Test
    fun legacyBrownComponentIsNotAnExtraOption() {
        assertFalse(AppIconCatalog.options.any { it.alias == AppIconCatalog.LEGACY_BROWN_ALIAS })
        assertEquals(6, AppIconCatalog.options.map { it.alias }.toSet().size)
    }

    @Test
    fun legacyPrefValuesMigrateToBrown() {
        assertEquals("", AppIconCatalog.option("brown").id)
        assertEquals("", AppIconCatalog.option("IconBrown").id)
        assertEquals("", AppIconCatalog.option("green").id)
        assertEquals("blue", AppIconCatalog.option("blue").id)
        assertEquals("03_brown_bg_brown", AppIconCatalog.option("03_brown_bg_brown").id)
    }

    @Test
    fun nothingEnabledMeansBrown() {
        assertEquals("", AppIconPlanner.currentId { false })
    }

    @Test
    fun enabledAliasWinsAndBlueIsKept() {
        assertEquals("blue", AppIconPlanner.currentId { it == "com.leo.bookself.IconBlue" })
        assertEquals("", AppIconPlanner.currentId { it == AppIconCatalog.DEFAULT_ALIAS })
        assertEquals("01_black_bg_brown", AppIconPlanner.currentId { it == "com.leo.bookself.Icon01BlackBgBrown" })
        assertEquals("04_blue_bg_blue", AppIconPlanner.currentId { it == "com.leo.bookself.Icon04BlueBgBlue" })
        // 旧棕色入口只可能出现在迁移路径里，同样判定为棕色
        assertEquals("", AppIconPlanner.currentId { it == AppIconCatalog.LEGACY_BROWN_ALIAS })
    }

    @Test
    fun stepsEnableTargetFirstThenDisableOthersAndLegacy() {
        for (id in ids) {
            val target = AppIconCatalog.option(id)
            val steps = AppIconPlanner.steps(target)
            assertEquals(target.alias, steps.first().alias)
            assertTrue(steps.first().enabled)
            assertEquals(7, steps.size)
            assertTrue(steps.drop(1).none { it.enabled })
            assertTrue(steps.drop(1).none { it.alias == target.alias })
            assertEquals(AppIconCatalog.LEGACY_BROWN_ALIAS, steps.last().alias)
        }
    }

    @Test
    fun applyingStepsLeavesExactlyOneLauncher() {
        val allAliases = AppIconCatalog.options.map { it.alias } + AppIconCatalog.LEGACY_BROWN_ALIAS
        val state = mutableMapOf(
            AppIconCatalog.DEFAULT_ALIAS to true,
            AppIconCatalog.BLUE_ALIAS to false,
            AppIconCatalog.LEGACY_BROWN_ALIAS to false,
        )
        allAliases.forEach { state.putIfAbsent(it, false) }

        for (id in ids) {
            val target = AppIconCatalog.option(id)
            for (step in AppIconPlanner.steps(target)) {
                state[step.alias] = step.enabled
                assertTrue("切换到 ${target.title} 的过程中桌面入口不能为 0",
                    state.values.any { it })
            }
            assertEquals(setOf(target.alias), state.filterValues { it }.keys)
        }
    }

    @Test
    fun legacyBrownSelectedUserMigratesToDefaultComponent() {
        // 模拟旧版选了「棕色」：只有 .IconBrown 被启用，偏好值写的是 brown。
        val state = mutableMapOf(
            AppIconCatalog.DEFAULT_ALIAS to false,
            AppIconCatalog.BLUE_ALIAS to false,
            AppIconCatalog.LEGACY_BROWN_ALIAS to true,
        )
        AppIconCatalog.options.forEach { state.putIfAbsent(it.alias, false) }
        val pref = "brown"
        val current = AppIconPlanner.currentId { state[it] == true }
        val target = AppIconCatalog.option(pref)
        assertEquals("", current)
        assertEquals("", target.id)

        for (step in AppIconPlanner.steps(target)) {
            state[step.alias] = step.enabled
            assertTrue("迁移过程中桌面入口不能为 0", state.values.any { it })
        }
        assertEquals(setOf(AppIconCatalog.DEFAULT_ALIAS), state.filterValues { it }.keys)
    }
}
