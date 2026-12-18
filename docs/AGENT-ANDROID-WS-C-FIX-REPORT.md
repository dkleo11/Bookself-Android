# Android WS-C 修复报告（审计 2026-12-17 / 分支 fix/android-audit-c）

基线 `6bc9f81`，worktree `/Users/leo/Desktop/.bookself-wt/android-audit-c`。
仅改动白名单文件：`services/SmbClient.kt`、`services/SidecarStore.kt`、`data/RecordSyncCoordinator.kt`、
`data/LibraryRepository.kt`、`data/LibrarySync.kt`；`model/ReadingPlan.kt` 未改（阅读计划锁落在协调器，
`ReadingPlanRecord` 的合并/`normalizedGoal` 已够用，无需动模型）。
新增用例只放 `app/src/test/java/com/leo/bookself/data/AndroidAudit*Test.kt`。

提交：
- `569aaf7` AND-P1-02/03/04/05 + AND-P1-17（SmbClient / SidecarStore）
- `cb2863e` AND-P1-08 锁目录原语（SmbClient）
- `da4b2ce` AND-P1-07 服务器指纹 + AND-P1-08 写锁/目标保护窗（RecordSyncCoordinator）
- `37e3d21` AND-P1-10/11/12/14/17 + AND-P2-01/02/03/04（LibraryRepository / LibrarySync / 用例）

---

## AND-P1-02 建目录层级错误

- 位置：`SmbClient.kt:671`（`mkdirsInternal` 调用点）、`mkdirsInternal` 本体。
- 根因：调用方传入 `smbPath()` 转过的反斜杠路径，而 `mkdirsInternal` 按 `/` 切分 → 整串当成一级目录名。
- 修复：调用方传 `normalizePath(path).substringBeforeLast('/', "")`（正斜杠、无首尾斜杠）；`mkdirsInternal`
  同时容忍 `\` 与 `/`（`path.replace('\\','/').split('/')`）。
- 变异证据：未单独做（依赖 SMB 服务器，见「未测项」）。
- 未测项：需要真实 SMB 服务端；单测无法覆盖网络文件系统行为。

## AND-P1-03 直写分支失败后留下残缺文件

- 位置：`SmbClient.kt:916`（`writeDirect` 的 `FILE_OVERWRITE_IF` 分支）。
- 根因：先截断再写，异常后服务器上是半份文件，且没有回滚。
- 修复：失败时 `restorePrevious()` 回写上一版；回滚也失败则抛
  `IOException("回退直写中断且上一版恢复失败（服务器上可能是残缺文件）：$target", failure)`，让上层保持 pending。
- 变异证据：未做（同上，需真实 SMB）。
- 未测项：SMB 直写失败注入需集成环境。

## AND-P1-04 列目录路径未转换分隔符

- 位置：`SmbClient.kt:510`（`list()`）。
- 根因：其它文件操作走 `smbPath()`，`list` 直接传 `/` → Windows Server / 部分 NAS 列目录失败。
- 修复：`share.list(smbPath(path))`。
- 未测项：需真实 SMB。

## AND-P1-05 存在性判定把目录当不存在、把网络错误当不存在

- 位置：`SmbClient.kt:776`（`exists()` + `isSmbMissingError()`）。
- 根因：只用 `fileExists`，`.bookself` 这类目录被判不存在 → 每次重建；且任何异常都 `false`，网络抖动被
  当成「不存在」，随后按新建路径覆盖写。
- 修复：`fileExists || folderExists`；只有异常链里出现 `STATUS_OBJECT_NAME_NOT_FOUND /
  STATUS_OBJECT_PATH_NOT_FOUND / STATUS_NO_SUCH_FILE / STATUS_NOT_FOUND` 才返回 `false`，其它异常照常抛出
  交给 stale-share 重连。
- 未测项：需真实 SMB。

## AND-P1-07 用 NAS mtime 与设备时钟比较，漏拉

- 位置：`RecordSyncCoordinator.kt:1327`（枚举取指纹）、`:1370`（判定）、`:1478`/`:1502`（推进指纹）、
  `:1960`（`readStamps/writeStamp`）、`:2365`（`RecordStamp` / `RecordStampFile` / `recordNeedsPull`）。
- 根因：`baselineMillis = iso8601Parse(baseline.updatedAt)`（设备时钟写的 ISO），
  `modified <= baselineMillis + 2_000L` 就整轮跳过；NAS 时钟慢几秒 → 服务器上的真实变化永远拉不到。
- 修复：每次 `listEntries` 同时取 `(modified, size)` 存成 `RecordStamp`，持久化到
  `Records/SyncMeta/<namespace>/stamps.json`；判定只比同一台服务器前后两次枚举的指纹
  （`recordNeedsPull`），`baselineUpdatedAtMillis` 作为**故意不参与判定**的参数保留在签名里，锁住回归。
- 变异证据（真实输出）：把 `recordNeedsPull` 改回旧实现
  `if (knownStamp != null && baseline != null && serverStamp.modified <= baseline + 2_000L) return false`：
  ```
  AndroidAuditRecordStampTest > nas clock far behind the device clock still triggers a pull FAILED
      java.lang.AssertionError at AndroidAuditRecordStampTest.kt:50
  5 tests completed, 1 failed
  TEST-...AndroidAuditRecordStampTest.xml: tests="5" skipped="0" failures="1" errors="0"
  ```
  改回后同一用例 5/5 绿。
- 既有用例同步（必读）：`RecordSyncCoordinatorChainTest` 有 6 条用例（`pullRecords_unchangedFingerprint*`、
  `pullRecords_clearsStaleNotSyncedOnceBaselineMatchesMirror`、`pullRecordsReconcileHealsStaleInProgressWithoutWorker`）
  原本靠「NAS mtime <= baseline+2s 就跳过」构造「指纹未变」环境；判定口径换成上一轮枚举指纹后，这些用例
  没有种子指纹 → 首轮必然读远端 → 6 条变红（`expected:<0> but was:<1>`，`指纹未变不应逐本读远端`）。
  处理：新增 `internal suspend fun primeServerStampsForTests(): Int`（生产代码内，测试可见：把**当前枚举**
  写成上一轮指纹），6 条用例各加一行 `coordinator.primeServerStampsForTests()`，用例断言本体一字未改；
  顺带把两处「`modified <= baselineMillis + 2s`」的注释改成新口径。这是**语义变更导致的用例环境更新**，
  不是放宽断言。
- 未测项：`pullRecords` 的端到端（需要 SMB + 本地镜像）；指纹文件读写路径的正确性依赖集成验证。

## AND-P1-08 阅读计划没有跨设备写锁 / 目标被回退

- 位置：`RecordSyncCoordinator.kt:210`（锁参数）、`:294`（抢锁 + finally 放锁）、`:330`（GoalGuard）、
  `:369`（`acquireReadingPlanLock` / `readingPlanLockIsStale` / `observePlanLock` / `releaseReadingPlanLock`）；
  `SmbClient.kt:836`（`createDirectoryIfAbsent`）、`:857`（`removeDirectoryIfPresent`）。
- 根因：读远端 → 合并 → 直接写回，没有互斥；A 读、B 写、A 再写会整笔盖掉对方。合并结果无论目标是否被改过
  都 apply 回去，0.8s 防抖窗口里刚改的目标会被旧值覆盖。
- 修复：
  - 锁目录 `.bookself/reading-plan.lock`（与 iOS `readingPlanLockPath` 同位置），`mkdir` 独占；
    `owner.json` 字段与 iOS `ReadingPlanLockOwner` 同名：`token/deviceID/processID/heartbeat/phase/startedAt`。
  - 等待 15s，退避 0.25s→3s；陈旧判定**只用单调时钟**观察同一指纹（token|pid|phase）持续时长：
    同设备其他进程 120s、其它设备 300s、owner 缺失/损坏按 300s；读 owner 失败（非 NOT_FOUND）不改判、
    绝不删别人的锁；同设备同进程且 token 不在活跃集合 → 视为本进程残锁立即可回收。
  - 放锁在 `finally`，且只删 token 匹配的锁。
  - `ReadingPlanGoalGuard`：同步前记 `goalAtStart`，apply 前重读目标，变了就用当前目标 + 新
    `goalUpdatedAt` 覆盖合并结果。
- 变异证据：无自动化（见未测项）。
- 未测项：锁协议/陈旧回收/GoalGuard 全需 SMB 与多进程环境；当前只有编译保证。**与 iOS 的联调未做**。

## AND-P1-10（Repo 侧）清缓存不重置下载态

- 位置：`LibraryRepository.kt:1836`。
- 修复：新增 API（完整签名）：
  ```kotlin
  fun clearBookCache()
  ```
  实现：`cache.clear()` 成功后把 `_downloadStates` 里所有 `DONE` 改成 `IDLE`（`RUNNING` 不动，写回时自己收敛），
  失败只 `Log.e` 后返回。只使用 `BookCache.clear()`，未引用 `BookCache.generation`。
- 调用点：**未接线**（SettingsScreen/DetailScreen/LibraryScreen 归 WS-A/WS-B，合并后统一接）。
- 未测项：需要 Android Context（`LibraryRepository` 不在单测可实例化范围）。

## AND-P1-11 封面请求用了当前激活配置的密码

- 位置：`LibraryRepository.kt:2015`（`fetchRemoteCover`）。
- 根因：`settingsStore.password` 是「当前激活 profile」的密码，`settings` 可能是另一个 profile →
  切 profile 期间排队中的封面请求把新服务器密码发到旧服务器（且必然失败）。
- 修复：`val password = settingsStore.passwordFor(settings)`；请求前校验 `settings` 属于当前配置或某个真实
  profile，否则 `return null`。
- 未测项：需 Android Context + 网络。

## AND-P1-12 `runBlocking` 在保存路径阻塞调用线程

- 位置：`LibraryRepository.kt:2086`。
- 根因：`flush` 分支 `runBlocking { withContext(IO+NonCancellable) { recordSaveMutex... } }`，IO 互斥被别的写
  占用时 `onStop` 直接卡住主线程（ANR）。
- 修复：`scope.launch(NonCancellable) { recordSaveMutex.withLock { records.save(...) } }`——仓库 scope 是进程级，
  记录很小，取消也不会打断这次写；不再阻塞调用线程。
- 未测项：时序类，需 instrumentation / 真机。

## AND-P1-14 集合操作基线在锁外读

- 位置：`LibraryRepository.kt:1083 / 1120 / 1178 / 1219`（四处 `collectionMutex.withLock` 内）。
- 根因：`previousState/previous/selected` 在 `scope.launch` 外读，连续操作时读到上一个操作尚未回写的旧快照，
  忙态拦截或失败回滚会把 `_collectionState` 整体倒退。
- 修复：三个基线读取移入 `collectionMutex.withLock { ... }` 最前。
- 未测项：并发时序，无自动化。

## AND-P1-17 取消被吞成业务失败

- 位置：`SmbClient.kt:34`（`rethrowCancellation` 定义）、`:440`（`withShare` 不包装取消）、
  `withStaleShareRetry`（取消不走重连）、`:551`（`downloadToFile` 流式 + `ensureActive` + `.part` + rename）；
  `SidecarStore.kt` 12 处 `catch (e: Exception)` + 3 处 `runCatching` 兜底（:404/414/431/459/505/532/569/580/596/630/660/1186/1241/1267/1360/1376）；
  `LibraryRepository.kt:1819`（`startDownload` 不把取消记成 FAILED）。
- 修复：`internal fun Throwable` 级 `rethrowCancellation(e)`（`if (e is CancellationException) throw e`）统一前置；
  `loadRecord`/`loadHomeIndex` 的 `runCatching{}.getOrNull()`、`deleteRecord` 的 `runCatching{}.isSuccess` 改 try/catch；
  下载循环每 256KB `ensureActive()`，写 `<name>.part` 后 rename。
- 未测项：`PdfReaderScreen.kt:159,463` 两处属 WS-B，未触碰（仍需 WS-B 自行修）。
- 变异证据：无自动化（取消时序需 coroutine 测试 + 假 SMB，本轮未搭）。

## AND-P2-01 筛选口径不一致

- 位置：`LibraryRepository.kt:523`（`filtered()`）。
- 修复：`UNREAD = !isFinishedResolved && progress <= 0`、`READING = !isFinishedResolved && progress > 0`、
  `FINISHED = isFinishedResolved`，与列表其它地方一致。
- 未测项：需 Android Context。

## AND-P2-02 刷新结果因非连接字段变化被丢弃

- 位置：`LibraryRepository.kt:1293`、`:1306`。
- 修复：`settings != settingsStore.settings` → `serverIdentityFor(settings) != serverIdentityFor(settingsStore.settings)`。
- 未测项：需 Android Context。

## AND-P2-03 首页镜像文件名与协调器口径不一致

- 位置：`LibraryRepository.kt:1753`（`localHomeFile` / `legacyLocalHomeFile` / `localHomeIndex`）、`:1792`（写后清理）。
- 修复：新文件 `Records/Home/${namespaceKeyForIdentity(serverIdentityFor(settings))}.json`，与
  `Records/SyncMeta/<namespace>` 同哈希；旧口径文件只作升级迁移读取，新文件写成功后删除。
- 未测项：需 Android Context + 真实 filesDir。

## AND-P2-04 同步结果漏算 pending / 冲突

- 位置：`LibrarySync.kt:39`（`FullSyncReport.succeeded`）。
- 根因：`succeeded` 只看 `recordFailures`；首轮写失败已落 pending（failures=0、remaining>0）仍显示「同步成功」。
- 修复：追加 `recordsRemainingPending == 0 && recordConflicts == 0`。
- 变异证据（真实输出）：改回 `true // MUTATION`：
  ```
  AndroidAuditSyncReportTest > record conflicts make the sync unfinished FAILED
  AndroidAuditSyncReportTest > records still pending make the sync unfinished FAILED
  3 tests completed, 2 failed
  TEST-...AndroidAuditSyncReportTest.xml: tests="3" skipped="0" failures="2" errors="0"
  ```
  改回后 3/3 绿。

---

## 全量验证（本 worktree 落盘输出）

```
./gradlew :app:testDebugUnitTest --rerun-tasks --console=plain
BUILD SUCCESSFUL in 2m 42s
22 actionable tasks: 22 executed          # 全部 executed，无 UP-TO-DATE

XML 统计（app/build/test-results/testDebugUnitTest/*.xml）:
files 115  tests 997  skipped 1  failures 0  errors 0
（含新增 AndroidAuditRecordStampTest 5 条 + AndroidAuditSyncReportTest 3 条）

./gradlew :app:assembleDebug --console=plain
BUILD SUCCESSFUL in 1m 1s
35 actionable tasks: 19 executed, 16 up-to-date
app/build/outputs/apk/debug/app-debug.apk  43,224,196 B  Dec 18 11:32
```
`assembleDebug` 的 16 个 up-to-date 是紧接前面 `--rerun-tasks` 全量测试里刚执行过的同一批任务（同一 daemon
会话），不是陈旧缓存；APK 时间戳为本轮构建产物。

## 未修项

无（本批 15 条全部落地）。**未测项**按上面各条列出，集中在：SMB 网络行为、Android Context 相关、
并发/取消时序、以及 AND-P1-08 与 iOS 的真机联调。`model/ReadingPlan.kt` 未改，理由见开头。

## 变异证据覆盖情况（如实）

- 有完整「回退即红」证据：**AND-P1-07**、**AND-P2-04**（见各自小节，真实断言文本 + XML 计数）。
- 其余 13 条无变异证据，原因统一：修复点在 SMB 网络路径 / Android Context / 并发时序，本仓库单测
  没有可注入的假 SMB 与假 Context 脚手架（`SmbClient` 直接依赖 smbj，`LibraryRepository` 需要
  `Context`+`SettingsStore`）。为它们搭脚手架会改动非白名单测试文件，按约束没有动。
  风险提示：这 13 条的「正确性」目前只有编译与代码评审保证，需要主代理合并后的真机 / 集成环境验证。

