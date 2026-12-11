package com.leo.bookself.services

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 服务器书的封面：只靠 range 读（尾部中央目录 + OPF + 封面条目）就要取出封面字节。
 * 用本地文件当 range 源跑同一套代码，等价于 SMB 上的字节流。
 */
class RemoteCoverExtractorTest {

    private val coverBytes = ByteArray(2048) { (it % 199).toByte() }

    private fun makeEpub(opf: String, extra: List<Pair<String, ByteArray>>): File {
        val file = File.createTempFile("bookself-remote-cover-", ".epub")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?>
                   <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                     <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
                   </container>""".toByteArray(),
            )
            put("OEBPS/content.opf", opf.toByteArray())
            for ((name, bytes) in extra) put(name, bytes)
        }
        return file
    }

    @Test
    fun coverImagePropertyWins() = runBlocking {
        val epub = makeEpub(
            opf = """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>封面</dc:title></metadata>
                  <manifest>
                    <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="img1" href="images/other.jpg" media-type="image/jpeg"/>
                    <item id="cover" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>""",
            extra = listOf(
                "OEBPS/text/ch1.xhtml" to "<html><body><p>正文</p></body></html>".toByteArray(),
                "OEBPS/images/other.jpg" to ByteArray(16) { 7 },
                "OEBPS/images/cover.jpg" to coverBytes,
            ),
        )
        try {
            val bytes = RemoteCoverExtractor.coverBytes(FileByteRangeSource(epub))
            assertNotNull("没抽到封面", bytes)
            assertEquals(coverBytes.size, bytes!!.size)
            assertTrue(coverBytes.contentEquals(bytes))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun epub2MetaCoverIsHonoured() = runBlocking {
        val epub = makeEpub(
            opf = """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>旧封面</dc:title>
                    <meta name="cover" content="cover-id"/>
                  </metadata>
                  <manifest>
                    <item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="cover-id" href="pics/front.jpeg" media-type="image/jpeg"/>
                    <item id="other" href="pics/other.jpeg" media-type="image/jpeg"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>""",
            extra = listOf(
                "OEBPS/ch1.xhtml" to "<html><body><p>正文</p></body></html>".toByteArray(),
                "OEBPS/pics/front.jpeg" to coverBytes,
                "OEBPS/pics/other.jpeg" to ByteArray(8) { 1 },
            ),
        )
        try {
            val bytes = RemoteCoverExtractor.coverBytes(FileByteRangeSource(epub))
            assertNotNull(bytes)
            assertTrue(coverBytes.contentEquals(bytes))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun brokenEpubReturnsNullInsteadOfThrowing() = runBlocking {
        val notAZip = File.createTempFile("bookself-not-a-zip-", ".epub")
        try {
            notAZip.writeBytes(ByteArray(1024) { 0x41 })
            assertEquals(null, RemoteCoverExtractor.coverBytes(FileByteRangeSource(notAZip)))
        } finally {
            notAZip.delete()
        }
    }

    /** 真实 EOCD 后面带存档注释，注释里还含同样的签名：必须按注释长度认出真正的那条。 */
    @Test
    fun eocdScanIgnoresSignatureBytesInsideArchiveComment() {
        val comment = "xx".toByteArray() + byteArrayOf(0x50, 0x4b, 0x05, 0x06) + "zz".toByteArray()
        val record = ByteArray(22)
        record[0] = 0x50
        record[1] = 0x4b
        record[2] = 0x05
        record[3] = 0x06
        record[20] = comment.size.toByte() // 注释长度（小端，这里 < 256 够用）
        assertEquals(0, findEocdOffset(record + comment))
    }

    /** 压缩数据里出现 0x06054b50：注释长度对不上，不能被当成 EOCD（否则封面随机抽失败）。 */
    @Test
    fun eocdScanRejectsSignatureThatDoesNotReachEndOfArchive() {
        val bogus = ByteArray(22) { 0x7f }
        bogus[0] = 0x50
        bogus[1] = 0x4b
        bogus[2] = 0x05
        bogus[3] = 0x06
        bogus[20] = 0
        bogus[21] = 0 // 注释长度 0，但记录后面还有 8 字节 → 不可能在文件末尾
        assertEquals(-1, findEocdOffset(bogus + ByteArray(8)))
    }

    @Test
    fun eocdScanReturnsMinusOneForTooShortTail() {
        assertEquals(-1, findEocdOffset(ByteArray(0)))
        assertEquals(-1, findEocdOffset(ByteArray(21)))
    }

    // MARK: - 远端作者（OPF dc:creator）

    @Test
    fun authorIsReadFromOpfCreator() = runBlocking {
        val epub = makeEpub(
            opf = """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>围城</dc:title>
                    <dc:creator>钱钟书</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="c1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine><itemref idref="c1"/></spine>
                </package>""",
            extra = listOf(
                "OEBPS/text/ch1.xhtml" to "<html><body><p>正文</p></body></html>".toByteArray(),
            ),
        )
        try {
            assertEquals("钱钟书", RemoteCoverExtractor.authorOf(FileByteRangeSource(epub)))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun authorWithAttributesAndEntitiesIsDecoded() = runBlocking {
        val epub = makeEpub(
            opf = """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
                    <dc:creator opf:role="aut">&#38065;钟书 &amp; 杨绛</dc:creator>
                  </metadata>
                  <manifest/>
                  <spine/>
                </package>""",
            extra = emptyList(),
        )
        try {
            assertEquals("钱钟书 & 杨绛", RemoteCoverExtractor.authorOf(FileByteRangeSource(epub)))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun missingCreatorReturnsNull() = runBlocking {
        val epub = makeEpub(
            opf = """<?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>没有作者</dc:title>
                  </metadata>
                  <manifest/>
                  <spine/>
                </package>""",
            extra = emptyList(),
        )
        try {
            assertEquals(null, RemoteCoverExtractor.authorOf(FileByteRangeSource(epub)))
        } finally {
            epub.delete()
        }
    }

    @Test
    fun creatorParsingSkipsEmptyFirstAndTakesFirstRealOne() {
        val opf = """<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
            <dc:creator>   </dc:creator>
            <dc:creator opf:role="aut"><b>钱钟书</b></dc:creator>
            <dc:creator>杨绛</dc:creator>
        </metadata>"""
        assertEquals("钱钟书", RemoteCoverExtractor.creatorOf(opf))
    }

    @Test
    fun creatorParsingReturnsNullForMalformedOrMissingXml() {
        assertEquals(null, RemoteCoverExtractor.creatorOf("<package><metadata></package>"))
        assertEquals(null, RemoteCoverExtractor.creatorOf("not xml at all"))
    }
}
