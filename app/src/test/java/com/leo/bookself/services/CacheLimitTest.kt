package com.leo.bookself.services

import com.leo.bookself.model.CacheLimitOption
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P2-24 contract: `BookCache` must resolve its cold-start limit from the
 * persisted `bookself.serverSettings` (same JSON iOS `persistedLimit` reads),
 * falling back to the default 300 MB only when nothing valid is stored.
 */
class CacheLimitTest {

    private val defaultBytes = 300L * 1024 * 1024
    private val fiftyMegabytes = 50L * 1024 * 1024

    @Test
    fun missingSettingsFallsBackToDefault() {
        assertEquals(defaultBytes, cacheLimitFromStoredSettings(null))
        assertEquals(defaultBytes, cacheLimitFromStoredSettings(""))
        assertEquals(defaultBytes, cacheLimitFromStoredSettings("   "))
    }

    @Test
    fun storedLimitIsUsedOnColdStart() {
        val raw = """{"host":"192.168.1.20","share":"books","username":"leo","cacheLimitBytes":$fiftyMegabytes}"""
        assertEquals(fiftyMegabytes, cacheLimitFromStoredSettings(raw))
    }

    @Test
    fun decodedSettingsDefaultsOtherFieldsButKeepsLimit() {
        val raw = """{"cacheLimitBytes":${CacheLimitOption.ALL[1].bytes}}"""
        assertEquals(CacheLimitOption.ALL[1].bytes, cacheLimitFromStoredSettings(raw))
    }

    @Test
    fun nonPositiveLimitFallsBackToDefault() {
        assertEquals(defaultBytes, cacheLimitFromStoredSettings("""{"cacheLimitBytes":0}"""))
        assertEquals(defaultBytes, cacheLimitFromStoredSettings("""{"cacheLimitBytes":-1}"""))
    }

    @Test
    fun brokenJsonFallsBackToDefault() {
        assertEquals(defaultBytes, cacheLimitFromStoredSettings("{not json"))
    }
}
