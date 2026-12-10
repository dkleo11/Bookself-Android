# Android 同步第三修（P0-1 / P0-2）只读审查

审查日期：2026-12-10 19:20（CST）
审查对象：`docs/AGENT-ANDROID-SYNC-FIX3-REPORT.md` 及工作区中的
`SidecarStore.kt`、`RecordSyncCoordinator.kt`、`RecordSyncCoreTest.kt`、
`RecordSyncCoordinatorChainTest.kt`（对照 `docs/REVIEW-ANDROID-SYNC-FIX2.md` 的 P0-1/P0-2）。
约束：只读；未改源码/测试/既有报告；未 `git commit`；仅写本报告；未启停模拟器、未使用 adb。
验证：`JAVA_HOME=$(cat ~/.android-java-home-x64) ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest --rerun-tasks`（19:20 CST，BUILD SUCCESSFUL 38s）。

---

## 结论

| 项 | 结论 | 说明 |
|---|---|---|
| P0-1 判据 | **已修** | `SidecarStore.kt:748` 已是 `val staleMirror = !localTrusted`；秒级 `updatedAt` 不再参与旧镜像判定。编辑后的 `effectiveLocal` 仍保留本机独有集合（`:749-753`）。 |
| P0-1 同秒/慢时钟 | **已修** | 同秒真实翻页、慢时钟真实进度都走 `Push`；同秒双端编辑走 `Conflict`（有 planner + 真实协调器链路测试，断言远端写入次数/最终值）。 |
| P0-1 pending 证据 | **已修** | `RecordSyncCoordinator.kt:921-929` 把 `readPending != null` 与镜像 mtime 一并作为 `localTrusted`；`pullRecords_newerMirrorTouchFailure…` 用「baseline 已推进、mtime 没顶上去」的真实链路证明只靠 pending 才能补推。 |
| P0-2 写序 | **已修** | `RecordSyncCoordinator.kt:746-801`：镜像重写确认 → pending 落盘并回读 → baseline → touch+mtime 校验；任一步失败返回 `Unconfirmed`（计入 failed、发布 `NOT_SYNCED`），baseline 不推进、pending 保留。 |
| P0-2 每步确认 | **部分达标** | 镜像/pending 的确认有效；**baseline 的「回读确认」是空转的**：`FileSyncMetaStore.writeBaseline` 吞异常，`readBaseline` 只判非空，已有 baseline 时失败也会被当成成功（P1-2）。数据不丢，但会在下一轮变成一次多余的冲突。 |
| 回归 | **未见破坏** | 普通双端同步、冲突面板、自动冲突 pending、墓碑并集/删除、flush、pull 普通路径写失败全部通过；全量 650 例 0 失败。 |
| 测试 | **可复跑，数字一致** | 本次独立复跑：`xml=87 tests=650 failures=0 errors=0 skipped=1`，与报告完全一致；新用例是真实取值断言，不是空断言。 |

**总评：两处 P0 的主场景都已真正修好，修复方式与报告描述一致；残留 4 项 P1 均不在主路径（需镜像丢失、本地 IO 失败、同秒竞态或带外写并发才触发），不阻塞验收。**

---

## P0

**无新增 P0。** 原两项 P0 均已在代码和链路测试层闭合，逐条核对如下。

### P0-1（原）`staleMirror` 只用 `localTrusted`：已闭合

- `SidecarStore.kt:722-728` 的 `@param localTrusted` 文档与新行为一致；
  `:748` 为单一判据 `!localTrusted`；`:749-753` 在不可信时仍用
  `mergeRecords(local, base)` 保留本机独有书签/笔记/标注/墓碑，只把标量收敛到基线。
- `RecordSyncCoordinator.kt:913-929` 的 `localTrusted` 来源：`choice != null`（冲突选择）、
  `fromQueue`（用户刚写的队列记录）、`readPending != null`、`mirrorModifiedAtOrAfterBaseline`。
  计算发生在 `saveMirror`（`:931`）之前，不会被本次写入刷新 mtime 影响。
- `BookRecordSyncPlanner.plan` 的唯一生产调用点（`SidecarStore.kt:904`）把
  `localTrusted` 原样传入 `syncer.sync`；其他调用点（`resolveConflict`/`retryPending`）
  走冲突选择或 pending 重放，不存在漏传。
- 同秒双端编辑：`localScalarChanged && remoteScalarChanged && 值不同` → `Conflict`
  （`SidecarStore.kt:761-769`）。自动路径在 `handle` 落 pending（`RecordSyncCoordinator.kt:1014-1049`），
  链路测试断言 pending=0.5、远端仍 0.9、状态 `CONFLICT`。
- 旧镜像/快时钟旧镜像仍不会回推：`localTrusted=false` → `UpToDate(base)` 或 `Pull`，
  `prepareOnOpen_clockSkewedMirror_doesNotPushBack`、`pullRecords_clockSkewedOldMirror…`
  仍通过（0 远端写、镜像收敛 0.9）。

### P0-2（原）保留较新镜像的写序：已闭合

`RecordSyncCoordinator.kt:746-801` 的实际顺序：

1. `:756-762` 原子重写镜像并确认成功；失败 → 尽力 `writePending` → `Unconfirmed`，baseline 不动。
2. `:763-778` 写 pending 并 `readPending != null` 回读确认；失败 → `Unconfirmed`，baseline 不动。
3. `:779-788` 写 baseline 并 `readBaseline != null`；失败 → `Unconfirmed`，pending 保留。
4. `:789-801` `touchMirror(mirrorFile) && mirrorModifiedAtOrAfterBaseline`；失败 → `Unconfirmed`，
   pending 保留；成功才 `Got(mirror, needsPush = true)`。

失败兜底语义正确：镜像写失败/暂存失败都不推进 baseline；touch 失败时 baseline 已推进但
pending 已在盘上，下一轮 `perform` 的 `localTrusted` 因 pending 为真，planner 走 `Push`
而不是把镜像判成旧副本。`pullRecords_newerMirrorTouchFailureStillStagesPendingForPush`
用注入 `touchMirror = { false }` 把这条链路真正跑通（baseline=0.9、mirror=0.95、pending=0.95，
下一轮正常协调器 `pushAllPending` 推出 0.95 并清 pending）。

---

## P1

### P1-1（新回归，窄）镜像文件缺失 + baseline 存在时 `localTrusted` 恒为真，stub 可覆盖远端标量

- `RecordSyncCoordinator.kt:975-984`：`if (!mirror.isFile) return true`——镜像不存在就认「可信」。
  这本身是为首同步设计，但在 **baseline 已存在** 时也成立。
- 可达路径：某次 `perform` 的 `saveMirror` 失败（`markFailure` 但流程继续）→ 远端操作成功 →
  `commitSynced` 写入 baseline；此后本机镜像缺失、本地回退记录也没有。自动路径
  (`prepareOnOpen`) 因 `hasBody(mirror)` 为假而提前返回，但卡片菜单「同步阅读记录」
  （`LibraryScreen.kt:219-221` → `LibraryRepository.kt:1497` → `syncNow`）会走到
  `stubRecord`（`RecordSyncCoordinator.kt:419-429`，只有 progress、`updatedAt=1970`、无 page/locator）。
- 旧判据里 `!isRecordNewer(1970, base)` 会把这种 stub 判成旧镜像并收敛；新判据不再看
  `updatedAt`，`localTrusted=true` → planner 认为是本机真实改动。

用编译产物做的 planner 探针（jshell，未改仓库文件）：

```text
local = stub{progress 0.9, page null, locator null, updatedAt 1970-01-01T00:00:00Z}
remote = base{progress 0.9, page 90, locator "page:90", updatedAt 2026-01-20T00:00:00Z}
plan(local, remote, base, localTrusted = true)  -> Push(record: page=null, locator=null)
plan(local, remote, base, localTrusted = false) -> UpToDate
```

`execute` 会把 Push 记录的 `updatedAt` 改成 now 并写入远端 → 对端的 page/locator 被清空、
若书架上的 `Book.progress` 落后还会把进度推回旧值（书签/笔记因 `mergeRecords` 并集仍在）。
触发需要「镜像丢失」这一罕见状态（正常 pull/perform 都会先落镜像），故不判 P0；
但它是本轮移除时间戳兜底后新增的信任面。

**建议**：`localTrusted` 在 `!mirror.isFile && baseline 存在` 时取 false；或在
`perform` 里把 `stubRecord` 标记为不可信入参（例如传入 `localTrusted=false`）。

### P1-2（验收偏差）P0-2 的 baseline「回读确认」空转，IO 失败被当作成功

- `FileSyncMetaStore.writeBaseline` 走 `writeJson`，异常被 `runCatching` 吞掉只打日志
  （`LocalRecordStore.kt:185-187`、`:218-223`），调用方拿不到失败。
- P0-2 的确认是 `meta.writeBaseline(...); meta.readBaseline(key) != null`（`:780-783`）。
  由于 pull 的保留分支必然已有 baseline，`readBaseline` 读到的旧文件同样非空 → 写入失败也会
  `baselineOk = true`，随后 touch 以 **旧 baseline 的 mtime** 比较并通过，分支返回
  `Got(needsPush=true)`。
- 后果不是丢数据（mirror 0.95、pending 0.95 都在），而是下一轮 `pushAllPending` 用
  旧 base 0.4 对比 local 0.95 / remote 0.9 → 判成 Conflict，弹出一次本不该有的冲突。
  这直接违反本轮「mirror→pending→baseline→touch 且每步确认」的验收口径。
- 同类问题在 step 2 的 `readPending != null` 上不成立（`:713` 已跳过有 pending 的书，
  读到非空基本就是本次写入），但若 flush 并发写入 pending 则也会退化为非空确认。

**建议**：baseline 确认改成内容比对（`readBaseline(key) == remoteRecord` 或至少
`updatedAt == remoteRecord.updatedAt`），pending 同理比对 `record.updatedAt`。

### P1-3（报告已承认）`pullRecords` 保留分支仍按严格 `updatedAt` 判「本机更新」

- `RecordSyncCoordinator.kt:743-745`：`mirrorIsNewer` 仍要求
  `isRecordNewer(mirror.updatedAt, remoteRecord.updatedAt)`。同秒、或本机时钟慢但 mtime
  可信的 mirror-only 改动，若走到 `pullRecords` 而不是 `prepareOnOpen`，会被远端整份覆盖
  （`writeMirror`/`writeBaseline` 都在 `:803-819`），随后 `prepareOnOpen` 只会收敛。
- 两个生产调用点（`LibraryRepository.kt:895-903`、`:989-1005`）都是「先 `pushAllPending`
  再 `pullRecords`」，且 `pullRecords` 会跳过 queued/pending 的书（`:713-717`），所以正常
  翻页在 1.2s 防抖内就被推走；残余窗口是「push 返回 Stale 未落 pending + 同秒远端记录」
  或「翻页发生在 push 与 pull 之间后进程被杀」。报告「限制 3」已如实记录。
- 结论：P0-1 的验收项「同秒本机翻页不丢」在 `prepareOnOpen`/`pushAllPending` 入口成立，
  在 `pullRecords` 单独入口不成立；彻底解法仍是 server-stamp/fingerprint 或同秒并列走冲突。

### P1-4（新，窄竞态）P0-2 分支用「带外预读」的镜像重写 mirror/pending，可与退出 flush 互相覆盖

- `pullRecords` 在 `:738` 读 mirror（持 `bookLock(book.id)`），`:756`/`:768` 再写回；
  但 `enqueueSave(flush = true)` 的 mirror+pending 写入（`RecordSyncCoordinator.kt:465-487`）
  **不持** `bookLock`，只经过 `mirrorLocks`（`writeMirror` 内部）。
- 交错：pull 读到 0.95 → 退出 flush 写入最新一页 0.96（mirror+pending）→ pull 用 0.95
  覆盖 mirror、并用 0.95 覆盖 pending → baseline 0.9、touch。flush 的 0.96 只剩内存队列，
  `drain` 的 `perform` 会再写回并推送；但若进程在 drain 前被杀，这一页丢失。
- 旧实现该分支不写 mirror/pending（只写 baseline+touch），flush 的副本不会被动。
  这不是主路径，但属于「保留本机进度」分支新增的丢页窗口。

**建议**：重写前在锁内重读 mirror/pending 并取较新者合并；或镜像内容一致时只 `touch`
不重写；pending 已存在时不覆盖。

---

## P2

1. **pending 常驻的状态噪声**：P0-2 分支成功后 pending 仍保留到真正推送；`seed` 会把这本已
   拉到远端 0.9、仅本机 0.95 待推的书显示为「上次同步失败」（`RecordSyncCoordinator.kt:873-875`）。
   报告「限制 2」已记录。
2. **`recordsRemainingPending` 时点偏差**：`fullSync` 在 step 2 里算 remaining
   （`LibraryRepository.kt:989-992`），step 5 的 `pullRecords` 之后才可能新增 P0-2 pending；
   报告显示 0 待重试，盘上却有 1，直到下一轮前台同步。
3. **`PullSummary.pulled` 语义**：保留本机镜像的分支仍 `pulled += 1`（`:836-848`），
   实际未把远端记录落到镜像/书架，只是「保留本机 + 等补推」；沿用 fix2 的既有 P1。
4. **缺两类失败用例**：P0-2 的 pending 写入失败、baseline 写入失败没有单测（后者正是 P1-2
   无法被发现的直接原因）。现有用例覆盖了镜像写失败、touch 失败、普通分支镜像写失败。
5. **系统时钟回拨仍无解**：`localTrusted` 依赖本机文件 mtime；用户手动把系统时钟拨回后
   新写入的 mirror mtime 早于 baseline，仍会被判旧镜像（报告「限制 1」已承认）。这是
   mtime 方案的固有上限，需要 server-stamp。
6. **过时注释**：`RecordSyncCoreTest.kt` 的 `saveFailure_stagesPendingPersisted` /
   `retryPending_afterNetworkRecovered_syncs` 仍写着「与基线同秒会被判成旧镜像，见 P0-1
   的 staleMirror 规则」；新规则下同秒 + `localTrusted=true` 已不再判旧。断言本身正确，
   注释会误导后续维护。
7. **回读只判「非空」**：与 P1-2 同源；`readPending`/`readBaseline` 的确认建议统一升级为
   内容/时间戳比对。

---

## 回归检查

- **普通双端同步**：`pullRecordsThenPrepareOnOpen_doesNotPushBackStaleMirror` 通过
  （B 拉 0.9 后开书 0 远端写；镜像/基线都是 0.9）。
- **同秒/慢时钟**：`prepareOnOpen_sameSecondTrustedLocalFlip_isPushedNotOverwritten`
  （remote saves=1、远端/镜像/基线均 0.5）、`prepareOnOpen_slowClockTrustedProgress_isNotDiscarded`
  （远端 0.5）、`prepareOnOpen_sameSecondUntrustedMirror_convergesToBase`（0 写、0.9）通过。
- **同秒双端编辑**：`prepareOnOpen_sameSecondBothDevicesEdit_raisesConflictNotSilentPull`
  断言 Conflict、远端仍 0.9、pending 0.5、状态 CONFLICT；planner 级
  `planner_sameSecondTrustedBothSidesConflictInsteadOfSilentPull` 同步覆盖。
- **冲突/墓碑**：`bothChangedScalars_conflictKeepsCollectionsOnBothSides`、
  `RecordDeleteTombstoneTest 6/0/0`、`RecordDeletionMergeTest 9/0/0`、
  `prepareOnOpen_remoteTombstoneOnly_doesNotPushOldMirror` 全部通过。
- **旧镜像/时钟偏差**：`planner_staleMirrorOlderThanBaseNeverPushes`、
  `staleMirrorWithLocalBookmark_keepsCollectionWithoutProgressRegression`、
  `pullRecords_clockSkewedOldMirrorIsOverwrittenInsteadOfKept`、
  `pushAllPending_pullOnlyIsNotCountedAsPush` 通过。
- **P0-2 三条链路**：`pullRecords_newerMirrorPublishesNotSyncedThenPushAllPendingPushesIt`
  （pull 返回时 pending 已在盘上、`pushed=1`、pending 清空）、
  `pullRecords_newerMirrorWriteFailureKeepsBaselineAndStagesPending`（baseline 仍 0.9、
  pending 0.95、补推 0.95）、`pullRecords_newerMirrorTouchFailureStillStagesPendingForPush`
  （baseline 0.9、pending 0.95、下一协调器补推 0.95）全部通过。
- **pull 普通路径**：`pullRecords_mirrorWriteFailureKeepsBaselineAndStagesPending` 通过
  （镜像写失败不推进 baseline、pending 0.95、补推）。
- **flush/退出**：`flushSaveWritesPendingThenDrainConfirmsAndClearsIt` 通过（flush 返回时
  mirror+pending 落盘、900ms 内开始远端写、成功后 pending 清空）。
- **书架回写**：保留本机镜像时 `onPulled` 收到 0.95（不闪回 0.9），断言成立。

## 测试复跑

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 19:20 CST）：`BUILD SUCCESSFUL in 38s`；JUnit XML
`xml=87 tests=650 failures=0 errors=0 skipped=1`（最新结果文件 mtime 19:20:00）。
重点套件：

| 套件 | tests/failures/errors |
|---|---|
| `RecordSyncCoreTest` | 22/0/0 |
| `RecordSyncCoordinatorChainTest` | 17/0/0 |
| `RecordSyncCoordinatorTest` | 5/0/0 |
| `SidecarStorePlanTest` | 8/0/0 |
| `SmbAtomicWriteTest` | 6/0/0 |
| `ReadingPlanSyncTest` | 13/0/0 |
| `LibrarySyncTest` | 5/0/0 |
| `RecordDeleteTombstoneTest` | 6/0/0 |
| `RecordDeletionMergeTest` | 9/0/0 |

唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。
与 `AGENT-ANDROID-SYNC-FIX3-REPORT.md` 的 87/650/0/0/1 完全一致，可复跑；本轮只跑单测，
未复跑 `assembleDebug`（单测任务已完整编译 main/test 源码），未启停模拟器、未使用 adb。
增量核对：sync 两套件 18→22、12→17（+9），加上另一代理的 `ReaderJumpBackControlTest` 5 例，
合计 +14、XML +1，与报告解释一致。

## 验收表

| 验收项 | 结果 | 证据 |
|---|---|---|
| `staleMirror` 只由 `!localTrusted` 决定 | 通过 | `SidecarStore.kt:748` |
| 同秒真实翻页保留（Push） | 通过 | `planner_sameSecondTrustedLocalFlipIsKept`；chain 远端 0.5、saves=1 |
| 慢时钟真实进度保留（Push） | 通过 | `planner_slowClockTrustedLocalProgressIsKept`；chain 远端 0.5 |
| 同秒双端编辑 Conflict、不静默 Pull | 通过 | `planner_sameSecondTrustedBothSidesConflictInsteadOfSilentPull`；chain CONFLICT+pending 0.5 |
| 同秒旧镜像仍收敛基线 | 通过 | `planner_untrustedSameSecondMirrorConvergesToBase`；chain 0.9、0 写 |
| 旧镜像/快时钟不回推 | 通过 | `prepareOnOpen_clockSkewedMirror…`、`pullRecords_clockSkewed…` |
| pending 作为 trusted 证据 | 通过 | `:921-929`；`pullRecords_newerMirrorTouchFailure…` 补推 0.95 |
| 写序 mirror→pending→baseline→touch | 通过 | `:756-801` 代码顺序 + 三条链路测试 |
| 镜像/暂存失败不推进 baseline、保留 pending | 通过 | `pullRecords_newerMirrorWriteFailure…` |
| touch 失败保留 pending、下一轮补推 | 通过 | `pullRecords_newerMirrorTouchFailure…` |
| 每步「确认」为真实确认 | **部分** | baseline 回读只判非空（P1-2） |
| 普通同步/冲突/墓碑回归 | 通过 | 上述套件全绿 |
| 单测真断言、数字可复跑 | 通过 | 87 XML / 650 tests / 0 failures / 1 skip |

## 建议修复顺序

1. **P1-1**：`perform` 里对「镜像缺失 + baseline 存在」或 stub 入参显式取
   `localTrusted=false`，避免手动同步把 page/locator 清空。
2. **P1-2**：baseline/pending 回读改为内容比对，让 P0-2 的「每步确认」名副其实。
3. **P1-4**：保留分支重写 mirror/pending 前在锁内重读并合并，或仅 `touch` 不重写内容。
4. **P1-3 / P2-5**：中期引入 server-stamp/fingerprint，彻底裁决同秒与时钟回拨。
5. 其余 P2 为状态文案/计数时点/注释清理，可随后续小修一并处理。
