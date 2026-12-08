package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import com.leo.bookself.model.ReaderLocator
import com.leo.bookself.model.iso8601Now
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class NasInteropTest {
    @Test fun readIosRecordAndWriteBackOverSmb() = runBlocking {
        val folder = System.getenv("BOOKSELF_NAS_FOLDER").orEmpty()
        assumeTrue(Regex("/Books/Bookself-Sync-Verification-[A-Za-z0-9]+(/[-A-Za-z0-9]+)?").matches(folder))
        val settings = ServerSettings(
            host = requireNotNull(System.getenv("BOOKSELF_NAS_HOST")),
            share = "personal_folder",
            username = "DKNAS",
            folderPath = folder,
        )
        val password = File(requireNotNull(System.getenv("BOOKSELF_NAS_SECRET_FILE"))).readText().trimEnd('\r', '\n')
        val key = requireNotNull(System.getenv("BOOKSELF_NAS_RECORD_KEY"))
        require(Regex("[0-9a-f]{24}").matches(key))
        val client = SmbClient()
        try {
            val store = SidecarStore(client, settings, password)
            val original = store.loadRecord(key)
            assertNotNull(original)
            assertEquals(10, original!!.page)
            assertEquals(ReaderLocator.encode("Text/Chapter 1.xhtml", 100, 0, "双端验证：续读"), original.locator)
            val locator = ReaderLocator.encode("Text/Chapter 1.xhtml", 124, 0, "双端验证：下一页")
            store.saveRecord(original.copy(page = 11, progress = 0.55, locator = locator, updatedAt = iso8601Now()))
            assertEquals(11, store.loadRecord(key)?.page)
            val day = "2040-12-01"
            val peerTotals = ReadingTimeSync.run(client, settings, password, "android-fixture", mapOf(day to 40.0))
            assertEquals(60.0, peerTotals[day])
            assertEquals(peerTotals, ReadingTimeSync.run(client, settings, password, "android-fixture", mapOf(day to 40.0)))
        } finally {
            client.disconnect()
        }
    }
}
