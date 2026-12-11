# AGENT-ANDROID-SYNCSTATE：同步完成后仍显示「未同步」的查证与修复

分支：`fix/android-syncstate`（base `40dc17f`）
验证：`:app:compileDebugKotlin` + `:app:testDebugUnitTest` 通过（764 个 JVM 单测，0 失败）。

## 1. 结论

**Android 有同款「记录同步状态」UI（书库卡片角标），但没有 iOS 的「默认 notSynced」显示。**
Android 的状态表 `_ui` 是 `Map<bookId, RecordSyncUi>`，**没有条目 = 不画图标**，所以「从未同步过」
的书不会像 iOS 那样默认显示未同步。

不过查证中发现同类缺口确实存在，只是触发路径不同：

1. `pullRecords` 只给本轮**真正读到远端记录**的书发布状态；指纹未变（`modified <= baseline + 2s`）、
   服务器无记录、本机有 pending/在途队列的书一律 `Skip`，**不改 `_ui`**。因此任何遗留的
   `NOT_SYNCED` 会在这本书被跳过时永久留在卡片上——同步已经完成，图标却消失不掉。
2. 更直接的一条：`seed()` 是**异步整表覆盖**（`_ui.update { seeded }`）。它按磁盘快照扫描几百本书
   期间，`pushAllPending` / `retryPending` 可能已经把某本书推完并发布了 `UP_TO_DATE`；后到的
   seed 会用旧快照把它覆盖回 `NOT_SYNCED`。之后 pull 又因指纹未变跳过这本书，状态再也不会被纠正。
   这就是「同步完成后仍显示未同步」的 Android 形态。
3. `pullRecords` 的 `PullReadResult.Failed` 只累加 `failed` 计数，不发布状态：远端读取失败的书会
   沿用之前的旧状态（可能是未同步，也可能是空白），不反映真实错误。

以上三条已修（见 §3），并用 6 个链路单测锁住（见 §4）。

## 2. 查证证据（修复前）

### 2.1 Android 的状态 UI 确实存在，但「无条目」是隐藏而不是未同步

| 位置 | 事实 |
| --- | --- |
| `ui/screens/LibraryScreen.kt:163` | `val syncUi by library.recordSync.collectAsState()` |
| `ui/screens/LibraryScreen.kt:617` | `val syncState = syncUi[book.id]?.state`（缺省 null） |
| `ui/screens/LibraryScreen.kt:986` / `:1063` | 列表行 / 网格卡片渲染 `SyncStatusBadge(syncState, …)` |
| `ui/components/RecordSyncDialogs.kt:76-82` | `syncBadgeIcon(null) = null`；`UP_TO_DATE` / `NOT_SYNCABLE` 也不画。只有 `NOT_SYNCED` / `PENDING` / `IN_PROGRESS` / `CONFLICT` / `FAILED` 有图标 |
| `data/RecordSyncCoordinator.kt:392` | `stateOf(bookId) = _ui.value[bookId]`，缺失返回 null |

也就是说：iOS 的 `state(for:)` 默认 `.notSynced`（`ios-syncstate/Bookself/Services/ReaderSyncCoordinator.swift:613`）
在 Android 的**书库 UI 上没有对应物**。

`services/SidecarStore.kt:967-969` 的 `BookRecordSyncer.status()` 确实有 iOS 同款默认
（`states[key] ?: pending ? PENDING : NOT_SYNCED`），但全仓只有单测调用它，UI 不消费；不是本次
用户可见路径（保留原样，避免影响同步器 API）。

### 2.2 真正的缺口（pull 跳过 / seed 覆盖 / 失败不发布）

- `data/RecordSyncCoordinator.kt:1020` `pullRecords`：循环内只有 `Got` 分支会 `publish`
  （`needsPush` → `NOT_SYNCED`，否则 `UP_TO_DATE`）；`Skip`（pending/队列、指纹未变、远端无记录、
  基线更新）与 `Failed` 分支都不动 `_ui`。
- `data/RecordSyncCoordinator.kt:1310` `seed`：`_ui.update { seeded }` 整表替换；没有「发布序号」概念，
  无法判断当前条目是否比快照新。
- 触发链路（真实场景）：`LibraryRepository.performFullSync` 第 1 步 `refreshRemoteLibrary()` 内
  `syncQueue.seed(...)`（`LibraryRepository.kt:880`）→ 随后 `pushAllPending`（`:1044`）→
  `pullRecords`（`:1058`）。seed 的磁盘扫描（每本 `readPending` + `readMirror` + `readBaseline`）
  与推送的状态发布并发；seed 后到时把刚推完的 `UP_TO_DATE` 覆盖回 `NOT_SYNCED`，pull 又因
  指纹未变跳过该书（`RecordSyncCoordinator.kt:1065-1067`），状态无法自愈。

## 3. 修复内容

### 3.1 `pullRecords` 结束前做状态对账（`RecordSyncCoordinator.kt:1212` 调用，`:1246` 实现）

`reconcilePullStates(namespace, books, failedBookIds, unconfirmedBookIds, meta)` 在 pull 循环结束后，
对**本次扫描到的每本书**按磁盘证据重新计算并发布状态（`Dispatchers.IO` 上读文件）：

| 证据 | 状态 |
| --- | --- |
| 本机有 `pending` 或在途写队列（`queued`） | `NOT_SYNCED`（已是 `PENDING` 则保留「待重试」语义） |
| 本轮远端读取失败（`PullReadResult.Failed`） | `FAILED`（原因「拉取服务器记录失败，稍后重试」） |
| 镜像与基线内容一致（`mirrorNeedsPush == false`），或本机无镜像但基线在 | `UP_TO_DATE` |
| 镜像比基线多出内容（`mirrorNeedsPush == true`） | `NOT_SYNCED`（原因「有尚未推送的本机进度」） |
| 镜像与基线都不存在 | 移除条目 → UI 不画图标 |

「内容一致」用的就是同步器同一口径：`BookRecordSyncPlanner.bodyDiffers`（progress/page/locator +
书签/笔记/标注集合，**忽略 updatedAt / deviceName** 这类元数据）。对指纹未变的书不重新读远端是
刻意的：指纹未变意味着**基线就是服务器那份**，拿 `mirror` 对 `baseline` 即可判定
「本地 vs 服务器一致 / 本地新」，不需要再逐本付 SMB 读成本。

安全边界：

- `CONFLICT`（用户还没选）与 `IN_PROGRESS`（同步器在跑）不覆盖；`Unconfirmed`（镜像/pending 写入
  未确认）已在循环里发布了带具体原因的 `NOT_SYNCED`，对账也跳过它，避免把「写失败」误判成已同步。
- 上一轮是 `FAILED` 且本机镜像、基线都读不到（元数据损坏）时保留 `FAILED`，不清成「无记录」。
- 命名空间在循环中切换（`namespaceOf() != namespace`）时立即停止，避免把状态写到新服务器名下。

### 3.2 `seed()` 不再覆盖更新的状态发布（`RecordSyncCoordinator.kt:151-164`、`:1310`、`:1675`）

- 新增 `stateSeq: AtomicLong` + `stateRevs: ConcurrentHashMap<String, Long>`；每次 `publish(bookId, ui)`
  先分配序号再写 `_ui`。
- `seed()` 在扫描开始时记下 `startRev`，应用快照时只覆盖**序号 ≤ startRev** 的条目；扫描期间新发布的
  `UP_TO_DATE` / `IN_PROGRESS` 优先保留（`seeded + keepNewer`，`keepNewer` 胜出）。
- 仍保留 seed 的清理职责：不在当前书单（`liveIds`）里的条目会被丢弃（切换服务器/目录后不残留图标）。
- 用 `ConcurrentHashMap` 而不是 `synchronized(guard)`：seed 在 `_ui.update` 的 lambda 里读序号，
  若也拿 `guard` 会形成「StateFlow 锁 → guard」与「guard → StateFlow 锁」的反向锁序。

### 3.3 UI 刷新

无需新增机制：`_ui` 是 `MutableStateFlow`，`LibraryScreen.kt:163` 用 `collectAsState()` 收集；
`pullRecords` 结束前的对账 `publish`/`_ui.update` 直接触发 Compose 重组。对账在 `pullRecords`
返回前完成，调用方（`fullSync` 的报告 / 被动同步）看到的状态与磁盘一致。

### 3.4 关于「持久化」

Android 的「已同步」不单独落盘：重启后 `_ui` 为空（本来就不画图标），`seed()` 会按
`mirror` / `baseline` / `pending` 重新推导问题状态。磁盘上的 `baseline` 与 `pending` 就是持久证据，
新增一份状态文件只会引入第二套真相。故本次只保证「同步结束时内存状态与磁盘证据一致」，
不新增持久化格式。

## 4. 单测（`RecordSyncCoordinatorChainTest`）

新增 6 个真实链路用例（`app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt`）：

| 用例 | 断言 |
| --- | --- |
| `pullRecords_unchangedFingerprintPublishesUpToDateWhenConsistent` | 指纹未变、镜像==基线 → `UP_TO_DATE`，且 `remote.loads == 0` |
| `pullRecords_clearsStaleNotSyncedOnceBaselineMatchesMirror` | 先 `seed()` 标 `NOT_SYNCED`，模拟推送已推进基线 → pull 跳过后对账为 `UP_TO_DATE` |
| `pullRecords_unchangedFingerprintKeepsNotSyncedForUnpushedLocalChanges` | 镜像比基线新、指纹未变 → `NOT_SYNCED` 且带 reason |
| `pullRecords_remoteReadFailurePublishesFailedState` | 远端 `loadRecord` 抛 IO → `pull.failed == 1` 且状态 `FAILED` |
| `pullRecords_noRecordAnywhereLeavesNoBadge` | 两边都无记录 → `stateOf == null`（不画图标） |
| `pullRecords_reconcileKeepsConflictSnapshot` | 自动冲突后 pull → `CONFLICT` 与两份记录快照均保留 |

红→绿证据：

- 修复前跑该测试类：`44 tests completed, 4 failed`。当时新增的 5 个用例里失败的正好是 4 个
  （`unchangedFingerprintPublishesUpToDate…`、`clearsStaleNotSynced…`、
  `unchangedFingerprintKeepsNotSynced…`、`remoteReadFailurePublishesFailedState`）；
  「无记录」用例修复前后都通过（现状已正确）。冲突快照用例是修复后补的回归保护，不参与红→绿。
- 修复后：该测试类 `45 tests, 0 failures`；全量 `764 tests, 0 failures, 0 errors`。

## 5. 验证命令

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk   # 本机 local.properties 未入库，构建需要
cd /Users/leo/Desktop/.bookself-wt/android-syncstate
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`；`app/build/test-results/testDebugUnitTest/` 共 94 个 XML、764 tests、
0 failures、0 errors、1 skipped。

未跑模拟器：任务要求不使用 emulator-5554（被 PDF 代理占用）。UI 刷新链路由
`StateFlow → collectAsState()` 的既有接线保证，并有上述 JVM 用例覆盖状态内容。

## 6. 改动文件

| 文件 | 改动 |
| --- | --- |
| `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt` | 新增 `reconcilePullStates`、pull 结束对账调用、失败/未确认书 id 跟踪、`seed` 发布序号保护 |
| `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt` | 新增 6 个同步状态对账用例 |

## 7. 限制 / 未做

- 未改 `BookRecordSyncer.status()` 的默认 `NOT_SYNCED`：它是同步器内部 API，当前 UI 不消费；
  真要给它加默认值语义需要单独的调用方梳理，不属于本次用户可见问题。
- `pullRecords` 在「列目录失败」时仍直接返回、不对账：此时没有任何服务器证据，保留现有状态更诚实；
  若后续要覆盖该场景，可只做「本地一致 → 已同步」的弱对账。
- iOS 侧同款问题不在本分支处理（`ios-syncstate` 由另一条线修复）。
