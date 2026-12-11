package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「文件大小」格式化纯函数：nil/0/负数、B 与 KB 边界、MB/GB 单位切换与一位小数。
 * 期望值与 iOS `BookFileSizeFormatterTests` 逐条一致（1024 进制，KB 及以上一位小数）。
 */
class FileSizeFormatterTest {

    @Test
    fun nullZeroAndNegativeRenderDash() {
        assertEquals("—", FileSizeFormatter.format(null))
        assertEquals("—", FileSizeFormatter.format(0L))
        // 负数是坏数据，按未知处理，不显示负数大小。
        assertEquals("—", FileSizeFormatter.format(-5L))
    }

    @Test
    fun bytesBelowOneKilobyteStayIntegerB() {
        assertEquals("1 B", FileSizeFormatter.format(1L))
        assertEquals("999 B", FileSizeFormatter.format(999L))
        assertEquals("1000 B", FileSizeFormatter.format(1000L))
    }

    @Test
    fun kilobyteBoundaryUsesOneDecimal() {
        assertEquals("1.0 KB", FileSizeFormatter.format(1024L))
        assertEquals("742.0 KB", FileSizeFormatter.format(742L * 1024L))
    }

    @Test
    fun megabyteAndGigabyteBoundaries() {
        assertEquals("1.0 MB", FileSizeFormatter.format(1_048_576L))
        assertEquals("9.0 MB", FileSizeFormatter.format(9_487_168L))
        assertEquals("1.1 GB", FileSizeFormatter.format(1_234_567_890L))
    }

    @Test
    fun localBookUsesRealFileLengthEvenIfRemoteSizeDiffers() {
        val local = Book(title = "本机书", origin = BookOrigin.local, remoteSize = 999L)
        assertEquals(12_345L, FileSizeFormatter.bookBytes(local, 12_345L))
    }

    @Test
    fun localBookWithoutFileFallsBackToRemoteSize() {
        val local = Book(title = "本机书", origin = BookOrigin.local, remoteSize = 4_096L)
        assertEquals(4_096L, FileSizeFormatter.bookBytes(local, null))
    }

    @Test
    fun serverBookUsesRemoteSizeOnly() {
        val server = Book(title = "服务器书", origin = BookOrigin.server, remoteSize = 8_388_608L)
        assertEquals(8_388_608L, FileSizeFormatter.bookBytes(server, 123L))
    }

    @Test
    fun noSizeAtAllResolvesToNull() {
        val localWithoutFile = Book(title = "无大小", origin = BookOrigin.local)
        assertEquals(null, FileSizeFormatter.bookBytes(localWithoutFile, null))
        // 服务器书忽略本机缓存文件长度，只看 remoteSize；remoteSize 也没有 → null。
        val serverWithoutSize = Book(title = "无大小", origin = BookOrigin.server)
        assertNull(FileSizeFormatter.bookBytes(serverWithoutSize, 42L))
    }
}
