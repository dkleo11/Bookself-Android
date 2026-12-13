# FIX-R3 — Android「已读完徽标」跨端 P1 + P2 收尾

- 对象：`/Users/leo/Desktop/.bookself-wt/android-finish-badge`，分支 `fix/android-finish-badge`，
  动手前 HEAD `ded3817`，基线 `f14f913`
- 上一轮审查：`docs/REVIEW2-ANDROID-FINISH-BADGE.md`（判定「可合并」，列 1 条跨端 P1-后续项 + 7 条 P2）
- iOS 参考：`/Users/leo/Desktop/Bookself`，main 已含 `4e468d4`（`c3a2ef0` 合并提交）
- 本轮只改 Android 三个源文件 + 一个测试文件；`RecordSyncCoordinator.kt`、`SmbClient.kt` **零改动**
- 时间：2026-12-13

---

## 0. 结论

| 项 | 级别 | 状态 |
|---|---|---|
| P1-N：planner 缺取消短路（`Pull` 清掉取消 pending） | 跨端 P1 | ✅ 已修（`SidecarStore.kt:847-871`） |
| ②：记录通道不消费 `record.cancelled`（「已读完 42%」） | 跨端 P2→事实阻断 | ✅ 已修（`LibraryRepository.kt:2427-2453`） |
| ③：缺 `isScalarless` 开书分支（服务器空毒记录清掉本机位置） | P2 | ✅ 已修（`OpeningRecordPreference.kt:36-56`） |
| ④：`isEmptyBody` 少 iOS 三项集合 | P2 | ✅ 已修（`SidecarStore.kt:978-1001`） |

全量单测：`tests=908 failures=0 errors=0 skipped=1`（105 个 XML 同一秒）；`FinishedBadgeTest` 33 例全绿；
Gradle 输出 `22 actionable tasks: 22 executed`。新增 11 个用例，全部调用生产函数。

---

## 1. P1-N：`BookRecordSyncPlanner.plan` 补取消短路

### 1.1 四条判据与字段逐条对应

iOS 实现在 `SidecarStore.swift:2331-2342`（本轮核对的行号；上一轮报告写的 2323-2327 是同一段，文件又前进后行号变了）：

```swift
if local.isCancelFact, let localCancelAt = local.finishedChangedAt,
   !remote.isCancelFact,
   remote.finishedChangedAt.map({ $0 <= localCancelAt }) ?? true {
    return .push(SidecarStore.merged(local: remote, remote: local))
}
```

| # | iOS 判据 | Android 字段/写法 | 说明 |
|---|---|---|---|
| 1 | `local.isCancelFact`（`cancelled == true`） | `local.isCancelFact`（`BookRecord.kt:81`） | 逐字同义；`cancelled == null` 的旧记录为 false |
| 2 | `let localCancelAt = local.finishedChangedAt`（缺则不短路） | `iso8601Parse(local.finishedChangedAt)`，为 null 则不短路 | 不退回 `updatedAt`：它是写入时刻，退回去就是上一轮 P0 的「旧完成反杀取消」 |
| 3 | `!remote.isCancelFact` | `!remote.isCancelFact` | 两端都取消时无需保护，走并集 |
| 4 | `remote.finishedChangedAt ?? true`（缺事件时间一律不能推翻） | `remoteFinish == null \|\| remoteFinish <= cancelAt` | 同真值表；服务器带**更晚**真实完成时让服务器赢 |
| 合并 | `merged(local: remote, remote: local)`（第二个参数为标量底） | `mergeRecords(remote, local)` | `mergeRecords` 的 KDoc 明确「第二个参数为标量底」，与 iOS 同构 |

**旧记录兼容**：判据 1 要求显式 `cancelled=true`。1.0 时代的取消只写「恢复后的 <1 进度」，没有
`cancelled` 键、也没有 `finishedChangedAt`——这类记录**无法**被识别为取消（也不该被识别，否则一次
普通半程阅读会被当成取消）。因此它们走原合并路径，行为与本轮之前完全一致；这一点用
`plannerLegacyRecordWithoutCancelFlagIsNotTreatedAsCancel` 锁定（含「有事件时间但无 `cancelled`」的情形）。

### 1.2 放置位置

`plan()` 内、`if (remote == null) return SyncPlan.Push(local)`（`:845`）之后，
`if (base == null)`（`:873`）之前 —— 与 iOS 同序。好处：

- `base == null` 的「无基线」分支不再可能把取消 pending 判成 `Pull`；
- `base != null` 的冲突判定也不再可能先于取消事实生效（有基线 + 两端都改 → 原本会 `Conflict`）。

### 1.3 行为（单测断言，非探针口述）

```
plan(取消 0% + 书签, 服务器 1.0 无事件, base=null)      -> Push(progress=0, cancelled=true, page=null, 书签 2 条)
plan(取消 0%,       服务器 1.0 无事件, base=旧1.0)      -> Push(progress=0)          ← 不再 Conflict
plan(取消 0%,       服务器 1.0 事件 11:00 > 取消 10:00) -> Pull(1.0)                ← 服务器赢，与本轮前一致
plan(本机 0.42 无 cancelled, 服务器 1.0, base=null)      -> Pull(1.0)                ← 旧记录不被误判成取消
```

`Pull` 之后 `commitSynced`（`SidecarStore.kt:1158-1164`）会 `writeBaseline` + `clearPending` 清掉取消
pending —— 这三行就是本轮堵掉的路径。

---

## 2. ②：记录通道消费 `record.cancelled`

`internal fun shelfBookAfterRecord(book, record)`（`LibraryRepository.kt:2420`）新增取消分支，
位于「已知状态时间」计算之后、迟到 100% 守卫之前（与 iOS `applyReadingRecord` 的段序一致）：

```
2425:    val knownState = book.finishedUpdatedAt          // 与 iOS finishedStateDate 同义
2439:    if (record.isCancelFact) {
2440:        val stateEventAt = eventAt ?: writtenAt       // 与 iOS stateEventAt = recordFinishedAt ?? recordUpdatedAt 同
2441:        if (knownState != null && (stateEventAt == null || stateEventAt <= knownState)) return book
2442:        statusBook = statusBook.copy(isFinished = false, progressBeforeFinish = null, finishedUpdatedAt = …)
2455:    if (clamped >= 1.0 && !statusBook.isFinished && !record.isCancelFact && …) return statusBook
```

三道闸门（与 iOS 同口径）：

1. **只认显式 `cancelled=true`**：没有该键的 0 进度记录（历史空毒记录 / 旧客户端空侧车）不是取消
   证据，徽标不得误翻；
2. **陈旧保护**：取消事件（缺事件时间时退回写入时间）**不晚于**本机已知状态时间 → 整条丢弃，
   进度 / 页码 / 状态时间一律不动（另一台设备后来真的读完了，不能被迟到取消反杀）；
3. **本机从无状态时间（全新设备）直接采纳**，不做比较。

后续标量写入照常（取消记录携带的恢复后 <1 进度与页码会写回书架），保住了「进度 0 / 未读」
文案；同时 `effectivelySame` 补比 `progressBeforeFinish`，否则「只清快照」会被判成无改动丢弃。

下游影响：`applyRecordToShelf`（`:1966-1984`）在返回值与入参不同时 `save()` +
`publishLocalHomeIndexChange()` + `scheduleHomeSync()` —— 记录通道翻掉徽标后 home.json 也随之更新，
不再依赖「home 先到、record 后到」的时序。

**通道可达性核对**：`pullRecords` 只把 `PullReadResult.Got(remoteRecord)` 交给 `onPulled`
（`RecordSyncCoordinator.kt:1187,1222`），取消记录（progress 0 + `cancelled`）不会被 `hasBody`
或 `isEmptyBody` 提前拦掉（两处都已有 `isCancelFact` 例外）。

---

## 3. ③：`isScalarless` 开书分支

`OpeningRecordPreference.kt` 新增 `isScalarlessRecord(record)`（`!isCancelFact && progress==0 &&
page==null && locator==null`，对齐 `BookRecordSyncer.isScalarless`），并在
`openingRecordForPending` 里加分支：

```
if (isScalarlessRecord(remote) && !isScalarlessRecord(local)) return withScalars(union, local)
```

即：服务器记录标量全空（历史版本 push 过的空毒记录）而本机有有效位置时，集合仍并集，标量取本机
—— 不再「开书回到第 1 页、丢掉本机位置」。取消事实不算空记录（progress 0 但 `cancelled=true`
仍取本机标量）。两端都空时维持原路径。

---

## 4. ④：`isEmptyBody` 对齐 iOS

抽成文件级 `internal fun isEmptyRecordBody(record)`（`SidecarStore.kt:978-1001`），把旧的 6 项补齐为
iOS 的 9 项（`deletions` / `pdfMarks` / `pdfMarkDeletions`），保留 Android 自有的取消例外
（iOS 用调用侧 `isCancelFact` 守卫实现同一效果）。`BookRecordSyncer.isEmptyBody` 改为一行委托。
影响面只有 `guardedSave` 的「写前重读：服务器已被抢先 → Stale」判定：只有 PDF 划线 / 删除墓碑的记录
不再被当成空记录直接覆盖。**未引回归**（全量 908 例通过，含 `RecordDeletionMergeTest` / `PdfMark*`）。

---

## 5. 约束核对

| 约束 | 结果 |
|---|---|
| 不碰 `SmbClient.kt` | ✅ `git diff --stat` 为空 |
| `RecordSyncCoordinator.kt` 只在必要处最小改动 | ✅ **零改动**（`git diff --numstat` 无该文件）；本轮四项全部落在 `SidecarStore.kt` / `LibraryRepository.kt` / `OpeningRecordPreference.kt`，与主干 P0 的同步 I/O 区域（`prepareOnOpen:663`、`adoptRemoteRecord:875`、`writeMirror:1605`、`hasBody:1658`、`mirrorNeedsPush:1720`、`chooseRecordOnOpen:1780`）无任何 hunk 重叠 |
| 不 push / 不合并 / 不用模拟器 | ✅ 仅本地提交 |

改动行数（`git diff --numstat`）：

```
39   5   app/src/main/java/com/leo/bookself/data/LibraryRepository.kt
19   0   app/src/main/java/com/leo/bookself/data/OpeningRecordPreference.kt
51   9   app/src/main/java/com/leo/bookself/services/SidecarStore.kt
271  1   app/src/test/java/com/leo/bookself/data/FinishedBadgeTest.kt
```

`SidecarStore.kt` 的 9 行删除全部来自 `isEmptyBody` 旧实现（1 行签名 + 1 行注释 + 7 行判据）被一行委托
替换，不等于逻辑回退。

---

## 6. 跨端矩阵（Android 本轮 vs iOS `4e468d4`）

| # | 契约点 | iOS | Android | 结论 |
|---|---|---|---|---|
| 1 | `cancelled` / `finishedChangedAt` 线格式 | `SidecarStore.swift:36-49,1031` | `SidecarStore.kt:297-302` + `BookRecord.kt` | ✅ 未变 |
| 2 | 迟到 100% 无事件时间 | 一律 stale（`:727`） | 一律 stale（`:2455-2461`） | ✅ |
| 3 | 迟到 100% 带事件时间 | `<= knownStateAt` → stale | `eventAt <= knownState` → 丢弃 | ✅ |
| 4 | 完成状态落盘时间 | `recordFinishedAt ?? recordUpdatedAt` | `eventAt ?: writtenAt` | ✅ 条件等价 |
| 5 | 取消恢复优先级 | remote → snapshot → fallback → 0 | 同序同边界同兜底 | ✅ |
| 6 | 取消兜底值 | 0 | 0 | ✅ |
| 7 | 记录页码 | `ceil(p*N)`，`p<=0 → nil`，无末页保护 | 同 + `p<1` 不落末页 + `N==1 → null` | ⚠️ 主体 ✅，两处 Android-only（上一轮 P2-4，未改） |
| 8 | 开书取消优先 | `preferCanceledPending(pending:remote:localCancelledAt:)` | `preferCanceledPending(remote, local)` | ⚠️ 主干 ✅；`cancelAt` 来源仍少 `localCancelledAt`（上一轮 P2-2，未改） |
| **9** | 服务器空毒记录（标量全空） | `openingRecord` 取本机标量（`:1182-1184`） | **本轮已加同构分支**（`OpeningRecordPreference.kt:57-61`） | **❌ → ✅** |
| **10** | 记录通道消费 `cancelled` | `applyReadingRecord` 的 `recordCancelled` 段（`:679-716`） | **本轮已加**（`LibraryRepository.kt:2439-2453`），三道闸门逐条对应 | **❌ → ✅** |
| **11** | 同步 planner 取消短路 | `plan` 内 `isCancelFact` → `.push(merged)`（`:2331-2342`） | **本轮已加**（`SidecarStore.kt:865-871`），四条判据逐条对应 | **❌ → ✅** |
| 12 | home 条目 LWW + `keepsLocalResumeState` | `:1391-1398` | `localResuming` + `stateStamp+1s` | ✅（构造上差 `opened != null`，上一轮 P2-3 未变） |
| **13** | `isEmptyBody` / 空记录判定 | 9 项、无 cancel 例外（`:2725-2737`） | **9 项 + 取消例外**（`SidecarStore.kt:978-1001`） | **❌ → ✅（Android 取消例外 = iOS 调用侧守卫的等价物）** |
| 14 | 取消后 currentPage | `toggleFinished` 重置 `currentPage` | `toggleFinished` 不重置 | ⚠️ 无用户可见影响（阅读器只吃 `record.page`），未改 |

结论变化：上一轮 3 个 ❌（9/10/11）+ 1 个 ❌（13）本轮全部变 ✅；剩 3 个 ⚠️ 都是**已知、有意的
Android-only 差异**（P2-2 / P2-4 / #14），不是本次任务范围。

---

## 7. 新测试（11 例，`FinishedBadgeTest` 22 → 33）

| 用例 | 覆盖 | 断言的行为 |
|---|---|---|
| `plannerPushesCancelFactInsteadOfPullingStaleServerHundred` | P1-N | `plan(cancel, 1.0 无事件, base=null)` 是 `Push`：progress=0、`isCancelFact`、事件时间保留、page/locator 为 null、书签并集 2 条 |
| `plannerCancelFactBeatsConflictWithOldHundredBase` | P1-N | 有基线 `旧1.0` + 两端都改 → 仍是 `Push(progress=0)`，不进入 `Conflict` |
| `plannerServerWithLaterFinishEventStillWins` | P1-N 反面 | 服务器完成事件 11:00 > 取消 10:00 → `Pull(1.0)` |
| `plannerLegacyRecordWithoutCancelFlagIsNotTreatedAsCancel` | 旧记录兼容 | 无 `cancelled`（有 / 无事件时间各一）→ 仍 `Pull`，不被误判成取消 |
| `remoteCancelRecordClearsFinishedBadge` | ② | 已读完 → 远端取消记录：`isFinished=false`、42%、快照清空、状态时间=取消事件时间 |
| `zeroProgressRecordWithoutCancelFlagDoesNotClearBadge` | ② 闸门 1 | 无 `cancelled` 的 0 进度记录不翻徽标、不动快照 |
| `staleRemoteCancelDoesNotReverseLaterFinish` | ② 闸门 2 | 迟到取消整条丢弃；无事件时间时退回写入时间（晚 → 采纳，早 → 丢弃） |
| `freshDeviceAdoptsRemoteCancelRecord` | ② 闸门 3 | 本机无状态时间 → 直接采纳取消记录 |
| `scalarlessServerRecordDoesNotDropLocalPosition` | ③ | 服务器空毒记录 + 本机 0.42/42/locator → 取本机标量、书签并集；两端都空时维持原路径 |
| `scalarlessServerRecordStillYieldsToLocalCancelFact` | ③ 例外 | 本机取消事实（progress 0）不被服务器空记录换回 |
| `recordWithOnlyCollectionsIsNotEmptyBody` | ④ | 只有 PDF 划线 / 删除墓碑 / PDF 墓碑 → 非空；取消事实非空；纯空记录为空 |

均为行为断言（`plan(...) as SyncPlan.Push` 在修复前是 `Pull`，会直接抛 `ClassCastException`；
`shelfBookAfterRecord` 的 `isFinished` 断言在修复前恒为 true）。

---

## 8. 真实测试结果

命令（JDK 21 `jdk-21.0.13.1+2`，`-XX:ReservedCodeCacheSize=64M` 经
`-Dorg.gradle.jvmargs` 与 `GRADLE_OPTS` 同时传入；本机 JVM 偶发 `CodeHeap::allocate` 处 SIGBUS，重试即可）：

```bash
./gradlew -Dorg.gradle.jvmargs="-Xmx4096m -Dfile.encoding=UTF-8 -XX:ReservedCodeCacheSize=64M" \
          :app:compileDebugKotlin :app:testDebugUnitTest --rerun-tasks
```

```
BUILD SUCCESSFUL in 1m 36s
22 actionable tasks: 22 executed
```

XML 统计（`app/build/test-results/testDebugUnitTest/`）：

```
files 105   tests 908   failures 0   errors 0   skipped 1
全部文件 mtime = 2026-12-13 10:31:34（同一秒），根节点 timestamp = 2026-12-13T02:31:27Z
唯一 skip：NasInteropTest.readIosRecordAndWriteBackOverSmb（需真实 NAS，与本改动无关）
FinishedBadgeTest：33 tests / 0 fail / 0 err / 0 skip / time 0.344
```

基线 897 + 新增 11 = 908（105 个测试文件数不变）。跑了两轮（改注释前后各一次），两轮均为
`908/0/0/1`。

---

## 9. 仍未做（上一轮已记、本轮不扩大）

- P2-2「`cancelAt` 缺本机 `localCancelledAt` 兜底」：需要把书架状态时间传进
  `preferCanceledPending`，属开书路径签名变更，与本轮四项无关。
- P2-4 页码注释措辞；P2-5 单页 PDF 重开仍会 `progress=1.0`；#14 `currentPage` 重置。
- P2-7 接线层测试（`adoptRemoteRecord` 写序、`pullRecords→applyRecordToShelf` 端到端、真实夹具）。
  本轮 ② 的验证停在纯函数 + 通道可达性核对（`RecordSyncCoordinator.kt` 未改，也不该在这一轮改）。
- 已知取舍（两端共有）：本机已有完成/取消状态时，缺 `finishedChangedAt` 的旧格式真实完成记录会被
  丢弃，直到出现一条带事件时间的新记录。
