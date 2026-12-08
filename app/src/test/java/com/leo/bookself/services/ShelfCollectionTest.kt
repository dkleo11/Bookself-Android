package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShelfCollectionTest {
    @Test fun remoteMembershipSurvivesMovingLibraryFolder() {
        assertEquals("Novel.epub", ShelfCollection.bookKey("unused", "/Old/Novel.epub", "/Old"))
        assertEquals("Novel.epub", ShelfCollection.bookKey("unused", "/New/Novel.epub", "/New"))
        assertNull(ShelfCollection.bookKey("unused", "/Old-B/Novel.epub", "/Old"))
        assertEquals("book-1", ShelfCollection.bookKey("book-1", null, null))
    }
}
