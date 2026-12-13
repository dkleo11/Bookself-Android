package com.leo.bookself.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 开书时限：服务器书打开时愿意为「读服务器记录」等多久。
 *
 * 与 [com.leo.bookself.services.SmbClient] 的 socket 预算同一口径但更短：连接超时 30s +
 * 读超时 60s 是单次 SMB 往返的上限，开书不能拿它当等待预算——NAS 睡眠/断网时用户会停在
 * 「加载中」白屏，兜底代码（连不上就显示本机进度）永远走不到。书架能看到的书必须能在
 * 五秒内翻到第一页。
 */
internal const val OPEN_RECORD_DEADLINE_MS = 5_000L

/** [runWithinDeadline] 的结果：正常完成 / 抛错 / 超时（三者互斥，避免用 null 表示多种含义）。 */
internal sealed interface DeadlineOutcome<out T> {
    data class Done<T>(val value: T) : DeadlineOutcome<T>
    data class Failed(val error: Throwable) : DeadlineOutcome<Nothing>
    data object TimedOut : DeadlineOutcome<Nothing>
}

/**
 * 在 [scope] 上跑 [block]，最多等 [timeoutMs]。
 *
 * **为什么不能直接 `withTimeoutOrNull { block() }`**：smbj 的读写是阻塞 socket IO，协程
 * 取消不会打断阻塞调用；`withTimeout` 只能在下一次挂起点生效，于是「超时」要等这次阻塞
 * IO 自己返回（最坏 = 连接 30s + 每次读 60s）。这里把 block 丢到 [scope]（一个**比本次
 * 等待更长命**的作用域）里执行，等待方卡在 `await()`（可取消的挂起点）上，超时立刻返回。
 *
 * 超时后**刻意不取消**那个协程：阻塞读停不下来，取消只会让它在中途放弃写入，留下
 * 「读到了服务器记录但没采纳」的半状态。让它跑完、在自己的锁内收敛（采纳服务器记录、
 * 写镜像/基线）是幂等的，下一次开书会看到结果。
 */
internal suspend fun <T> runWithinDeadline(
    scope: CoroutineScope,
    timeoutMs: Long,
    block: suspend () -> T,
): DeadlineOutcome<T> {
    val work = scope.async(Dispatchers.IO) {
        try {
            DeadlineOutcome.Done(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            DeadlineOutcome.Failed(e)
        }
    }
    return withTimeoutOrNull(timeoutMs) { work.await() } ?: DeadlineOutcome.TimedOut
}
