package com.leo.bookself.model

import com.leo.bookself.design.RefDate
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

@Serializable
enum class BookFormat { epub, pdf }

/** Where the book came from. Internal only — never rendered in the UI. */
@Serializable
enum class BookOrigin { local, server }

/**
 * Mirrors the iOS `Book` model, including field names and date encoding
 * (seconds since 2001-01-01), so `library.json` remains interchangeable.
 */
@Serializable
data class Book(
    var id: String = UUID.randomUUID().toString(),
    var title: String,
    var author: String = "",
    var format: BookFormat = BookFormat.epub,
    /** File name inside filesDir/Books (nil until a real file is imported). */
    var fileName: String? = null,
    /** SMB path inside the chosen books folder (nil for local books). */
    var remotePath: String? = null,
    var remoteSize: Long? = null,
    /** Optional real cover image, stored in filesDir/Covers/<coverName>. */
    var coverName: String? = null,
    var progress: Double = 0.0,
    var pageCount: Int = 0,
    var currentPage: Int = 0,
    var lastOpened: Double? = null,
    var dateAdded: Double = RefDate.now(),
    var isFinished: Boolean = false,
    var collection: String? = null,
    var blurb: String = "",
    var language: String = "zh",
    var progressBeforeFinish: Double? = null,
    var origin: BookOrigin? = null,
    var remoteShelfIdentity: String? = null,
) {
    /** Legacy data has no origin; infer from remotePath exactly like iOS. */
    val originResolved: BookOrigin
        get() = origin ?: if (remotePath == null) BookOrigin.local else BookOrigin.server

    val progressText: String
        get() {
            if (isFinished) return "已读完"
            if (!progress.isFinite()) return "未读"
            val clamped = min(max(progress, 0.0), 1.0)
            if (clamped <= 0.0) return "未读"
            return "${round(clamped * 100).toInt()}%"
        }

    val authorText: String get() = author.ifEmpty { "未知作者" }

    companion object {
        /** Same derivation as iOS: SHA256("local|<fileName>|<byteCount>") first 16 bytes → UUID. */
        fun localFileID(fileName: String, byteCount: Long): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("local|$fileName|$byteCount".toByteArray(Charsets.UTF_8))
            return uuidFromPrefix(digest)
        }

        /** Same as iOS `stableRemoteID`: SHA256(path) first 16 bytes → UUID. */
        fun stableRemoteID(path: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(path.toByteArray(Charsets.UTF_8))
            return uuidFromPrefix(digest)
        }

        private fun uuidFromPrefix(bytes: ByteArray): String {
            val buf = ByteArray(16)
            System.arraycopy(bytes, 0, buf, 0, 16)
            return UUID.fromString(
                "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x".format(
                    buf[0], buf[1], buf[2], buf[3], buf[4], buf[5], buf[6], buf[7],
                    buf[8], buf[9], buf[10], buf[11], buf[12], buf[13], buf[14], buf[15]
                )
            ).toString()
        }
    }
}

/** Demo shelf used only on a fresh install, exactly once (iOS parity). */
val SampleBooks: List<Book> = listOf(
    Book(title = "中国文化的深层结构", author = "孙隆基", progress = 0.42, lastOpened = RefDate.fromNowMinusSeconds(3600), blurb = "对中国文化结构的一次系统剖析。"),
    Book(title = "现代性的困惑", author = "李子贤", progress = 0.08, lastOpened = RefDate.fromNowMinusSeconds(86400)),
    Book(title = "The Nightingale", author = "Kristin Hannah", progress = 0.76, lastOpened = RefDate.fromNowMinusSeconds(7200), blurb = "Two sisters in wartime France.", language = "en"),
    Book(title = "Atomic Habits", author = "James Clear", progress = 0.31, language = "en"),
    Book(title = "人类简史", author = "尤瓦尔·赫拉利", progress = 1.0, lastOpened = RefDate.fromNowMinusSeconds(86400 * 12), isFinished = true),
    Book(title = "围城", author = "钱钟书"),
    Book(title = "月亮与六便士", author = "毛姆"),
    Book(title = "万历十五年", author = "黄仁宇", progress = 0.55),
    Book(title = "Norwegian Wood", author = "Haruki Murakami", language = "en"),
    Book(title = "Educated", author = "Tara Westover", progress = 0.93, language = "en"),
    Book(title = "乡土中国", author = "费孝通"),
    Book(title = "The Design of Everyday Things", author = "Don Norman", language = "en"),
)
