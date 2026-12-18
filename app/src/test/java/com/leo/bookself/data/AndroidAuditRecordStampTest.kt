package com.leo.bookself.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AND-P1-07：判断服务器记录是否变化，只能比同一台服务器前后两次目录枚举的
 * `(modified, size)`；绝不能拿 NAS mtime 与记录里的 `updatedAt`（设备时钟）比。
 */
class AndroidAuditRecordStampTest {

    @Test
    fun `identical stamp means the server file did not move`() {
        val stamp = RecordStamp(modified = 1_700_000_000_000L, size = 512L)
        assertFalse(recordNeedsPull(stamp, stamp))
    }

    @Test
    fun `byte count change alone triggers a pull`() {
        assertTrue(
            recordNeedsPull(
                RecordStamp(modified = 1_700_000_000_000L, size = 640L),
                RecordStamp(modified = 1_700_000_000_000L, size = 512L),
            ),
        )
    }

    @Test
    fun `modified time change alone triggers a pull`() {
        assertTrue(
            recordNeedsPull(
                RecordStamp(modified = 1_700_000_030_000L, size = 512L),
                RecordStamp(modified = 1_700_000_000_000L, size = 512L),
            ),
        )
    }

    @Test
    fun `first pull has no previous stamp so it always reads`() {
        assertTrue(recordNeedsPull(RecordStamp(modified = 1L, size = 1L), null))
    }

    @Test
    fun `nas clock far behind the device clock still triggers a pull`() {
        // NAS 的 mtime 属于服务器时钟，比本机记录里的 updatedAt 慢一小时是常态。
        // 旧实现 `modified <= baselineMillis + 2s` 会据此整轮跳过拉取，进度就此卡住。
        val nasModified = 1_000_000L
        val deviceBaselineMillis = nasModified + 3_600_000L
        assertTrue(
            recordNeedsPull(
                RecordStamp(modified = nasModified, size = 700L),
                RecordStamp(modified = nasModified, size = 640L),
                baselineUpdatedAtMillis = deviceBaselineMillis,
            ),
        )
    }
}
