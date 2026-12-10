# AGENT-ANDROID-SYNC-FIX2：P0-1 / P1-1 / P1-2 残留修复报告

日期：2026-12-10（CST）
对象：`docs/REVIEW-ANDROID-SYNC-FIX.md` 的「P0-1 残留」「P1-1」「P1-2」三段。
范围：`RecordSyncCoordinator.kt`、`SidecarStore.kt`、`SmbClient.kt`、`ReaderScreen.kt`（sync hunk）、
`RecordSyncCoreTest` / `RecordSyncCoordinatorTest` / `RecordSyncCoordinatorChainTest` /
`SidecarStorePlanTest`；未改 `HomeScreen.kt`，未改 iOS 工程，未 `git commit`，未启动/重启模拟器、
未调用 adb。

## 起始状态（必须说明）

上一次派发因供应商额度中断，工作区里已经留下了它写了一半的改动（文件 mtime 17:37–17:42），
且与 `AGENT-ANDROID-SYNC-FIX-REPORT` 的原始修复混在同一份未提交工作树里。本次从头逐条审计
审查报告里的残留，补齐并通过测试锁住缺口（本轮新增/改动见下文「本轮改动」标注），最终以
「构建 + 全量单测」验证整条链路。

## 结论

| 项 | 结论 | 证据 |
|---|---|---|
| P0-1 | **已修好** | planner 的旧镜像收敛不再依赖 `remote == base`；mirror 早于 baseline（或时间戳不新于基线）时标量一律取基线；`pullRecords` 先写 mirror、成功才推进 baseline |
| P1-1 | **已修好** | 退出/后台 flush 在返回前落 mirror + pending；`pullRecords` 保留较新 mirror 时发布 `NOT_SYNCED`；`pushAllPending` 的 pending/mirror/baseline 读取全部在 `Dispatchers.IO` |
| P1-2 | **已修好** | 每次写前刷新 `.bak`（且备份必须可解码）；写后回读主文件确认，最多 3 次重读重合并；`openFile` 申请 DELETE 失败退化为普通句柄/直接覆盖，不再抛给调用方 |
| 测试 | **可复跑，636/0/0/1** | `xml=86 tests=636 failures=0 errors=0 skipped=1`，唯一 skip 仍是需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb` |

## P0-1：旧镜像回推

### 1）planner：旧镜像不再只在 `remote == base` 时被保护

`SidecarStore.kt:746-751`：新增 `staleMirror = !localTrusted || !isRecordNewer(local.updatedAt, base.updatedAt)`。

- `localTrusted` 由协调器用**本机 mtime**判定（见 2），不受跨设备时钟偏差影响；
- 时间戳相同（ISO-8601 只到秒）也按「不是基线之后的新改动」处理；
- 旧镜像收敛为 `base`（集合完全相同）或 `mergeRecords(local, base)`（保留本机独有集合、标量取
  base），之后 `localChanged / localScalarChanged` 都用 `effectiveLocal` 计算。

因此以下三种原先会 `Push(旧 progress)` 的路径全部收敛为 Pull/UpToDate：
远端只改集合（含墓碑）、base 与 local 同秒、local 因时钟偏差看起来更新。若本机旧镜像里还有
独有书签，允许 Push，但 `localSide = withScalars(union, effectiveLocal)` 的标量是基线的，
`execute` 里 `updatedAt = now()`（`SidecarStore.kt:918`）写回的也是基线进度，不再回退。

### 2）协调器：用本机 mtime 计算「镜像是否可信」

`RecordSyncCoordinator.kt:914-922` `mirrorModifiedAtOrAfterBaseline()`：
mirror 文件 mtime `<` baseline 文件 mtime → 不可信（pull 的写序正是 mirror→baseline）；
用户翻页写 mirror → 比 baseline 新 → 可信。`perform` 在 `saveMirror` **之前**算这个值
（`RecordSyncCoordinator.kt:867`），队列里的记录（`fromQueue`）与冲突选择（`choice`）直接视为可信，
因为它们是用户刚写的真实改动。

### 3）`pullRecords`：mirror 写成功才推进 baseline

`RecordSyncCoordinator.kt:731-772`：

- 先读现有 mirror，判断是否「确实更新」：`updatedAt` 比远端新 **且** 镜像文件在 baseline 之后写过
  （`:738` 新增 mtime 条件）。只有两者都成立才保留镜像、推进 baseline、发布 `NOT_SYNCED`；
  时钟偏差造成的「假更新」按远端整份覆盖，避免随后被 `pushAllPending` 回推。
- 否则 `writeMirror(namespace, key, remoteRecord)`；**返回 false** 时不写 baseline，改为
  `writePending(remoteRecord, "拉取到服务器记录但本机镜像写入失败，稍后重试")` 并发布
  `NOT_SYNCED`（`:751-781`）。baseline 保持旧值，下一轮 pull 会重读这份远端记录，pending 让
  `pushAllPending` 也能重试。
- `writeMirror` 的返回值不再被丢弃。

### 4）书架回写不回退

保留本机较新镜像时，`onPulled` 收到的是**本机镜像**而不是远端值（`:750-751`），
列表不会闪回服务器上的旧进度（`RecordSyncCoordinatorChainTest`
`pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt` 断言 0.95）。

## P1-1：退出确认 / 状态语义 / IO 线程

1. **退出/后台 flush 落 pending**：`RecordSyncCoordinator.kt:458-480`，`flush = true` 时在
   `Dispatchers.IO + NonCancellable` 上同步写 mirror，写成功后立刻落 `PendingEdit`
   （reason「退出时远端尚未确认，等待下次同步」）。同步若在进程存活期间完成，
   `commitSynced` 会 `clearPending`。drain 的 1.2s 防抖被 `flushNow` + 每书 `Channel` 打断
   （`:503-507`、`:538-541`）。
2. **保留较新 mirror 不再发布 `UP_TO_DATE`**：`pullRecords` 的 `needsPush` 分支发布
   `NOT_SYNCED`（「有尚未推送的本机进度」）；镜像写失败发布 `NOT_SYNCED` 并计入 `failed`。
3. **`pushAllPending` 的本地 IO 移出调用方线程**：`RecordSyncCoordinator.kt:623-662`，
   `readPending` / `mirrorDiffersFromBaseline`（含 `readMirror` + `readBaseline`）全在
   `withContext(Dispatchers.IO)`；`remaining` 的 `pendingBookKeys()` 同样在 IO。
4. **「只拉不算推送」**：只有 `SyncOutcome.Synchronized.wroteRemote == true` 才计入
   `pushed`（`:648-652`），手动同步摘要不再把纯 Pull 算成推送。

## P1-2：`.bak`、回读确认、DELETE 降级

1. **每次写前刷新 `.bak`**：`SmbClient.kt:500-514` 的 `writeFileAtomicallyWith` 在打开临时文件
   之前先写 `"$target.bak"`；`saveReadingPlan` 始终传 `backupBytes`（服务器上现有的有效计划，
   主文件损坏时用 `.bak` 的那份，绝不用坏的半份主文件），所以成功路径也会刷新备份
   （`SidecarStore.kt:531-549`）。
2. **iOS 式回读确认 + 重试**：`SidecarStore.kt:524-562`，最多
   `READING_PLAN_WRITE_ATTEMPTS = 3` 次：写 → `delay(100)` → `loadReadingPlanSnapshot()`；
   只有读到**主文件**（`ReadingPlanSource.MAIN`）且 `sameContent` 才返回；
   读到 `.bak` 或内容不一致 → 以本次输出为底重读重合并再写；3 次仍不收敛抛 `IOException`，
   调用方（`runPlanSync`）保留 `plan/pending.json`，下一轮重试。
3. **DELETE 权限失败不再抛**：`SmbClient.kt:404-434`，`openTemp(true)` 失败/为 null 时用
   `openTemp(false)`（仅 `GENERIC_WRITE`）再试；仍拿不到或 rename 被拒 → `writeDirect` 直接覆盖
   （`SmbClient.kt:520-533`）。临时文件 `finally` 清理。
4. **读取回退**：`SidecarStore.kt:475-499` 主文件读失败/坏 JSON/空文件 → `.bak`；两者都不行
   返回 `MISSING`，写回确认只接受 `MAIN`。

## 本轮改动（相对上一次中断留下的工作区）

- `RecordSyncCoordinator.kt`
  - `pullRecords` 保留镜像增加「镜像文件 mtime 不早于 baseline」条件，关闭时钟偏差这条 P0-1
    旁路；镜像保留时不再用远端值回写书架。
  - 其余 P0-1/P1-1 接线（`staleMirror`/`localTrusted`、mirror→baseline 顺序、flush pending、
    IO 扫描）经审计确认无误，未再改写。
- `RecordSyncCoreTest.kt`
  - 新增 `planner_remoteCollectionOnlyWithSameSecondLocalScalars_neverPushesOldProgress`、
    `planner_sameSecondMirrorIsStaleAndUpToDate`（planner 级契约）。
  - 修正两处旧夹具：`saveFailure_stagesPendingPersisted` / `retryPending_afterNetworkRecovered_syncs`
    原先用「progress 改了但 updatedAt 不动」模拟本地改动，新规则会正确判为旧镜像；真实保存路径
    每次都写 `updatedAt = iso8601Now()`（`ReaderScreen.kt:620`），夹具改为推进时间戳。
- `RecordSyncCoordinatorChainTest.kt`
  - 新增 `prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror`、
    `pullRecords_clockSkewedOldMirrorIsOverwrittenInsteadOfKept`、
    `pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending`；
    `rec()` 支持墓碑；`pullRecords_newerMirror…` 增加书架回写断言。
- `SidecarStorePlanTest.kt` 新增 `corruptMainWriteRefreshesBackupFromLastValidCopy`。
- `docs/AGENT-ANDROID-SYNC-FIX2-REPORT.md`（本文件）。

## 测试覆盖映射（新增/关键用例）

| 要求 | 用例 |
|---|---|
| 真实 `pullRecords → prepareOnOpen` 不回推旧镜像 | `RecordSyncCoordinatorChainTest.pullRecordsThenPrepareOnOpen_doesNotPushBackStaleMirror` |
| 远端只改集合（书签） | `…prepareOnOpen_remoteCollectionOnly_doesNotPushOldMirror` |
| 远端只改集合（墓碑） | `…prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror` |
| 同秒 / 时钟偏差 / pull 保留假更新镜像 | `…prepareOnOpen_sameSecondTimestamp_doesNotPushBack`、`…prepareOnOpen_clockSkewedMirror_doesNotPushBack`、`…pullRecords_clockSkewedOldMirrorIsOverwrittenInsteadOfKept` |
| mirror 写失败不推进 baseline + pending | `…pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending` |
| `pushAllPending` mirror-only 扫描 / 只拉不算推 | `…pushAllPending_pushesMirrorOnlyProgress`、`…pushAllPending_equalMirrorAndBaselineAvoidsNetwork`、`…pushAllPending_pullOnlyIsNotCountedAsPush` |
| 退出 flush 落 pending、drain 打断防抖并清 pending | `…flushSaveWritesPendingThenDrainConfirmsAndClearsIt` |
| 保留较新镜像发布 `NOT_SYNCED` 后补推 | `…pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt` |
| `loadReadingPlan` 的 `.bak` 回退 | `SidecarStorePlanTest` 8 例（坏/缺主文件、主文件优先、双坏、每次写刷新、回读重试、坏主文件刷新备份、无备份字节） |
| `writeFileAtomically` 策略 | `SmbAtomicWriteTest` 6 例（备份先于主文件、显式备份字节、rename 失败降级、DELETE 被拒降级、临时句柄失败降级、无旧目标不写备份） |
| planner 纯契约 | `RecordSyncCoreTest` 18 例中的 `planner_staleMirrorOlderThanBaseNeverPushes`、`planner_sameSecondMirrorIsStaleAndUpToDate`、`planner_remoteCollectionOnlyWithSameSecondLocalScalars_neverPushesOldProgress` 等 |

## 验证

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 18:13 CST，最后一次全量 `--rerun-tasks`）：

- `BUILD SUCCESSFUL in 51s`；`app/build/outputs/apk/debug/app-debug.apk` 34,877 KB。
- JUnit XML：`xml=86 tests=636 failures=0 errors=0 skipped=1`（最新 mtime 18:13:51）。
- 重点套件：`RecordSyncCoreTest 18/0/0`、`RecordSyncCoordinatorChainTest 12/0/0`、
  `RecordSyncCoordinatorTest 5/0/0`、`ReadingPlanSyncTest 13/0/0`、
  `SidecarStorePlanTest 8/0/0`、`SmbAtomicWriteTest 6/0/0`、`LibrarySyncTest 5/0/0`。
- 唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。
- `RecordSyncCoordinatorChainTest` 单独连跑 5 次均 `BUILD SUCCESSFUL`（24–33s），
  排除并发用例的偶发竞态。期间修掉一处测试自身竞态：`flushSave…` 原先等「pending 被清」
  就断言状态，而 `commitSynced` 先清 pending、`handle` 才发布 `UP_TO_DATE`，会撞见
  `IN_PROGRESS`；改为等状态落到 `UP_TO_DATE` 再断言（生产代码无需改动）。
- 未启动/重启模拟器，未使用 adb；未 `git commit`。

## 仍不在本轮范围（审查 P2，未改）

- 跨设备仍靠 `updatedAt` 而非 server-stamp/fingerprint（review P2-4 / 原 P2-8）。
- `pullRecords` 的列目录跳过仍以服务器 mtime `<= baseline + 2s` 为准（服务器时钟异常时会漏拉）。
- `seed` 整表替换 `_ui` 会清掉内存 CONFLICT（P2-6/P2-10）；`fullSync` 取消仍写「上次同步」（P2-8）。
- `saveReadingPlan` 在主文件读异常（非 404）时仍按「无远端」合并写入，靠回读确认兜底；
  极端「读超时、写成功」窗口仍可能覆盖对端刚写的 goal（已缩到一次写以内 + `.bak` 可回退）。
- `enqueueSave(flush = true)` 在 ON_STOP 主线程做一次 `runBlocking` 本地写（只落本机文件，
  不进 SMB）；这是「退出必须落盘」的取舍。
