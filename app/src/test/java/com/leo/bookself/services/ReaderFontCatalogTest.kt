package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 全局阅读字体选项：仓耳今楷04 / 楷体。
 *
 * 两条硬要求：
 *  1. 字体文件是否真的能用必须说得清 —— 内置资源 / 用户导入 / 系统字体 / 回退，
 *     四者不能混。缺字体时**明确回退并给出原因**，不能拿宋体冒充仓耳今楷04。
 *  2. 许可必须与文件本身对得上：楷体用 SIL OFL 1.1 的霞鹜文楷（fsType=0，允许嵌入）；
 *     仓耳今楷04 的 name 表写明「无论以何种方式使用都必须事先取得北京仓耳文字技术
 *     有限公司的书面许可」，站点只授权个人非商业使用，因此**不随构建内置**，
 *     只能由用户导入自己已获授权的文件。
 */
class ReaderFontCatalogTest {

    private fun asset(name: String): File {
        val roots = listOf(
            File("src/main/assets/fonts/$name"),
            File("app/src/main/assets/fonts/$name"),
        )
        return roots.firstOrNull { it.exists() } ?: roots.first()
    }

    @Test fun catalogHasExactKaitiAndCangerEntries() {
        val kaiti = ReaderFonts.option("kaiti")
        assertNotNull("缺少楷体选项", kaiti)
        assertEquals("楷体", kaiti!!.label)
        // 楷体必须指向真实的内置 Kai 字体，而不是「宋体/系统」的别名。
        assertEquals("fonts/LXGWWenKaiLite-Regular.ttf", kaiti.assetPath)
        assertTrue("楷体必须是内置资源", kaiti.bundledInBuild)
        assertTrue("楷体许可必须写 OFL", kaiti.licenseName.contains("OFL", ignoreCase = true))

        val canger = ReaderFonts.option("cangerJinkai04")
        assertNotNull("缺少仓耳今楷04选项", canger)
        assertEquals("仓耳今楷04", canger!!.label)
        assertEquals("TsangerJinKai04 W02", canger.faceName)
        // 许可只允许个人非商业使用，不得随构建分发：只能导入用户自己的授权文件。
        assertNull("仓耳今楷04 不得内置进 APK", canger.assetPath)
        assertTrue("必须说明需要仓耳书面授权", canger.licenseNote.contains("书面"))
        assertEquals("tsanger-jinkai04.ttf", canger.importedFileName)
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

    @Test fun importRequiresTheRealFontFamily() {
        // 把别的字体改名成「仓耳今楷04」骗不过导入校验。
        assertTrue(ReaderFonts.matchesTargetFamily("cangerJinkai04", "仓耳今楷04 W02"))
        assertTrue(ReaderFonts.matchesTargetFamily("cangerJinkai04", "TsangerJinKai04 W02"))
        assertTrue(ReaderFonts.matchesTargetFamily("kaiti", "霞鹜文楷 轻便版"))
        assertEquals(false, ReaderFonts.matchesTargetFamily("cangerJinkai04", "LXGW WenKai Lite"))
        assertEquals(false, ReaderFonts.matchesTargetFamily("kaiti", "TsangerJinKai04 W02"))
    }

    @Test fun legacyPrefValuesStillResolve() {
        assertEquals("system", ReaderFonts.normalizeId(null))
        assertEquals("system", ReaderFonts.normalizeId(""))
        assertEquals("system", ReaderFonts.normalizeId("serif-not-a-font"))
        assertEquals("songti", ReaderFonts.normalizeId("serif"))
        assertEquals("kaiti", ReaderFonts.normalizeId("kaiti"))
        assertEquals("cangerJinkai04", ReaderFonts.normalizeId("cangerJinkai04"))
    }

    @Test fun bundledKaitiIsUsedWhenTheAssetIsInTheBuild() {
        val plan = planReaderFont("kaiti", bundled = setOf("kaiti"), imported = emptySet())
        assertEquals("kaiti", plan.effectiveId)
        assertEquals(ReaderFontSource.Bundled, plan.source)
        assertNull(plan.unavailableReason)
    }

    @Test fun missingCangerFallsBackVisiblyInsteadOfPretending() {
        val plan = planReaderFont("cangerJinkai04", bundled = emptySet(), imported = emptySet())
        assertEquals("cangerJinkai04", plan.requestedId)
        // 关键：不是「悄悄用系统字体还显示仓耳今楷04」，而是明确换回系统字体 + 原因。
        assertEquals("system", plan.effectiveId)
        assertEquals(ReaderFontSource.SystemDefault, plan.source)
        assertNotNull(plan.unavailableReason)
        assertTrue(plan.unavailableReason!!.contains("仓耳今楷04"))
    }

    @Test fun importedCangerWinsOnceTheLicensedFileIsOnDisk() {
        val plan = planReaderFont("cangerJinkai04", bundled = emptySet(), imported = setOf("cangerJinkai04"))
        assertEquals("cangerJinkai04", plan.effectiveId)
        assertEquals(ReaderFontSource.Imported, plan.source)
        assertNull(plan.unavailableReason)
    }

    @Test fun systemAliasesNeverClaimToBeAnotherFont() {
        // 宋体/苹方/圆体在 Android 上映射到系统族（PARITY 里已记录的差异），
        // 但它们必须标成 SystemFamily，而不是伪装成内置文件。
        for (id in listOf("system", "songti", "pingfang", "yuanti")) {
            val plan = planReaderFont(id, bundled = emptySet(), imported = emptySet())
            assertEquals(id, plan.effectiveId)
            assertTrue(
                "$id 应走系统字体",
                plan.source == ReaderFontSource.SystemFamily || plan.source == ReaderFontSource.SystemDefault,
            )
        }
    }

    @Test fun fontIsNotOnDiskMeansItIsNotBundled() {
        // 构建里放没放这个文件，以磁盘为准：内置声明与实际 assets 必须一致。
        val kaiti = ReaderFonts.option("kaiti")!!
        assertTrue("内置楷体资源不存在：${kaiti.assetPath}", asset(File(kaiti.assetPath!!).name).exists())
        val canger = ReaderFonts.option("cangerJinkai04")!!
        assertNull(canger.assetPath)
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

    @Test fun readerFontSizeDefaultsToTwentySpAndClamps() {
        // 全新状态（没有任何偏好）必须是 20sp；越界值按 14–32 夹住。
        assertEquals(20f, ReaderFonts.fontSize(null), 0f)
        assertEquals(14f, ReaderFonts.fontSize(9f), 0f)
        assertEquals(32f, ReaderFonts.fontSize(80f), 0f)
        assertEquals(26f, ReaderFonts.fontSize(26f), 0f)
        assertEquals(20, ReaderFonts.DEFAULT_FONT_SIZE.toInt())
    }
}
