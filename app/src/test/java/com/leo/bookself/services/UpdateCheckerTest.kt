package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

/**
 * 更新检查的纯逻辑回归测试：版本 / 构建号比较、渠道匹配、一次性提示键、节流。
 * 覆盖需求里的「新/旧版、去重、节流、自动关闭」，并证明同一条目不会被另一个渠道误用。
 */
class UpdateCheckerTest {

    // MARK: 版本 / 构建号比较（versionName + versionCode）

    @Test
    fun newerVersionIsNewer() {
        assertTrue(UpdateLogic.isNewer("1.1", "2", "1.0", 1))
    }

    @Test
    fun olderOrEqualVersionIsNotNewer() {
        assertFalse(UpdateLogic.isNewer("0.9", "9", "1.0", 1))
        assertFalse(UpdateLogic.isNewer("1.0", "1", "1.0", 1))
        assertFalse(UpdateLogic.isNewer("1.0.0", "1", "1.0", 1))
    }

    @Test
    fun versionComparedNumericallyNotLexically() {
        assertTrue(UpdateLogic.isNewer("1.10", "1", "1.9", 99))
        assertFalse(
            "版本号更低时，更大的构建号不能把它判成新版",
            UpdateLogic.isNewer("1.9", "100", "1.10", 1),
        )
    }

    @Test
    fun buildBumpOnSameVersionCountsAsNewer() {
        assertTrue(UpdateLogic.isNewer("1.0", "12", "1.0", 11))
        assertFalse(UpdateLogic.isNewer("1.0", "11", "1.0", 12))
    }

    @Test
    fun unparsableBuildFallsBackToVersion() {
        assertTrue(UpdateLogic.isNewer("2.0", "beta", "1.0", 3))
        assertFalse(UpdateLogic.isNewer("1.0", "beta", "1.0", 3))
        assertFalse(UpdateLogic.isNewer("", "", "1.0", 1))
    }

    // MARK: 一次性提示键

    @Test
    fun promptKeyIncludesVersionAndBuild() {
        assertEquals("1.1/2", UpdateLogic.promptKey("1.1", "2"))
        assertEquals("1.1/3", UpdateLogic.promptKey(" 1.1 ", "3"))
        assertFalse(UpdateLogic.promptKey("1.1", "2") == UpdateLogic.promptKey("1.1", "3"))
    }

    // MARK: 节流 / 自动关闭

    @Test
    fun throttleWindow() {
        val now = 1_000_000L
        val interval = UpdateChecker.AUTO_INTERVAL_MS
        assertTrue(UpdateLogic.isDue(null, now, autoEnabled = true, intervalMs = interval))
        assertFalse(UpdateLogic.isDue(now - 60_000, now, autoEnabled = true, intervalMs = interval))
        assertTrue(UpdateLogic.isDue(now - interval - 1, now, autoEnabled = true, intervalMs = interval))
        assertFalse(
            "自动检查关闭后永远不检查",
            UpdateLogic.isDue(null, now, autoEnabled = false, intervalMs = interval),
        )
    }

    // MARK: 一次性提示（检查结论）

    @Test
    fun newVersionDecidesPrompt() {
        val decision = UpdateLogic.decide("9.9", "99", "1.0", 1, promptedKey = null)
        assertTrue("新版必须提示", decision is UpdateLogic.Decision.Prompt)
        assertEquals("9.9/99", (decision as UpdateLogic.Decision.Prompt).key)
    }

    @Test
    fun sameVersionAndBuildIsAlreadyNotified() {
        val decision = UpdateLogic.decide("9.9", "99", "1.0", 1, promptedKey = "9.9/99")
        assertTrue(decision is UpdateLogic.Decision.AlreadyNotified)
    }

    @Test
    fun olderVersionDecidesUpToDate() {
        val decision = UpdateLogic.decide("0.9", "9", "1.0", 1, promptedKey = null)
        assertTrue(decision is UpdateLogic.Decision.UpToDate)
    }

    @Test
    fun nextVersionPromptsAgain() {
        val decision = UpdateLogic.decide("9.10", "100", "1.0", 1, promptedKey = "9.9/99")
        assertTrue(decision is UpdateLogic.Decision.Prompt)
        assertEquals("9.10/100", (decision as UpdateLogic.Decision.Prompt).key)
    }

    @Test
    fun sameVersionNewBuildPromptsAgain() {
        val decision = UpdateLogic.decide("9.9", "100", "9.9", 99, promptedKey = "9.9/99")
        assertTrue("同版本换构建号要重新提示", decision is UpdateLogic.Decision.Prompt)
    }

    // MARK: 官方软件源（硬编码，设置里不可更改）
    //
    // 旧行为（≤1.1.1）：设置页可编辑 updateFeedUrl / updateReleasePageUrl，
    // 清空软件源后自动检查与手动检查都不再发请求。该行为已废弃：地址恒为
    // 官方常量，旧 prefs 键只在 UpdateChecker 构造时清除，下面的测试锁定新语义。

    @Test
    fun officialFeedAndReleasePageAreHardcoded() {
        assertEquals("https://dkleo11.github.io/Bookself-Android/source.json",
                     UpdateChecker.OFFICIAL_FEED_URL)
        assertEquals("https://github.com/dkleo11/Bookself-Android/releases/latest",
                     UpdateChecker.OFFICIAL_RELEASE_PAGE_URL)
    }

    @Test
    fun promptDownloadLinkIsAlwaysOfficial() {
        val prompt = UpdateChecker.Prompt("9.9", "99", "说明")
        assertEquals(UpdateChecker.OFFICIAL_RELEASE_PAGE_URL, prompt.releasePageUrl)
    }

    @Test
    fun legacyCustomSourceValuesAreClearedOnUpgrade() {
        val prefs = FakeSharedPreferences(
            mutableMapOf<String, Any?>(
                UpdateChecker.LEGACY_KEY_FEED_URL to "https://example.com/custom-source.json",
                UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL to "https://example.com/releases",
                UpdateChecker.KEY_AUTO to false,
            ),
        )
        clearLegacyUpdateSourcePrefs(prefs)
        assertFalse("旧的自定义软件源键必须被清除", prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL))
        assertFalse("旧的自定义发布页键必须被清除", prefs.contains(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL))
        assertFalse("自动检查开关不能被清理误伤", prefs.getBoolean(UpdateChecker.KEY_AUTO, true))
    }

    @Test
    fun legacyEmptyFeedMigratesToAutoCheckOff() {
        val prefs = FakeSharedPreferences(
            mutableMapOf<String, Any?>(
                // 旧版「显式清空软件源」= 用户不想请求任何更新源。
                UpdateChecker.LEGACY_KEY_FEED_URL to "",
                UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL to "https://example.com/releases",
                UpdateChecker.KEY_LAST_CHECK to 123_456_789L,
                UpdateChecker.KEY_PROMPTED to "9.9/99",
            ),
        )
        clearLegacyUpdateSourcePrefs(prefs)
        assertFalse("旧的自定义软件源键必须被清除", prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL))
        assertFalse("旧的自定义发布页键必须被清除", prefs.contains(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL))
        assertTrue("空源迁移必须写入 KEY_AUTO", prefs.contains(UpdateChecker.KEY_AUTO))
        assertFalse(
            "旧版清空软件源 = 不检查更新，升级后必须保持关闭",
            prefs.getBoolean(UpdateChecker.KEY_AUTO, true),
        )
        assertEquals("迁移应合并为一次 Editor 写入", 1, prefs.editCount)
        assertEquals("不得误删节流时间", 123_456_789L, prefs.getLong(UpdateChecker.KEY_LAST_CHECK, -1L))
        assertEquals("不得误删已提示版本", "9.9/99", prefs.getString(UpdateChecker.KEY_PROMPTED, null))
    }

    @Test
    fun legacyCustomOrMissingFeedKeepsAutoCheckDefault() {
        // 非空自定义源：自定义地址已作废，只删旧键；不写 KEY_AUTO，保持默认「开启」。
        val custom = FakeSharedPreferences(
            mutableMapOf<String, Any?>(
                UpdateChecker.LEGACY_KEY_FEED_URL to "https://example.com/custom-source.json",
                UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL to "https://example.com/releases",
                UpdateChecker.KEY_LAST_CHECK to 42L,
                UpdateChecker.KEY_PROMPTED to "1.2/3",
            ),
        )
        clearLegacyUpdateSourcePrefs(custom)
        assertFalse("旧的自定义软件源键必须被清除", custom.contains(UpdateChecker.LEGACY_KEY_FEED_URL))
        assertFalse("旧的自定义发布页键必须被清除", custom.contains(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL))
        assertFalse("非空源迁移不得写入 KEY_AUTO", custom.contains(UpdateChecker.KEY_AUTO))
        assertTrue("自动检查保持默认开启", custom.getBoolean(UpdateChecker.KEY_AUTO, true))
        assertEquals("迁移应合并为一次 Editor 写入", 1, custom.editCount)
        assertEquals("不得误删节流时间", 42L, custom.getLong(UpdateChecker.KEY_LAST_CHECK, -1L))
        assertEquals("不得误删已提示版本", "1.2/3", custom.getString(UpdateChecker.KEY_PROMPTED, null))

        // 两个旧键都不存在：直接返回，不创建 Editor，也不碰任何现有键。
        val untouched = FakeSharedPreferences(
            mutableMapOf<String, Any?>(
                UpdateChecker.KEY_LAST_CHECK to 7L,
                UpdateChecker.KEY_PROMPTED to "x/y",
            ),
        )
        clearLegacyUpdateSourcePrefs(untouched)
        assertEquals("无旧键时不得创建 Editor", 0, untouched.editCount)
        assertTrue("无旧键时自动检查保持默认开启", untouched.getBoolean(UpdateChecker.KEY_AUTO, true))
        assertEquals("不得误改节流时间", 7L, untouched.getLong(UpdateChecker.KEY_LAST_CHECK, -1L))
        assertEquals("不得误改已提示版本", "x/y", untouched.getString(UpdateChecker.KEY_PROMPTED, null))
    }

    // MARK: 软件源解析（渠道分开）

    private fun feed(
        iosVersion: String = "9.9",
        iosBuild: Int = 99,
        androidVersion: String = "7.7",
        androidBuild: Int = 77,
    ): String = """
        {
          "name": "Bookself",
          "apps": [
            {
              "name": "Bookself",
              "bundleIdentifier": "com.leo.bookself",
              "platform": "ios",
              "versions": [
                { "version": "$iosVersion", "buildVersion": $iosBuild, "localizedDescription": "iOS 9.9 说明" },
                { "version": "1.0", "buildVersion": 1, "localizedDescription": "旧版" }
              ]
            },
            {
              "name": "Bookself Android",
              "platform": "android",
              "androidPackageName": "com.leo.bookself",
              "versions": [
                { "version": "$androidVersion", "buildVersion": $androidBuild, "localizedDescription": "Android 7.7 说明" }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun feedPicksAndroidEntryForAndroidChannel() {
        val latest = UpdateFeed.latest(feed(), UpdateChannel.ANDROID, "com.leo.bookself")
        assertEquals("7.7", latest.version)
        assertEquals("77", latest.build)
        assertEquals("Android 7.7 说明", latest.notes)
    }

    @Test
    fun feedPicksIosEntryForIosChannel() {
        val latest = UpdateFeed.latest(feed(), UpdateChannel.IOS, "com.leo.bookself")
        assertEquals("9.9", latest.version)
        assertEquals("99", latest.build)
    }

    @Test
    fun feedAcceptsNumericScalars() {
        val json = """
            { "apps": [ { "androidPackageName": "com.leo.bookself", "versions": [ { "version": 2, "buildVersion": "20" } ] } ] }
        """.trimIndent()
        val latest = UpdateFeed.latest(json, UpdateChannel.ANDROID, "com.leo.bookself")
        assertEquals("2", latest.version)
        assertEquals("20", latest.build)
    }

    @Test
    fun feedMissingChannelThrows() {
        val json = """{ "apps": [ { "bundleIdentifier": "com.other.app", "versions": [ { "version": "1.0", "buildVersion": 1 } ] } ] }"""
        val error = runCatching { UpdateFeed.latest(json, UpdateChannel.ANDROID, "com.leo.bookself") }
        assertTrue(error.exceptionOrNull() is UpdateFeedError.MissingChannel)
    }

    @Test
    fun feedGarbageThrows() {
        val error = runCatching { UpdateFeed.latest("<html>nope", UpdateChannel.ANDROID, "com.leo.bookself") }
        assertTrue(error.exceptionOrNull() is UpdateFeedError.Unreadable)
    }

    @Test
    fun feedWithoutAppsThrows() {
        val error = runCatching { UpdateFeed.latest("""{"name":"x"}""", UpdateChannel.ANDROID, "com.leo.bookself") }
        assertTrue(error.exceptionOrNull() is UpdateFeedError.Unreadable)
    }

    // MARK: 一键下载安装（源字段解析、官网白名单、文件头与大小校验）

    @Test
    fun feedParsesDownloadUrlAndSize() {
        val json = """
            {
              "apps": [
                {
                  "androidPackageName": "com.leo.bookself",
                  "versions": [
                    {
                      "version": "1.1.4",
                      "buildVersion": "8",
                      "downloadURL": "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.4/Bookself-1.1.4.apk",
                      "size": 34383323,
                      "localizedDescription": "一键更新"
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val latest = UpdateFeed.latest(json, UpdateChannel.ANDROID, "com.leo.bookself")
        assertEquals("https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.4/Bookself-1.1.4.apk", latest.downloadUrl)
        assertEquals(34383323L, latest.sizeBytes)
    }

    @Test
    fun feedPicksNewestEvenWhenVersionsUnsorted() {
        val json = """
            {
              "apps": [
                {
                  "androidPackageName": "com.leo.bookself",
                  "versions": [
                    { "version": "1.1.2", "buildVersion": "6", "downloadURL": "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.2/Bookself-1.1.2.apk" },
                    { "version": "1.1.4", "buildVersion": "8", "downloadURL": "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.4/Bookself-1.1.4.apk" },
                    { "version": "1.1.3", "buildVersion": "7" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val latest = UpdateFeed.latest(json, UpdateChannel.ANDROID, "com.leo.bookself")
        assertEquals("1.1.4", latest.version)
        assertEquals("8", latest.build)
    }

    @Test
    fun trustedDownloadUrlAllowlist() {
        assertTrue(
            UpdateLogic.isTrustedDownloadUrl(
                "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.3/Bookself-1.1.3.apk",
            ),
        )
        assertFalse(
            "HTTP 明文地址必须拒绝",
            UpdateLogic.isTrustedDownloadUrl(
                "http://github.com/dkleo11/Bookself-Android/releases/download/v1.1.3/Bookself-1.1.3.apk",
            ),
        )
        assertFalse(
            "非 github.com 域名必须拒绝",
            UpdateLogic.isTrustedDownloadUrl(
                "https://evil.example.com/dkleo11/Bookself-Android/releases/download/v1.1.3/Bookself-1.1.3.apk",
            ),
        )
        assertFalse(
            "其他仓库地址必须拒绝",
            UpdateLogic.isTrustedDownloadUrl(
                "https://github.com/other/Repo/releases/download/v1.1.3/Bookself-1.1.3.apk",
            ),
        )
        assertFalse(
            "路径穿越必须拒绝",
            UpdateLogic.isTrustedDownloadUrl(
                "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.3/../../evil/a.apk",
            ),
        )
        assertFalse(
            "非 apk 文件必须拒绝",
            UpdateLogic.isTrustedDownloadUrl(
                "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.3/Bookself-1.1.3.zip",
            ),
        )
        assertFalse(UpdateLogic.isTrustedDownloadUrl(null))
    }

    @Test
    fun trustedRedirectUrlAllowlist() {
        assertTrue(
            UpdateLogic.isTrustedRedirectUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-2e65be/123/456",
            ),
        )
        assertTrue(
            UpdateLogic.isTrustedRedirectUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset-2e65be/123",
            ),
        )
        assertTrue(
            UpdateLogic.isTrustedRedirectUrl(
                "https://github-releases.githubusercontent.com/123/456",
            ),
        )
        assertTrue(
            UpdateLogic.isTrustedRedirectUrl(
                "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.3/Bookself-1.1.3.apk",
            ),
        )
        assertFalse(
            UpdateLogic.isTrustedRedirectUrl(
                "http://objects.githubusercontent.com/asset.apk",
            ),
        )
        assertFalse(
            UpdateLogic.isTrustedRedirectUrl(
                "https://cdn.evil.example.com/Bookself.apk",
            ),
        )
    }

    @Test
    fun apkFileNameSanitizesUnsafeCharacters() {
        assertEquals("Bookself-1.1.3-7.apk", UpdateLogic.apkFileName("1.1.3", "7"))
        val sanitized = UpdateLogic.apkFileName("../1.2/3", "8/9")
        assertFalse(sanitized.contains(".."))
        assertFalse(sanitized.contains("/"))
        assertEquals("Bookself-_1.2_3-8_9.apk", sanitized)
    }

    @Test
    fun validateDownloadedFileChecksHeaderAndSize() {
        val dir = createTempDirectory("bookself-update-test").toFile()
        try {
            val valid = File(dir, "valid.apk").apply {
                writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00))
            }
            assertNull(UpdateLogic.validateDownloadedFile(valid, expectedSizeBytes = 6L))
            assertNull(UpdateLogic.validateDownloadedFile(valid, expectedSizeBytes = null))
            assertTrue(UpdateLogic.validateDownloadedFile(valid, expectedSizeBytes = 100L) != null)

            val badHeader = File(dir, "bad.apk").apply {
                writeBytes("<html>404</html>".toByteArray())
            }
            assertTrue(UpdateLogic.validateDownloadedFile(badHeader, expectedSizeBytes = null) != null)

            val empty = File(dir, "empty.apk").apply { writeBytes(ByteArray(0)) }
            assertTrue(UpdateLogic.validateDownloadedFile(empty, expectedSizeBytes = null) != null)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun promptCanDirectInstallChecksOfficialUrl() {
        val trusted = UpdateChecker.Prompt(
            version = "1.1.4",
            build = "8",
            notes = "notes",
            downloadUrl = "https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.4/Bookself-1.1.4.apk",
            sizeBytes = 1234L,
        )
        assertTrue(trusted.canDirectInstall)

        val untrusted = UpdateChecker.Prompt(
            version = "1.1.4",
            build = "8",
            notes = "notes",
            downloadUrl = "https://example.com/evil.apk",
            sizeBytes = 1234L,
        )
        assertFalse(untrusted.canDirectInstall)
        assertNull(untrusted.trustedDownloadUrl)
    }
}
