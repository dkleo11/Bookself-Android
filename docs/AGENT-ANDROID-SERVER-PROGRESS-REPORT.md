# AGENT-ANDROID-SERVER-PROGRESS：打开书默认采用服务器进度

日期：2026-12-11（CST）
分支：`fix/android-server-progress`（基于 `c7eec5e`）
范围：`data/LibraryRepository.kt`、`data/RecordSyncCoordinator.kt`、`services/SidecarStore.kt`、
`ui/screens/ReaderScreen.kt`（仅开书记录段 720–790）、`app/src/test/...`（3 个测试文件）。

## 结论

1. **打开服务器书时，只要服务器可达且该书记录存在，progress / page / locator 一律取服务器值**，
   不再受本机镜像 / pending 的 `updatedAt`、镜像 mtime 影响；本机的书签 / 笔记 / 标注以服务器为底
   按 id 并集合并（只加不减，删除墓碑照常生效）。
2. **打开书不写远端记录侧车（`records/<key>.json`）**：旧实现只要本机有「未同步改动」就在开书瞬间 `syncNow`，会把本机旧进度推回
   服务器（与本需求正好相反）。现在补推只发生在手动同步 / 书库刷新 / 后台重试。
   **限定**：书架进度/页码真的变化时，`onApplied → scheduleHomeSync` 仍会在 3 秒后写远端
   `home.json`（写的是服务器值），`syncReadingPlan()` 也可能写 `reading-plan.json`；因此
   「不写远端」只对记录侧车成立（P2-1 更正）。
3. **手动同步链路修复**：显式推送不再让服务端按 `updatedAt` 二次裁决标量，手动同步成功后服务器
   上确实是用户刚读到的进度；再次打开书按服务器记录恢复，链路闭合。
4. 服务器无记录 → 用本机并沿用首次同步路径把本机进度推上去；离线 → 本机兜底（不回归）；
   手动冲突选择入口（卡片「同步阅读记录」→ 冲突弹窗 → `ConflictChoice`）保持不变。

## 旧行为 → 新行为

| 场景 | 旧行为 | 新行为 |
|---|---|---|
| 服务器有记录，本机镜像 `updatedAt` 更新 | `prepareOnOpen` 返回 `Synchronized(本机那份)`，阅读器直接采用 → 停在本机旧进度 | 先读服务器，返回「服务器标量 + 本机集合」，即使本机时间戳更新也不退回旧页 |
| 服务器有记录，本机镜像 mtime 比 baseline 新 | 旧 `prepareOnOpen` 触发 `syncNow`，planner 认为本机改动可信 → **Push 本机进度到服务器** | 开书只读**记录侧车**不写；`wroteRemote=false`，`remote.saves==0`（`home.json` 可能 3s 后另行写入） |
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
- **服务器记录被墓碑清空**（记录文件存在但为空 = 删除墓碑）：`loadRecord` 返回 null 后，
  `prepareOnOpen` 再用 `isTombstone` 判一次；是墓碑就**不首推**本机进度（返回 null，阅读器
  按本机镜像打开，远端保持删除）。判不了的远端异常仍退回旧行为（见修复节 P2-5 风险）。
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
   修复节 P1-1 已补「覆盖前独立备份」：有真实本机进度被覆盖时可在 `open-backup/` 找回，但恢复仍需手工操作。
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

## 修复节（2026-12-11 09:40–10:05 CST）：审查 P1/P2 修复

依据 `docs/REVIEW-ANDROID-SERVER-PROGRESS.md`（P1-1、P2-1/2/3/5/8/10）。只改白名单文件 +
本报告；`services/LocalRecordStore.kt`（`FileSyncMetaStore` 类实际所在文件）未动。

### P1-1 开书覆盖前写独立本地备份

- 新增 `services/FileSyncMetaStore.kt`：独立小存储 `OpenRecordBackupStore`（不实现
  `SyncMetaStore`，与 base/pending/mirror 平级但完全隔离）。
- `adoptRemoteRecord` 在写镜像/基线**之前**判断：本机记录 `progress>0` 或 `page!=null`，
  且与服务器标量（progress/page/locator）不同 → 原子写
  `filesDir/Records/SyncMeta/<namespace>/open-backup/<key>.open-backup.json`
  （内容 = 被覆盖的本机记录，含 bookKey/relativePath/书签/笔记/标注）。
- 该目录不会被 `readBaseline/readPending/pendingBookKeys` 枚举，`pushAllPending` /
  `retryPending` / `pullRecords` 都看不到它 → **不参与任何自动/手动同步、不会被推回服务器**，
  也不是 pending（不会被重试通道清掉）。
- 备份成功/失败都会写 logcat：`开书采纳服务器进度，被覆盖的本机进度已备份：<绝对路径>` /
  `...备份写入失败（覆盖后不可恢复）：<绝对路径>`。
- **恢复路径**：把 `<key>.open-backup.json` 复制为同 namespace 下的
  `mirror/<key>.json`（或 `filesDir/Records/<book.id>.json` 本机回退记录），再打开书 /
  手动同步；备份不参与同步，可反复使用。namespace 是服务器身份哈希，可在
  `Records/SyncMeta/` 下按目录修改时间定位。
- 单测 `prepareOnOpen_overwrittenLocalProgressIsBackedUpIndependently`：本机 0.55/第 5 章、
  服务器 0.3/第 3 章 → 开书 0.3、备份 0.55/page5、补推 0 次、远端仍 0.3、备份保留。

### P2-3 pending 改写时间戳用本机 now

- 改写 pending 时 `record.updatedAt = iso8601Now()`（与 `stagedAt` 同一时刻），内容仍是
  「服务器标量 + 本机集合」。服务器时间戳领先本机（如 2099）时，开书后第一次保存
  （`updatedAt` = 保存时刻）不会再被 `mergePendingIntoLocal` 判成旧值，服务器旧页不会覆盖
  刚读到的页。
- 单测 `prepareOnOpen_rewrittenPendingUsesLocalNow_firstSaveWins`：服务器 2099/0.3/第 3 页、
  有 pending → 开书后 pending 时间戳不是未来；模拟第一次保存到第 6 页 → 镜像与远端都第 6 页、
  只写 1 次远端（旧实现此处会退回第 3 页且 0 次推送）。

### P2-2 采纳后清理 UI 冲突/待重试状态

- 采纳成功且本机写入发生后 `publishAdoptedState`：
  - 镜像（服务器标量 + 本机集合）与基线仍有差异 → `NOT_SYNCED`（本机新增标注待合并）；
  - 完全一致 → `UP_TO_DATE`；
  - 两者 `conflict=null`。卡片不再显示 CONFLICT/PENDING，点「同步阅读记录」也不会用 `_ui`
    里的旧 conflict 快照弹窗（`LibraryScreen` 读 `recordSync[id].conflict`）。
- 测试：原 `syncNow_sameSecondBothDevicesEdit_raisesConflictAndOpenDoesNotReviveLocal` 增加
  「开书后 UP_TO_DATE、conflict=null」断言；新增 `prepareOnOpen_clearsPendingUiState`
  （先 seed 出 PENDING，开书后收敛为 UP_TO_DATE）。

### P2-5 墓碑空文件：能判则判，风险如实记录

- `SidecarRemote` 新增默认方法 `isTombstone(bookKey) = false`；`SidecarStore` 实现为
  「`readFile` 成功且字节为空」；`ServerScopedRemote` 转发并保留服务器切换闸门。
- `prepareOnOpen` 在 `loadRecord == null` 后判墓碑：是墓碑 → 返回 null（阅读器按本机镜像打开），
  不写 pending、不首推，远端保持删除。
- **仍存风险**：记录删除语义只有「空文件」，没有独立删除标记/时间戳；本次只拦开书首推。
  开书后用户继续翻页保存，`perform/syncNow` 看到远端 null 仍会按「服务器无记录」创建记录
  （即复活）。彻底阻止需要产品定义「墓碑是否永久压制该书同步」并持久化墓碑标记（本次未做，
  避免改变既有同步语义）。
- 测试 `prepareOnOpen_tombstonedRecord_doesNotPushLocalBack`；`RecordSyncCoordinatorTest`
  补 `ServerScopedRemote.isTombstone` 的闸门/转发断言。

### P2-1 / P2-10 报告与注释更正

- `prepareOnOpen` / `LibraryRepository.prepareRecordOnOpen` / `ReaderScreen` 开书段注释：
  「不写远端」限定为不写 `records/<key>.json`；`onApplied → scheduleHomeSync` 可能 3 秒后写
  `home.json`，`syncReadingPlan()` 可能写 `reading-plan.json`。
- `RecordSyncCoordinator.kt` 旧注释「切回那台后 seed/prepareOnOpen 会把这份进度同步上去」
  改为「由 pushAllPending / retryPending 补推（开书不再推送）」。
- 本报告结论 #2 / 旧行为表 / 边界行为已同步更正。

### 测试与构建（修复后重跑）

- `./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain --rerun-tasks`
  → `BUILD SUCCESSFUL in 53s`，`41 actionable tasks: 41 executed`。
- JUnit：`suites=89 tests=697 failures=0 errors=0 skipped=1`（691 → 697，净增 6；
  唯一 skip 仍是需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb`）。
- 重点套件：`RecordSyncCoordinatorChainTest 33/0/0`、`RecordSyncCoordinatorTest 10/0/0`、
  `BookRecordMergeTest 13/0/0`。
- APK：`app/build/outputs/apk/debug/app-debug.apk`，35,730,994 bytes（09:58 生成）。

## 复检修复：墓碑统一拦截（P2-5 残遗，2026-12-11 10:20–10:35）

复检（`docs/RECHECK-ANDROID-SYNC-FIX.md` 剩余问题 1）实测：P2-5 只拦 `prepareOnOpen` 首推。
`pushAllPending`（启动即跑 + 每 3 分钟）、`retryPending`（网络恢复）、开书后继续翻页保存仍把
远端墓碑空文件当「服务器无记录」→ planner `Push` → `guardedSave`（`current == null`）放行 →
`saveRecordPreferScalars` 落盘，复活已删除记录（实测 `saves=1 tombstoned=false progress=0.5`）。

### 修法（单一闸门，不重复开书逻辑）

- **位置**：`BookRecordSyncer.runSync`，planner 产出 `SyncPlan.Push` 之后、`execute`/`guardedSave`
  之前。手动同步、`pushAllPending`、`retryPending`（`syncNow` 链路）、阅读器保存（`enqueueSave →
  drain → syncNow`）、冲突裁决（`resolveConflict`）全部汇到这里，只此一处判定。
- **判据**：仅当 `plan is SyncPlan.Push && remoteNow == null && isRemoteTombstone(bookKey)`。
  `isRemoteTombstone` 只认 `SidecarRemote.isTombstone`（`SidecarStore` 的空文件语义）；
  缺失文件返回 false —— **真·新书仍首推**，不会把 `null` 一律当墓碑。判定异常（网络 / 已切
  服务器）按「不是墓碑」继续：随后 `guardedSave` 的读取同样失败并走暂存本机，不写远端。
- **命中后**：`suppressTombstoned` 不调 `execute`、不写远端、不推进 baseline；本机内容保留
  （镜像原位 + `pending/<key>.json`，已有 pending 且内容未变则不重写）；返回
  `SyncOutcome.Pending(suppressed = true)`，不伪装 `Synchronized`（否则 `commitSynced` 会清掉
  pending、把「没写」记成已同步）。
- **UI**：`RecordSyncCoordinator.handle` 对 `suppressed` 的 Pending 发布 `NOT_SYNCED` 并显示
  `TOMBSTONE_SUPPRESSED_REASON`（「服务器上这本书的记录已删除（墓碑），本机内容保留但不再推送」），
  不打同步失败标记，避免阅读器误报「同步失败 / 稍后重试」。
- **未动**：`prepareOnOpen` 的墓碑拦截原样保留（开书路径不重复判断）；`ServerScopedRemote`
  闸门、`saveRecordPreferScalars` 语义、planner 冲突规则均未改。直接调 `SidecarStore.saveRecord`
  的旧迁移/恢复路径（`restoreRecord` 等）不在推送决策链内，本次不涉。

### 新增测试（`RecordSyncCoordinatorChainTest`，+3）

| 用例 | 断言 |
|---|---|
| `pushAllPending_tombstonedRecord_doesNotReviveDeletedRecord` | 墓碑 + mirror 0.5/base 0.3 → `saves=0`、`push.pushed=0`、`tombstoned` 仍 true、镜像 0.5 保留、pending 落 0.5、baseline 仍 0.3、状态 `NOT_SYNCED` |
| `retryPending_tombstonedRecord_doesNotReviveDeletedRecord` | 有 pending + 墓碑，网络恢复重试 → `saves=0`、墓碑仍 true、pending/镜像保留、`NOT_SYNCED` |
| `pushAllPending_missingRemoteRecord_stillPushesNewBook` | 远端无文件（非墓碑）→ `pushed=1`、`saves=1`、远端 0.3/第 3 页（新书首推未被误拦） |

回归有效性实测：把闸门条件临时置为 `false`（其余不动），前两条用例如期失败
（`pushAllPending` 断言 `saves=1` 而非 0；`retryPending` 等到超时仍未走到墓碑判定），
恢复后全绿。

### 验证（本次全量重跑）

```bash
cd /Users/leo/Desktop/.bookself-wt/android-progress
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain --rerun-tasks
```

- `BUILD SUCCESSFUL in 54s`，`41 actionable tasks: 41 executed`。
- JUnit：`suites=89 tests=700 failures=0 errors=0 skipped=1`（697 → 700，净增 3）；
  唯一 skip 仍是需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb`。
- 重点套件：`RecordSyncCoordinatorChainTest 36/0/0`（33 → 36）、
  `RecordSyncCoordinatorTest 10/0/0`、`BookRecordMergeTest 13/0/0`、`RecordSyncCoreTest 22/0/0`。
- APK：`app/build/outputs/apk/debug/app-debug.apk`，35,730,994 bytes（10:32 生成），
  已确认新字符串进入 `classes5.dex` / `classes6.dex`。

### 仍存边界

- 判墓碑与写远端是两次远端操作，中间另一台设备先删除（写墓碑）再到本机写入的 TOCTOU 窗口
  仍存在（SMB 无 CAS）；闸门只能把窗口收窄到「本次 plan 之后」。
- 墓碑抑制后该书 pending 会长期保留（`pendingBookKeys` 计入「剩余待同步」），每次被动同步
  仍会读一次墓碑判定；这是「本机内容不丢、远端不复活」的取舍，未新增墓碑持久标记/清理策略。
- `open-backup` 无清理、备份不可自助恢复、`publishAdoptedState` 的 UI 竞态（复检 P2-2/P2-3/P2-4）
  不在本次白名单范围，维持原状。

## 产品决策：墓碑从「永久压制」改为「一次性压制」（2026-12-11 10:36–10:47）

用户决策：删除墓碑不再永久压制本机副本——**删除之后用户又重新读出的新进度应允许覆盖
墓碑重建记录；删除之前留下的旧副本继续压制**。目标是解决「删除后重新拿起这本书读了几页，
进度却被墓碑永久挡住，只能等另一台设备先建记录」的问题。

### 语义

`BookRecordSyncer.runSync` 的统一 Push 闸门（`plan is SyncPlan.Push && remoteNow == null &&
isRemoteTombstone`）改成按时间判定：

| 条件 | 行为 |
|---|---|
| 本机待推送记录 `updatedAt > 墓碑 mtime + 2s` | 允许 Push：覆盖墓碑、重建远端记录，推进 baseline |
| `updatedAt <= 墓碑 mtime + 2s`（含相等） | 继续压制：不写远端、不推进 baseline、本机镜像 + pending 保留 |
| 墓碑 mtime 拿不到（服务器未提供 / 列目录失败 / 文件已消失） | 回退永久压制并写日志（没有证据就不复活删除） |
| 本机 `updatedAt` 无法解析 | 回退永久压制并写日志 |
| 远端文件缺失（非墓碑） | 仍按新书首推（`isTombstone` 的 not-found=false 语义不变） |

「本机待推送记录」取 `mergePendingIntoLocal` 之后的那份：磁盘镜像、pending、队列三者
按原有规则合并，因此旧 pending 和新镜像不会互相遮盖。

### 实现

- **`SidecarRemote.tombstoneModifiedAt(bookKey): Long?`**（默认 null）：`SidecarStore` 实现为
  列 `records` 父目录、按 `fileNameFor(bookKey)` 匹配 `RemoteEntry.modified`（epoch ms，
  来自 smbj `lastWriteTime`）。不做额外 `stat`，复用 `SmbClient.list`。
- **`SidecarRemote.deleteRecord(bookKey): Boolean`**（默认 false）：`SidecarStore` 写空文件并
  返回是否成功。写墓碑失败时不返回成功，协调器据此**不清本机副本**（否则既没墓碑也没
  唯一副本）。
- **`BookRecordSyncer.allowsTombstoneRebuild`**：严格 `>` 比较；mtime / updatedAt 缺失或
  读取异常一律 false（保守压制），异常路径走新增的 `logW` 诊断口（协调器传 `runtime.logW`，
  单测默认静默）。
- **`RecordSyncCoordinator.prepareOnOpen`**：原来「墓碑一律 return null」改为同一判据：
  本机可推送记录晚于墓碑 mtime + 2s → 继续走首推路径（`syncNow`）；否则 return null 并
  日志「本机副本不晚于墓碑 mtime」。
- **`RecordSyncCoordinator.deleteRecord(book)`**：先写远端墓碑（经 `ServerScopedRemote`
  服务器身份闸门），成功后在同一把 `bookLock` 内清本机镜像 → pending/baseline →
  `Records/<bookId>.json` 回退记录，再清内存队列并移除 UI 状态。
- **`FileSyncMetaStore.clearRecord(bookKey)`**：新增扩展函数（`services/FileSyncMetaStore.kt`），
  清 baseline + pending；镜像由协调器的 `deleteMirror` 用同一把按文件锁删除。
- **`ServerScopedRemote`**：`tombstoneModifiedAt` / `deleteRecord` 同样过「服务器没被切走」闸门。

### 新增/调整测试（净增 7）

`RecordSyncCoreTest`（+4，22 → 26）：

| 用例 | 断言 |
|---|---|
| `tombstoneOlderLocal_isSuppressedWithoutRemoteWrite` | 墓碑 mtime 2026-01-10 + 本机 2026-01-02 → suppressed、`saveCount=0`、无 baseline、pending 保留 0.5 |
| `tombstoneLocalAtToleranceBoundary_isStillSuppressed` | 恰好 `mtime+2s` 不算更新（严格大于才放行） |
| `tombstoneNewerLocal_rebuildsRemoteRecord` | 本机 2026-01-20 → Push、`saveCount=1`、远端非空 0.55、baseline 0.55、墓碑被覆盖 |
| `tombstoneMtimeUnavailable_fallsBackToSuppressionAndLogs` | `tombstoneModifiedAt` 抛 IO → suppressed、0 写、日志含「永久压制」 |

`RecordSyncCoordinatorChainTest`（+3，36 → 39）：

| 用例 | 断言 |
|---|---|
| `pushAllPending_tombstonePendingOlderThanMtime_staysSuppressed` | 墓碑 + 旧 pending → 0 写、pending 保留原 `updatedAt` 2026-01-02、baseline 仍 0.3 |
| `prepareOnOpen_tombstonePendingNewerThanMtime_rebuildsRecord` | 墓碑 + 新 pending 2026-01-20 → 开书 Synchronized/wroteRemote、远端 0.55/第 5 页、baseline 推进、pending 清空、墓碑消失 |
| `deleteRecord_clearsLocalMirrorPendingAndBaseline` | `deleteRecord` 后镜像/pending/baseline 全不存在、本机回退记录被删；随后 `pushAllPending` 0 推送 0 写 |

原 `pushAllPending_tombstonedRecord_doesNotReviveDeletedRecord` 补上墓碑 mtime（2026-01-10 >
镜像 2026-01-02），由「mtime 缺失回退」升级为「墓碑 + 无 pending 的旧副本」显式用例；
`prepareOnOpen_tombstonedRecord_doesNotPushLocalBack` 保持 mtime 缺失，继续覆盖 fallback 分支。
`RecordSyncCoordinatorTest` 增加 `ServerScopedRemote` 对 `tombstoneModifiedAt` / `deleteRecord`
的闸门与转发断言。

### 验证（本次全量重跑）

```bash
cd /Users/leo/Desktop/.bookself-wt/android-progress
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain --rerun-tasks
```

- `BUILD SUCCESSFUL in 55s`，`41 actionable tasks: 41 executed`。
- JUnit：`suites=89 tests=707 failures=0 errors=0 skipped=1`（700 → 707，净增 7）；
  唯一 skip 仍是需真实 NAS 的 `NasInteropTest.readIosRecordAndWriteBackOverSmb`。
- 重点套件：`RecordSyncCoordinatorChainTest 39/0/0`（36 → 39）、
  `RecordSyncCoreTest 26/0/0`（22 → 26）、`RecordSyncCoordinatorTest 10/0/0`、
  `FileSyncMetaStoreTest 6/0/0`。
- APK：`app/build/outputs/apk/debug/app-debug.apk`，35,730,994 bytes。

### 时钟偏差限制（必须知悉）

判据跨两个时钟：本机 pending 的 `updatedAt` 来自**手机时钟**，墓碑 mtime 来自**服务器时钟**。
`+2s` 只吸收正常 NTP 抖动，不能消除真实偏差：

- **手机时钟慢于服务器超过 2s**：删除后真实的新进度可能仍被判为旧副本 → 继续压制。
  本机内容不丢（镜像 + pending 保留），但要等手机时钟追上，或用户读到更晚时间点才会重建。
- **手机时钟快于服务器超过 2s**：删除前的旧副本可能被误判为「删除后的新进度」→ 覆盖墓碑
  重建，删除失效。概率低于前者（需要旧副本刚好落在偏差窗口内且仍被同步触发），但存在。
- 两端时间都可解析且墓碑 mtime 缺失时一律压制，不会因时间未知而复活删除。

### 仍存边界

- `RecordSyncCoordinator.deleteRecord` 已实现并测试，但当前 app 没有「删除服务器书记录」的
  UI/仓库入口，本次未接线（白名单外）；将来接删除书的入口时应调用它，而不是只写
  `SidecarStore.deleteRecord`。
- 判墓碑 / 读 mtime / 写远端仍是多次 SMB 往返，与「另一台设备刚删除」之间的 TOCTOU 窗口
  存在（SMB 无 CAS）；闸门只能把窗口收窄到本次 plan 之后。
- 压制后该书 pending 仍会长期保留（`pendingBookKeys` 计入剩余待同步），每次被动同步仍读一次
  墓碑 + 一次目录列表；未新增墓碑持久标记 / 自动清理策略。
- 2s 容忍是常量 `TOMBSTONE_REBUILD_TOLERANCE_MS`，未做设备间时钟校准。
