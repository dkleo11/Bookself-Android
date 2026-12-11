package com.leo.bookself.model

import java.util.Locale

/**
 * 详情页「文件大小」的展示格式，纯函数，可 JVM 单测。
 *
 * 规则与 iOS `BookFileSizeFormatter` 逐字节对齐：
 * - 单位 B / KB / MB / GB，1024 进制；
 * - KB 及以上保留一位小数，B 取整；
 * - null / 0 / 负数 → 「—」（空文件不显示 `0 B`，避免看着像正常读数）。
 * - 小数点固定用 `Locale.US`，不受系统区域设置影响。
 */
object FileSizeFormatter {

    fun format(bytes: Long?): String {
        if (bytes == null || bytes <= 0L) return "—"
        if (bytes < 1024L) return "$bytes B"
        val kilobytes = bytes.toDouble() / 1024
        if (kilobytes < 1024) return decimal(kilobytes, "KB")
        val megabytes = kilobytes / 1024
        if (megabytes < 1024) return decimal(megabytes, "MB")
        return decimal(megabytes / 1024, "GB")
    }

    /**
     * 详情页取数：本机书用磁盘上的真实文件长度；服务器书用同步元数据里的
     * [Book.remoteSize]；本机文件缺失时退回 remoteSize；两处都拿不到 → null
     * （由 [format] 显示「—」），绝不猜一个看起来合理的数字。
     *
     * `localFileLength` 由调用方在 IO 线程上取（`File.length()` 是磁盘 IO），
     * 本函数本身无 IO，可直接单测。
     */
    fun bookBytes(book: Book, localFileLength: Long?): Long? {
        if (book.originResolved == BookOrigin.local && localFileLength != null) {
            return localFileLength
        }
        return book.remoteSize
    }

    /** 小数点固定为「.」（与 iOS 的 `en_US_POSIX` 一致），`%.1f` 为四舍五入。 */
    private fun decimal(value: Double, unit: String): String =
        java.lang.String.format(Locale.US, "%.1f %s", value, unit)
}
