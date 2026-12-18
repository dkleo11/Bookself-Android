package com.leo.bookself.model

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `AND-P0-01` 的备份侧证据：加密偏好 `bookself_secure.xml` 必须被
 * `fullBackupContent` / `dataExtractionRules` 排除。
 *
 * 密文绑在 Keystore 设备主密钥上，备份或换机直传都不带主密钥，
 * 恢复后密文还在却解不开——不排除就等于把「换机后一读密码就崩」写进备份。
 */
class ManifestBackupRulesTest {

    private val appDir = File("src/main")
    private val manifest = File(appDir, "AndroidManifest.xml")
    private val backupRules = File(appDir, "res/xml/backup_rules.xml")
    private val extractionRules = File(appDir, "res/xml/data_extraction_rules.xml")

    private fun excludeRegex(fileName: String) =
        Regex("<exclude[^>]*path=\"${Regex.escape(fileName)}\"[^>]*/?>")

    @Test
    fun manifestDeclaresBothBackupRuleFiles() {
        assertTrue("找不到 AndroidManifest.xml：${manifest.absolutePath}", manifest.isFile)
        val text = manifest.readText()

        assertTrue("allowBackup 应为 true（备份仍要，只是排除密文）", text.contains("android:allowBackup=\"true\""))
        assertTrue(
            "缺少 android:fullBackupContent=\"@xml/backup_rules\"（API < 31 的备份规则）",
            text.contains("android:fullBackupContent=\"@xml/backup_rules\""),
        )
        assertTrue(
            "缺少 android:dataExtractionRules=\"@xml/data_extraction_rules\"（API 31+ 的备份 / 换机规则）",
            text.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""),
        )
    }

    @Test
    fun bothRuleFilesExcludeSecurePrefs() {
        assertTrue("缺少 ${backupRules.path}", backupRules.isFile)
        assertTrue("缺少 ${extractionRules.path}", extractionRules.isFile)

        assertTrue(
            "backup_rules.xml 未排除 bookself_secure.xml，备份会把解不开的密文带到新机器",
            excludeRegex("bookself_secure.xml").containsMatchIn(backupRules.readText()),
        )
        assertTrue(
            "data_extraction_rules.xml 未排除 bookself_secure.xml（cloud-backup / device-transfer 都要排除）",
            excludeRegex("bookself_secure.xml").containsMatchIn(extractionRules.readText()),
        )

        val extraction = extractionRules.readText()
        assertTrue("cloud-backup 段必须有排除项", extraction.contains("<cloud-backup>"))
        assertTrue("device-transfer 段必须有排除项", extraction.contains("<device-transfer>"))
    }
}
