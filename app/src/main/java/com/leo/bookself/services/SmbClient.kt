package com.leo.bookself.services

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.leo.bookself.model.ServerSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 协程取消信号必须原样上抛：`CancellationException` 从 `Exception` 分支里被当成「失败」
 * 吞掉，会让结构化并发失效（切页 / 换服务器后请求继续空跑，甚至把取消记成「同步失败」）。
 *
 * AND-P1-17：所有 `catch (e: Exception)` / `runCatching` 的兜底分支统一先过这里。
 */
internal fun rethrowCancellation(e: Throwable) {
    if (e is CancellationException) throw e
}

open class SmbError(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 服务器上目标路径已存在（FILE_CREATE 冲突）。调用方据此保留本机书并提示，绝不覆盖。 */
class SmbFileExistsError(val path: String) : SmbError("服务器上已有同名文件：$path")

data class RemoteEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    /** 服务器文件的最后写入时间（epoch 毫秒）；服务器未提供时为 null。
     *  对应 iOS `RemoteEntry.modified`（contentModificationDate），P2-20 用作新书 dateAdded。 */
    val modified: Long? = null,
) {
    val fileExtension: String get() = name.substringAfterLast('.', "").lowercase()
    val isBookFile: Boolean get() = !isDirectory && (fileExtension == "epub" || fileExtension == "pdf")
}

/**
 * `SidecarStore` 依赖的最小文件系统端口。生产实现是 [SmbClient]；单测用内存假实现，
 * 这样 `loadReadingPlan` 的 `.bak` 回退 / 写回确认可以在 JVM 上验证，而不需要真实 NAS。
 */
interface SidecarFileSystem {
    suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean
    suspend fun mkdirs(settings: ServerSettings, password: String, path: String)
    suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry>
    suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray
    suspend fun writeFile(settings: ServerSettings, password: String, path: String, bytes: ByteArray)
    suspend fun writeFileAtomically(
        settings: ServerSettings,
        password: String,
        path: String,
        bytes: ByteArray,
        backupBytes: ByteArray? = null,
    )
}

/** smbj 在「共享已被底层关闭」时使用的消息后缀（`DiskShare has already been closed`）。 */
private const val STALE_SHARE_MESSAGE_SUFFIX = "has already been closed"

/**
 * 异常链里是否有「这个共享已经关了」。
 *
 * smbj 0.13 的 `Share.send()` 在 `disconnected` 置位后抛
 * `SMBRuntimeException("<类名> has already been closed")`；置位点只有 `Share.close()`，
 * 而 `Session.close()/logoff()` 会把该会话下所有共享一起关掉（`Connection.close()` 会调到）。
 * 关键：**共享失效与会话/TCP 连接失效是两件独立的事**，`Connection.isConnected()` 在
 * `Connection.close()` 里要等所有 Session 关闭（含一次 LOGOFF 往返）之后才会变 false，
 * 所以「连接还连着、共享已经死了」是一个真实存在且不短的窗口。
 *
 * 这种错误不是业务错误，而是缓存陈旧：丢弃连接重连一次就能好，绝不能直接报给 UI。
 */
internal fun Throwable.isStaleShareError(): Boolean {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is SMBRuntimeException &&
            cause.message.orEmpty().contains(STALE_SHARE_MESSAGE_SUFFIX, ignoreCase = true)
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

/**
 * 异常链里是否有「同名目标已存在」（STATUS_OBJECT_NAME_COLLISION）。
 *
 * 上传新书用 `FILE_CREATE`：服务器以原子语义拒绝覆盖已有文件。把这个状态从
 * smbj 的异常链里识别出来，才能给用户一条明确提示（而不是笼统的「SMB 操作失败」），
 * 同时保证绝不覆盖服务器上的同名书。
 */
internal fun Throwable.isNameCollision(): Boolean {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is SMBApiException && cause.status == NtStatus.STATUS_OBJECT_NAME_COLLISION) {
            return true
        }
        // 个别服务器/传输层会把状态只带在消息里（没有 SMBApiException 类型），
        // 认这段标准状态名即可；不会把普通网络错误误判成「同名」。
        if (cause is SMBRuntimeException &&
            cause.message.orEmpty().contains("STATUS_OBJECT_NAME_COLLISION", ignoreCase = true)
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

/**
 * 异常链里是否是「服务器明确答复目标不存在」。
 *
 * 只有这些 `NtStatus` 能证明文件/目录真的不在：连接抖动、超时、权限拒绝都不算。
 * `exists()` 用它区分「false」和「抛出去」——旧实现 `runCatching{}.getOrElse{false}`
 * 把断网也变成「不存在」。
 */
internal fun Throwable.isSmbMissingError(): Boolean {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is SMBApiException &&
            cause.status in setOf(
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
                NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
                NtStatus.STATUS_NO_SUCH_FILE,
                NtStatus.STATUS_NOT_FOUND,
            )
        ) {
            return true
        }
        // 个别服务器/传输层只把状态写在消息里（没有 SMBApiException 类型）。
        if (cause is SMBRuntimeException &&
            MISSING_STATUS_TEXT.any { cause.message.orEmpty().contains(it, ignoreCase = true) }
        ) {
            return true
        }
        cause = cause.cause
    }
    return false
}

private val MISSING_STATUS_TEXT = listOf(
    "STATUS_OBJECT_NAME_NOT_FOUND",
    "STATUS_OBJECT_PATH_NOT_FOUND",
    "STATUS_NO_SUCH_FILE",
    "STATUS_NOT_FOUND",
)

/**
 * 只有这些 SMB 状态能证明「连接 / 会话 / tree connect 已经失效」。
 *
 * 其余 `NtStatus`（`STATUS_OBJECT_NAME_NOT_FOUND` / `STATUS_NO_SUCH_FILE` /
 * `STATUS_OBJECT_PATH_NOT_FOUND` / `STATUS_OBJECT_NAME_COLLISION` /
 * `STATUS_ACCESS_DENIED` …）都是服务器**正常应答**出来的业务结果：连接明明是好的，
 * 断掉重连只会让「读一本没记录的书」付出一次 connect + authenticate + connectShare。
 */
private val SESSION_LOST_STATUSES = setOf(
    NtStatus.STATUS_NETWORK_NAME_DELETED,
    NtStatus.STATUS_USER_SESSION_DELETED,
    NtStatus.STATUS_CONNECTION_DISCONNECTED,
    NtStatus.STATUS_CONNECTION_RESET,
    NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
)

/**
 * 消息里带这些状态名 = 服务器给过业务答复（个别服务器/传输层不抛 `SMBApiException`，
 * 只把状态写在消息里，`isNameCollision` 已经在用同一套兜底）。
 */
private val BUSINESS_STATUS_TEXT = listOf(
    "STATUS_OBJECT_NAME_NOT_FOUND",
    "STATUS_OBJECT_PATH_NOT_FOUND",
    "STATUS_NO_SUCH_FILE",
    "STATUS_OBJECT_NAME_COLLISION",
    "STATUS_ACCESS_DENIED",
    "STATUS_NOT_SUPPORTED",
)

/**
 * 无状态 `SMBRuntimeException` 的**断线白名单**：只有这些消息特征能证明连接已经不可用。
 *
 * 每一项都对应 smbj 的真实抛点：
 * - `Connection is not established`（拿已断开连接的事务）
 * - `Transport is not connected`（`AsyncDirectTcpTransport`）
 * - `Connection closed by server` / `EOF while reading packet`（`AsyncPacketReader` /
 *   `DirectTcpPacketReader`）
 * - `<Share> has already been closed`（`Share#checkOpen`，共享/树已关）
 * - `Authentication failed for ...`（会话未认证，需要重连重新认证）
 * - socket / timeout / broken pipe 之类的传输层措辞
 *
 * 反过来，**认不出 = 不算断线**：`SMBRuntimeException` 也是 smbj 的通用运行期异常，
 * 消息可以是业务状态、参数错误、路径非法。旧实现「除业务状态名外一律判断线」会把这些
 * 也判成断线，正好制造任务要消除的「误断连 + 多一次重连」。
 */
private val CONNECTION_LOST_TEXT = listOf(
    // 连接 / 会话未建立或未认证
    "not established",
    "not connected",
    "not authenticated",
    "not authorized",
    "unauthenticated",
    "authentication failed",
    "logon failure",
    "logged off",
    "NETWORK_NAME_DELETED",
    "USER_SESSION_DELETED",
    "NETWORK_SESSION_EXPIRED",
    // 共享 / tree connect 已关闭
    "has already been closed",
    "already been closed",
    "share is closed",
    "tree connect is closed",
    "tree disconnected",
    // 传输层 / 对端关闭 / 超时
    "transport",
    "socket",
    "broken pipe",
    "connection reset",
    "connection closed",
    "closed by server",
    "disconnected",
    "connection aborted",
    "eof",
    "timed out",
    "timeout",
)

/**
 * 异常链里是否有「传输层已经断了」的证据。
 *
 * 判据必须只认传输层：历史实现按类名匹配 `SMBApi`，于是**任何**业务状态错误
 *（记录不存在、导入撞名、无权限）都被当成断线，命中 `disconnectInternal()` 把唯一
 * 的连接/会话/tree connect 全部关掉。`pullRecords` 逐本读记录时「缺记录」很常见，
 * 结果变成「读一本、断一次、重连一次」，同步耗时成倍，还会撞上 NAS 的并发会话上限。
 */
internal fun Throwable.isSmbConnectionError(): Boolean {
    var t: Throwable? = this
    while (t != null) {
        when {
            // 状态类异常：以服务器给的状态为准，业务状态直接判「不是连接问题」。
            t is SMBApiException -> return t.status in SESSION_LOST_STATUSES

            // 无状态 SMBRuntimeException：只有白名单里的断线特征才算；业务状态名、
            // 认不出的运行期消息一律不算（避免误断连）。认不出时继续看 cause，
            // 包装型异常底下的 socket/transport 失败仍要认出来。
            t is SMBRuntimeException -> {
                val text = t.message.orEmpty()
                if (BUSINESS_STATUS_TEXT.any { text.contains(it, ignoreCase = true) }) return false
                if (CONNECTION_LOST_TEXT.any { text.contains(it, ignoreCase = true) }) return true
            }

            else -> if (t.isTransportLayerFailure()) return true
        }
        t = t.cause
    }
    return false
}

/** 传输层故障（socket / 对端关闭 / 超时 / 通道关闭）——按类型优先，类名兜底。 */
private fun Throwable.isTransportLayerFailure(): Boolean {
    if (this is java.net.SocketException ||
        this is java.net.SocketTimeoutException ||
        this is java.io.EOFException ||
        this is java.nio.channels.ClosedChannelException ||
        this is com.hierynomus.protocol.transport.TransportException
    ) return true
    val name = javaClass.simpleName
    return name.contains("Transport", true) ||
        name.contains("BrokenPipe", true) ||
        name.contains("Socket", true) ||
        name.contains("EOF", true) ||
        name.contains("ClosedChannel", true)
}

/**
 * 单次外部调用的固定序列：取缓存的共享 → 执行 → 若共享已被底层关闭，丢弃并重连后**重试一次**。
 *
 * 抽成与 smbj 无关的纯函数，是为了让根因「缓存的 DiskShare 已关闭却仍被复用」能用
 * fake 共享在 JVM 单测里稳定复现（真实触发依赖服务器/传输层的时机，线上只能偶发看到）。
 */
internal fun <S, T> withStaleShareRetry(
    isStale: (Throwable) -> Boolean,
    open: () -> S,
    discard: () -> Unit,
    block: (S) -> T,
): T {
    try {
        return block(open())
    } catch (failure: Exception) {
        // 取消不是「共享已死」，绝不能走重连重试。
        rethrowCancellation(failure)
        if (!isStale(failure)) throw failure
    }
    // 共享已死：先丢掉整个连接（含半关状态），再重建一次。重连后仍失败就让异常照常上抛。
    discard()
    return block(open())
}

/**
 * 单个 SMB 共享的缓存 + 生命周期闸门（纯逻辑，不依赖 smbj，可用 fake 共享单测）。
 *
 * 三条不变量：
 * 1. **复用条件 = key 相同 且 共享仍存活**。只看 `Connection.isConnected()` 不够：
 *    Session 被关掉时 `Share.disconnected` 会先置位，此时复用就必然拿到已关闭的共享。
 * 2. **「使用中」与「关闭」互斥**。[locked] 同时包住 block 与 discard，A 关闭时不可能
 *    有 B 正在用（这正是 `DiskShare has already been closed` 的历史成因）。
 * 3. **关闭异常一律吞掉**：清理失败不该变成用户可见的横幅。
 *
 * 用阻塞 `ReentrantLock` 而不是协程 `Mutex`：block 里跑的是 smbj 的阻塞 IO，本来就要独占
 * 一个 IO 线程；而「关闭」必须能无条件地与在途操作共用同一把锁——协程 Mutex 只在挂起点
 * 上生效，非协程的关闭路径（清理、测试、将来的配置切换）很容易漏掉。
 */
internal class SmbShareCache<S : Any>(
    private val isOpen: (S) -> Boolean,
    private val close: (S) -> Unit,
) {
    private val gate = ReentrantLock()
    private var key: String? = null
    private var handle: S? = null

    /** 当前缓存的句柄（诊断/测试用）。 */
    internal val cached: S? get() = handle

    /** 在闸门内执行。所有对共享的使用与关闭都必须走这里。 */
    internal fun <T> locked(block: () -> T): T = gate.withLock(block)

    /** key 相同且共享仍存活才复用；否则返回 null，由调用方重建。 */
    internal fun reusable(key: String): S? {
        val share = handle ?: return null
        if (this.key != key || !isOpen(share)) return null
        return share
    }

    /** 安装新句柄（调用方须持有 [locked]）。旧句柄先关掉，避免泄漏 tree connect。 */
    internal fun install(key: String, share: S) {
        if (handle !== share) discard()
        this.key = key
        handle = share
    }

    /** 关闭并丢弃缓存；关闭异常吞掉。调用方须持有 [locked]。 */
    internal fun discard() {
        val share = handle
        handle = null
        key = null
        if (share != null) runCatching { close(share) }
    }
}

/**
 * Single-connection SMB client, semantics identical to iOS `SMBClient`:
 * one reusable connection per (host, port, share, user, password), reconnect
 * on failure, serialize all operations, map "not found" to null.
 *
 * 并发模型（Android 侧补充）：收藏夹、（书库刷新）、记录同步、封面抽取、阅读器各自
 * 在不同协程里访问同一个实例。所有 SMB 往返（含 [disconnect]）都在 [shares] 的同一把
 * 闸门内串行；缓存的共享只有在「key 未变且自身仍存活」时才复用，一旦底层把它关掉
 * （服务器踢会话 / 传输层断开）就丢弃重连一次再执行，不让一次性故障冒到 UI。
 */
class SmbClient : SidecarFileSystem {
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null

    /**
     * 共享缓存：key = host|port|share|user|password，只缓存一个 tree connect。
     * 存活判定同时看 `DiskShare` 自己和 `Connection`：前者会被 Session 关闭单独置死。
     */
    private val shares = SmbShareCache<DiskShare>(
        isOpen = { share -> share.isConnected && connection?.isConnected == true },
        close = { share -> share.close() },
    )

    private fun smbPath(path: String): String = path.trim('/').replace('/', '\\')

    companion object {
        private const val DOWNLOAD_BUFFER_BYTES = 256 * 1024

        /** Mirrors iOS SMBClient.normalizedPath: backslashes → slashes, one
         *  leading slash, collapse . / .. / duplicates, no trailing slash. */
        fun normalizePath(raw: String): String {
            val replaced = raw.trim().replace('\\', '/')
            val parts = ArrayDeque<String>()
            for (part in replaced.split('/')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.add(part)
                }
            }
            return "/" + parts.joinToString("/")
        }
    }

    private fun fileAttributesOf(entry: FileIdBothDirectoryInformation): Boolean =
        (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L

    private suspend fun <T> withShare(
        settings: ServerSettings,
        password: String,
        block: (DiskShare) -> T,
    ): T = withContext(Dispatchers.IO) {
        shares.locked {
            try {
                withStaleShareRetry(
                    isStale = Throwable::isStaleShareError,
                    open = { ensureConnected(settings, password) },
                    discard = { disconnectInternal() },
                ) { share ->
                    try {
                        block(share)
                    } catch (e: Exception) {
                        // A dropped socket surfaces as a generic IOException/transport
                        // error; drop the connection so the next call reconnects.
                        if (isConnectionError(e)) disconnectInternal()
                        throw e
                    }
                }
            } catch (e: SmbError) {
                throw e
            } catch (e: Exception) {
                // AND-P1-17：取消不能被包装成「SMB 操作失败」——包装后 CancellationException
                // 变成 SmbError，上层再也认不出这是取消。
                rethrowCancellation(e)
                throw SmbError("SMB 操作失败：${e.message ?: e.javaClass.simpleName}", e)
            }
        }
    }

    private fun ensureConnected(settings: ServerSettings, password: String): DiskShare {
        val key = listOf(settings.host, settings.port, settings.share, settings.username, password).joinToString("|")
        // 复用条件包含共享自身的存活状态：smbj 的 Session/DiskShare 可能先于 TCP 连接被关，
        // 那种情况下 connection.isConnected 仍是 true，复用就会拿到一个已关闭的 DiskShare
        // 并抛出 "DiskShare has already been closed"。
        shares.reusable(key)?.let { return it }
        disconnectInternal()

        val config = SmbConfig.builder()
            .withTimeout(30, TimeUnit.SECONDS)
            .withSoTimeout(60, TimeUnit.SECONDS)
            .build()
        val newClient = SMBClient(config)
        val newConnection = newClient.connect(settings.host, settings.port)
        try {
            val auth = AuthenticationContext(settings.username, password.toCharArray(), null)
            val newSession = newConnection.authenticate(auth)
            val newShare = newSession.connectShare(settings.share) as? DiskShare
                ?: throw SmbError("「${settings.share}」不是可访问的共享文件夹")

            client = newClient
            connection = newConnection
            session = newSession
            shares.install(key, newShare)
            return newShare
        } catch (e: Exception) {
            // 半途失败（认证 / tree connect）：把刚建好的连接收掉，免得留下一条
            // 没登记的会话（它会继续占着服务器的会话额度，下次调用再撞上服务器踢人）。
            runCatching { newConnection.close() }
            runCatching { newClient.close() }
            throw e
        }
    }

    /**
     * 丢弃缓存的连接与共享。与 [withShare] 共用同一把闸门：关闭不会落在别的协程
     * 「正在用」中间；关闭过程中的异常只吞掉，不抛给调用方。
     */
    suspend fun disconnect() {
        withContext(Dispatchers.IO) { shares.locked { disconnectInternal() } }
    }

    /** 调用方必须持有闸门（[SmbShareCache.locked]）；[withShare] 与 [disconnect] 都满足。 */
    private fun disconnectInternal() {
        // 顺序与 smbj 的 close 链一致：共享(tree connect) → 会话 → 连接 → client。
        // 每一步都 runCatching：关闭失败不影响后续清理，也不会抛出。
        shares.discard()
        runCatching { session?.close() }
        runCatching { connection?.close() }
        runCatching { client?.close() }
        session = null
        connection = null
        client = null
    }

    /**
     * 只认传输层（见 [isSmbConnectionError]）：业务状态错误不重连。
     */
    private fun isConnectionError(e: Exception): Boolean = e.isSmbConnectionError()

    override suspend fun list(settings: ServerSettings, password: String, path: String): List<RemoteEntry> =
        withShare(settings, password) { share ->
            // AND-P1-04：和其余文件操作一样走 smbPath()（`/` → `\\`，去首尾斜杠），
            // 否则严格要求反斜杠分隔符的服务器（Windows Server / 部分 NAS）列目录会失败。
            val entries = share.list(smbPath(path))
            entries
                // iOS 跳过所有点开头项（.bookself / .DS_Store / Spotlight 索引目录），
                // 否则用户能在文件夹浏览器里点进隐藏的记录目录。
                .filter { it.fileName != "." && !it.fileName.startsWith(".") }
                .map { entry ->
                    val childPath = normalizePath(
                        if (path == "/" || path.isEmpty()) entry.fileName
                        else path.trimEnd('/') + "/" + entry.fileName
                    )
                    RemoteEntry(
                        name = entry.fileName,
                        path = childPath,
                        isDirectory = fileAttributesOf(entry),
                        size = entry.endOfFile,
                        // P2-20：iOS 用 contentModificationDate（≈ 最后写入时间）作新书 dateAdded；
                        // smbj 对应 FileIdBothDirectoryInformation.lastWriteTime。
                        modified = entry.lastWriteTime?.toEpochMillis(),
                    )
                }
        }

    override suspend fun readFile(settings: ServerSettings, password: String, path: String): ByteArray =
        withShare(settings, password) { share ->
            val file = share.openFile(
                smbPath(path),
                setOf(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
            file.use { f -> f.inputStream.readBytes() }
        }

    /**
     * 流式下载到本机文件：整本读成 ByteArray 会让大 PDF（100MB+）直接 OOM，
     * 这里按 256KB 缓冲边读边写，返回写入字节数。
     *
     * AND-P1-17：
     * 1. 拷贝循环每块前 `ensureActive()`：退出页面 / 换服务器时协程被取消，
     *    旧实现会把整本书继续读完并把取消吞成 SMB 错误。
     * 2. 先写同目录 `<name>.part`，成功后 rename 成目标：中途取消 / 断网不会把
     *    `destination` 留成半份文件（旧实现直接截断目标文件，缓存层却以为已下载完成）。
     */
    suspend fun downloadToFile(
        settings: ServerSettings,
        password: String,
        path: String,
        destination: File,
        onProgress: ((written: Long, total: Long) -> Unit)? = null,
    ): Long {
        val parent = destination.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val temp = File(parent, destination.name + ".part")
        val ctx = currentCoroutineContext()
        try {
            val written = withShare(settings, password) { share ->
                val file = share.openFile(
                    smbPath(path),
                    setOf(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
                file.use { f ->
                    val total = runCatching { f.fileInformation.standardInformation.endOfFile }.getOrDefault(0L)
                    f.inputStream.use { input ->
                        temp.outputStream().buffered().use { out ->
                            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                            var written = 0L
                            while (true) {
                                // 取消检查放在读之前：已取消就不再发起下一块 IO。
                                ctx.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                written += read
                                onProgress?.invoke(written, total)
                            }
                            written
                        }
                    }
                }
            }
            // 提交点：同目录 rename。失败才退化为「删目标再 rename」，绝不留下两份。
            if (!temp.renameTo(destination)) {
                runCatching { destination.delete() }
                if (!temp.renameTo(destination)) {
                    throw IOException("下载已完成但无法落地到目标文件：${destination.path}")
                }
            }
            return written
        } catch (t: Throwable) {
            // 失败 / 取消：清掉临时文件，目标位置上原来的文件（如果有）保持不动。
            runCatching { temp.delete() }
            throw t
        }
    }

    /** 服务器文件大小（字节）；文件不存在 / 无权限时抛出 SmbError。 */
    suspend fun fileSize(settings: ServerSettings, password: String, path: String): Long =
        withShare(settings, password) { share ->
            share.getFileInformation(smbPath(path)).standardInformation.endOfFile
        }

    /**
     * 只读一段字节：封面预览靠它读 ZIP 的尾部中央目录与封面条目，不必把整本书下载下来
     * （与 iOS `SMBClient.readRange` 同语义）。越界时返回实际读到的部分（可能为空）。
     */
    suspend fun readRange(
        settings: ServerSettings,
        password: String,
        path: String,
        offset: Long,
        length: Int,
    ): ByteArray = withShare(settings, password) { share ->
        if (length <= 0) return@withShare ByteArray(0)
        val file = share.openFile(
            smbPath(path),
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        file.use { f ->
            val buffer = ByteArray(length)
            var total = 0
            while (total < length) {
                val read = f.read(buffer, offset + total, total, length - total)
                if (read <= 0) break
                total += read
            }
            if (total == length) buffer else buffer.copyOf(total)
        }
    }

    override suspend fun writeFile(settings: ServerSettings, password: String, path: String, bytes: ByteArray) =
        withShare(settings, password) { share -> writeBytesInternal(share, smbPath(path), bytes) }

    /**
     * 流式上传一本**新书**：`FILE_CREATE` 语义 —— 目标已存在时抛出 [SmbFileExistsError]，
     * 绝不覆盖服务器上的同名文件（导入的「同名冲突」保护靠这个原子性，而不是先
     * `exists()` 再写，避免两步之间被另一台设备抢先）。
     *
     * 整本书不读进内存：本机文件 → SMB OutputStream 流式复制。写入失败会尽力删掉
     * 自己刚创建出来的半份文件；若冲突/写入发生在 openFile 之前，则不会误删别人的文件。
     *
     * @return 服务器确认的文件字节数（与调用方传入的本机文件大小比对，防止短写）。
     */
    suspend fun uploadNewFile(
        settings: ServerSettings,
        password: String,
        path: String,
        source: File,
    ): Long = withShare(settings, password) { share ->
        val target = smbPath(path)
        // AND-P1-02：mkdirsInternal 按 `/` 切分层级，旧实现传入的是 smbPath 转成反斜杠后的
        // 路径（整串没有一处 `/`），多级嵌套且父目录不存在时递归建目录直接失效。这里传规范化后
        // 的正斜杠父目录。
        mkdirsInternal(share, normalizePath(path).substringBeforeLast('/', ""))
        val file = try {
            share.openFile(
                target,
                setOf(AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_CREATE,
                null,
            )
        } catch (e: Exception) {
            // 只把「目标已存在」翻译成业务错误；其它失败保留原始异常（会被 withShare
            // 统一包成 SmbError 并按需要重连）。
            if (e.isNameCollision()) throw SmbFileExistsError(path)
            throw e
        }
        val expected = source.length()
        var completed = false
        try {
            file.use { handle ->
                handle.outputStream.use { output ->
                    source.inputStream().use { input ->
                        input.copyTo(output, bufferSize = 256 * 1024)
                    }
                }
            }
            val written = share.getFileInformation(target).standardInformation.endOfFile
            if (written != expected) {
                throw SmbError("服务器写入不完整：$written / $expected 字节")
            }
            completed = true
            written
        } finally {
            // 半份文件是下次导入的「同名冲突」来源，写入失败时尽量清掉；清理失败不影响
            // 原始异常上抛，用户仍会收到「已保留本机书」的提示。
            if (!completed) runCatching { share.rm(target) }
        }
    }

    /**
     * 小文件原子写：先刷新 `.bak`（默认取当前主文件整份；调用方可传 `backupBytes`
     * 保证备份是一份可解码的内容），再写同目录唯一临时文件 + rename 覆盖目标。
     *
     * smbj 0.13.0 的 `DiskEntry.rename(name, replaceIfExists=true)` 走 SMB2
     * `FileRenameInformation`（带 ReplaceIfExists 标志），服务端据此做**一次原子的**
     * 命名空间替换；rename 失败（无 DELETE 权限 / 目标被占用 / 服务器不支持）时才退化
     * 为「直接覆盖目标」，并靠写后回读校验 + 上一版恢复兜住截断风险。
     *
     * 记录侧车（`records/<key>.json`）、`home.json`、阅读计划都走这里：这几份文件一旦被
     * 截断，读侧会把 0 字节当成「用户删除」的墓碑、把半份 JSON 当成「没有记录」，
     * 于是永久压制同步或直接覆盖另一台设备的进度。
     *
     * 临时文件无论成败都会清理。只用于小 JSON；书籍正文仍走流式下载。
     */
    override suspend fun writeFileAtomically(
        settings: ServerSettings,
        password: String,
        path: String,
        bytes: ByteArray,
        backupBytes: ByteArray?,
    ) = withShare(settings, password) { share ->
        mkdirsInternal(share, path.substringBeforeLast('/', "").trim('/'))
        val target = smbPath(path)
        val tempPath = "$target.tmp-${UUID.randomUUID().toString().take(10)}"
        writeFileAtomicallyWith(
            target = target,
            tempPath = tempPath,
            bytes = bytes,
            backupBytes = backupBytes,
            openTemp = { withDelete ->
                runCatching {
                    val masks = if (withDelete) {
                        setOf(AccessMask.GENERIC_WRITE, AccessMask.DELETE)
                    } else {
                        setOf(AccessMask.GENERIC_WRITE)
                    }
                    share.openFile(
                        tempPath,
                        masks,
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OVERWRITE_IF,
                        null,
                    )
                }.getOrNull()
            },
            writeTemp = { file, data -> file.outputStream.use { out -> out.write(data) } },
            renameTemp = { file, destination ->
                runCatching { file.rename(destination, true) }.isSuccess
            },
            closeTemp = { file -> runCatching { file.close() } },
            readExisting = { readBytesInternal(share, it) },
            writeDirect = { destination, data -> writeBytesInternal(share, destination, data) },
            remove = { runCatching { share.rm(it) } },
        )
    }

    override suspend fun exists(settings: ServerSettings, password: String, path: String): Boolean =
        withShare(settings, password) { share ->
            val target = smbPath(path)
            if (target.isEmpty()) return@withShare true
            try {
                // AND-P1-05：smbj 的 fileExists 不把目录视为存在，旧实现对 `.bookself`
                // 目录永远返回 false，ensureContainer 每轮都要多跑 3~5 次 mkdirs/exists 往返。
                share.fileExists(target) || share.folderExists(target)
            } catch (e: Exception) {
                // 只把「服务器明确答复不存在」翻译成 false；会话断开 / 超时 / 权限错误
                // 必须照常抛出（withShare 会顺带做 stale-share 重连重试），
                // 否则网络抖动会被误报成「文件不存在」→ 跳过拉取 / 误判可以新建覆盖。
                if (e.isSmbMissingError()) false else throw e
            }
        }

    override suspend fun mkdirs(settings: ServerSettings, password: String, path: String) =
        withShare(settings, password) { share -> mkdirsInternal(share, path.trim('/')) }

    /** 同一 DiscShare 内读整份小文件；不存在 / 无权限等异常一律 null（仅回退路径用）。 */
    private fun readBytesInternal(share: DiskShare, path: String): ByteArray? = runCatching {
        val file = share.openFile(
            path,
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        file.use { it.inputStream.readBytes() }
    }.getOrNull()

    /** 同一 DiscShare 内直接覆盖写（回退路径 / 原子写内部用，避免嵌套 withShare）。 */
    private fun writeBytesInternal(share: DiskShare, path: String, bytes: ByteArray) {
        val file = share.openFile(
            path,
            setOf(AccessMask.GENERIC_WRITE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null,
        )
        file.use { f -> f.outputStream.use { out -> out.write(bytes) } }
    }

    private fun mkdirsInternal(share: DiskShare, path: String) {
        if (path.isEmpty() || path == ".") return
        var current = ""
        // 兼容 `\` 与 `/` 两种分隔符：调用方无论传哪种形式都能正确逐级建目录。
        for (part in path.replace('\\', '/').split('/')) {
            if (part.isBlank()) continue
            current = if (current.isEmpty()) part else "$current/$part"
            if (!share.folderExists(smbPath(current))) {
                runCatching { share.mkdir(smbPath(current)) }
            }
        }
    }

    suspend fun delete(settings: ServerSettings, password: String, path: String) =
        withShare(settings, password) { share ->
            runCatching { share.rm(smbPath(path)) }
            Unit
        }

    /**
     * AND-P1-08：独占创建目录（SMB 没有 CAS，用「同名目录不能重复创建」做跨设备互斥）。
     *
     * 返回 `true` 表示**本次**创建成功（= 抢到锁）；`false` 表示目录已存在（别人持有）。
     * 与 iOS `SMBClient.createDirectoryIfAbsent` 同语义：先确保父目录存在，
     * 再 `mkdir`；`mkdir` 失败后如果目录已存在就返回 false，否则照常抛出
     * （网络 / 权限问题不能被当成「没抢到锁」，否则会把并发放行）。
     */
    suspend fun createDirectoryIfAbsent(settings: ServerSettings, password: String, path: String): Boolean =
        withShare(settings, password) { share ->
            val target = smbPath(path)
            if (share.folderExists(target)) return@withShare false
            mkdirsInternal(share, normalizePath(path).substringBeforeLast('/', ""))
            try {
                share.mkdir(target)
                true
            } catch (e: Exception) {
                rethrowCancellation(e)
                if (share.folderExists(target)) false else throw e
            }
        }

    /** AND-P1-08：尽力删除锁目录（先删 owner.json 再 rmdir），失败不抛出。 */
    suspend fun removeDirectoryIfPresent(settings: ServerSettings, password: String, path: String) {
        withShare(settings, password) { share ->
            val target = smbPath(path)
            runCatching { share.rm("$target\\owner.json") }
            runCatching { if (share.folderExists(target)) share.rmdir(target, false) }
            Unit
        }
    }
}

/**
 * 原子写策略核心（与 smbj 解耦，便于 JVM 单测）：
 *
 * 1. **先刷新 `.bak`**：默认是当前主文件整份；调用方给了 `backupBytes` 就用它
 *    （阅读计划用它保证备份始终是一份可解码的 JSON）。
 * 2. 临时文件句柄优先申请 DELETE（可 rename）；申请失败/为 null 时退化成普通
 *    GENERIC_WRITE 句柄再试一次，仍拿不到就直接覆盖目标——绝不把「没有 DELETE
 *    权限」变成整次写入失败。
 * 3. rename 成功即为提交点（SMB2 `FileRenameInformation` + replace-if-exists 是
 *    服务端原子命名空间操作）。
 * 4. **回退直写必须读回校验**：直写是「截断再写」（与原子前的老实现同一条危险路径）。
 *    回读为空、或回读严格是新内容的前缀 = 只写了半份 / 0 字节：立刻用刚备份的上一版把
 *    目标恢复回去，再把失败抛给调用方（落 pending，下一轮重试）。回读成另一份完整内容
 *    （Samba 写后缓存滞后 / 另一台设备刚写）不算证据，照旧返回成功。
 * 5. 临时文件无论成败都清理。
 */
internal fun <H : Any> writeFileAtomicallyWith(
    target: String,
    tempPath: String,
    bytes: ByteArray,
    backupBytes: ByteArray?,
    openTemp: (withDelete: Boolean) -> H?,
    writeTemp: (H, ByteArray) -> Unit,
    renameTemp: (H, String) -> Boolean,
    closeTemp: (H) -> Unit,
    readExisting: (String) -> ByteArray?,
    writeDirect: (String, ByteArray) -> Unit,
    remove: (String) -> Unit,
) {
    val previous = backupBytes ?: runCatching { readExisting(target) }.getOrNull()
    if (previous != null) runCatching { writeDirect("$target.bak", previous) }

    var handle: H? = null
    var renamed = false
    try {
        try {
            handle = openTemp(true) ?: openTemp(false)
            val file = handle
            if (file != null) {
                writeTemp(file, bytes)
                // 句柄关掉前 rename：SMB2ShareAccess.ALL 允许在打开状态改名。
                renamed = runCatching { renameTemp(file, target) }.getOrDefault(false)
            }
        } finally {
            runCatching { handle?.let(closeTemp) }
        }
        if (!renamed) {
            // 回退：旧目标已在开头整份备份，这里直接覆盖；备份失败不阻断写入。
            // AND-P1-03：writeDirect 是 `FILE_OVERWRITE_IF`（先截断再写），必须和回读校验
            // 放在同一个回滚保护里：中途抛异常（断网 / 取消）时目标已经是 0 字节或半份内容，
            // 旧实现直接跳过恢复逻辑，NAS 上留下残缺 JSON。
            fun truncated(x: ByteArray?): Boolean =
                x == null || (x.size < bytes.size && bytes.copyOf(x.size).contentEquals(x))

            /** 尽力把上一版写回目标；返回是否成功。恢复本身也做独立容错，不覆盖原始失败。 */
            fun restorePrevious(): Boolean {
                if (previous == null) return false
                return runCatching { writeDirect(target, previous) }.isSuccess
            }

            try {
                writeDirect(target, bytes)
            } catch (failure: Exception) {
                val restored = restorePrevious()
                // 连恢复都失败时，服务器上可能只剩残缺文件——把这条信息带上，调用方落 pending。
                if (!restored && previous != null) {
                    throw IOException("回退直写中断且上一版恢复失败（服务器上可能是残缺文件）：$target", failure)
                }
                throw failure
            }
            // 直写非原子（先截断再分块写）：网络在写中途断掉会留下 0 字节 / 半份 JSON。
            // 判据只看「截断证据」：回读为空，或回读严格是新内容的**前缀**（顺序写只能
            // 写到这里）。回读成整份旧内容（Samba 刚写完可能还返回写前缓存）或另一台
            // 设备的完整内容都不算证据——那时就退回旧行为，不把「服务器暂时读旧」变成
            // 整次写入失败（永久 DENY DELETE 的服务器会一直走这条回退路径）。
            // 命中证据时用刚备份的上一版把目标恢复回去，再把失败抛给调用方（落 pending）。
            var readBack = runCatching { readExisting(target) }.getOrNull()
            if (truncated(readBack)) {
                // 再读一次：写前缓存/目录元数据更新可能让第一次回读仍是旧内容。
                readBack = runCatching { readExisting(target) }.getOrNull()
            }
            if (truncated(readBack)) {
                restorePrevious()
                throw IOException("写入未确认（回退直写后回读到半份/空内容，已恢复上一版）：$target")
            }
        }
    } finally {
        runCatching { remove(tempPath) }
    }
}
