# Android 同步 UI 审查修复第二轮（P1-1 / P2-2 / P2-1 / P2-3 / P2-5）

依据：`docs/REVIEW-android-sync-ui-1.1.2.md`（审查分支 `review/android-sync-ui` HEAD `dd6884b`）。
本 worktree：`/Users/leo/Desktop/.bookself-wt/android-sync-gaps2`，分支 `fix/android-sync-gaps2`，基线 `47d810a`。
范围：只修审查清单中的 P1、P2-2(a)、P2-1(b)、P2-3(c)、P2-5(d)；`ui/` 里 reader 裸读 `isFinished` 的 4 处（P2-4）按要求本次不修。

验证环境：`JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`，`ANDROID_HOME=$HOME/Library/Android/sdk`，`GRADLE_OPTS` 与 `-Dorg.gradle.jvmargs` 均为 `-Xmx2g -XX:ReservedCodeCacheSize=64M`。

## P1-1（必修）`toggleFinished` 按裸 `isFinished` 分支导致点击与文案相反

- **文件:行**：
  - `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:640-646`（`toggleFinished`）
  - `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:2435-2437`（新增纯函数 `toggledFinishedBookState`）
  - `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:715-724`（`markFinished` 幂等判断）
  - `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:2393-2396`（`finishedBookState` 幂等判断）
- **改法**：
  - 新增纯状态迁移 `toggledFinishedBookState(book, stamp)`：`book.isFinishedResolved` 为真走 `cancelFinishedBookState`，否则走 `finishedBookState`；`toggleFinished` 直接委托它，不再按裸 `existing.isFinished` 分支。`progress = 1.0 && isFinished = false` 的旧数据点一次即取消，保留 `progressBeforeFinish` 并从该快照恢复进度（0.42 示例恢复 0.42；无快照仍按既有兜底回 0）。
  - `markFinished` / `finishedBookState` 的幂等判断改读 `isFinishedResolved`，但**保留显式 `previousProgress` 通道**：阅读器末页自动完成会先 `markOpened(1.0)` 再调用（此时 resolved 已为真），必须继续写完成状态与 0.42 快照。首版改法无条件按 resolved 早退时，既有测试 `FinishedBadgeTest.autoFinishCanUsePreviousPageProgressExplicitly` 暴露 NPE，已改为 `isFinished || (previousProgress == null && isFinishedResolved)`。
- **新增测试**：`app/src/test/java/com/leo/bookself/data/ToggleFinishedStateTest.kt`（5 条）：
  - `legacyHundredPercentUnfinishedTogglesToUnreadInOneClick`：100% + false + `lastOpened` + 快照 0.42，一次 toggle 后 `isFinished=false`、`progress=0.42`、`progressBeforeFinish=null`、时间戳写入、显示 `42%`；
  - `legacyHundredPercentWithoutSnapshotRestoresToStart`：无快照兜底 0；
  - `resolvedHundredPercentIsIdempotentInFinishedBookState`：无 `previousProgress` 时幂等返回同对象，显式 `previousProgress=0.42` 仍落完成与快照；
  - `placeholderHundredPercentStillMarksFinished`：0 页且从未打开的占位 100% 仍可标记已读完；
  - `toggleFinishedUsesResolvedStateMachine`：源码接线断言（委托、禁止裸 `existing.isFinished`、两处幂等读 `isFinishedResolved`）。
- **变异（改回旧实现：`toggleFinished` 裸分支 + `toggledFinishedBookState` 读 `isFinished` + `markFinished`/`finishedBookState` 裸判断）**：
  - 定向 `ToggleFinishedStateTest`：5 tests，**4 红**：
    - `legacyHundredPercentUnfinishedTogglesToUnreadInOneClick`：`java.lang.AssertionError: 点一次就必须取消已读完，不能仍执行标记已读完`
    - `legacyHundredPercentWithoutSnapshotRestoresToStart`：`java.lang.AssertionError: 没有合法快照也必须取消已读完`
    - `resolvedHundredPercentIsIdempotentInFinishedBookState`：`java.lang.AssertionError: 已按已读完归类的书不得再写 isFinished/清快照 expected same:<Book(... progress=1.0 ...)>`
    - `toggleFinishedUsesResolvedStateMachine`：`java.lang.AssertionError: toggleFinished 必须委托 toggledFinishedBookState（与 UI 同口径）`
  - 改回后上述 6 个相关测试类（`ToggleFinishedStateTest` / `SyncGaps2FixTest` / `FinishedBadgeTest` / `MarkFinishedTest` / `SyncUiFixTest` / `RereadFinishedTest`）定向 **74 tests / 0 failures / 0 errors** 全绿。

## P2-2 (a) `fullSync` 解锁放到最外层 `finally`

- **文件:行**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:1468-1482`（`fullSync` 外层 `try/finally` 解锁）、`:1484-1508`（`runFullSyncLocked`，把 `_syncStatus.update { running = true }` 纳入 try，状态/prefs 落盘在内层 finally）。
- **改法**：`fullSync` 拿到 `tryLock` 后只做 `try { runFullSyncLocked(report) } finally { syncRunMutex.unlock() }`；`running = true` 与收尾落盘移入 `runFullSyncLocked`。即使状态更新 / `prefs.edit().apply()` 抛异常，外层 finally 仍解锁，不再永久卡在「正在同步，请稍候」。
- **新增测试**：`app/src/test/java/com/leo/bookself/ui/SyncGaps2FixTest.kt:37-64` `fullSyncReleasesMutexInOutermostFinally`（断言外层 finally 解锁、内层 `editor.apply()` 后无 unlock、`running=true` 在 try 内）。
- **变异（恢复旧结构：`running=true` 在 try 外、unlock 回到内层 finally 末尾）**：**1 红**：
  - `fullSyncReleasesMutexInOutermostFinally`：`java.lang.AssertionError: unlock 必须包在最外层 finally 里（runFullSyncLocked 之后）`

## P2-1 (b) `runPassiveSync` 与 `fullSync` 共用 `syncRunMutex`

- **文件:行**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:1405-1441`（`runPassiveSync` 入口 `syncRunMutex.tryLock()`，拿不到复位 `passiveRunning` 后让出；`finally` 内层 `try/finally` 保证 `_syncStatus` / `passiveRunning` / unlock 都执行）。
- **改法**：去掉只看 `_syncStatus.value.running` 的竞态窗口，被动同步也取同一把闸门；与 `fullSync` 的 `tryLock` 互斥（全量在跑→被动跳过本轮，被动在跑→全量返回「正在同步，请稍候」）。
- **新增测试**：`SyncGaps2FixTest.kt:66-87` `runPassiveSyncSharesSyncRunMutexWithFullSync`。
- **变异（恢复旧逻辑：只读 `_syncStatus.value.running`、不拿/不放 `syncRunMutex`）**：**1 红**：
  - `runPassiveSyncSharesSyncRunMutexWithFullSync`：`java.lang.AssertionError: runPassiveSync 必须以 tryLock 获取同一把 syncRunMutex，拿不到则让出`

## P2-3 (c) `startRefreshRemoteLibrary` 重抛取消异常 + 去重

- **文件:行**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:207`（`remoteRefreshInFlight` 原子标记）、`:1243-1264`（入口 `compareAndSet` 去重；`ensureContainer` 用 `try/catch CancellationException { throw e } catch (_: Exception) {}` 替换 `runCatching`；`finally` 复位标记）。
- **改法**：已在刷新/排队时直接忽略新请求不重入；`CancellationException` 原样重抛，其它异常继续尽力忽略；协程结束（含取消/异常）复位去重标记。
- **新增测试**：`SyncGaps2FixTest.kt:89-115` `startRefreshRemoteLibraryRethrowsCancellationAndDeduplicates`。
- **变异（恢复旧实现：`runCatching` 无去重标记）**：**1 红**：
  - `startRefreshRemoteLibraryRethrowsCancellationAndDeduplicates`：`java.lang.AssertionError: startRefreshRemoteLibrary 不得再用 runCatching 吞掉 CancellationException`

## P2-5 (d) HomeScreen / App 页面级刷新迁到仓库 scope

- **文件:行**：
  - `app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt:136`：`library.refreshRemoteLibrary()` → `library.startRefreshRemoteLibrary()`
  - `app/src/main/java/com/leo/bookself/App.kt:201`：`scope.launch { repository.refreshRemoteLibrary() }` → `repository.startRefreshRemoteLibrary()`，并删除已无用的 `rememberCoroutineScope` / `kotlinx.coroutines.launch` 导入与 `scope` 变量。
- **新增测试**：`SyncGaps2FixTest.kt:117-131` `pageLevelRefreshRunsOnRepositoryScope`（两个文件都不得出现裸 `.refreshRemoteLibrary()`，必须调用 `startRefreshRemoteLibrary()`）。
- **变异（两个文件都改回页面级调用）**：**1 红**（循环首个文件即失败）：
  - `pageLevelRefreshRunsOnRepositoryScope`：`java.lang.AssertionError: ui/screens/HomeScreen.kt 不得再在页面 scope / LaunchedEffect 直接调用 suspend refreshRemoteLibrary()`

> 说明：P1 与 P2(a)-(d) 曾同时改回旧实现做一次合并回退变异，新增 9 条测试 **8 红**（P1 4、P2 每项 1，唯一通过的是占位 100% 仍可标记完成的 `placeholderHundredPercentStillMarksFinished`）；之后调整 P1 幂等条件（保留显式 `previousProgress`）又单独复跑 P1 变异，仍为 4 红，结果同上。

## 全量验证

命令：

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks \
  -Dorg.gradle.jvmargs="-Xmx2g -XX:ReservedCodeCacheSize=64M"
```

- `BUILD SUCCESSFUL in 2m 41s`（41 actionable tasks: 41 executed）；产出 `app/build/outputs/apk/debug/app-debug.apk`（43,158,032 bytes）。
- 解析 `app/build/test-results/testDebugUnitTest/*.xml`：**113 XML / 981 tests / 0 failures / 0 errors / 1 skipped**（基线 972 + 新增 9：`ToggleFinishedStateTest` 5 + `SyncGaps2FixTest` 4）。
- 无 `hs_err_pid*.log`；未启动 / kill 模拟器；未 push。

## 未测项 / 限制

- 所有新增测试均为 JVM 单测 + 源码接线断言；仓库无 Robolectric / Android 测试环境，`fullSync` / `runPassiveSync` 的锁竞争、`startRefreshRemoteLibrary` 的去重与取消重抛、页面刷新 scope 均未在真实 App / 模拟器 / SMB NAS 上做端到端验证。
- P1 的动作验证通过纯状态迁移函数 `toggledFinishedBookState` + `toggleFinished` 接线断言完成，未直接构造 `LibraryRepository` 实例调用 `toggleFinished`（构造函数依赖 Android `Context`）。
- `ui/` 里 reader 裸读 `isFinished` 的 4 处（P2-4：`ReaderScreen.kt`、`PdfReaderScreen.kt`、`ReaderSession.kt`）按要求本次不修。
- `ensureContainerFor` 的配置快照过期比对（审查 P2-3 第 2 点）未处理，仅按任务清单做了重抛与去重。
