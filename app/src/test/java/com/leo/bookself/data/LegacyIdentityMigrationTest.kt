package com.leo.bookself.data

import com.leo.bookself.model.ServerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 旧 Android 服务器身份（`serverURLText|normalizedFolderPath`）→ 新公式
 * （`smb://host:port/share/folder`，与 iOS 一致）的升级迁移。
 *
 * 不迁移会让老书的 `remoteShelfIdentity` 永远匹配不上 `serverIdentityFor(当前配置)`，
 * `RecordSyncCoordinator.isSyncable` 直接返回 false——阅读记录静默停止同步。
 */
class LegacyIdentityMigrationTest {

    private fun settings(
        host: String = "NAS.Local",
        port: Int = 445,
        share: String = "Books",
        folder: String = "library",
    ): ServerSettings = ServerSettings(
        host = host, port = port, share = share, username = "leo", folderPath = folder,
    )

    @Test
    fun legacyFormatIsExactlyTheOldFormula() {
        assertEquals("smb://NAS.Local/Books|/library", legacyServerIdentity(settings()))
        assertEquals("smb://NAS.Local/Books|/", legacyServerIdentity(settings(folder = "/")))
    }

    @Test
    fun legacyAndCurrentIdentitiesDiffer() {
        val s = settings()
        assertNotEquals(legacyServerIdentity(s), serverIdentityFor(s))
    }

    @Test
    fun legacyIdentityMapsBackToTheOwningProfile() {
        val profiles = listOf(
            settings(),
            settings(host = "other-nas", folder = "comics"),
        )
        val stored = legacyServerIdentity(profiles[1])
        // 与 LibraryRepository.migrateLegacyServerIdentities 相同的反查逻辑。
        val owner = profiles.firstOrNull { legacyServerIdentity(it) == stored }
        assertTrue(owner != null)
        assertEquals("smb://other-nas:445/Books/comics", serverIdentityFor(owner!!))
    }

    @Test
    fun newIdentityIsNotMistakenForLegacy() {
        val s = settings()
        val current = serverIdentityFor(s)
        val profiles = listOf(s)
        assertTrue("新公式身份必须已匹配现状，不能被反复迁移", profiles.any { serverIdentityFor(it) == current })
        assertTrue("新公式身份不应再被当成旧格式反查", profiles.none { legacyServerIdentity(it) == current })
    }

    @Test
    fun migrationIsIdempotentAcrossProfiles() {
        val profiles = listOf(settings(), settings(host = "other-nas"))
        var stored = legacyServerIdentity(profiles[0])
        // 第一次迁移：旧格式 → 新格式。
        val owner = profiles.firstOrNull { legacyServerIdentity(it) == stored }
        stored = serverIdentityFor(owner!!)
        // 第二次迁移：已经是新格式，任何 profile 的新公式都能直接命中，不再改动。
        assertTrue(profiles.any { serverIdentityFor(it) == stored })
    }
}
