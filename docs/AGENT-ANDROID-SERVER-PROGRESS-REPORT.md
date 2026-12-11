# AGENT-ANDROID-SERVER-PROGRESS：打开书默认采用服务器进度

日期：2026-12-11（CST）
分支：`fix/android-server-progress`（基于 `c7eec5e`）
范围：`data/LibraryRepository.kt`、`data/RecordSyncCoordinator.kt`、`services/SidecarStore.kt`、
`ui/screens/ReaderScreen.kt`（仅开书记录段 720–790）、`app/src/test/...`（3 个测试文件）。

## 结论

1. **打开服务器书时，只要服务器可达且该书记录存在，progress / page / locator 一律取服务器值**，
   不再受本机镜像 / pending 的 `updatedAt`、镜像 mtime 影响；本机的书签 / 笔记 / 标注以服务器为底
   按 id 并集合并（只加不减，删除墓碑照常生效）。
2. **打开书不写远端**：旧实现只要本机有「未同步改动」就在开书瞬间 `syncNow`，会把本机旧进度推回
   服务器（与本需求正好相反）。现在补推只发生在手动同步 / 书库刷新 / 后台重试。
3. **手动同步链路修复**：显式推送不再让服务端按 `updatedAt` 二次裁决标量，手动同步成功后服务器
   上确实是用户刚读到的进度；再次打开书按服务器记录恢复，链路闭合。
4. 服务器无记录 → 用本机并沿用首次同步路径把本机进度推上去；离线 → 本机兜底（不回归）；
   手动冲突选择入口（卡片「同步阅读记录」→ 冲突弹窗 → `ConflictChoice`）保持不变。

## 旧行为 → 新行为

| 场景 | 旧行为 | 新行为 |
|---|---|---|
| 服务器有记录，本机镜像 `updatedAt` 更新 | `prepareOnOpen` 返回 `Synchronized(本机那份)`，阅读器直接采用 → 停在本机旧进度 | 先读服务器，返回「服务器标量 + 本机集合」，即使本机时间戳更新也不退回旧页 |
| 服务器有记录，本机镜像 mtime 比 baseline 新 | 旧 `prepareOnOpen` 触发 `syncNow`，planner 认为本机改动可信 → **Push 本机进度到服务器** | 开书只读不写；`wroteRemote=false`，`remote.saves==0` |
| 服务器有记录，本机 pending 的 `updatedAt` 更新 | `recordFromSyncOutcome(Pending)` 直接采用 pending；后续重试再把旧进度推回服务器 | 开书取服务器值，并把 pending 改写成「服务器标量 + 本机集合」，断掉复活路径 |
| 服务器无该书记录 | `prepareOnOpen` → `syncNow` → Push 本机 | 不变（本机是唯一副本，首次同步把它推上去） |
| 连不上服务器 | `prepareOnOpen` → `syncNow` 失败 → `Pending(本机)`；或 `null` + 阅读器再读一次（二次超时） | 读远端失败即返回 `Pending(本机记录)`，一次超时，阅读器不再重复打网络 |
| 开书时撞上并发冲突（另一台设备刚写） | `Conflict.local` 被当成开书结果 | 仍提示「到卡片处理」，但进度起点取 `Conflict.remote`（服务器优先） |
| 手动同步推送 | `SidecarStore.saveRecord` 内部按 `updatedAt` 二次选标量；服务端时间戳更晚时进度被静默换回旧值 | `BookRecordSyncer` 改走 `saveRecordPreferScalars`：只并集合，标量保留 planner 的裁决 |
| 自动冲突暂存 | `pending.record.updatedAt = stagedAt`，让旧进度获得「最新」时间戳 | 保留内容自身的 `updatedAt`（`stagedAt` 只记在 `PendingEdit`），与 `stagePending` 同口径 |

## 边界行为

- **离线 / 连不上服务器**：`prepareOnOpen` 读远端抛异常 → `localFallbackOnOpen` 返回
  `SyncOutcome.Pending(本机记录)`，阅读器按本机记录打开并提示「连不上服务器，显示本机保存的阅读进度」。
  与旧行为等价（仍用本机），差别只是不再多打一次 SMB 读。
- **服务器无记录**：`remote.loadRecord(key) == null` → 沿用旧路径（`pending != null || hasBody(mirror)`
  时 `syncNow`，把本机进度作为首同步推上去）；本机也没有内容才返回 `null`，阅读器按空记录打开。
- **冲突**：开书不再产生冲突（不推送就不会两端都改）。冲突仍由**手动**同步 / 后台重试触发，
  卡片弹窗与 `resolveRecordConflict(KEEP_LOCAL/KEEP_REMOTE)` 原样保留；开书时若撞上并发冲突，
  进度起点取服务器那份，同时提示用户去卡片处理。
- **书属于另一台服务器 / 已删除的 profile**：`prepareOnOpen` 因 `!isSyncable` 返回 `null`，
  阅读器走 `RecordRouter.load`（按书自己的 profile 读）后同样用 `chooseRecordOnOpen`；只有
  `usedLocalFallback`（真正退回本机副本）时才保留「取较新一份」的旧逻辑。
- **服务器记录被墓碑清空**（空文件 = 无记录）：按「服务器无记录」处理。
- **切换服务器 / 目录期间**：采纳服务器记录后若 `namespaceOf()` 已变化，只把服务器记录交还阅读器，
  不再写任何本机状态（与既有 `ServerScopedRemote` 闸门一致）。

## 手动同步链路核查（单独结论）

用户实测：读到第五章 → 退出 → 点「同步阅读记录」→ 再打开仍是旧进度。逐段核查结论如下：

1. **bookKey / 写入目标没有写错。** `RecordSyncCoordinator.syncNow` → `perform` 把 `bookKey` 归一化为
   `SidecarStore.bookKeyForRelativePath(remotePath)`（`SmbClient.normalizePath` 后 SHA-256 前 24 hex），
   与 `RecordRouter.load` / 阅读器读取同一把 key；远端写落在 `<folder>/.bookself/records/<key>.json`，
   不是只写了 `home.json` 或 `reading-plan.json`。手动同步同时会经 `onApplied` 回写书架，但书架只是
   展示层，不是记录本体。
2. **「写完却还是旧进度」的根因在 `SidecarStore.saveRecord` 的二次合并。** 该函数为了避免覆盖另一台
   设备刚写的书签/笔记，会**再按 `updatedAt` 选一次标量**（`mergeSidecarRecordForSave`）。只要服务端那份
   记录的 `updatedAt` 更晚（跨设备时钟偏差、或该记录上次由时间更快的设备写入），刚推上去的第五章就被
   静默换回旧页；`smb.writeFile` 正常返回，调用方拿到 `SyncOutcome.Synchronized(wroteRemote=true)`。
3. **协调器随即把基线推进到「本来想写的那份」**（`BookRecordSyncer.commitSynced(record)` 用的是推送前
   的 record，而不是服务端实际落盘的内容）→ 本机 mirror/baseline 是第五章、服务器仍是旧页，两边分叉，
   UI 却显示「已同步」。
4. **下一次打开把旧进度读回来并再次放大。** 旧 `prepareOnOpen` 只在有本机改动时才同步、否则返回 `null`；
   `ReaderScreen` 用 `preferFreshestRecord` 在「服务器记录」和「本机镜像」之间比 `updatedAt`，镜像时间戳
   更新就采用镜像；若走到 planner，则按「镜像 mtime 是否晚于 baseline」判 trusted，仍可能把旧进度当真。
   于是开书回到旧页，并把这份旧进度当成「真实本机改动」再推回服务器 —— 看起来就是「同步成功了，进度却
   退回旧页」。
5. **放大器：自动冲突暂存曾用 `stagedAt` 覆写 `pending.record.updatedAt`**（`handle(Conflict, automatic)`），
   让一份内容很旧的 pending 拥有全场最新的时间戳，之后每次同步/重试都会把它当最新改动推上去。本次一并改为
   保留内容自身时间戳。

修复对应三处：
- 开书改读服务器并以服务器标量为起点（`prepareOnOpen` 重写 + `chooseRecordOnOpen`）；
- 推送改走 `SidecarRemote.saveRecordPreferScalars`（只并集合，标量由 planner 决定），
  `guardedSave` 的 compare-before-write 仍然保留；
- 自动冲突暂存不再改写内容时间戳。

## 实现要点

| 文件 | 改动 |
|---|---|
| `data/RecordSyncCoordinator.kt` | 重写 `prepareOnOpen`（先读服务器 → 采纳 / 离线兜底 / 无记录走旧路径）；新增 `adoptRemoteRecord`（镜像 → pending → baseline 的写序，任一步失败不推进基线）、`localFallbackOnOpen`；新增纯函数 `chooseRecordOnOpen` / `localRecordsForOpen` + `OpenRecord` / `OpenRecordSource` 语义标签；`handle(Conflict, automatic)` 不再覆写 `updatedAt`；`ServerScopedRemote` 转发 `saveRecordPreferScalars` 并保留服务器闸门；采纳后 `onApplied` 同步书架进度 |
| `services/SidecarStore.kt` | `SidecarRemote` 新增 `saveRecordPreferScalars`（默认回落 `saveRecord`，内存 fake 无需改）；`SidecarStore` 实现为「标量保留 + 集合并集」；`BookRecordSyncer.guardedSave` 推送改走该入口 |
| `ui/screens/ReaderScreen.kt` | 开书记录段：`Conflict` 取 `remote`；兜底分支在真读到服务器时用 `chooseRecordOnOpen`，`usedLocalFallback` 时保留 `preferFreshestRecord`；连不上服务器（`Pending`）也给一次提示 |
| `data/LibraryRepository.kt` | `prepareRecordOnOpen` 的文档更新（行为已变） |

`services/LocalRecordStore.kt` 未改：本机记录写入的合并语义（`mergeLocalRecordForSave`）与「服务器优先」
不冲突，改它反而会影响本机书。

## 单测（新增 / 改写）

`RecordSyncCoordinatorChainTest`（27/0/0/0，真实协调器 + 临时目录链路）：

- 新增 `prepareOnOpen_serverChapterFiveWinsOverNewerLocalMirror`：**local=第三章、remote=第五章**，
  镜像 mtime 比 baseline 新 → 返回第五章、`wroteRemote=false`、0 次远端写、集合并集、镜像/基线都采纳第五章。
- 新增 `prepareOnOpen_newerPendingDoesNotReviveOldProgress`：pending 的 `updatedAt` 比服务器新 →
  开书取第五章、pending 改写成第五章；随后 `pushAllPending` 0 次推送、远端仍是第五章。
- 新增 `prepareOnOpen_offlineFallsBackToLocalRecord`：远端读抛 `IOException` → `Pending(本机第三章)`。
- 新增 `syncNow_manualPushReallyWritesChapterFiveToServer`：模拟真实 `SidecarStore.saveRecord` 的合并行为
  （服务端时间戳比本机「现在」还晚），断言手动同步后服务器是第五章/第 5 页，再打开仍是第五章、只推送 1 次；
  用例内同时断言旧合并函数在该时间戳下确实会退回第三章（回归背景）。
- 改写 `prepareOnOpen_trustedLocalFlip_serverProgressStillWins`（原 `..._isPushedNotOverwritten`）：
  同秒真实翻页，开书改取服务器 0.4、不推送。
- 改写 `prepareOnOpen_slowClockLocalProgress_serverProgressWins`（原 `..._isNotDiscarded`）：
  慢时钟 trusted 镜像，开书取服务器 0.9、不推送。
- 改写 `syncNow_sameSecondBothDevicesEdit_raisesConflictAndOpenDoesNotReviveLocal`
  （原 `prepareOnOpen_..._raisesConflictNotSilentPull`）：冲突改由手动/自动同步触发（不再由开书触发），
  并验证开书把 pending 改写成服务器值、补推不复活旧进度。
- 原有 P0-1/P0-2/P1-1..P1-4 用例全部保留（远端只改集合、墓碑、时钟偏差旧镜像、pull 保留较新镜像、
  flush 与 pull 锁序等）。

`RecordSyncCoordinatorTest`（10/0/0/0）：

- `chooseRecordOnOpen_serverProgressWinsAndLocalCollectionsAreMerged`
- `chooseRecordOnOpen_usesLocalWhenServerHasNoRecord`
- `chooseRecordOnOpen_reportsNoneWhenBothMissing`
- `localRecordsForOpen_unionsPendingAndMirrorCollections`
- `scopedRemote_preferScalarsIsGatedAndForwarded`（切服务器仍拒绝写；未切时原样转发）

`BookRecordMergeTest`（13/0/0/0）：

- `mergeWithRemoteAsBaseKeepsServerScalarsEvenWhenLocalIsNewer`：锁定「以服务器为底 → 标量取服务器、
  集合按 id 并集」这条开书契约。

保留未改：`LibrarySyncTest`（5/0/0/0）、`RecordSyncCoreTest`（22/0/0/0）、`FileSyncMetaStoreTest`（6/0/0/0）。

## 构建与测试

```bash
cd /Users/leo/Desktop/.bookself-wt/android-progress
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

结果（2026-12-11 09:12–09:13 CST）：`./gradlew ... --rerun-tasks` 全量重跑
`BUILD SUCCESSFUL in 56s`，`41 actionable tasks: 41 executed`（无缓存复用），产出
`app/build/outputs/apk/debug/app-debug.apk`（35,714,610 bytes，09:13:04）。不加重跑参数时的
增量构建同样 `BUILD SUCCESSFUL in 35s`。

JUnit XML：`suites=89 tests=691 failures=0 errors=0 skipped=1`
（基线 681 → 691，净增 10 条；唯一 skip 仍是需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb`）。

## 遗留风险

1. **开书多一次 SMB 读**：服务器书每次打开都读一次 `<key>.json`（原来多数情况下也读一次，只是走
   `RecordRouter`）。网络差时开书首屏会多等一次往返；离线时有「一次超时」的固定成本（旧实现同样有）。
2. **「一律服务器优先」会丢弃本机更新的位置**：按要求实现，跨设备时钟偏差下本机刚读的几页可能在开书时
   被服务器旧值覆盖；本机集合不丢，位置以服务器为准。若日后想恢复「本机更新时提示保留本机」，需要产品决策。
3. **手动同步仍按 planner 判定**：本机相对 baseline 确有改动时才推送；两端都改时弹冲突让用户选。
   `saveRecordPreferScalars` 只保证「planner 决定要写的标量一定落地」，不改变「该不该写」的判定。
   特例：**没有 baseline 的首次同步**（本机从未同步过这本书、服务器上却有另一台设备写的记录）走
   `BookRecordSyncPlanner.plan` 的 `base == null` 分支，仍按 `updatedAt` 选较新一方；跨设备时钟偏差下
   该分支可能选中服务器那份。本次未改这条分支（改动会波及所有首同步语义），如需彻底闭合需单独评审。
4. **`saveRecordPreferScalars` 对并发写仍是 compare-before-write**：`guardedSave` 在写前重读远端，
   快照不一致就放弃并回报 `Stale`；SMB 无原子 CAS，极端交错下仍可能覆盖另一台设备刚写的一页
   （既有风险，本次未扩大）。
5. **`preferFreshestRecord` 现在只用于「本机副本兜底」分支**（`usedLocalFallback` / 非服务器书）。
   函数与其单测仍在 `ReaderSession.kt` / `ReaderSessionTest.kt`（不在本次白名单内，未改）。
6. **未做实机验证**：本报告的全部结论来自 JVM 单测与静态推导，未在真实 NAS + 真机上复现用户场景；
   建议发布前用两台设备（其中一台故意调快/调慢系统时间）走一遍「读第 5 章 → 退出 → 手动同步 → 重开」。
