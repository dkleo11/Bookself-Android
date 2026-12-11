package com.leo.bookself.services

import com.leo.bookself.data.LibrarySource
import com.leo.bookself.model.Book
import com.leo.bookself.model.BookFormat
import com.leo.bookself.model.BookOrigin
import com.leo.bookself.model.ServerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「书库位置 = 某台服务器时导入自动上传」的纯逻辑契约：
 * 是否上传、服务器落点文件名/路径、Book 改写、初始阅读记录字段。
 *
 * 这些值一旦和刷新服务器书库 / 记录同步的口径分叉，就会表现为
 * 「卡片出现了但打开没进度」「另一端看不到这本书」。
 */
class ImportServerShelfTest {

    private fun settings(
        folder: String = "/library/",
        host: String = "NAS.Local",
        share: String = "Books",
        username: String = "leo",
    ): ServerSettings = ServerSettings(
        host = host,
        port = 445,
        share = share,
        username = username,
        folderPath = folder,
    )

    private fun importedBook(
        id: String = "abcdef1234567890",
        fileName: String? = "abcdef123456-三体.epub",
        format: BookFormat = BookFormat.epub,
        title: String = "三体",
    ): Book = Book(
        id = id,
        title = title,
        format = format,
        fileName = fileName,
        origin = BookOrigin.local,
    )

    // MARK: - 是否上传

    @Test
    fun uploadsOnlyWhenServerLocationSelectedAndConfigured() {
        assertTrue(shouldUploadImportToServer(LibrarySource.SERVER, settings()))
        // 本机位置永远保持原行为。
        assertFalse(shouldUploadImportToServer(LibrarySource.LOCAL, settings()))
        // 服务器位置但配置被清空：不上传，调用方保留本机书并提示。
        assertFalse(shouldUploadImportToServer(LibrarySource.SERVER, settings(host = "")))
        assertFalse(shouldUploadImportToServer(LibrarySource.SERVER, settings(username = "")))
        assertFalse(shouldUploadImportToServer(LibrarySource.SERVER, settings(share = "")))
    }

    // MARK: - 服务器落点

    @Test
    fun serverFileNameDropsLocalStoredIdPrefix() {
        // 本机落盘名是 `<id 前 12 位>-<原文件名>`；服务器上要恢复用户看得懂的名字。
        assertEquals("三体.epub", serverFileNameForImportedBook(importedBook()))
    }

    @Test
    fun serverFileNameSanitizesIllegalCharactersAndKeepsExtension() {
        val book = importedBook(fileName = "abcdef123456-我的/书:上.epub")
        assertEquals("我的-书-上.epub", serverFileNameForImportedBook(book))
    }

    /** DocumentProvider 丢了 DISPLAY_NAME 时 Book 只有书名：补上格式扩展名，别落成无扩展名文件。 */
    @Test
    fun serverFileNameFallsBackToTitleAndFormat() {
        val book = importedBook(fileName = null, format = BookFormat.pdf, title = "论文")
        assertEquals("论文.pdf", serverFileNameForImportedBook(book))
    }

    @Test
    fun serverPathUsesNormalizedConfiguredFolder() {
        assertEquals(
            "/library/三体.epub",
            serverPathForImportedBook(settings(folder = "/library/"), importedBook()),
        )
        assertEquals(
            "/三体.epub",
            serverPathForImportedBook(settings(folder = "/"), importedBook()),
        )
    }

    // MARK: - Book 改写

    @Test
    fun uploadedBookUsesStableServerIdentityAndCarriesMetadata() {
        val identity = "smb://nas.local:445/Books/library"
        val path = "/library/三体.epub"
        val before = importedBook().copy(
            progress = 0.25,
            pageCount = 10,
            currentPage = 3,
            lastOpened = 123.0,
            coverName = "cover.jpg",
            author = "刘慈欣",
        )
        val after = bookAfterServerUpload(
            book = before,
            remotePath = "/library//三体.epub/",
            remoteSize = 4096L,
            shelfIdentity = identity,
        )

        assertEquals(BookOrigin.server, after.originResolved)
        assertEquals("/library/三体.epub", after.remotePath)
        assertEquals(4096L, after.remoteSize)
        assertEquals(identity, after.remoteShelfIdentity)
        // id 必须与刷新书库 / 另一台设备的公式一致：身份 + NUL + remotePath。
        assertEquals(Book.stableRemoteID("$identity\u0000$path"), after.id)
        // 服务器书正文只来自 BookCache / SMB，本机导入副本由调用方清理。
        assertNull(after.fileName)
        assertEquals(before.coverName, after.coverName)
        assertEquals(before.title, after.title)
        assertEquals(before.author, after.author)
        assertEquals(before.progress, after.progress, 1e-9)
        assertEquals(before.pageCount, after.pageCount)
        assertEquals(before.currentPage, after.currentPage)
        assertEquals(before.lastOpened, after.lastOpened)
        assertEquals(before.dateAdded, after.dateAdded, 1e-9)
    }

    @Test
    fun serverBookIdIsStableAcrossDevicesAndUniquePerShelfOrPath() {
        val identity = "smb://nas:445/books/Books"
        val a = bookAfterServerUpload(importedBook(), "/Books/围城.epub", 100, identity)
        val same = bookAfterServerUpload(importedBook(id = "ffffffffffff0000"), "/Books/围城.epub", 100, identity)
        val otherShelf = bookAfterServerUpload(importedBook(), "/Books/围城.epub", 100, "smb://other:445/books/Books")
        val otherPath = bookAfterServerUpload(importedBook(), "/Books/洗澡.epub", 100, identity)

        assertEquals(a.id, same.id)
        assertNotEquals(a.id, otherShelf.id)
        assertNotEquals(a.id, otherPath.id)
    }

    // MARK: - 上传后并入书架

    @Test
    fun mergeCarriesLocalProgressButKeepsServerBookShape() {
        val identity = "smb://nas:445/Books/library"
        val server = bookAfterServerUpload(importedBook().copy(coverName = "server-cover.jpg"), "/library/三体.epub", 4096, identity)
        val local = importedBook().copy(
            progress = 0.42,
            pageCount = 320,
            currentPage = 7,
            lastOpened = 456.0,
            coverName = null,
            collection = "科幻",
        )

        val merged = mergeImportedServerBook(server, null, local)

        assertEquals(0.42, merged.progress, 1e-9)
        assertEquals(320, merged.pageCount)
        assertEquals(7, merged.currentPage)
        assertEquals(456.0, merged.lastOpened)
        assertEquals("科幻", merged.collection)
        assertEquals("server-cover.jpg", merged.coverName)
        // 服务器侧字段不得被本机条目改回去；本地文件引用不复活。
        assertEquals(server.id, merged.id)
        assertEquals(identity, merged.remoteShelfIdentity)
        assertEquals("/library/三体.epub", merged.remotePath)
        assertNull(merged.fileName)
    }

    @Test
    fun mergeKeepsExistingServerReadingStateOverLocalImport() {
        val identity = "smb://nas:445/Books/library"
        val server = bookAfterServerUpload(importedBook(), "/library/三体.epub", 4096, identity)
        val existing = server.copy(
            id = "existing-server-id",
            progress = 0.88,
            currentPage = 12,
            lastOpened = 900.0,
            isFinished = true,
            coverName = "existing-cover.jpg",
            dateAdded = 10.0,
        )
        val local = importedBook().copy(progress = 0.2, lastOpened = 100.0, dateAdded = 20.0)

        val merged = mergeImportedServerBook(server, existing, local)

        // 并发刷新建过的服务器书已经读过 → 它的进度优先（另一台设备的进度更可信）。
        assertEquals(0.88, merged.progress, 1e-9)
        assertEquals(12, merged.currentPage)
        assertEquals(900.0, merged.lastOpened)
        assertTrue(merged.isFinished)
        assertEquals("existing-server-id", merged.id)
        assertEquals("existing-cover.jpg", merged.coverName)
        // 添加日期取最早的一条，不因重导/并发刷新而变新。
        assertEquals(10.0, merged.dateAdded, 1e-9)
        assertNull(merged.fileName)
    }

    // MARK: - 初始阅读记录

    @Test
    fun initialRecordMatchesSidecarKeyAndWireFormat() {
        val book = importedBook()
        val remotePath = "/library/三体.epub"
        val record = initialServerRecord(
            book = book,
            remotePath = "/library//三体.epub/",
            deviceName = "Pixel 8",
            updatedAt = "2026-12-11T00:00:00Z",
        )

        assertEquals(SidecarStore.bookKeyForRelativePath(remotePath), record.bookKey)
        assertEquals(remotePath, record.relativePath)
        assertEquals(book.title, record.title)
        assertEquals(0.0, record.progress, 1e-9)
        assertEquals(0, record.page)
        assertNull(record.locator)
        assertEquals("Pixel 8", record.deviceName)
        assertEquals("2026-12-11T00:00:00Z", record.updatedAt)
        // 初始记录不能带任何集合/墓碑（否则另一端会把不存在的标注当成已删除）。
        assertTrue(record.bookmarks.isEmpty())
        assertTrue(record.notes.isEmpty())
        assertTrue(record.highlights.isEmpty())
        assertNull(record.deletions)
    }

    /** 未读过的新书在 home.json / 记录里的「页码」口径都是 0，两端一致。 */
    @Test
    fun initialRecordStartsAtFirstPage() {
        val record = initialServerRecord(importedBook(), "/library/三体.epub", "Android")
        assertEquals(0, record.page)
        assertEquals(0.0, record.progress, 1e-9)
    }

    /** 重新导入本机已读过的书：初始记录沿用本机进度，不能把用户位置重置为 0。 */
    @Test
    fun initialRecordCanCarryExistingLocalProgress() {
        val record = initialServerRecord(
            book = importedBook(),
            remotePath = "/library/三体.epub",
            deviceName = "Android",
            progress = 0.42,
            page = 7,
        )
        assertEquals(0.42, record.progress, 1e-9)
        assertEquals(7, record.page)
    }

    /** 外部传进来的坏进度（NaN / 越界）必须按侧车清洗口径收敛，不能写进 JSON。 */
    @Test
    fun initialRecordClampsInvalidProgressAndNegativePage() {
        val nan = initialServerRecord(
            importedBook(), "/library/三体.epub", "Android", progress = Double.NaN, page = -3,
        )
        assertEquals(0.0, nan.progress, 1e-9)
        assertEquals(0, nan.page)

        val over = initialServerRecord(
            importedBook(), "/library/三体.epub", "Android", progress = 1.7, page = 12,
        )
        assertEquals(1.0, over.progress, 1e-9)
        assertEquals(12, over.page)
    }
}
