package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingTimeSyncTest {
    @Test fun deviceRetryNeverDuplicatesOrRegresses() {
        val day = "2026-12-08"
        val existing = mapOf(day to 60.0)
        assertEquals(existing, ReadingTimeSync.mergeDevice(existing, existing))
        assertEquals(existing, ReadingTimeSync.mergeDevice(existing, mapOf(day to 30.0, "corrupt" to 5.0)))
    }

    @Test fun peerSnapshotsSumAndClamp() {
        val day = "2026-12-08"
        assertEquals(100.0, ReadingTimeSync.totals(listOf(mapOf(day to 60.0), mapOf(day to 40.0), mapOf(day to Double.NEGATIVE_INFINITY)))[day]!!, 0.0)
        assertEquals(86400.0, ReadingTimeSync.totals(listOf(mapOf(day to 86400.0), mapOf(day to 1.0)))[day]!!, 0.0)
    }
}
