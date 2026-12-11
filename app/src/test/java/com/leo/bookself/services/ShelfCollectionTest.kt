package com.leo.bookself.services

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ShelfCollectionTest {
    private fun sample() = listOf(
        ShelfCollection("a", "想读", listOf("x.epub")),
        ShelfCollection("b", "已买", emptyList()),
        ShelfCollection("c", "文学", listOf("y.epub", "z.epub")),
    )

    @Test fun remoteMembershipSurvivesMovingLibraryFolder() {
        assertEquals("Novel.epub", ShelfCollection.bookKey("unused", "/Old/Novel.epub", "/Old"))
        assertEquals("Novel.epub", ShelfCollection.bookKey("unused", "/New/Novel.epub", "/New"))
        assertNull(ShelfCollection.bookKey("unused", "/Old-B/Novel.epub", "/Old"))
        assertEquals("book-1", ShelfCollection.bookKey("book-1", null, null))
    }

    @Test fun deleteRemovesOnlyTargetAndKeepsOtherCollections() {
        val remaining = ShelfCollectionRules.delete(sample(), "b")
        assertEquals(listOf("a", "c"), remaining.map { it.id })
        assertEquals(listOf("x.epub"), remaining.first { it.id == "a" }.bookKeys)
        assertEquals(listOf("y.epub", "z.epub"), remaining.first { it.id == "c" }.bookKeys)
    }

    @Test fun deleteUnknownCollectionFailsWithFriendlyMessage() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShelfCollectionRules.delete(sample(), "missing")
        }
        assertEquals("这个收藏夹已不存在，请刷新书库后重试。", error.message)
    }

    @Test fun renameTrimsNameAndOnlyChangesTarget() {
        val renamed = ShelfCollectionRules.rename(sample(), "c", "  新文学  ")
        assertEquals("新文学", renamed.first { it.id == "c" }.name)
        assertEquals(listOf("y.epub", "z.epub"), renamed.first { it.id == "c" }.bookKeys)
        assertEquals("想读", renamed.first { it.id == "a" }.name)
        assertEquals("已买", renamed.first { it.id == "b" }.name)
    }

    @Test fun renameRejectsBlankName() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShelfCollectionRules.rename(sample(), "a", "   ")
        }
        assertEquals("收藏夹名称需为 1 至 80 个字符。", error.message)
    }

    @Test fun renameCountsCodePointsNotUtf16Length() {
        val eighty = "😀".repeat(80)
        assertEquals(160, eighty.length)
        val renamed = ShelfCollectionRules.rename(sample(), "b", eighty)
        assertEquals(eighty, renamed.first { it.id == "b" }.name)

        val tooLong = "😀".repeat(81)
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShelfCollectionRules.rename(sample(), "b", tooLong)
        }
        assertEquals("收藏夹名称需为 1 至 80 个字符。", error.message)
    }

    @Test fun renameRejectsNameAlreadyUsedByAnotherCollection() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShelfCollectionRules.rename(sample(), "b", " 想读 ")
        }
        assertEquals("当前书库已有同名收藏夹，请换一个名称。", error.message)
    }

    @Test fun renameAllowsKeepingItsOwnName() {
        val renamed = ShelfCollectionRules.rename(sample(), "a", "想读")
        assertEquals("想读", renamed.first { it.id == "a" }.name)
        assertEquals(3, renamed.size)
    }

    @Test fun renameUnknownCollectionFailsBeforeNameValidation() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ShelfCollectionRules.rename(sample(), "missing", "新名字")
        }
        assertEquals("这个收藏夹已不存在，请刷新书库后重试。", error.message)
    }
}
