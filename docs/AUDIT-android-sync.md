# Android 1.1.2 同步审计：一直转圈 / 同步后进度显示不对

- 工作树：`/Users/leo/Desktop/.bookself-wt/android-sync-check`，分支 `fix/android-sync-check`
- 基线：`9c2b9f9`（Bookself Android 1.1.2，版本号 1.1.2 (6)）
- 对照：iOS 工作树 `/Users/leo/Desktop/.bookself-wt/ios-sync-hang`（`b1faa02`）只读；Android 仅改白名单内文件，未 push。

## 结论

**Android 存在与 iOS 1.1.2 同类的两类问题，已修复并补 JVM 单测：**

1. **同步状态 `IN_PROGRESS` 可永久残留 / worker 死掉后这本书再也不重试**（卡片「正在同步…」/转圈不结束）——根因是 `RecordSyncCoordinator.drain` 没有顶层 `try/finally`、`perform` / `handle` 的未预期异常（含回写书架回调抛错）会直接杀死 drain 协程；`seed` / `pullRecords` 对账又把 `IN_PROGRESS` 无条件当成「同步器在跑」保留/跳过。已修 6 处路径。
2. **同步后书架进度显示不对 / 完成状态翻转**（3 个缺失的 iOS 1.1.2 口径）：
   - 缺少 iOS P1-7：已读完的书收到「非取消的 <1 记录」会把 `progress` / `currentPage` 写回去（内部「50% + 已读完」，取消已读完后恢复落点错位）。
   - 缺少 iOS `applyHomeIndex` 的「home 镜像不倒退 sidecar 已确定进度」：更晚打开但进度更低的 home 条目会把 66% 打回 2% / 0%；且 `fullSync` / `runPassiveSync` 传给 `pullRecords` 的是 home 合并**之前**的 books 快照，漂移修正看不到这次倒退，卡片会一直停错进度。
   - 缺少 iOS P2-A「取消同秒必赢」：本机 `finishedUpdatedAt` 是带亚秒的 `RefDate.now()`，服务器取消时间戳是整秒；同一秒内先读完随后取消，旧代码用严格 `<=` / `>` 会判成陈旧而静默输掉（记录通道与 home 通道都中）。

**未发现**「立即同步」/ 被动同步自身存在永不返回的路径（详见下文逐条证据）；首次全量同步大量记录仍可能慢（受 SMB 超时约束，属耗时非死锁）。

## ① IN_PROGRESS / 转圈残留：逐条证据与修复

修复前（基线 `9c2b9f9`）的问题点：

| 路径 | 证据（基线行号） | 后果 | 修复后 |
| --- | --- | --- | --- |
| `perform` 外层异常（`runtime.passwordFor` / `runtime.remoteFor` 抛错，如 Keystore/EncryptedSharedPreferences 故障） | `RecordSyncCoordinator.kt:1433-1437` 不在任何 try/catch 内；`drain` `:566-608` 无兜底/finally；`syncNow` `:613-639` 直接 `deferred.await()` | drain worker 死在 `IN_PROGRESS`；`workers[book.id]` 仍留着已结束 Job → `enqueueSave` 看到非空不再拉 worker、book 永不重试；`syncNow` 把异常抛给 UI 协程 | `performAndHandle` `RecordSyncCoordinator.kt:650-681` 统一收口：异常 → `FAILED` + `markFailure` + 返回 `SyncOutcome.Failed`；`syncNow` `:684-717` 也走它 |
| `handle` 的 `onApplied(book.id, outcome.record)` 抛错 | 基线 `:1535` 裸调用，刚发布的 `IN_PROGRESS` 无终态 | 同样 worker 死 + 永久转圈 | `handle` `:1602-1634` 用 `runCatching`；失败如实落 `FAILED`「同步成功但回写书架失败」，不谎报 `UP_TO_DATE` |
| worker 异常 / 取消退出未清 `workers` / `debounceSignals` | 基线 `drain` 只在正常无工作分支清理 `:574-584` | 已死 worker 占位 → 后续保存永不拉起新 worker | `drain` `try/finally` `:566-639`，按每代唯一 `wakeup` Channel 身份只清自己这一代（避免误删新 worker） |
| 协程取消（作用域关闭）留下 `IN_PROGRESS` | `BookRecordSyncer.runSync` `SidecarStore.kt:1136-1138` 取消原样上抛，drain 无 finally | 转圈永不清 | `performAndHandle` 捕获 `CancellationException`：若仍是 `IN_PROGRESS` 落 `NOT_SYNCED`「同步被中断，进度已保存在本机，稍后重试」后原样抛出；不写 pending、不打失败标记 |
| `pullRecords` 对账无条件跳过 `IN_PROGRESS` | 基线 `:1283-1284` | 已遗留的转圈状态永远不会被对账收敛 | `reconcilePullStates` `:1354-1371`：只跳过 `CONFLICT` / `unconfirmed` / **有存活 worker** 的书；无 worker 的 `IN_PROGRESS` 按磁盘证据重算 |
| `seed` 无条件保留 `IN_PROGRESS` | 基线 `:1366` | 冷启动扫描无法清掉死 worker 的转圈状态 | `seed` `:1438-1448`：先取 `activeWorkers`，只保留有存活 worker 的 `IN_PROGRESS` |

未改的白名单外发现（不产生用户可见转圈）：`BookRecordSyncer.runSync`（`SidecarStore.kt:1130/1146`）先 `remember(IN_PROGRESS)`，在「冲突选 KEEP_REMOTE 但服务器记录已消失」的提前 return 路径没有落终态（取消路径同样保留内部 `states` 为 IN_PROGRESS）。Android 协调器每次 `perform` 都新建 syncer 且不传 `onState`，UI 状态只由协调器 `handle` 发布（该路径发布 `NOT_SYNCABLE` 终态），所以经协调器调用**不会**显现；但它违反 `BookRecordSyncer` 自身状态机契约，建议后续在 `SidecarStore.kt` 单独修（本次受白名单限制未改）。

## ② 全量同步 / 串行 / 协程是否会永不结束

核对后**未发现**永不返回的路径：

- `LibraryRepository.fullSync()` `:1381-1413`：`try { performFullSync } finally { running=false; 写 lastSyncAt/Summary; syncRunMutex.unlock() }`；`CancellationException` 虽 rethrow 但 finally 仍执行 → `syncStatus.running` 不会残留（设置页转圈 `SettingsScreen.kt:501/507/522` 直接绑定该值）。
- 重入保护：`syncRunMutex.tryLock()` 失败立即返回 `"正在同步，请稍候"`，不排队、不二次等待（`:1383-1387`）。
- `performFullSync` `:1415-1470`：离线 / 刷新失败 / 未配置都早退并给 `libraryError`；收藏夹失败单独 catch；顶层 `fullSync` 还兜底 `Exception`。
- `pushAllPending` / `pullRecords` / `syncNow` 都是 suspend + 每本书 `bookLock`（`Mutex.withLock`，可挂起不占线程）；`pullRecords` 逐本串行且每本远端读失败继续下一本。
- 阻塞 SMB（smbj）有界：`SmbClient.kt:401-402` `.withTimeout(30s).withSoTimeout(60s)`；开书限时 `OpenRecordDeadline.kt:17/38-52`，超时后刻意不取消后台阻塞调用（让其在自己锁内幂等收敛），阅读器最多等 5 秒。
- `pullRecords` 的指纹优化：`modified <= baselineMillis + 2_000` 时不读远端（`RecordSyncCoordinator.kt:1143` 附近），只有首同步 / 远端改动过的书才逐本读；因此「首次大库慢」是 O(有改动书数) 的有界耗时，不是死循环。
- 被动同步 `runPassiveSync`（`LibraryRepository.kt`）：`passiveWakeThrottle` + `Channel.CONFLATED`，`try/finally` 保证 `passiveRunning` 与 `_syncStatus.passiveRunning` 复位；与 `fullSync` 互斥（`if (_syncStatus.value.running) return`）。

未测项：`LibraryRepository.fullSync` 需要 Android `Context` / SharedPreferences，本仓 JVM 单测无 Robolectric 依赖，未直接为它补单测；其状态收敛由代码路径 + `RecordSyncCoordinator` 层单测覆盖。

## ③ 进度显示 / 完成态：修复项（对齐 iOS 1.1.2）

### 3.1 已读完 + 非取消 <1 记录不再闪回（P1-7）

- 文件：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt`
- 旧行为（基线 `shelfBookAfterRecord` `:2504-2529`）：非取消、`clamped < 1` 的记录直接 `statusBook.copy(progress = clamped, currentPage = page)`，只保住 `isFinished`，内部变成「50% + 已读完」，取消已读完后恢复落点也基于错进度。
- 修复（`:2557-2565`）：`statusBook.isFinished && clamped < 1.0 && !record.isCancelFact` → 返回原 `book`（进度 / 页码都不写）；完成状态只能由取消事实或 home 条目翻掉。对齐 iOS `LibraryStore.swift:766-786`。

### 3.2 home 镜像不再倒退 sidecar 已确定的进度

- 文件：同上，`homeIndexBookAfter`（`:2405-2495`）
- 旧行为（基线 `:2409-2414`）：`opened > lastOpened` 时无条件 `progress = incomingProgress`，不看本机已有进度。另一台设备「更晚打开但进度更低」的 home 条目会把 66% 打回 2% / 0%。
- 连带问题：`fullSync` 的 `books` 快照取自 home 合并之前（`LibraryRepository.kt:1438` → `:1454`），`runPassiveSync` 候选也用 `booksBefore`（`LibraryRepository.kt:1335-1352`）；随后 `pullRecords` 的漂移修正拿旧快照 `book.progress` 比较（`RecordSyncCoordinator.kt:1143-1152`），看不到已倒退的 shelf，导致错进度留存到下轮同步，形成翻转。
- 修复（`:2433-2448`）：对齐 iOS `LibraryStore.swift:1550-1573`——只接受比本机更晚打开的条目；进度仅在 `!hasAuthority || incoming >= book.progress - 1e-9` 时写入（`hasAuthority = book.progress > 0 && !cancelsLocalFinish`），并保留例外：本机已读完 + 更晚的远端取消且带真实 `<1` 进度时允许写入取消进度（否则取消已读完后进度不落）。

### 3.3 取消同秒必赢（P2-A），整秒口径

- 文件：同上，新增 `stateEventOrder` / `cancelNotStale` / `finishBeatsCancel`（`:2648-2664`）
- 旧行为：`shelfBookAfterRecord` 取消陈旧判断 `stateEventAt <= knownState`、`homeIndexBookAfter` 状态判断 `stateStamp > knownState` 都用原始 Double 比较；本机 `finishedUpdatedAt = RefDate.now()` 带毫秒（如 `.750`），服务器时间戳是整秒（`.000`），同一秒内的取消被判成「不更新」静默输掉。
- 修复：比较前 `floor` 到整秒。取消侧 `cancelNotStale` = 整秒不早于即赢（同秒取消生效且不把状态时间往回挪）；完成侧 `finishBeatsCancel` = 整秒严格更晚（同秒旧 100% 仍判陈旧，防止同一份记录每轮到达反复反杀取消）。记录通道（`:2526-2570`）与 home 通道（`:2426-2430`）都换用该口径。对齐 iOS `SidecarStore.swift:1029-1064` 与 `LibraryStore.swift:681-786`、`applyHomeIndex` `:1539-1547`。

### 3.4 已核对未发现问题的点

- `FullSyncReport.succeeded` 与 `summary`（`LibrarySync.kt:36-63`）：推送计数只算 `wroteRemote`（`RecordSyncCoordinator.kt:1045-1083` 附近），拉取计数只算真正读到远端记录（`BaselineDrift` / `Skip` 不计数），失败/冲突/待重试字段来源正确。
- 已读完归一化 `normalizedFinished` / `progressText` / `finishedBookState` / `restoredProgressAfterCancel` 既有 12 组单测覆盖，本次修改未改变其口径，全部保持通过。

## 测试

环境：`JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`，`ANDROID_HOME=$HOME/Library/Android/sdk`，`GRADLE_OPTS` 与 `-Dorg.gradle.jvmargs` 均带 `-XX:ReservedCodeCacheSize=64M`。

命令：

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks \
  -Dorg.gradle.jvmargs="-Xmx2g -XX:ReservedCodeCacheSize=64M"
```

结果（解析 `app/build/test-results/testDebugUnitTest/*.xml`，110 个 XML）：

| 时点 | tests | failures | errors | skipped |
| --- | --- | --- | --- | --- |
| 基线 `9c2b9f9`（改动前） | 945 | 0 | 0 | 1 |
| 最终（含修复与新增） | **956** | **0** | **0** | **1** |

> 任务说明给的基线是 908；本工作树实测基线为 945（110 个测试类 XML），已按实测记录。

新增 11 个 JVM 单测：

- `FinishedBadgeTest`（5）：
  - `pulledBelowOneWithoutCancelDoesNotRegressFinishedProgress`
  - `homeOlderProgressDoesNotRegressSidecarAuthority`
  - `homeNewerCancelStillBeatsLocalAuthority`（守卫例外 / 防误伤）
  - `sameSecondCancelRecordBeatsFinishedState`
  - `sameSecondCancelHomeEntryBeatsFinishedState`
- `RecordSyncCoordinatorChainTest`（6）：
  - `drainUnexpectedExceptionPublishesFailedAndCleansWorkerForNextSave`
  - `drainCancellationClearsInProgressInsteadOfStuckSpinner`
  - `drainOnAppliedFailurePublishesFailedInsteadOfStuckInProgress`
  - `syncNowUnexpectedExceptionReturnsFailedInsteadOfThrowing`
  - `pullRecordsReconcileHealsStaleInProgressWithoutWorker`
  - `seedDoesNotKeepStaleInProgressWithoutWorker`

## 「回退即红」变异数字

做法：保留新增测试，把生产文件临时 `git checkout HEAD --` 回退到旧实现，跑
`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.data.FinishedBadgeTest --tests com.leo.bookself.data.RecordSyncCoordinatorChainTest`，统计 XML；随后恢复修复代码重跑全量。

| 变异 | 红 | 红的测试 / 真实断言 |
| --- | --- | --- |
| 只回退 `RecordSyncCoordinator.kt` | **6** | 6 条新 coordinator 测试全红：`syncNowUnexpectedExceptionReturnsFailedInsteadOfThrowing`（`IllegalStateException: keystore unavailable` 直接抛出）、`drainUnexpectedException…` / `drainOnAppliedFailure…`（3s 超时仍 `IN_PROGRESS`）、`drainCancellationClearsInProgress…`（2s 超时）、`pullRecordsReconcileHealsStaleInProgressWithoutWorker`（`expected:<UP_TO_DATE> but was:<IN_PROGRESS>`）、`seedDoesNotKeepStaleInProgressWithoutWorker`（2s 超时） |
| 只回退 `LibraryRepository.kt` | **4** | `sameSecondCancelRecordBeatsFinishedState`（`同一整秒的取消必须赢`）、`sameSecondCancelHomeEntryBeatsFinishedState`（`同一整秒的 home 取消条目必须生效`）、`homeOlderProgressDoesNotRegressSidecarAuthority`（`expected:<0.66> but was:<0.02>`）、`pulledBelowOneWithoutCancelDoesNotRegressFinishedProgress`（`expected:<1.0> but was:<0.5>`） |
| 两个生产文件都恢复修复 | **0** | 全量 956 tests / 0 failures / 0 skipped 变化（1 skipped 为既有） |

另外 1 条新测试 `homeNewerCancelStillBeatsLocalAuthority` 是新守卫「取消例外」的防误伤契约（旧实现也通过，故不计入变异红数）；11 条新测试中 10 条可被回退单独染红。

## 未测项 / 限制

- 未跑模拟器 / 真机、未连真实 SMB NAS 做端到端「点立即同步」计时验证（任务要求只用 JVM 单测，未启动或 kill 模拟器）。
- `LibraryRepository.fullSync` / `performFullSync` 无直接 JVM 单测（依赖 Android Context，仓库无 Robolectric），其状态收敛由代码路径审查 + 协调器层单测证明。
- 异常注入用 `RecordSyncRuntime.passwordFor` 端口模拟 Keystore / 加密配置读取失败，未制造真实 `EncryptedSharedPreferences` 损坏。
- UI 文案与 Compose 转圈动画未做 UI 测试；状态字段 `syncStatus.running` / `RecordSyncUi.state` 与既有 UI 绑定不变。
- 同秒取消依赖整秒 `floor` 比较；若未来有人在状态时间戳里写入非整秒的服务器记录，需同步保持该口径。
