package com.leo.bookself.data

import com.leo.bookself.model.BookRecord
import com.leo.bookself.model.mergeRecords
import com.leo.bookself.services.BookRecordSyncPlanner

/**
 * 打开书时，本机「取消已读完」的 pending 是否应当胜过服务器还停在 100% 的旧标量
 * （对齐 iOS `SidecarStore.preferCanceledPending`）。
 *
 * 「服务器标量无条件优先」有一个硬缺口：本机刚点「标记为未读」，服务器（或某个旧
 * 客户端延迟推送的记录）还停在 `progress >= 1`，开书时按服务器标量就等于把刚写下的
 * 取消事实**在本次读取结果里抹掉**——阅读器拿 100% 的标量落末页，PDF 再保存一次就
 * 自动重新完成。取消是用户刚做出的操作，必须优先于服务器上的旧标量。
 *
 * 判定（与 iOS 逐条一致）：
 *  1. 服务器还停在 100%（`remote.progress >= 1`）才需要保护；
 *  2. 本机是取消事实：记录带 `cancelled=true`（真实书库取消后 progress 就是 0，不能
 *     拿 `progress > 0` 当门槛）；或本机明确停在半程（`0 < progress < 1`）且记录里
 *     有取消状态时间；
 *  3. 服务器若带着比本机取消**更晚**的真实完成事件（另一台设备取消后确实读完了），
 *     服务器赢；缺事件时间（旧客户端）一律不能推翻本机取消。
 */
internal fun preferCanceledPending(remote: BookRecord, local: BookRecord): Boolean {
    if (!remote.progress.isFinite() || remote.progress < 1.0) return false
    if (!local.progress.isFinite()) return false
    val cancelAt = refSecondsFromIsoOrNull(local.finishedChangedAt)
    if (!local.isCancelFact && (cancelAt == null || local.progress <= 0.0 || local.progress >= 1.0)) {
        return false
    }
    val remoteFinish = refSecondsFromIsoOrNull(remote.finishedChangedAt)
    if (remoteFinish != null && cancelAt != null && remoteFinish > cancelAt) return false
    return true
}

/**
 * 记录是否**没有可信的阅读位置**（对齐 iOS `BookRecordSyncer.isScalarless`）：
 * progress 为 0、没有页码、没有 locator。
 *
 * 用来挡住「离线时伪造的空毒记录」：历史版本在服务器无记录且本机无快照时 push 过这种
 * 空记录，它没有任何可信位置，不能当权威把本机有效位置清掉。
 *
 * **取消事实例外**。真实 186 本取消后进度就是 0、page/locator 都是 nil，但它带着
 * `cancelled` 标记与取消事件时间，是一条有语义的持久记录，判成空记录会被清掉。
 */
internal fun isScalarlessRecord(record: BookRecord): Boolean =
    !record.isCancelFact && record.progress == 0.0 && record.page == null && record.locator == null

/**
 * 开书时用哪份标量（对齐 iOS `SidecarStore.openingRecordForPending`）：
 * 取消事实成立 → 集合仍与服务器并集，但 progress/page/locator/完成状态取**本机**；
 * 其余情况维持「服务器标量 + 本机集合」。
 */
internal fun openingRecordForPending(remote: BookRecord, local: BookRecord?): BookRecord {
    if (local == null) return remote
    val union = mergeRecords(local, remote)
    // 服务器记录是空毒记录（progress 0 / page null / locator null）而本机有有效位置：
    // 服务器那份没有任何可信位置，不能当权威把本机 page / progress 清掉、开书回到第 1 页。
    // 集合仍按并集（对齐 iOS `SidecarStore.openingRecord` 的 `isScalarless` 分支）。
    if (isScalarlessRecord(remote) && !isScalarlessRecord(local)) {
        return BookRecordSyncPlanner.withScalars(union, local)
    }
    if (!preferCanceledPending(remote, local)) return union
    return BookRecordSyncPlanner.withScalars(union, local)
}
