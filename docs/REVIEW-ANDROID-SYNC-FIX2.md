# Android 同步 P0-1 / P1-1 / P1-2 第二修只读审查

审查日期：2026-12-10 18:45（CST）
审查对象：`docs/AGENT-ANDROID-SYNC-FIX2-REPORT.md` 及工作区中的
`RecordSyncCoordinator.kt`、`SidecarStore.kt`、`SmbClient.kt`、
`ReaderScreen.kt`（sync hunk）、`RecordSyncCoreTest.kt`、
`RecordSyncCoordinatorChainTest.kt`、`RecordSyncCoordinatorTest.kt`、
`SidecarStorePlanTest.kt`（含 `SmbAtomicWriteTest`）。
约束：只读；未改源码/测试/既有报告；未 commit；未启停模拟器、未使用 adb。
验证：`JAVA_HOME=$(cat ~/.android-java-home-x64) ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest --rerun-tasks`（18:40 CST，BUILD SUCCESSFUL 1m6s）。

---

## 结论

| 项 | 结论 | 说明 |
|---|---|---|
| P0-1 回推 | **主场景已修，判据过度收紧** | `staleMirror` 不再依赖 `remote == base`，旧镜像/集合变更/同秒/快时钟都能收敛。但它在时间戳相等或本机时钟偏慢时忽略 `localTrusted`（mtime 证据），把**真实的同秒翻页 / 慢时钟进度**判成旧镜像，随后 `handle` 用基线覆盖镜像，造成本机进度丢失。 |
| P0-1 pull 写序 | **普通路径安全，保留镜像分支有窗口** | 常规路径 mirror→baseline 且 mirror 写失败落 pending；`needsPush` 分支（保留较新镜像）却是 baseline→touch mirror，两步之间被杀或 touch 失败后，下一轮会把这份本机进度当旧镜像收敛掉，且没有 pending。 |
| P1-1 | **已修，语义与测试基本到位** | 退出 flush 写 mirror + pending，drain 可打断防抖并在确认后清 pending；保留较新 mirror 发布 `NOT_SYNCED`；`pushAllPending`/`pullRecords` 的本地 IO 在 `Dispatchers.IO`，`seed` 在仓库 IO scope。 |
| P1-2 | **机制已落地，真实环境覆盖仍不足** | 每次写前刷新可解码 `.bak`、回读主文件确认 + 3 次重合并、DELETE 失败退化为普通句柄/直接覆盖，均有实现与 fake 单测；writeTemp 抛错时不会走直接覆盖回退，真实 NAS 的 DELETE 拒绝路径未实测。 |
| 回归 | **未见破坏** | 双端普通同步、冲突面板、自动冲突写 pending、墓碑并集/删除用例均通过；本次判据收紧会把「同秒双端编辑」从冲突降级为静默 Pull（见 P0-1）。 |
| 测试 | **可复跑，数字一致** | `xml=86 tests=636 failures=0 errors=0 skipped=1`，与报告一致；唯一 skip 为需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb`。断言是真实取值断言，但新用例把上述过严判据当成契约固化。 |

---

## P0

### P0-1（残留/新回归）`staleMirror` 在时间戳不严格更新时压掉真实本机改动

**位置**
- `SidecarStore.kt:746`：
  `val staleMirror = !localTrusted || !isRecordNewer(local.updatedAt, base.updatedAt)`；
  `:747-751` 为 stale 时 `effectiveLocal = base`（集合相同）或 `mergeRecords(local, base)`。
- `RecordSyncCoordinator.kt:864-868`：`localTrusted` 用**本地 mtime**
  （`mirrorModifiedAtOrAfterBaseline`，`:914-922`）计算；队列/冲突来源直接为 true。
  mtime 是「镜像在 baseline 之后写过」的强证据，但 `:746` 的第二个 `||` 分支完全绕过它。
- `RecordSyncCoordinator.kt:947-951`：planner 返回 `UpToDate`/`Pull` 后，
  `handle` 无条件 `saveMirror(outcome.record)`，把这份真实进度用基线覆盖；
  `onApplied` 还会把书架回写到基线进度。
- `SidecarStore.kt:917-919`：Push 成功时 `updatedAt = now()`；`commitSynced`
  （`:938-944`）把 baseline 写成同一个 now，`handle` 同一秒把 mirror 也写成它。
- `ReaderScreen.kt:620`：翻页保存的 `updatedAt = iso8601Now()`，ISO-8601 只到秒。

**可复现证据（用当前编译类执行 planner，未改仓库文件；探针在 /Users/leo/.hermes/cache/scratch）**

```text
base   = { progress: 0.4, page: 4, updatedAt: 2026-01-20T12:00:00Z }
remote = base
local  = { progress: 0.5, page: 5, updatedAt: 2026-01-20T12:00:00Z }  // 同一秒的真实翻页
plan(local, remote, base, localTrusted = true)  → UpToDate(0.4)       // 真实 0.5 被丢弃

base   = { progress: 0.9, page: 9, updatedAt: 2026-01-20T12:00:00Z }  // 对端时钟快
local  = { progress: 0.5, page: 5, updatedAt: 2026-01-20T11:58:00Z }  // 本机时钟慢，但 mtime 晚于 baseline
plan(local, remote, base, localTrusted = true)  → UpToDate(0.9)       // 整段阅读进度被丢弃
```

同程序确认原 P0 场景仍正确：旧镜像 + 远端只改书签 → `Pull(0.9)`；
旧镜像 + 本机独有书签 + 远端只改集合 → `Push`，标量 0.9、集合并集。

**触发链（生产）**
1. 一次 Push 在 T 秒完成：baseline/mirror 的 `updatedAt` 都是 T。
2. 用户在 T 秒内再翻一页：`ReaderScreen.kt:620` 的 `updatedAt` 仍是 T。
3. `enqueueSave` 先落 mirror（mtime 晚于 baseline），drain 等 1.2s 后
   `perform`：`localTrusted = true`，但 `:746` 因 `T == base.T` 判 stale →
   `UpToDate(base)` → `handle` 覆盖 mirror + 回写书架。若此时退出，flush 写的
   pending 也会被同一判据当成已同步清掉。
4. 慢时钟设备同理：只要本机 `updatedAt` 仍早于 base 的 `updatedAt`，整段阅读
   期间的保存都会被这一判据逐个压回基线，直到本机时钟越过 base 时间。

同一根因还会把「同秒双端都改了进度」从冲突（两份待选）降级为静默 `Pull`：
`effectiveLocal` 被压成 base 后 `localScalarChanged == false`，`:757` 直接 Pull。

**测试现状**：`RecordSyncCoreTest.kt:240-247` 的
`planner_sameSecondMirrorIsStaleAndUpToDate`、`RecordSyncCoordinatorChainTest.kt:285-304`
的 `prepareOnOpen_sameSecondTimestamp_doesNotPushBack`（`seed(..., mirrorNewerThanBaseline = true)`
明确模拟「mtime 可信」）都把这条过严判据断言成正确行为，因此测试无法发现真实同秒进度丢失。

**建议**：`staleMirror` 的时间戳分支只应在 `!localTrusted`（无 mtime 证据）时生效；
`localTrusted == true` 时应保留 mirror（集合仍可 `mergeRecords(local, base)`），
同秒由 mtime 而不是秒级时间戳裁决；或引入 iOS 的 server-stamp/fingerprint。
同时补「同秒真实翻页」与「慢时钟真实翻页」两条链路测试。

### P0-2（残留）`pullRecords` 保留较新镜像分支：baseline 先写、mirror 只 touch，失败无 pending

**位置**
- `RecordSyncCoordinator.kt:739-749`：`mirrorIsNewer` 成立时先
  `meta.writeBaseline(key, remoteRecord)`（`:742`），再
  `mirrorFile(...).setLastModified(now)`（`:745-747`），随后返回
  `Got(mirror, needsPush = true)`。
- 对比常规分支 `:751-766`：先 `writeMirror`，失败时 `writePending` 且不推进 baseline。
- `RecordSyncCoordinator.kt:864-868` + `SidecarStore.kt:746`：下一轮 `perform`
  重新按 mtime 判 `localTrusted`；若 `setLastModified` 没执行成功（进程被杀 /
  异常被 `runCatching` 吞掉），mirror 的 mtime 早于刚写的 baseline →
  `localTrusted = false` → `staleMirror` → `UpToDate(base)` → `handle` 覆盖 mirror。

**后果**：这正是「保留本机较新进度、只推进 baseline」的分支，却在两步之间留下
一个会丢掉这份进度的窗口；且该分支写入失败时不会像常规分支那样落 pending。
建议把 mirror 内容原子重写/至少 touch 放到 baseline 之前，或先落 pending 再推进
baseline。

---

## P1

### P1-1 退出确认 / 状态语义 / IO 边界：已落地

- **退出写 pending**：`RecordSyncCoordinator.kt:458-480`，`flush = true` 时在
  `Dispatchers.IO + NonCancellable` 同步写 mirror，成功且属于当前 profile 时写
  `PendingEdit`（`:465-477`）；同步在进程存活期完成由 `commitSynced` 清 pending。
  链路测试 `flushSaveWritesPendingThenDrainConfirmsAndClearsIt` 断言 flush 返回时
  mirror/pending 都在盘上、900ms 内开始远端写、成功后 pending 清空。
- **保留较新 mirror 发布 `NOT_SYNCED`**：`:786-793`，needsPush 时不报 `UP_TO_DATE`；
  `:775-781` 镜像写失败也报 `NOT_SYNCED` 并计入 failed。测试
  `pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt` 断言
  状态、书架回写 0.95、随后补推 0.95。
- **IO 线程**：`pushAllPending` 的 pending/mirror/baseline 读取在
  `withContext(Dispatchers.IO)`（`:637-644`），`remaining` 也在 IO（`:658-660`）；
  `pullRecords` 整段 bookLock 在 IO（`:703`）；仓库 scope 本身是
  `SupervisorJob() + Dispatchers.IO`（`LibraryRepository.kt:148`），`seed` 也在该 scope。
  只余 `perform` 在调用方线程做两次 `File.lastModified()`（`:867`），代价可忽略。
- **只拉不算推**：`:650-655` 仅 `Synchronized.wroteRemote == true` 计 pushed；
  测试 `pushAllPending_pullOnlyIsNotCountedAsPush` 通过。

残留（均为语义/边界，非主路径）：
1. `flush` 对「本次退出没有任何新改动」也会写 pending：`ReaderScreen.kt:660-661`
   的 `persistRecordNow()` 只要 `record != null` 就 `flush = true`。若进程在 drain
   清 pending 前被杀，下次 `seed` 会把一本已同步的书显示成「上次同步失败」（
   `RecordSyncCoordinator.kt:821-823`）。不丢数据，但状态噪声。
2. `pushAllPending` 只统计 pushed/conflicts，`else -> Unit`（`:655`）不统计失败，
   `PushSummary` 无 failed 字段；手动同步摘要会漏报单书失败。
3. `pullRecords` 的 `Got(needsPush = true)` 仍 `pulled += 1`（`:795`），
   但这一支并没有把远端记录落到镜像/书架，`PullSummary.pulled` 名不副实。

### P1-2 `.bak` / DELETE 回退 / 回读确认：机制已实现

- **每次写前刷新 `.bak`**：`SmbClient.kt:513-514` 在打开临时文件前
  `writeDirect("$target.bak", previous)`；`SidecarStore.kt:543-548` 始终传
  `backupBytes = snapshot.record ?: output`，备份必为可解码计划。
  `SmbAtomicWriteTest.successRefreshesBackupBeforeMainWrite` 断言 ops 顺序
  备份先于 rename。
- **DELETE 失败回退**：`SmbClient.kt:409-424` 的 `openTemp` 内部 `runCatching`，
  DELETE 句柄拿不到返回 null → `openTemp(false)`；`writeFileAtomicallyWith:520-526`
  再失败则 `writeDirect`（`:530-533`）；`finally` 清理临时文件。fake 用例
  `deleteMaskDeniedFallsBackWithoutThrowing`、`tempOpenFailureFallsBackToDirectWrite`
  通过。
- **回读确认**：`SidecarStore.kt:531-561`，最多 3 次「写 → delay 100 → 读主文件」，
  `source == MAIN` 且 `sameContent`（goal/goalUpdatedAt/days，`:264-267`）才返回；
  否则把本次输出作为底再合并重写，3 次不收敛抛 `IOException`，`runPlanSync`
  保留 `plan/pending.json`。`readbackFailureRetriesAndConverges` 断言 2 次写后收敛。
- **读取回退**：`SidecarStore.kt:475-497` 主文件异常/坏 JSON/空 → `.bak`；
  双坏返回 `MISSING`；`validMainWinsOverBackup`、`corruptMainFallsBackToBackup` 通过。

残余缺口：
1. **writeTemp 抛错不走直接覆盖回退**：`SmbClient.kt:520-526` 的异常会穿过
   `try/finally`（`:527-529`）直接上抛，`:530` 的 `if (!renamed) writeDirect`
   不会执行；此时虽有 `.bak`，但调用方收到失败而不是「普通句柄/直接覆盖」兜底。
   当前 fake 用例没有覆盖 `writeTemp` 抛错。
2. **DELETE 拒绝路径未在真实 NAS 实测**：`SmbAtomicWriteTest` 是策略 fake；
   报告的真实 NAS 证据只覆盖 rename 成功路径。Samba 对 `FILE_OVERWRITE_IF` +
   临时文件句柄的实际权限行为仍属未验证。
3. **读异常回退旧 `.bak`**：`SidecarStore.kt:475-481` 对任何非 404 读异常都回退
   `.bak`，随后 `saveReadingPlan` 会拿旧计划合并写回（报告自己也列为范围外）。
   极端「读超时、写成功」窗口仍可能覆盖对端刚写的 goal；本轮回读确认只能缩小，
   不能证明。
4. **回读用 100ms 固定等待**：`:550` 是启发式；Samba 慢时可能三次都读到旧内容，
   最终报失败并保留 pending（安全但会多轮重试）。

---

## P2

1. `seed` 仍是整表替换 `_ui`（`RecordSyncCoordinator.kt:833-834`），会清掉内存中的
   `CONFLICT`/`IN_PROGRESS`；报告明确未改，属既有 P2-10。
2. `pullRecords` 的列目录跳过仍以服务器 mtime `<= baseline + 2s` 为准（`:714-716`），
   服务器时钟异常时漏拉；报告列为范围外。
3. `pullRecords` 的跳过条件仍只看 pending/queued（`:706-709`），没有 mirror 维度；
   mirror-only 改动依赖前置 `pushAllPending` 扫描，单独调用 `pullRecords` 时会被远端覆盖。
4. `saveReadingPlan` 首次读到 `.bak` 时 `backup = snapshot.record`（`:543`），
   等价于把上一次的旧备份再写回 `.bak`；主文件被外部写坏且没有更新的有效副本时，
   备份仍是旧计划（可解码，但可能丢其他设备 days）。
5. `writeFileAtomicallyWith` 在目标不存在且调用方给了 `backupBytes` 时仍会创建
   `.bak`（SidecarStore 首次写即如此）， `noExistingTargetDoesNotWriteBackup` 只覆盖
   `backupBytes = null` 的路径，语义未被测试锁定。
6. `mirrorNeedsPush` 只比内容（`RecordSyncCoordinator.kt:1125-1133`），
   基线更新但 mirror 内容不同（旧内容）时仍会触发一次无谓的 `syncNow` SMB 往返；
   结果正确（收敛 UpToDate），只是额外延迟。
7. `enqueueSave(flush = true)` 在 ON_STOP/onDispose 主线程 `runBlocking`
   （`RecordSyncCoordinator.kt:459`）；报告承认是「退出必须落盘」的取舍。
8. `saveReadingPlan` 3 次失败后抛错，但最后一次写可能已在服务器成功；调用方保留
   pending 会在下一轮重复合并（幂等，不丢数据，但摘要会显示失败）。
9. `pullRecords` 的 `modified` 来自列目录，`Iso8601Parse` 失败时
   `baselineMillis == null` 会跳过 mtime 快路径、退化为逐本读（正确但慢）。

---

## 回归检查

- **双端普通同步**：A 推 0.9 → B pull（mirror 0.9、base 0.9）→ B `prepareOnOpen`
  收敛 UpToDate、零远端写；B 改 0.95（时间戳严格更新）→ Push 0.95；A pull 0.95。
  `RecordSyncCoordinatorChainTest.pullRecordsThenPrepareOnOpen_doesNotPushBackStaleMirror`
  覆盖。
- **冲突图标/冲突面板**：手动 `resolveConflict`、自动冲突写 pending + `CONFLICT`
  （`RecordSyncCoordinator.kt:953-989`）未改；`RecordSyncCoreTest.bothChangedScalars_conflictKeepsCollectionsOnBothSides`
  通过。注意同秒双端编辑会被 P0-1 判据降级为 Pull（不是本轮 UI 改动，但属行为回归）。
- **墓碑**：`mergeRecords`/`applyDeletions` 未改；`prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror`
  、`RecordDeleteTombstoneTest 6/0/0`、`RecordDeletionMergeTest 9/0/0` 通过。
- **书架回写**：保留较新 mirror 时 `onPulled` 用本机镜像（`:748-749`、`:794`），
  `pullRecords_newerMirror…` 断言 applied = 0.95；普通 Pull 用远端值。
- **ReaderScreen flush**：`ReaderScreen.kt:830-857` 的 ON_STOP/onDispose →
  `persistRecordNow` → `saveRecordAsync(flush = true)` 链路未改；测试直接调
  `enqueueSave(flush = true)` 覆盖协调器侧，未覆盖真实 lifecycle。

## 测试复跑

```
JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 18:40:04 CST）：`BUILD SUCCESSFUL in 1m 6s`；
JUnit XML `xml=86 tests=636 failures=0 errors=0 skipped=1`。重点套件：
`RecordSyncCoreTest 18/0/0`、`RecordSyncCoordinatorChainTest 12/0/0`、
`RecordSyncCoordinatorTest 5/0/0`、`SidecarStorePlanTest 8/0/0`、
`SmbAtomicWriteTest 6/0/0`、`ReadingPlanSyncTest 13/0/0`、`LibrarySyncTest 5/0/0`。
唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。
数字与 `AGENT-ANDROID-SYNC-FIX2-REPORT.md` 的 636/0/0/1 一致，可复跑。
未启动/重启模拟器，未使用 adb。

## 验收表

| 验收项 | 结果 | 证据 |
|---|---|---|
| 远端只改集合，旧镜像不回推（remote != base） | 通过 | planner 探针 `Pull(0.9)`；`prepareOnOpen_remoteCollectionOnly…` |
| 远端只改集合（书签），本机独有书签不丢且标量不回退 | 通过 | 探针 `Push`，progress 0.9，bm-r+bm-l；`RecordSyncCoreTest:214-236` |
| 远端只改墓碑 | 通过 | `prepareOnOpen_remoteTombstoneOnly…`、墓碑套件 |
| 同秒**旧**镜像不回推 | 通过 | `planner_sameSecondMirrorIsStaleAndUpToDate` |
| 同秒**真实**翻页 / 慢时钟真实进度不丢 | **失败** | 探针 `UpToDate(0.4)` / `UpToDate(0.9)`；P0-1 |
| 快时钟旧镜像不回推 | 通过 | `prepareOnOpen_clockSkewedMirror_doesNotPushBack`、`pullRecords_clockSkewedOldMirror…` |
| pull 普通路径 mirror→baseline，mirror 失败不推进 baseline + pending | 通过 | `pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending` |
| pull 保留较新 mirror 分支的写序/失败落 pending | **失败（窗口）** | `RecordSyncCoordinator.kt:742-747`；P0-2 |
| 保留较新 mirror 回写书架用本机值 | 通过 | 测试断言 applied 0.95 |
| 退出 flush 落 pending、drain 打断防抖并清 pending | 通过（进程存活前提） | `flushSaveWritesPendingThenDrainConfirmsAndClearsIt` |
| 保留较新 mirror 发布 `NOT_SYNCED` | 通过 | `pullRecords_newerMirrorPublishesNotSynced…` |
| `pushAllPending` 本地 IO 在 IO 线程 | 通过 | `:637-660`、`LibraryRepository.kt:148` |
| 只拉不算推送 | 通过 | `pushAllPending_pullOnlyIsNotCountedAsPush` |
| 每次写前刷新可解码 `.bak` | 通过 | `SmbAtomicWriteTest.successRefreshesBackup…`、`SidecarStorePlanTest` |
| DELETE 权限失败回退 | 通过（fake）；真实 NAS 未验 | `SmbAtomicWriteTest.deleteMaskDenied…` |
| 写后回读主文件 + 3 次重合并 | 通过 | `readbackFailureRetriesAndConverges` |
| 双端同步 / 冲突 / 墓碑回归 | 通过（同秒冲突降级见 P0-1） | 上述套件 |
| 单测真断言、数字可复跑 | 通过 | 86 XML / 636 tests / 0 failures / 1 skip |

## 建议修复顺序

1. **P0-1**：`SidecarStore.kt:746` 改为「只有 `!localTrusted` 或时间戳相等且
   mtime 不新于 baseline」才判 stale；`localTrusted == true` 且时间戳早于 base 时
   仍保留本机改动（集合用 `mergeRecords(local, base)`，标量用 local），并补
   同秒真实翻页、慢时钟真实翻页两条 coordinator 链路测试。
2. **P0-2**：保留较新镜像分支先原子写/至少 touch mirror，再做 baseline；任何一步
   失败落 pending，不静默推进 baseline。
3. P1 语义：`PullSummary` 区分 pulled/applied/keptLocal；`pushAllPending` 统计失败；
   flush 仅在内容与 baseline 有差异时写 pending。
4. P1-2：`writeTemp` 异常也走 `writeDirect` 回退；补真实 SMB 的 DELETE 拒绝用例
   （或明确记录只能靠 fake 验证）；评估读异常回退 `.bak` 的合并策略。
