package com.leo.bookself.data

import com.leo.bookself.services.ShelfCollection
import com.leo.bookself.services.ShelfCollectionRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收藏夹删除 / 重命名后的仓库 UI 状态契约：
 *  - 列表立即换成 store 返回的新列表；
 *  - 删除的若是当前选中项，selectedCollectionId 置空（书库回到「全部」）；
 *  - 删除别的收藏夹不影响当前选中项；重命名保持 id 与选中项。
 */
class CollectionStateTest {

    private fun sample() = listOf(
        ShelfCollection("a", "想读", listOf("x.epub")),
        ShelfCollection("b", "已买"),
        ShelfCollection("c", "文学", listOf("y.epub")),
    )

    private fun state(
        selected: String?,
        collections: List<ShelfCollection> = sample(),
    ) = LibraryRepository.CollectionUiState(
        tag = "local",
        collections = collections,
        loaded = true,
        selectedCollectionId = selected,
    )

    @Test
    fun deletingSelectedCollectionClearsSelectionBackToAll() {
        val existing = sample()
        val remaining = ShelfCollectionRules.delete(existing, "b")
        val next = collectionStateAfterDelete(state(selected = "b"), remaining, "b")

        assertNull(next.selectedCollectionId)
        assertEquals(listOf("a", "c"), next.collections.map { it.id })
        assertEquals("b", next.deletedId)
        assertFalse(next.busy)
        assertNull(next.error)
    }

    @Test
    fun deletingAnotherCollectionKeepsSelection() {
        val existing = sample()
        val remaining = ShelfCollectionRules.delete(existing, "a")
        val next = collectionStateAfterDelete(state(selected = "c"), remaining, "a")

        assertEquals("c", next.selectedCollectionId)
        assertEquals(listOf("b", "c"), next.collections.map { it.id })
    }

    @Test
    fun renamingUpdatesNameAndKeepsSelectionAndMembers() {
        val existing = sample()
        val updated = ShelfCollectionRules.rename(existing, "c", " 新文学 ")
        val next = collectionStateAfterRename(state(selected = "c"), updated, "c")

        assertEquals("新文学", next.collections.first { it.id == "c" }.name)
        assertEquals(listOf("y.epub"), next.collections.first { it.id == "c" }.bookKeys)
        assertEquals("c", next.selectedCollectionId)
        assertEquals("c", next.renamedId)
        assertFalse(next.busy)
        assertTrue(next.error == null)
    }

    @Test
    fun renameKeepsSelectionForOtherSelectedCollection() {
        val existing = sample()
        val updated = ShelfCollectionRules.rename(existing, "b", "待读")
        val next = collectionStateAfterRename(state(selected = "a"), updated, "b")

        assertEquals("a", next.selectedCollectionId)
        assertEquals("待读", next.collections.first { it.id == "b" }.name)
    }

    /**
     * 重命名撞上远端同名收藏夹时写前合并会移除原 id（成员并进同名那份）：
     * 若被合并掉的正是当前选中项，筛选也必须回到「全部」，否则顶栏会挂着不存在的收藏夹。
     */
    @Test
    fun renamingIntoExistingNameDropsMergedAwaySelection() {
        val merged = listOf(
            ShelfCollection("a", "想读", listOf("x.epub", "q.epub")),
            ShelfCollection("c", "文学", listOf("y.epub")),
        )
        val next = collectionStateAfterRename(state(selected = "b"), merged, "b")

        assertNull(next.selectedCollectionId)
        assertEquals(listOf("a", "c"), next.collections.map { it.id })
        assertEquals(
            "重名合并后成员应并进同名收藏夹",
            listOf("x.epub", "q.epub"),
            next.collections.first { it.id == "a" }.bookKeys,
        )
    }

    /** store 返回的列表里已经没有当前选中项（另一台设备删了它）时，同样回到「全部」。 */
    @Test
    fun danglingSelectionAfterRemoteChangeFallsBackToAll() {
        val remaining = sample().filterNot { it.id == "a" }
        val next = collectionStateAfterDelete(state(selected = "a"), remaining, "a")

        assertNull(next.selectedCollectionId)
        assertEquals(listOf("b", "c"), next.collections.map { it.id })
    }
}
