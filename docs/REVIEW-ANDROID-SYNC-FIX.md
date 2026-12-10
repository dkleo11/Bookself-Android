# Android 同步 P0-1 / P1-1 / P1-2 修复只读审查

审查日期：2026-12-10 16:25（CST）
审查对象：`docs/AGENT-ANDROID-SYNC-FIX-REPORT.md` 及工作区中的
`RecordSyncCoordinator.kt`、`SidecarStore.kt`、`SmbClient.kt`、
`LibraryRepository.kt`、`ReaderScreen.kt`（sync hunk）、
`RecordSyncCoreTest.kt`、`RecordSyncCoordinatorTest.kt`、`ReadingPlanSyncTest.kt`。
约束：只读；未改源码/测试/既有报告；未 commit；未启停模拟器、未使用 adb。
验证：`JAVA_HOME=$(cat ~/.android-java-home-x64) ./gradlew :app:testDebugUnitTest --rerun-tasks`
（16:11 CST，BUILD SUCCESSFUL 42s）。

---

## 结论

| 项 | 结论 | 说明 |
|---|---|---|
| P0-1 | **主路径已修，但未完全修好** | `pullRecords` 成功后会写 mirror；普通「pull 0.90→开书」不再回推。但 planner 的旧镜像保护只在 `remote == base` 时生效；远端只改了集合（书签/笔记/墓碑）时，旧 mirror 的标量仍会 `Push`。`pullRecords` 也仅按时间戳决定是否覆盖 mirror，同一秒/跨设备时钟偏差会保留旧 mirror，随后回推。 |
| P1-1 | **机制已落地，但确认语义与测试有缺口** | `pushAllPending` / `seed` 已扫描 `mirror != baseline`；flush 已通过每书 `Channel` 打断 1.2s 防抖。退出仍不写 pending、远端确认仍是异步，只能依赖下一次前台 `pushAllPending` 补推；`pullRecords` 自身不按 mirror 差异跳过；没有 `pushAllPending`/`drain`/flush 的单元测试。 |
| P1-2 | **部分修好** | 临时文件 + rename 原子写、`.bak` 读取回退已实现；但 `.bak` 只在 rename 失败分支刷新（本 NAS 成功路径不更新，实测 .bak 落后约 1.5 小时），没有 iOS 式回读确认/重试，最后 rename 者仍可静默覆盖；`openFile` 申请 DELETE 权限失败时不会走回退。 |
| 测试 | **可复跑，数字一致** | `xml=83 tests=608 failures=0 errors=0 skipped=1`，与报告一致；唯一 skip 为既有 `NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。重点套件：`RecordSyncCoreTest 16/0/0`、`RecordSyncCoordinatorTest 5/0/0`、`ReadingPlanSyncTest 13/0/0`、`LibrarySyncTest 5/0/0`。 |

---

## P0

### P0-1（残留）旧镜像保护只在「远端与基线完全相同」时生效；远端只改集合时仍会把旧进度推回

**位置**
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt:679-684`：
  `remoteChangedFirst = bodyDiffers(remote, base)`；只有 `!remoteChangedFirst &&
  isRecordNewer(base.updatedAt, local.updatedAt)` 才把 `effectiveLocal` 收敛为
  `base`/`mergeRecords(local, base)`。
- `SidecarStore.kt:686-705`：`remoteChangedFirst == true` 时 `effectiveLocal` 仍然是
  `local`。远端只改了集合（`remoteScalarChanged == false`、`localScalarChanged == true`）
  时走 `:701 SyncPlan.Push(localSide)`；`localSide = withScalars(union, effectiveLocal)`
  的标量就是旧 mirror 的进度。
- `SidecarStore.kt:848-852`：执行 Push 时无条件
  `updatedAt = now()`，旧进度以当前时间写回服务器。
- 触发入口：`RecordSyncCoordinator.kt:564`（`pushAllPending` 调到 `syncNow`）、
  `:519`（`prepareOnOpen` 调到 `syncNow`）、`LibraryRepository.kt:989/1003`
  （手动/全量同步先 push 后 pull）。

**可复现证据（用当前编译类直接执行 planner，未改仓库文件）**

```text
base   = { progress: 0.9, page: 90, updatedAt: 2026-01-20 }
remote = base + 另一台设备新增书签 bm-remote（progress 仍 0.9）
local  = { progress: 0.3, page: 30, updatedAt: 2026-01-01 }   // pull 只推进 baseline 后的旧 mirror

BookRecordSyncPlanner.plan(local, remote, base)
  → SyncPlan.Push(progress = 0.3, page = 30)
执行侧随即把 updatedAt 改成 now → 服务器进度静默回退到 0.3。
```

同一测试程序还确认：
- `local` 与 `base` 时间戳相同（ISO-8601 只到秒）且 `remote == base` 时，planner 仍
  返回 `Push(0.3)`（`:680` 的 `isRecordNewer` 是严格大于，同秒不算「基线更新」）；
- `local.updatedAt` 因跨设备时钟偏差看起来比 `base` 新时，planner 仍返回 `Push(0.3)`。

因此报告第 49-50 行「两处互为兜底……planner 也会收敛到服务器版本」不成立：兜底只在
`remote == base` 时成立；远端有任意集合变化，或时间戳相等/偏差，旧标量就会被推回。

### P0-1（残留）`pullRecords` 的 mirror 写入仍不是可靠的不变量

- `RecordSyncCoordinator.kt:638` 先 `writeBaseline(key, remote)`，`:643-647` 才按
  `isRecordNewer(mirror.updatedAt, remote.updatedAt)` 决定是否 `writeMirror`。
  - `writeMirror` 返回 `Boolean`，`:646` 直接丢弃返回值；写失败只打日志。此时 baseline
    已推进、mirror 仍旧，下一次 planner 进入上面的旧标量路径。
  - mirror 因同秒/时钟偏差看起来「更新」时不会覆盖（`:645`），baseline 却推进了；
    随后 `prepareOnOpen`/`pushAllPending` 会把旧 mirror 推回。
- 先 baseline、后 mirror 的顺序本身也存在进程被杀窗口（与报告 P1-1 的杀进程窗口同一类）；
  只要 mirror 写没完成，下一次同步就会拿旧 mirror 对上一个已推进的 baseline。

**回归验证**：普通路径（remote == base）确实已修 —— 我用当前类验证
`plan(0.3@旧, 0.9, 0.9) → UpToDate(0.9)`，与报告 P0 主场景及 `evidence.md` 的三轮实测一致。
问题只在上述边界。

---

## P1

### P1-1 `pushAllPending` / `seed` 已扫描 mirror，但退出确认仍靠下一轮前台补推

**已落地的部分**
- `RecordSyncCoordinator.kt:557-563`：无 pending、无 queued 时，用
  `mirrorDiffersFromBaseline` 扫描 `mirror != baseline`；`:918-928`、`:959-968` 为纯函数
  `mirrorNeedsPush`（空记录不算、缺基线算、忽略时间戳）。
- `RecordSyncCoordinator.kt:689-694`：`seed` 复用同一判定，冷启动图标与补推同口径。
- `RecordSyncCoordinator.kt:428-433`、`:444-468`：每书 `Channel(CONFLATED)`，flush 时
  `trySend`；`drain` 的 `withTimeoutOrNull(DEBOUNCE_MS) { wakeup.receive() }` 可被打断，
  实测证据 `docs/agent-sync-fix/evidence.md` 的 1.0s 也支持这一点。
- 我静态核对了 `ReaderScreen.kt:830-857` 的 ON_STOP/onDispose → `persistRecordNow()`
  → `saveRecordAsync(flush = true)` → `RecordSyncCoordinator.enqueueSave` 全链路。

**缺口**
1. **退出仍不落 pending、也不等待远端确认**。flush 只保证 mirror 落盘；远端写入仍在
   长期 scope 上异步执行。进程被杀时，下一次启动由 `pushAllPending` 扫描补推（逻辑成立），
   但如果下一次启动时服务器不可达，`syncNow` 会走 `BookRecordSyncer.stagePending` 落 pending
   （好）；如果根本不重启，就没有远端副本。这是设计选择，但报告把「退出时服务器已更新」
   当作验收，需要明确它只覆盖进程不被杀的情况。
2. **`pullRecords` 的跳过条件没有 mirror 维度**：`:615-619` 只看 pending/queued。
   `mirror` 比 baseline 新时，`:645-647` 保留 mirror，但 `:658` 仍发布
   `UP_TO_DATE`；书架上会显示「已同步」，实际还有仅镜像的本机进度未推。功能上会被下一轮
   `pushAllPending` 补上，但状态语义不对。
3. **`pushAllPending` 的本地 IO 在调用方线程**：`RecordSyncCoordinator.kt:557-562` 的
   `readPending`/`readMirror`/`readBaseline` 是同步文件 IO。`fullSync` 从设置页主线程
   调用（`SettingsScreen.kt` 的 `rememberCoroutineScope()`），547 本书 × 多份小文件会
   加重原有 P2-1 的主线程 jank；被动循环在 IO scope 上则无此问题。
4. **测试只覆盖纯函数**：`RecordSyncCoordinatorTest.kt:88-103` 只断言 `mirrorNeedsPush`
   的布尔结果；没有构造 `pushAllPending`、`drain`/flush 或 `prepareOnOpen` 的测试。
5. `pushAllPending` 把 `SyncOutcome.Synchronized` 一律计为 `pushed`（`:568-569`），
   但该结果也包含 `wroteRemote=false` 的 UpToDate/Pull；手动同步摘要的「记录推送」可能
   把「只拉了远端」算成推送。

### P1-2 原子写/`.bak` 回退已实现，但备份与并发语义未闭环

**已落地的部分**
- `SmbClient.kt:374-409`：同目录 `*.tmp-<uuid>` → 写完后 `file.rename(target, true)`；
  rename 失败才走 `:401-404` 的「旧目标整份写 `.bak` → 直接覆盖目标」；`finally` 清理临时文件。
- `SidecarStore.kt:467-485`：主文件读取失败/坏 JSON/空文件 → 读 `reading-plan.json.bak`
  再解码；`:540-543` 为纯解码函数。
- `SidecarStore.kt:502-515`：写前重读远端并 `ReadingPlanRecord.merged`（目标 LWW、
  每日每设备 max），再调原子写；字段契约未变。
- 证据 `docs/agent-sync-fix/evidence.md`：本 NAS 上 rename 成功，90 字节半份主文件在启动
  同步后 3 秒恢复为 784 字节有效 JSON，无 `.tmp-*` 残留。

**缺口**
1. **`.bak` 只在 rename 失败分支刷新**。本 NAS 的 rename 成功路径从不写 `.bak`；
   `evidence.md:82` 也显示 `.bak` mtime 14:04 而主文件 15:33。若主文件之后被外部写坏
   （旧客户端、服务器端故障），回退到的是很旧的计划，期间其他设备的 days 可能丢失。
   iOS `SidecarStore.swift:1087-1090` 是每次写前都刷新 `.bak`，Android 与它并不等价。
2. **没有回读确认/重试**。`SidecarStore.kt:509-515` 读一次 → merge → 一次 rename；
   在读取和 rename 之间另一台设备写入的 `goalUpdatedAt`/days 仍会被静默覆盖。报告第 168-172
   行已承认「最后 rename 的一方仍可能覆盖」，但 iOS 的 `performReadingPlanWrite` 有
   `.bak` + 回读 + 最多 3 次重读重合并（`SidecarStore.swift:1072-1109`）；Android 没有。
3. **`writeFileAtomically` 的降级分支不覆盖 openFile 失败**：`:385-390` 申请
   `GENERIC_WRITE + DELETE`；如果服务器拒绝 DELETE 权限，`openFile` 直接抛出，根本到不了
   `:398` 的 fallback。文档声称「句柄没有 DELETE 权限时退化」，与实现不符。
4. **读取回退可能使用过期 `.bak`**：`:467-485` 对任何主文件读异常都回退 `.bak`，
   而 `.bak` 可能很旧（见 1）。这会把「暂时不可读」变成「用旧计划合并并写回」，
   与原审查 P1-2 想避免的 `goalUpdatedAt` 回退是同一类风险。
5. 测试 `ReadingPlanSyncTest.kt:212-230` 只验证 `decodeReadingPlan`；没有 fake SMB 去验证
   `SidecarStore.loadReadingPlan` 的 `.bak` 回退，也没有验证 `SmbClient.writeFileAtomically`
   的 rename/降级路径。

---

## P2

1. **测试覆盖缺口（关键）**：`RecordSyncCoreTest.kt:166-230` 的三个新用例是
   planner/syncer 级等价状态，不是「真实 `pullRecords` → `prepareOnOpen`」；
   `RecordSyncCoordinatorTest.kt:88-103` 只测 `mirrorNeedsPush` 纯函数；
   `ReadingPlanSyncTest.kt:212-230` 只测解码。没有覆盖：
   `pullRecords` 写 mirror、`prepareOnOpen` 的真实调用、`pushAllPending` 扫描、
   `drain`/flush 打断、`writeFileAtomically`、`loadReadingPlan` 的 `.bak` 回退。
   因此报告里「测试」小节不能证明这些机制本身。
2. **P2-1 加重**：`pushAllPending` 每本书在调用方线程做 `readPending`/`readMirror`/
   `readBaseline`（`RecordSyncCoordinator.kt:557-562`）；`fullSync` 由设置页 Main scope
   直接 `launch`（`SettingsScreen.kt:130`、`:503`/`:667` 的调用链）。547 本书时是额外的
   主线程文件 IO，低端/e-ink 设备上会放大原有 P2-1 的 jank。
3. **状态语义**：`pullRecords` 保留较新 mirror 时仍发布 `BookSyncState.UP_TO_DATE`
   （`RecordSyncCoordinator.kt:645-659`），但本机仍有未推的进度；应保持
   `NOT_SYNCED` 或 `PENDING` 语义。
4. **时间戳相等/时钟偏差**：`SidecarStore.kt:680` 用严格的 `isRecordNewer`，同秒
   `base.updatedAt == local.updatedAt` 与跨设备时钟偏差都不进入旧镜像保护（用当前类实测
   仍 `Push(0.3)`）。这和 P0 残留同根：方案依赖各设备时钟一致，而没有 iOS 的
   server-stamp/fingerprint（原审查 P2-8）。
5. **`pullRecords` 覆盖 mirror 不合并本地集合**：`RecordSyncCoordinator.kt:645-646`
   直接用远端整条覆盖 mirror；本机 mirror 独有的书签/笔记/墓碑若尚未进入 pending/queued，
   会被丢掉。正常顺序（先 `pushAllPending` 再 `pullRecords`）通常能先推上去，但这不是
   结构性保证，尤其 `pullRecords` 也允许被单独调用。
6. **自动冲突图标在 seed 后降为 PENDING / 每轮刷新 pending**：`handle` 自动冲突写
   `PendingEdit(stagedAt = now)`（`RecordSyncCoordinator.kt:791-808`），而 `seed`
   只按 pending 重建 `PENDING`（`:685-687`）。`refreshRemoteLibrary` 每次都会 `seed`
   （`LibraryRepository.kt:846`），所以 CONFLICT 图标在一次刷新/重启后会变成「待重试」。
   另外 `pushAllPending` 每 3 分钟会对这些 pending 再跑一次 `syncNow`，重新写 pending，
   stagedAt 持续前移（不丢数据，但有无谓 SMB 往返，且把「冲突时刻」不断刷新）。
7. **`writeFileAtomically` 的 DELETE 权限降级缺陷**（见 P1-2 第 3 条）：
   `SmbClient.kt:385-396` 的 `openFile` 异常没有像 `rename` 失败一样走 `:398` 回退。
8. **手动同步取消仍写「上次同步」**：`LibraryRepository.kt:940-959` 的 `finally` 在
   `CancellationException` 后仍写 `lastSyncAt/lastSummary`；这是原审查 P2-2 的既有问题，
   本次修复没有改变它。`FullSyncReport.summary` 仍不含 `homeSynced` 失败字段
   （`LibrarySync.kt:36-64`）。
9. **`prepareOnOpen` 对任何读过的书都做一次远端读**：`RecordSyncCoordinator.kt:517-519`
   只要 mirror 有 body 就 `syncNow`，与 `ReaderScreen.kt:693` 注释「无改动不打网络」不完全
   一致；这是既有行为，但会让每次打开旧书都打一次 SMB。
10. **`seed` 整表替换 `_ui`**：`RecordSyncCoordinator.kt:697-698`
    `_ui.update { seeded }` 会清掉内存中的 CONFLICT/IN_PROGRESS 状态；在
    `refreshRemoteLibrary` 期间可能与正在进行的同步状态竞争（原有 P2-3/P2-4 一类问题）。

---

## 回归检查

- **手动同步**：`LibraryRepository.kt:964-1019` 的顺序仍是
  `refreshRemoteLibrary → pushAllPending → syncReadingPlanNow → syncHomeIndexNow →
  pullRecords → 收藏夹`；push 先于 pull，P0 主路径的顺序正确。
- **被动同步**：`LibraryRepository.kt:886-903` 同样是
  `pushAllPending → syncReadingPlanNow → syncHomeIndexNow → pullRecords(candidates)`；
  `candidates` 用 home 应用前的 `booksBefore` 快照（`accessibleBooks()`），逻辑正确。
- **冲突图标**：手动 `startSync` 仍只在 `SyncOutcome.Conflict` 时弹面板
  （`LibraryScreen.kt:202-228`）；自动路径写 pending + publish `CONFLICT`
  （`RecordSyncCoordinator.kt:787-822`），本次未破坏；重启/刷新后退化为 PENDING 见 P2-6。
- **墓碑**：`BookRecordSyncPlanner` 的改动只影响 scalar/集合比较与 `effectiveLocal`，
  `mergeRecords`、`mergeDeletions`、`applyingDeletions` 未改；`RecordDeleteTombstoneTest`
  6/0/0、`RecordDeletionMergeTest` 9/0/0 通过。
- **ReaderScreen sync hunk**：退出/后台 flush 与阅读时长结算仍在
  `ReaderScreen.kt:818-857`；本次报告未改该文件，行为与既有接线一致。

## 测试复跑

```
JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home
ANDROID_HOME=/Users/leo/Library/Android/sdk
./gradlew :app:testDebugUnitTest --rerun-tasks
```

结果：`BUILD SUCCESSFUL in 42s`；JUnit XML `xml=83 tests=608 failures=0 errors=0 skipped=1`
（最新 mtime 2026-12-10 16:11:54）。唯一 skip 为 `NasInteropTest.readIosRecordAndWriteBackOverSmb`。
报告数字 608/0/0/1 可复跑。未启动/重启模拟器，未调用 adb。

## 建议修复顺序

1. planner：当 `base` 比 `local` 新（或相等）时，不论远端是否只改集合，标量一律以 `base`
   为准；集合仍用 `mergeRecords` 保留本机独有项。或引入 iOS 的 server-stamp/fingerprint，
   不要只靠设备 `updatedAt` 判断 mirror 新旧。
2. `pullRecords`：先写 mirror 再推进 baseline；`writeMirror` 失败时不推进 baseline 或保留
   「未同步」标记；不要用「mirror 时间戳更新」作为唯一保留条件。
3. P1-1：补 `pushAllPending`/`drain` flush 的 JVM 测试（把纯决策与真实接线分开），
   并让 `pullRecords` 在本机 mirror 仍有差异时发布 `NOT_SYNCED` 而非 `UP_TO_DATE`。
4. P1-2：每次成功写前刷新 `.bak`（与 iOS 一致），或至少加回读确认 + 最多 3 次
   重读重合并；`openFile` 的 DELETE 失败走 fallback；补 fake SMB 的 `loadReadingPlan`
   `.bak` 回退测试。
5. P2：把 `pushAllPending` 的 mirror 扫描移到 IO、修正「记录推送」计数、消除
   `seed` 对内存 CONFLICT 的覆盖，并明确手动同步取消不写「上次同步」。
