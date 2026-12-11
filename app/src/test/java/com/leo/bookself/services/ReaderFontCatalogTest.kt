package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 全局阅读字体选项：宋体 / 圆体 / 楷体 / 通用导入字体。
 *
 * 三条硬要求：
 *  1. 字体文件是否真的能用必须说得清 —— 内置资源 / 用户导入 / 系统字体 / 回退，
 *     四者不能混。缺字体时**明确回退并给出原因**，不能拿别的字体冒充。
 *  2. 许可必须与文件本身对得上：楷体用 SIL OFL 1.1 的霞鹜文楷（fsType=0，允许嵌入）；
 *     圆体用 SIL OFL 1.1 的寒蝉圆黑体（fsType=0，允许嵌入）。
 *  3. 旧版的商业楷体固定项已移除：目录里不再有该名字，旧偏好 id 解析到通用
 *     「导入字体」；用户导入过的文件继续可用，文件不在时诚实回退系统字体。
 */
class ReaderFontCatalogTest {

    private fun asset(name: String): File {
        val roots = listOf(
            File("src/main/assets/fonts/$name"),
            File("app/src/main/assets/fonts/$name"),
        )
        return roots.firstOrNull { it.exists() } ?: roots.first()
    }

    @Test fun catalogNoLongerShowsTheLegacyCommercialFontAsFixedOption() {
        // 固定项与旧别名都不再作为目录项存在，列表里只剩通用「导入字体」。
        assertNull(ReaderFonts.option("cangerJinkai04"))
        assertNull(ReaderFonts.option("tsangerjinkai04"))
        assertNull(ReaderFonts.option("TsangerJinKai04 W02"))
        for (option in ReaderFonts.options) {
            val visible = option.label + option.detail + option.licenseName + option.licenseNote
            assertFalse(
                "字体列表仍出现旧版固定项名字：${option.id}",
                visible.contains("仓耳") || visible.contains("CangerJinkai") || visible.contains("TsangerJinKai"),
            )
        }
    }

    @Test fun genericImportEntryAlwaysExists() {
        val imported = ReaderFonts.option(ReaderFonts.ImportedId)
        assertNotNull("缺少通用「导入字体」入口", imported)
        assertEquals("导入字体", imported!!.label)
        assertEquals("imported.ttf", imported.importedFileName)
        assertFalse("通用导入项不得内置文件", imported.bundledInBuild)
        // 没有特征词 = 接受任意合法字体文件，不写死任何商业字体名。
        assertTrue(imported.familyTokens.isEmpty())
    }

    @Test fun songtiAndYuantiAreRealBuiltInOptions() {
        val songti = ReaderFonts.option(ReaderFonts.SongtiId)
        assertNotNull("缺少宋体选项", songti)
        assertEquals("宋体", songti!!.label)
        // 宋体走系统 serif（Noto Serif CJK），不是伪装的字体文件。
        assertEquals("serif", songti.systemFamily)
        assertNull(songti.assetPath)

        val yuanti = ReaderFonts.option(ReaderFonts.YuantiId)
        assertNotNull("缺少圆体选项", yuanti)
        assertEquals("圆体", yuanti!!.label)
        assertEquals("Chill Round Gothic", yuanti.faceName)
        assertEquals("fonts/ChillRoundGothic-Regular.ttf", yuanti.assetPath)
        assertTrue("圆体必须是内置资源", yuanti.bundledInBuild)
        assertTrue("圆体许可必须写 OFL", yuanti.licenseName.contains("OFL", ignoreCase = true))
        assertTrue(
            "内置圆体资源不存在：${yuanti.assetPath}",
            asset(File(yuanti.assetPath!!).name).exists(),
        )
        assertTrue(
            "缺少圆体许可文件 ChillRoundGothic-OFL.txt",
            asset("ChillRoundGothic-OFL.txt").exists(),
        )
    }

    @Test fun everyOptionIsHonestAboutItsLicense() {
        for (option in ReaderFonts.options) {
            assertTrue("${option.id} 缺少许可名", option.licenseName.isNotBlank())
            assertTrue("${option.id} 缺少许可说明", option.licenseNote.isNotBlank())
            // 只有三种来源是合法的：内置资源、导入文件、系统字体族。不能什么都不指。
            assertTrue(
                "${option.id} 没有可核对的文件或系统族",
                option.assetPath != null || option.importedFileName != null || option.systemFamily != null,
            )
        }
    }

    @Test fun importRequiresTheRealFontFamilyOnlyForFixedOptions() {
        // 通用导入项没有特征词，任何合法字体都能导入。
        assertTrue(ReaderFonts.matchesTargetFamily(ReaderFonts.ImportedId, "LXGW WenKai Lite"))
        assertTrue(ReaderFonts.matchesTargetFamily(ReaderFonts.ImportedId, "Chill Round Gothic"))
        // 固定项仍会核对 family 名，防止把别的字体改名冒充。
        assertTrue(ReaderFonts.matchesTargetFamily("kaiti", "霞鹜文楷 轻便版"))
        assertEquals(false, ReaderFonts.matchesTargetFamily("kaiti", "TsangerJinKai04 W02"))
        // 已移除的旧 id 不再是合法选项。
        assertEquals(false, ReaderFonts.matchesTargetFamily("cangerJinkai04", "TsangerJinKai04 W02"))
    }

    @Test fun legacyPrefValuesStillResolveWithoutCrashing() {
        assertEquals("system", ReaderFonts.normalizeId(null))
        assertEquals("system", ReaderFonts.normalizeId(""))
        assertEquals("system", ReaderFonts.normalizeId("serif-not-a-font"))
        assertEquals("songti", ReaderFonts.normalizeId("serif"))
        assertEquals("kaiti", ReaderFonts.normalizeId("kaiti"))
        // 旧版固定项偏好统一迁移到通用导入字体（文件在就继续用，不在则回退系统）。
        assertEquals(ReaderFonts.ImportedId, ReaderFonts.normalizeId("cangerJinkai04"))
        assertEquals(ReaderFonts.ImportedId, ReaderFonts.normalizeId("tsangerjinkai04"))
        assertEquals(ReaderFonts.ImportedId, ReaderFonts.normalizeId("cangerJinkai04-w02"))
    }

    @Test fun legacyCommercialPrefFallsBackVisiblyInsteadOfPretending() {
        val plan = planReaderFont("cangerJinkai04", bundled = emptySet(), imported = emptySet())
        assertEquals("cangerJinkai04", plan.requestedId)
        // 关键：不是「悄悄用系统字体还显示旧名字」，而是明确换回系统字体 + 原因。
        assertEquals("system", plan.effectiveId)
        assertEquals(ReaderFontSource.SystemDefault, plan.source)
        assertNotNull(plan.unavailableReason)
        assertTrue(plan.unavailableReason!!.contains("导入字体"))
    }

    @Test fun legacyImportedFileKeepsWorkingThroughTheGenericEntry() {
        val plan = planReaderFont("cangerJinkai04", bundled = emptySet(), imported = setOf("imported"))
        assertEquals(ReaderFonts.ImportedId, plan.effectiveId)
        assertEquals(ReaderFontSource.Imported, plan.source)
        assertNull(plan.unavailableReason)
    }

    @Test fun bundledKaitiAndYuantiAreUsedWhenTheAssetsAreInTheBuild() {
        val bundled = setOf("kaiti", "yuanti")
        val kaiti = planReaderFont("kaiti", bundled, emptySet())
        assertEquals("kaiti", kaiti.effectiveId)
        assertEquals(ReaderFontSource.Bundled, kaiti.source)
        assertNull(kaiti.unavailableReason)

        val yuanti = planReaderFont("yuanti", bundled, emptySet())
        assertEquals("yuanti", yuanti.effectiveId)
        assertEquals(ReaderFontSource.Bundled, yuanti.source)
        assertNull(yuanti.unavailableReason)
    }

    @Test fun missingAssetsFallBackInsteadOfPretending() {
        // 内置字体文件不在构建里时必须诚实回退，不伪装成系统字体族。
        for (id in listOf("kaiti", "yuanti")) {
            val plan = planReaderFont(id, bundled = emptySet(), imported = emptySet())
            assertEquals("system", plan.effectiveId)
            assertEquals(ReaderFontSource.SystemDefault, plan.source)
            assertNotNull("$id 缺文件却没有说明原因", plan.unavailableReason)
        }
    }

    @Test fun systemAliasesNeverClaimToBeAnotherFont() {
        // 宋体/苹方在 Android 上映射到系统族，必须标成 SystemFamily，而不是伪装成内置文件。
        for (id in listOf("system", "songti", "pingfang")) {
            val plan = planReaderFont(id, bundled = emptySet(), imported = emptySet())
            assertEquals(id, plan.effectiveId)
            assertTrue(
                "$id 应走系统字体",
                plan.source == ReaderFontSource.SystemFamily || plan.source == ReaderFontSource.SystemDefault,
            )
        }
    }

    @Test fun fontIsNotOnDiskMeansItIsNotBundled() {
        // 声明内置的选项必须真有 assets 文件；导入项必须没有内置资源。
        val kaiti = ReaderFonts.option("kaiti")!!
        assertTrue("内置楷体资源不存在：${kaiti.assetPath}", asset(File(kaiti.assetPath!!).name).exists())
        val yuanti = ReaderFonts.option("yuanti")!!
        assertTrue("内置圆体资源不存在：${yuanti.assetPath}", asset(File(yuanti.assetPath!!).name).exists())
        val imported = ReaderFonts.option("imported")!!
        assertNull(imported.assetPath)
    }

    @Test fun bundledKaitiFileReallyIsTheOpenFont() {
        // 用字体自己的 name 表核对：文件不是改了名的宋体，而是霞鹜文楷（OFL 1.1）。
        val file = asset("LXGWWenKaiLite-Regular.ttf")
        assertTrue("缺少字体文件 $file", file.exists())
        val info = FontNameTable.read(file.readBytes())
        assertEquals("LXGW WenKai Lite", info.familyName)
        assertTrue("许可表未写 OFL 1.1", info.licenseText.contains("SIL Open Font License"))
        assertTrue("字体应允许嵌入（fsType = 0）", info.embeddable)
    }

    @Test fun bundledYuantiFileReallyIsChillRoundGothic() {
        // 用字体自己的 name 表核对：圆体文件确实是寒蝉圆黑体（SIL OFL 1.1）。
        val file = asset("ChillRoundGothic-Regular.ttf")
        assertTrue("缺少字体文件 $file", file.exists())
        val info = FontNameTable.read(file.readBytes())
        assertEquals("Chill Round Gothic", info.familyName)
        assertTrue("许可表未写 OFL 1.1", info.licenseText.contains("SIL Open Font License"))
        assertTrue("字体应允许嵌入（fsType = 0）", info.embeddable)
        assertEquals(0, info.fsType)
    }

    @Test fun readerFontSizeDefaultsToTwentySpAndClamps() {
        // 全新状态（没有任何偏好）必须是 20sp；越界值按 14–32 夹住。
        assertEquals(20f, ReaderFonts.fontSize(null), 0f)
        assertEquals(14f, ReaderFonts.fontSize(9f), 0f)
        assertEquals(32f, ReaderFonts.fontSize(80f), 0f)
        assertEquals(26f, ReaderFonts.fontSize(26f), 0f)
        assertEquals(20, ReaderFonts.DEFAULT_FONT_SIZE.toInt())
    }

    @Test fun importedDisplayNameNeverLeaksTheRealFamily() {
        // 旧用户保留 tsanger-jinkai04.ttf 时，旧偏好 cangerJinkai04 仍解析到导入项，
        // 但主界面必须固定显示通用名，不能出现 TsangerJinKai04 W02 之类的真实 family。
        val legacy = planReaderFont("cangerJinkai04", bundled = emptySet(), imported = setOf(ReaderFonts.ImportedId))
        assertEquals(ReaderFonts.ImportedId, legacy.effectiveId)
        val legacyLabel = ReaderFonts.importedDisplayLabel(legacy)
        assertEquals("导入字体（已导入）", legacyLabel)
        assertFalse(legacyLabel!!.contains("Tsanger", ignoreCase = true))
        assertFalse(legacyLabel.contains("仓耳"))

        // 直接选通用导入项同样固定通用名。
        val direct = planReaderFont(ReaderFonts.ImportedId, emptySet(), setOf(ReaderFonts.ImportedId))
        assertEquals("导入字体（已导入）", ReaderFonts.importedDisplayLabel(direct))
        // 预留给多个导入槽的编号口径。
        assertEquals("导入字体 2（已导入）", ReaderFonts.importedDisplayName(2))
        assertEquals(ReaderFonts.IMPORTED_DISPLAY_NAME, ReaderFonts.importedDisplayName())

        // 非导入项返回 null，由界面继续显示 faceName + source（不改变既有口径）。
        assertNull(ReaderFonts.importedDisplayLabel(planReaderFont("kaiti", setOf("kaiti"), emptySet())))

        // 导入文件缺失时明确说不可用，同样不泄露真实 family。
        val missing = planReaderFont(ReaderFonts.ImportedId, emptySet(), emptySet())
        assertEquals("导入字体（不可用，已用系统字体）", ReaderFonts.importedDisplayLabel(missing))
        assertFalse(ReaderFonts.importedDisplayLabel(missing)!!.contains("Tsanger", ignoreCase = true))
    }

    @Test fun bundledAssetFailureFallsBackToSystemWithReason() {
        // 模拟 createFromAsset 抛异常（文件损坏 / 低内存）：必须被 Result 兜住，不许崩阅读页。
        val attempt = ReaderTypefaces.loadTypeface { throw IllegalStateException("low memory") }
        assertTrue(attempt.isFailure)
        assertNull(attempt.getOrNull())

        // 兜底 plan 是系统字体 + 可见原因，而不是继续声称圆体生效。
        val plan = planReaderFont("yuanti", bundled = setOf("yuanti"), imported = emptySet())
        val fallback = fallbackFontPlan(plan, "内置字体「圆体」加载失败：low memory，已用系统字体")
        assertEquals("yuanti", fallback.requestedId)
        assertEquals("system", fallback.effectiveId)
        assertEquals(ReaderFontSource.SystemDefault, fallback.source)
        assertTrue("兜底必须保留可见原因", fallback.isFallback)
        assertTrue(fallback.unavailableReason!!.contains("low memory"))
    }

    @Test fun loadCacheKeyContainsRequestedIdAndFallbackReason() {
        val imported = planReaderFont("cangerJinkai04", emptySet(), setOf(ReaderFonts.ImportedId))
        val system = planReaderFont("system", emptySet(), emptySet())
        val missingImport = planReaderFont(ReaderFonts.ImportedId, emptySet(), emptySet())

        assertEquals(readerFontLoadCacheKey(imported, false), readerFontLoadCacheKey(imported, false))
        assertNotEquals(readerFontLoadCacheKey(system, false), readerFontLoadCacheKey(imported, false))
        // 缺文件的导入项虽然也回退 system，但 requestedId/reason 不同，不能复用显式 system 的缓存。
        assertNotEquals(readerFontLoadCacheKey(system, false), readerFontLoadCacheKey(missingImport, false))
        assertNotEquals(readerFontLoadCacheKey(imported, false), readerFontLoadCacheKey(imported, true))
    }

    @Test fun legacyTsangerFileIsStillFoundThroughTheGenericImportSlot() {
        // 老用户文件映射是 JVM 层可测的接缝：imported.ttf 优先，找不到再回落 tsanger-jinkai04.ttf。
        assertTrue(ReaderTypefaces.legacyImportedFileNames(ReaderFonts.ImportedId).contains("tsanger-jinkai04.ttf"))
        assertTrue(ReaderTypefaces.legacyImportedFileNames("kaiti").isEmpty())

        val option = ReaderFonts.option(ReaderFonts.ImportedId)!!
        val dir = Files.createTempDirectory("bookself-fonts").toFile()
        try {
            val generic = dir.resolve("imported.ttf").apply { writeText("generic") }
            dir.resolve("tsanger-jinkai04.ttf").writeText("legacy")
            assertEquals(generic, ReaderTypefaces.importedFileFor(dir, option))
        } finally {
            dir.deleteRecursively()
        }

        val legacyOnly = Files.createTempDirectory("bookself-fonts").toFile()
        try {
            val legacy = legacyOnly.resolve("tsanger-jinkai04.ttf").apply { writeText("legacy") }
            assertEquals(legacy, ReaderTypefaces.importedFileFor(legacyOnly, option))
        } finally {
            legacyOnly.deleteRecursively()
        }

        val empty = Files.createTempDirectory("bookself-fonts").toFile()
        try {
            assertNull(ReaderTypefaces.importedFileFor(empty, option))
        } finally {
            empty.deleteRecursively()
        }
    }
}
