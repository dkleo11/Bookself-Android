package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 书库左上角选择器的主文案：自定义名称优先，未命名时回退服务器地址。
 *
 * 与 iOS `ServerSettings.selectorTitle` 同一口径，避免两端显示不一致。
 */
class ServerSettingsSelectorTitleTest {

    @Test
    fun namedServerShowsCustomName() {
        val settings = ServerSettings(
            name = "家庭服务器",
            host = "192.168.1.20",
            share = "books",
            username = "leo",
        )
        assertEquals("家庭服务器", settings.selectorTitle)
    }

    @Test
    fun nameIsTrimmedBeforeDisplay() {
        val settings = ServerSettings(
            name = "  书房 NAS  ",
            host = "nas.local",
            share = "library",
            username = "leo",
        )
        assertEquals("书房 NAS", settings.selectorTitle)
    }

    @Test
    fun blankNameFallsBackToServerAddress() {
        val settings = ServerSettings(
            name = "   ",
            host = "nas.local",
            port = 445,
            share = "library",
            username = "leo",
        )
        assertEquals("smb://nas.local/library", settings.selectorTitle)
    }

    @Test
    fun blankNameKeepsNonDefaultPortInAddress() {
        val settings = ServerSettings(
            name = "",
            host = "nas.local",
            port = 446,
            share = "library",
            username = "leo",
        )
        assertEquals("smb://nas.local:446/library", settings.selectorTitle)
    }

    @Test
    fun unsetNameDoesNotUseShareName() {
        // displayName 会退回共享名；选择器不允许，必须回退完整地址。
        val settings = ServerSettings(
            name = "",
            host = "nas.local",
            share = "library",
            username = "leo",
        )
        assertEquals("library", settings.displayName)
        assertEquals("smb://nas.local/library", settings.selectorTitle)
    }
}
