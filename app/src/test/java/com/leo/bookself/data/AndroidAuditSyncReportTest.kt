package com.leo.bookself.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AND-P2-04：`FullSyncReport.succeeded` 必须把「还有待重试」和「有冲突」也算成未完成。
 *
 * 旧实现只看 `recordFailures`：首轮写失败但已落 pending（failures=0、remaining>0）
 * 会被显示成「同步成功」，用户以为进度已上云，关掉 App 后再没人重试。
 */
class AndroidAuditSyncReportTest {

    private fun cleanReport() = FullSyncReport(
        libraryCount = 3,
        planSynced = true,
        homeSynced = true,
        collectionsCount = 2,
    )

    @Test
    fun `clean report counts as succeeded`() {
        assertTrue(cleanReport().succeeded)
    }

    @Test
    fun `records still pending make the sync unfinished`() {
        assertFalse(cleanReport().copy(recordsRemainingPending = 2).succeeded)
    }

    @Test
    fun `record conflicts make the sync unfinished`() {
        assertFalse(cleanReport().copy(recordConflicts = 1).succeeded)
    }
}
