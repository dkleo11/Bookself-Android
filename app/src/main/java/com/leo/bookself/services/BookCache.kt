package com.leo.bookself.services

import android.content.Context
import com.leo.bookself.model.CacheLimitOption
import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * On-device LRU cache for downloaded books and cover images.
 * `cacheDir/BookCache/{Books, Covers}/<sha256(key) first 32 hex>.<ext>`.
 * Eviction sorts by lastModified ascending; `cachedFile` refreshes mtime on a
 * hit, so recently opened books are evicted last. Files modified in the last
 * 60 seconds are never evicted (protects a book being opened right now).
 *
 * 缓存 key = 服务端身份 + 书在共享里的相对路径（见 [serverCacheIdentity]）。
 * 只按相对路径做 key 时，两台服务器的同名同路径书会共用一份缓存文件：
 * 换服务器后详情页显示「已下载」，打开却是另一台服务器的内容。缓存本身按设备隔离，
 * 不带身份的旧文件在升级后只会退化成「没下载过」，重新下载即可。
 */
class BookCache private constructor(
    private val root: File,
    initialLimit: Long,
    private val identityProvider: () -> String,
) {
    data class Usage(
        val totalBytes: Long,
        val booksBytes: Long,
        val coversBytes: Long,
        val limitBytes: Long,
        val fileCount: Int,
    )

    /** 冷启动就按用户上次在设置里选的档位，而不是写死 300 MB（iOS `persistedLimit`）。 */
    constructor(context: Context) : this(
        root = File(context.cacheDir, "BookCache"),
        initialLimit = activeCacheLimit(context),
        // 身份必须与书架同一口径（当前选中的 profile + 与 `serverIdentityFor` 相同的
        // host/port/share/文件夹归一化）；以前读「旧单配置」prefs 键，多服务器下会
        // 给同一台服务器算出两个缓存目录，或首次安装时身份为空。
        identityProvider = { activeCacheIdentity(context) },
    )

    private val booksDir = File(root, "Books")
    private val coversDir = File(root, "Covers")
    private val tmpDir = File(root, "Tmp")

    @Volatile
    var limitBytes: Long = initialLimit.coerceAtLeast(0)
        private set

    private val _generation = MutableStateFlow(0)

    /**
     * 缓存内容代数（`AND-P1-06` / `AND-P1-10` 契约）：每次实际新增或删除缓存文件后 +1。
     *
     * 书库 / 详情页 / 设置页靠它知道「缓存真的变了」，而不是各自轮询或假设。
     * 只订阅，不要直接改；写入点是 [store] / [storeFile] / [storeFromFile] 成功后
     * 与 [clear] / [evict] 实际删掉文件时。
     */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    private fun bumpGeneration() {
        _generation.update { it + 1 }
    }

    private val coverExtensions = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp", "tif", "tiff")

    init {
        ensureDirs()
    }

    fun usage(): Usage {
        val books = cachedFiles(booksDir)
        val covers = cachedFiles(coversDir)
        val all = books + covers
        return Usage(
            totalBytes = all.sumOf { it.length() },
            booksBytes = books.sumOf { it.length() },
            coversBytes = covers.sumOf { it.length() },
            limitBytes = limitBytes,
            fileCount = all.size,
        )
    }

    fun setLimit(bytes: Long) {
        limitBytes = bytes.coerceAtLeast(0)
        evict()
    }

    /**
     * 缓存文件路径。扩展名处理与 iOS `BookCache.fileURL` 一致：
     * 去空白 / 去前导点 / 小写；空扩展名不拼尾点。
     */
    internal fun fileFor(key: String, extension: String): File =
        File(dirFor(extension), cacheFileName(key, extension))

    internal fun cacheFileName(key: String, extension: String): String {
        val ext = normalizeCacheExtension(extension)
        val base = Hashing.sha256Hex(scopedKey(key)).take(32)
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    private fun scopedKey(key: String): String {
        val identity = runCatching { identityProvider() }.getOrNull().orEmpty()
        return if (identity.isEmpty()) key else "$identity\u0000$key"
    }

    private fun dirFor(extension: String): File =
        if (normalizeCacheExtension(extension) in coverExtensions) coversDir else booksDir

    /**
     * 写入缓存：先写同目录外的临时文件，再原子替换目标。
     * 替换失败时旧文件保持原样（不会出现「删了旧的、新的又没写进去」）。
     */
    @Throws(IOException::class)
    fun store(data: ByteArray, key: String, fileExtension: String): File {
        if (data.isEmpty()) throw IOException("空文件不能写入缓存")
        ensureDirs()
        val target = fileFor(key, fileExtension)
        val temp = File(tmpDir, target.name + "-" + System.nanoTime() + ".tmp")
        try {
            temp.writeBytes(data)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IOException("缓存写入失败", e)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        // 新文件保护：单个文件就超过上限时也要留着，否则返回的 File 当场失效。
        evict(preserving = setOf(target))
        bumpGeneration()
        return target
    }

    /**
     * 从本机文件流式写入缓存（导入上传成功后调用）。语义与 [store] 相同：
     * 先写唯一临时文件、原子替换、失败清理；整本书不读进内存。
     *
     * 落盘后同样跑 [evict]（`AND-P1-06`）：以前只有 [store] 会回收，流式下载 /
     * 本机上传走这里，缓存上限对它们完全失效。
     */
    @Throws(IOException::class)
    fun storeFile(source: File, key: String, fileExtension: String): File {
        if (!source.isFile) throw IOException("本机文件不存在")
        if (source.length() <= 0) throw IOException("空文件不能写入缓存")
        ensureDirs()
        val target = fileFor(key, fileExtension)
        val temp = File(tmpDir, target.name + "-" + System.nanoTime() + ".tmp")
        try {
            source.inputStream().use { input ->
                temp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            }
            if (temp.length() <= 0) throw IOException("缓存写入失败")
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                throw IOException("缓存写入失败", e)
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        evict(preserving = setOf(target))
        bumpGeneration()
        return target
    }

    /**
     * 流式下载用临时文件：与缓存同盘（Tmp 目录在 root 下），写完后 [storeFromFile]
     * 可以直接原子移动，避免整本进内存。
     */
    fun newTempFile(hint: String): File {
        ensureDirs()
        val safe = hint.replace(Regex("[^A-Za-z0-9._-]"), "_").take(24).ifEmpty { "book" }
        return File(tmpDir, "dl-$safe-${System.nanoTime()}.tmp")
    }

    /** 把已写好的临时文件移入缓存（[store] 的流式版本）。 */
    @Throws(IOException::class)
    fun storeFromFile(source: File, key: String, fileExtension: String): File {
        if (!source.isFile || source.length() <= 0) throw IOException("空文件不能写入缓存")
        ensureDirs()
        val target = fileFor(key, fileExtension)
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw IOException("缓存写入失败", e)
        }
        // `AND-P1-06`：流式下载是**大文件**主路径，以前这里不回收，缓存上限形同虚设。
        evict(preserving = setOf(target))
        bumpGeneration()
        return target
    }

    /** Cache hit refreshes lastModified (LRU touch) and returns the file. */
    fun cachedFile(key: String, fileExtension: String, touch: Boolean = true): File? {
        val file = fileFor(key, fileExtension)
        if (!file.isFile) return null
        // 0 字节 = 上次写入中断留下的残骸，当成未缓存并清掉，否则阅读器只会「解析失败」。
        if (file.length() <= 0) {
            file.delete()
            return null
        }
        if (touch) file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun clear() {
        var deleted = 0
        for (dir in listOf(booksDir, coversDir, tmpDir)) {
            dir.listFiles()?.forEach { if (runCatching { it.deleteRecursively() }.getOrDefault(false)) deleted++ }
        }
        ensureDirs()
        if (deleted > 0) bumpGeneration()
    }

    fun evict(preserving: Set<File> = emptySet()) {
        purgeStaleTemps()
        val files = cachedFiles(booksDir) + cachedFiles(coversDir)
        var total = files.sumOf { it.length() }
        var deleted = 0
        val now = System.currentTimeMillis()
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= limitBytes) break
            if (file in preserving) continue
            if (now - file.lastModified() < FRESH_WINDOW_MS) continue
            val length = file.length()
            if (file.delete()) {
                total -= length
                deleted++
            }
        }
        if (deleted > 0) bumpGeneration()
    }

    private fun cachedFiles(dir: File): List<File> =
        dir.listFiles()?.filter { it.isFile && !isTempName(it.name) } ?: emptyList()

    /** 写缓存中断留下的临时文件：不计入占用，超过保护窗口就清掉。 */
    private fun purgeStaleTemps() {
        val now = System.currentTimeMillis()
        for (dir in listOf(booksDir, coversDir, tmpDir)) {
            dir.listFiles()?.forEach { file ->
                if (isTempName(file.name) && now - file.lastModified() > FRESH_WINDOW_MS) file.delete()
            }
        }
    }

    private fun isTempName(name: String) = name.endsWith(".tmp")

    private fun ensureDirs() {
        for (dir in listOf(booksDir, coversDir, tmpDir)) {
            if (!dir.isDirectory) dir.mkdirs()
        }
    }

    companion object {
        private const val FRESH_WINDOW_MS = 60_000L

        /** JVM 单测入口：不依赖 Android Context（root 用真实临时目录）。 */
        internal fun forTesting(
            root: File,
            limitBytes: Long = CacheLimitOption.DEFAULT.bytes,
            identity: () -> String = { "" },
        ): BookCache = BookCache(root, limitBytes, identity)
    }
}

private fun settingsRaw(context: Context): String? =
    context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
        .getString("bookself.serverSettings", null)

/**
 * 当前生效的服务器配置：优先多服务器 profile 里 active 的那条，旧单配置键只作为
 * 首次升级前的回退。BookCache 与书架/同步必须看同一台服务器。
 */
private fun activeProfileSettings(context: Context): ServerSettings? {
    val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)
    val profilesRaw = prefs.getString("bookself.serverProfiles", null)
    val activeID = prefs.getString("bookself.activeServerProfileID", null)
    if (profilesRaw != null) {
        val profiles = runCatching {
            storedSettingsJson.decodeFromString(ListSerializer(ServerSettings.serializer()), profilesRaw)
        }.getOrNull()
        if (!profiles.isNullOrEmpty()) {
            return profiles.firstOrNull { it.profileID == activeID } ?: profiles.firstOrNull()
        }
    }
    val legacy = settingsRaw(context) ?: return null
    return runCatching { storedSettingsJson.decodeFromString<ServerSettings>(legacy) }.getOrNull()
}

/** 当前选中的服务器对应的缓存上限；解析失败 / 未配置时退回默认档位。 */
internal fun activeCacheLimit(context: Context): Long {
    val stored = activeProfileSettings(context) ?: return CacheLimitOption.DEFAULT.bytes
    return stored.cacheLimitBytes.takeIf { it > 0 } ?: CacheLimitOption.DEFAULT.bytes
}

/** 当前选中的服务器的缓存身份；与书架绑定同一套 profile。 */
internal fun activeCacheIdentity(context: Context): String {
    val stored = activeProfileSettings(context) ?: return ""
    return serverCacheIdentity(stored.host, stored.port, stored.share, stored.folderPath)
}

/** 扩展名规范化，与 iOS `normalizedExtension` 同语义。 */
internal fun normalizeCacheExtension(raw: String): String =
    raw.trim().trim('.').lowercase()

private val storedSettingsJson = Json { ignoreUnknownKeys = true }

/**
 * 从持久化的 `bookself.serverSettings` JSON 解析缓存上限，语义对齐 iOS
 * `BookCache.persistedLimit`：没存过 / 解析失败 / 非正数都退回默认 300 MB。
 */
internal fun cacheLimitFromStoredSettings(raw: String?): Long {
    if (raw.isNullOrBlank()) return CacheLimitOption.DEFAULT.bytes
    val stored = runCatching {
        storedSettingsJson.decodeFromString<ServerSettings>(raw)
    }.getOrNull() ?: return CacheLimitOption.DEFAULT.bytes
    return stored.cacheLimitBytes.takeIf { it > 0 } ?: CacheLimitOption.DEFAULT.bytes
}

/**
 * 缓存 key 的服务端身份：`smb://host:port/share/folder`。
 * 不含用户名 / 密码 —— 换密码不该让整库下载缓存失效。
 * host 小写、port 缺省补 445、文件夹走 SMB 归一化，与书架身份
 * `serverIdentityFor` 同一口径；未配置服务器时返回空串，保持旧文件名。
 */
internal fun serverCacheIdentity(host: String, port: Int, share: String, folderPath: String): String {
    val trimmedHost = host.trim().lowercase(java.util.Locale.ROOT)
    val trimmedShare = share.trim()
    if (trimmedHost.isEmpty() || trimmedShare.isEmpty()) return ""
    val normalizedPort = if (port == 0) 445 else port
    val folder = SmbClient.normalizePath(folderPath)
    return "smb://$trimmedHost:$normalizedPort/$trimmedShare$folder"
}

internal fun serverCacheIdentityFromRaw(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val stored = runCatching {
        storedSettingsJson.decodeFromString<ServerSettings>(raw)
    }.getOrNull() ?: return ""
    return serverCacheIdentity(stored.host, stored.port, stored.share, stored.folderPath)
}
