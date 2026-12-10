# AGENT-ANDROID-SYNC-FIX3：P0-1 / P0-2 第二修报告

日期：2026-12-10（CST）
对象：`docs/REVIEW-ANDROID-SYNC-FIX2.md` 的 P0-1（`staleMirror` 判据过紧、同秒/慢时钟丢本机进度）与
P0-2（`pullRecords` 保留较新镜像分支的 baseline→touch 写序窗口）。
范围：`RecordSyncCoordinator.kt`、`SidecarStore.kt`、sync 单测；未改 `HomeScreen.kt`、
`ReaderScreen.kt`（避开另一代理的返回钮改动）、未改 iOS 工程，未 `git commit`，未启动/重启模拟器、未使用 adb。

## 结论

| 项 | 结论 | 一句话证据 |
|---|---|---|
| P0-1 | **已修** | `staleMirror` 只由 mtime 证据 `localTrusted` 决定；同秒真实翻页/慢时钟真实进度保留，同秒双端编辑走冲突；只有镜像确实早于 baseline 的旧副本才收敛到基线。 |
| P0-2 | **已修** | 保留较新镜像分支改为「镜像重写确认 → pending 落盘并回读 → baseline → touch 并校验 mtime」；任一步失败不推进/不静默，pending 兜住，下一轮 `pushAllPending` 补推。 |
| 回归 | **未见破坏** | 旧镜像/时钟偏差/墓碑/普通双端同步/冲突/退出 flush/普通 pull 写失败用例全部通过。 |
| 测试 | **可复跑** | `BUILD SUCCESSFUL`；JUnit XML `xml=87 tests=650 failures=0 errors=0 skipped=1`；`RecordSyncCoreTest 22/0/0`、`RecordSyncCoordinatorChainTest 17/0/0`、`RecordSyncCoordinatorTest 5/0/0`。 |

## P0-1：`staleMirror` 不再用秒级时间戳压掉真实本机改动

### 修法

1. `SidecarStore.kt:742-751`
   - 旧判据：`!localTrusted || !isRecordNewer(local.updatedAt, base.updatedAt)`。
     第二个 `||` 分支完全绕过 mtime 证据：只要 `updatedAt` 与 baseline 相等（ISO-8601 只到秒）
     或本机时钟偏慢，就把真实翻页判成旧镜像，随后 `UpToDate/Pull` → `handle` 用 baseline
     覆盖 mirror，静默丢进度；同秒双端编辑还会因 `effectiveLocal` 被压成 base 而降级为静默 Pull。
   - 新判据：`val staleMirror = !localTrusted`（`:748`）。
     - `localTrusted == true`：镜像文件 mtime ≥ baseline 文件 mtime，证明它是上次成功同步
       之后写的 → 即使 `updatedAt` 同秒或偏慢，也保留本机标量；同秒双端都改 → `Conflict`。
     - `localTrusted == false`：镜像确实早于 baseline，才按旧副本收敛到基线（集合仍用
       `mergeRecords(local, base)` 保留本机独有书签/笔记/标注），避免把旧进度以当前时间回推。
   - `BookRecordSyncPlanner.plan` 的 `@param localTrusted` 文档同步改写（`:720-727`）。

2. `RecordSyncCoordinator.kt:913-929`
   - `localTrusted` 除 `choice != null`（冲突选择）与 `fromQueue`（用户刚写的队列记录）外，
     新增 **pending 存在即可信**：`withContext(Dispatchers.IO) { metaFor(namespace).readPending(bookKey) }`。
   - 原因：P0-2 的保留镜像分支、退出 flush、断网暂存都会先落 pending。如果镜像 mtime 因
     进程被杀/touch 失败没晚于 baseline，仅凭 mtime 会把这份真实进度当旧镜像收敛，
     并在 `commitSynced` 里 `clearPending` → 静默丢数据。pending 是比 mtime 更直接的
     「本机有未确认改动」证据。

3. `handle` 未改：可信本机改动最终走 `Push`（`execute` 里 `updatedAt = now()`）或
   `Conflict`；只有 `!localTrusted` 的旧镜像才被 `UpToDate/Pull` 覆盖。

### 行为对照（planner）

| 场景 | 旧行为 | 新行为 |
|---|---|---|
| 同秒真实翻页（`updatedAt == base`，mtime 新） | UpToDate(base)，丢本机进度 | Push(本机)，进度不丢 |
| 慢时钟真实进度（`updatedAt < base`，mtime 新） | UpToDate(base)，丢本机进度 | Push(本机)，进度不丢 |
| 同秒双端都改进度且值不同（mtime 新） | 静默 Pull（冲突被降级） | Conflict（两份待选，自动路径落 pending） |
| 同秒旧镜像（mtime 早于 baseline） | UpToDate(base) | UpToDate(base)（保持） |
| 快时钟旧镜像 + 远端只改集合（mtime 早） | Pull/UpToDate | Pull/UpToDate（保持，集合并集） |

## P0-2：保留较新镜像分支的写序与失败兜底

### 修法（`RecordSyncCoordinator.kt:746-801`）

旧实现（审查 `:739-749`）：

```
meta.writeBaseline(key, remoteRecord)      // 先推进 baseline
runCatching { mirror.setLastModified(now) } // 再 touch；失败被吞
return Got(mirror, needsPush = true)       // 没有 pending
```

两步之间被杀或 `setLastModified` 失败 → mirror mtime 早于 baseline，下一轮
`perform` 判 `localTrusted=false` → `staleMirror` → `UpToDate(base)` → `handle` 覆盖 mirror，
这份本机较新进度静默丢失。

新写序：

1. **镜像确认**（`:756-762`）：`writeMirror(namespace, key, mirror)` 原子重写并返回成功；
   失败时尽量 `writePending(mirror)`，baseline 不推进，返回 `Unconfirmed`（计入 failed、发布 `NOT_SYNCED`）。
2. **pending 先落盘并回读**（`:763-778`）：`meta.writePending(PendingEdit(mirror, ...))` 后
   `meta.readPending(key) != null` 才算成功；失败不推进 baseline。这是 baseline 与 mtime
   之间的安全网：进程在 3) 之后、touch 之前被杀，或 touch 失败，下一轮仍可按 pending 补推。
3. **baseline 推进**（`:779-788`）：镜像与 pending 都确认后才 `writeBaseline(remoteRecord)`，
   并回读确认；失败返回 `Unconfirmed`，pending 保留。
4. **touch + mtime 校验**（`:789-801`）：`touchMirror(file)` 后必须
   `mirrorModifiedAtOrAfterBaseline(namespace, key)`；失败返回 `Unconfirmed`，pending 保留，
   不再出现「baseline 已写、mirror 没顶上去、无 pending」的窗口。成功才 `Got(mirror, needsPush=true)`。

`touchMirror` 作为构造参数注入（`RecordSyncCoordinator.kt:113-121`，默认
`File.setLastModified(System.currentTimeMillis())`），只用于单测模拟 touch 失败；生产行为不变。
常规分支（mirror 写 → 失败 pending、成功才 baseline）保持原样（`:803-819`）。

### 为什么 pending 必须常驻（不成功后立刻清）

保留分支的 pending 在 `pushAllPending` 真正推送成功前一直保留：这样后续 `pullRecords`
会跳过这本书（`:706-710`），不会在「本机 0.95 尚未推送、远端又更新到 0.99」时被再次覆盖。
`BookRecordSyncer.commitSynced` 在远端确认后统一清 pending；清理前的瞬时状态由 pending 兜底。

## 测试

### `RecordSyncCoreTest`（22 例，0 失败）

新增/改写：

- `planner_sameSecondTrustedLocalFlipIsKept`：同秒真实翻页（`localTrusted=true`）→ Push，进度保留。
- `planner_slowClockTrustedLocalProgressIsKept`：本机时钟慢（`updatedAt < base`，mtime 可信）→ Push。
- `planner_sameSecondTrustedBothSidesConflictInsteadOfSilentPull`：同秒双端都改且值不同 → Conflict，
  不是 Pull/UpToDate。
- `planner_remoteCollectionOnlyWithTrustedSameSecondLocalFlipKeepsProgress`：远端只改集合 +
  本机同秒翻页 → 本机标量保留、集合并集。
- `planner_untrustedSameSecondMirrorConvergesToBase`：同秒旧镜像（mtime 早于 baseline）→ UpToDate(base)。
- `planner_staleMirrorOlderThanBaseNeverPushes` / `staleMirrorAfterPull_pullsInsteadOfPushingBackOldProgress` /
  `staleMirrorWithLocalBookmark_keepsCollectionWithoutProgressRegression` /
  `planner_remoteCollectionOnlyWithSameSecondLocalScalars_neverPushesOldProgress`：显式传
  `localTrusted = false`，继续锁「mtime 不可信的旧镜像绝不回推」。

### `RecordSyncCoordinatorChainTest`（17 例，0 失败）

新增/改写：

- `prepareOnOpen_sameSecondTrustedLocalFlip_isPushedNotOverwritten`：真实链路同秒翻页不被覆盖，
  remote/baseline/mirror 都是 0.5。
- `prepareOnOpen_slowClockTrustedProgress_isNotDiscarded`：慢时钟真实进度 0.5 推上服务器。
- `prepareOnOpen_sameSecondBothDevicesEdit_raisesConflictNotSilentPull`：同秒双端编辑 → Conflict，
  远端 0.9 不被覆盖，自动路径 pending 保留本机 0.5。
- `prepareOnOpen_sameSecondUntrustedMirror_convergesToBase`：同秒旧镜像仍收敛 0.9、零远端写。
- `pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt`：新增断言 pull 返回时
  pending 已在盘上（P0-2 安全网常驻）。
- `pullRecords_newerMirrorWriteFailureKeepsBaselineAndStagesPending`：保留分支镜像写失败
  （目录去写权限模拟）→ baseline 不推进、pending=0.95；恢复后 `pushAllPending` 推 0.95。
- `pullRecords_newerMirrorTouchFailureStillStagesPendingForPush`：注入 `touchMirror = { false }`
  模拟 baseline 已写但 mtime 没顶上去 → pull 报 Unconfirmed、baseline 已到远端 0.9、pending=0.95；
  下一轮正常协调器 `pushAllPending` 按 pending 推 0.95，证明不会被 mtime 判成旧镜像收敛。

旧链路回归保持通过：`pullRecordsThenPrepareOnOpen_doesNotPushBackStaleMirror`、
`prepareOnOpen_remoteCollectionOnly_doesNotPushOldMirror`、`prepareOnOpen_clockSkewedMirror_doesNotPushBack`、
`prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror`、`pullRecords_clockSkewedOldMirrorIsOverwrittenInsteadOfKept`、
`pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending`、flush/退出 pending、pushAllPending 扫描等。

## 验证

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 19:13 CST，`--rerun-tasks` 全量）：

- `BUILD SUCCESSFUL in 45s`；`assembleDebug` 通过，APK 已生成。
- JUnit XML：`xml=87 tests=650 failures=0 errors=0 skipped=1`（最新 mtime 19:13:57）。
- 重点套件：`RecordSyncCoreTest 22/0/0`、`RecordSyncCoordinatorChainTest 17/0/0`、
  `RecordSyncCoordinatorTest 5/0/0`、`SidecarStorePlanTest 8/0/0`、`SmbAtomicWriteTest 6/0/0`、
  `ReadingPlanSyncTest 13/0/0`、`LibrarySyncTest 5/0/0`。
- 唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。
- 与审查基线 636 的差异：本轮两个 sync 套件净增 9 例（18→22、12→17）；同时工作区有另一代理
  在 `ReaderScreen` 返回钮改动带来的 `ReaderJumpBackControlTest` 5 例，合计 +14、XML +1。
  本轮未改这些文件。
- 未启动/重启模拟器，未使用 adb；未 `git commit`。

## 限制（如实记录，未在本轮扩大范围）

1. **仍无 server-stamp/fingerprint**：P0-1 用本机 mtime 裁决同一秒内的先后；若文件系统 mtime
   被外部工具改写、设备时钟回拨且没有 pending，仍可能把真实改动判成旧镜像（iOS 的
   server-stamp 才是根解）。本轮已把 pending 纳入可信证据，覆盖 kill/touch 失败窗口。
2. **保留分支的 pending 会常驻到真正推送**：期间 `seed` 会把这本书显示为「上次同步失败/
   已暂存」（与 P1-1 flush pending 同一类状态噪声），不丢数据，但状态文案偏保守。
3. **`pullRecords` 的 `mirrorIsNewer` 仍要求 `updatedAt` 严格更新**（`RecordSyncCoordinator.kt:743-745`）：
   同秒且时间戳完全相等的本机 mirror 若先走 `pullRecords` 仍可能被远端覆盖；本轮按审查定位
   修的是 planner/handle 与保留分支写序，`prepareOnOpen` 同秒路径已锁测试。彻底解决需要
   server-stamp 或把同秒并列交给冲突面板。
4. **测试为临时目录 + fake SMB remote**：未连真实 NAS；镜像写失败用目录权限模拟（POSIX 语义），
   真实 SMB 的 touch/rename 时序未实测；未启停模拟器。

## 改动文件

- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt`
- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`
- `app/src/test/java/com/leo/bookself/services/RecordSyncCoreTest.kt`
- `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt`
- `docs/AGENT-ANDROID-SYNC-FIX3-REPORT.md`（本文件）

未改 `ReaderScreen.kt` / `HomeScreen.kt` / iOS；未 commit。
