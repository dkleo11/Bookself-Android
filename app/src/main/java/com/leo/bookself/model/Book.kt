package com.leo.bookself.model

import com.leo.bookself.design.RefDate
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

@Serializable
enum class BookFormat { epub, pdf }

/** Where the book came from. Internal only — never rendered in the UI. */
@Serializable
enum class BookOrigin { local, server }

/**
 * 旧版从服务器目录建书时写死的占位作者。
 * 只用于识别「待补全」的旧数据，绝不再作为真实作者写入或显示。
 */
const val LEGACY_PLACEHOLDER_AUTHOR = "家庭服务器"

/** author 为空，或仍是旧版占位 → 需要从远端 EPUB 的 OPF 补全真实作者。 */
fun needsRealAuthor(author: String): Boolean {
    val trimmed = author.trim()
    return trimmed.isEmpty() || trimmed == LEGACY_PLACEHOLDER_AUTHOR
}

/**
 * 作者栏文案：有作者 → `作者-来源`；作者为空（或旧占位）→ 只显示来源，
 * 避免出现「未知作者-服务器」/「家庭服务器-家庭服务器」。
 *
 * 纯函数；来源名由 `ServerSettingsStore.sourceNameFor` 解析。
 */
fun authorLine(author: String, sourceName: String): String {
    val realAuthor = author.trim().takeUnless { needsRealAuthor(it) }.orEmpty()
    return if (realAuthor.isEmpty()) sourceName else "$realAuthor-$sourceName"
}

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
    /**
     * 「已读完/未读完」状态的最后修改时间（2001 起秒数，与其它日期一致）。
     * 只有服务器书会随 home.json 的 `updatedAt` 跨端同步；本机书保持本机。
     * 普通翻页只刷新 [lastOpened]，不碰这个时间，另一台设备更晚的完成状态
     * 才不会被自己的普通阅读覆盖。
     */
    var finishedUpdatedAt: Double? = null,
    var origin: BookOrigin? = null,
    var remoteShelfIdentity: String? = null,
) {
    /** Legacy data has no origin; infer from remotePath exactly like iOS. */
    val originResolved: BookOrigin
        get() = origin ?: if (remotePath == null) BookOrigin.local else BookOrigin.server

    /**
     * 供 UI 显示的进度文案，四态：已读完 / 未读 / <1% / N%。
     *
     * 四舍五入规则沿用 iOS `Book.progressText`（`Int((clamped*100).rounded())`），
     * 唯一差异是「有进度但不足半个百分点」：iOS 会显示 `0%`，在「继续阅读」卡上
     * 与「未读」无法区分，因此 Android 显式显示 `<1%`（见
     * docs/AGENT-ANDROID-CARD-P2-REPORT.md，待 iOS 侧对齐后再统一）。
     */
    val progressText: String
        get() {
            if (isFinished) return "已读完"
            if (!progress.isFinite()) return "未读"
            val clamped = min(max(progress, 0.0), 1.0)
            if (clamped <= 0.0) return "未读"
            // 与 Swift 的 `(clamped * 100).rounded()` 一致：正数 .5 向上进位
            // （kotlin.math.round 是 ties-to-even，会在 0.045 → 4% 等处与 iOS 分叉）。
            val percent = floor(clamped * 100 + 0.5).toInt()
            return if (percent <= 0) "<1%" else "$percent%"
        }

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
