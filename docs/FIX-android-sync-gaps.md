# Android 同步审查遗留修复（P1-1 / P2-1 / P2-2）

依据：`docs/REVIEW-android-sync-fix-1.1.2.md`（审查 HEAD `f764fe0`；本 worktree 基线 `dd6884b`）。
范围：仅修 P1-1、P2-1、P2-2；P2-3 / P2-4 / P2-5 本次不修。

验证环境：`JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`，`ANDROID_HOME=$HOME/Library/Android/sdk`，`GRADLE_OPTS` 与 `-Dorg.gradle.jvmargs` 均为 `-Xmx2g -XX:ReservedCodeCacheSize=64M`。

## P1-1 陈旧 100% home 条目经位置块反杀取消

- **位置**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:2499-2517`（`homeIndexBookAfter` 位置块）。
- **改法**：在位置块内参照 iOS `applyReadingRecord` 的 `staleHundredRecord` 模式并补齐 home 通道（iOS 1.1.2 的 `applyHomeIndex` 本身没有这条守卫）：计算 `staleFinishedEntry = entryFinished && !entryHasNewerState && knownState != Double.NEGATIVE_INFINITY`；陈旧完成条目仍更新 `lastOpened`，但 `incomingProgress` 一律不写入（`if (incomingProgress != null && !staleFinishedEntry)`）。状态块原本就按 `entryHasNewerState` 跳过陈旧完成条目，因此最终保持本机取消后的进度（如 0.42 / 0），不再被写成 1.0，`normalizedFinished` / `progressText` 不会重新显示「已读完」。
- **新增测试**：`app/src/test/java/com/leo/bookself/data/FinishedBadgeTest.kt:1002` `staleSameSecondFinishedHomeEntryWithNewerLastOpenedDoesNotRevertCancel`，覆盖取消后 0.42 与无快照恢复 0 两种本机状态，条目 `lastOpened` 比本机更晚、同秒旧 100% 完成；断言 `isFinished=false`、`progress=0.42/0.0`、`progressText="42%"`、`lastOpened` 前进、状态时间不变。
- **变异（改回 `if (incomingProgress != null)`）**：定向 102 tests，**2 红**（本修复测试 1 红 + 无关计时用例 `concurrentFlushKeepsNewestRecordAndParseableFile` 1 红）：
  - `staleSameSecondFinishedHomeEntryWithNewerLastOpenedDoesNotRevertCancel`：`java.lang.AssertionError: 陈旧完成条目的进度不能覆盖取消后的位置 expected:<0.42> but was:<1.0>`
  - `concurrentFlushKeepsNewestRecordAndParseableFile`：`java.lang.AssertionError: 最终必须是 updatedAt 最大的那一份 expected:<0.8> but was:<0.3>`（并发计时抖动，与本修复无关，恢复后未复现）。
- **恢复后**：定向全绿（102 tests / 0 failures / 0 skipped）。

## P2-1 取消事实 progress=1.0 被完成归一翻回已读完

- **位置**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:2636-2640`（`shelfBookAfterRecord` 完成归一条件）。
- **改法**：条件补 `!record.isCancelFact`（对齐 iOS `LibraryStore.swift:805` 的 `!recordCancelled`）：
  ```kotlin
  if (clamped >= 1.0 && !updated.isFinished && !record.isCancelFact &&
      (knownState == null || (eventAt != null && finishBeatsCancel(eventAt, knownState)))
  )
  ```
- **新增测试**：`app/src/test/java/com/leo/bookself/data/FinishedBadgeTest.kt:1035` `cancelRecordWithFullProgressStaysUnfinished`，输入 `cancelled=true, progress=1.0`，覆盖全新设备（`knownState=null`）与已知更早状态两种场景，断言 `isFinished=false`。
- **变异（去掉 `!record.isCancelFact`）**：定向 102 tests，**1 红**：
  - `cancelRecordWithFullProgressStaysUnfinished`：`java.lang.AssertionError: 取消事实 + progress=1.0 不能被完成归一翻回已读完`
- **恢复后**：定向全绿（102 tests / 0 failures / 0 skipped）。

## P2-2 等 `bookLock` 期间取消残留 IN_PROGRESS

- **位置**：`app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt:611-623`（`drain` 外层 `catch (CancellationException)`）。
- **改法**：在 `drain` 的 `catch (e: CancellationException)` 中检查 `_ui.value[book.id]?.state == BookSyncState.IN_PROGRESS`，是则 `publish(BookSyncState.NOT_SYNCED, reason = "同步被中断，进度已保存在本机，稍后重试")` 后原样 `throw e`。`performAndHandle` 内部取消已发布 `NOT_SYNCED`，此处检查不会重复覆盖；等锁期间取消（`withLock` 在 `lock()` 抛出）现在也被覆盖。
- **新增测试**：`app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt:2029` `cancellationWhileWaitingForBookLockClearsInProgressInsteadOfStuckSpinner`：先用 `pullRecords` 持 `bookLock` 并挂在远端读上，再 `enqueueSave` 拉起 worker 使其 `publish(IN_PROGRESS)` 后阻塞在锁等待，取消 worker 作用域，断言状态收敛为 `NOT_SYNCED` 且 reason 含「中断」。
- **变异（恢复为 `catch (e: CancellationException) { throw e }`）**：定向 102 tests，**2 红**（本修复测试 1 红 + 已知 P2-5 计时抖动用例 `flushReturnsImmediatelyWithoutTouchingSMB` 1 红，实测 100ms > 20ms）：
  - `cancellationWhileWaitingForBookLockClearsInProgressInsteadOfStuckSpinner`：`kotlinx.coroutines.TimeoutCancellationException: Timed out waiting for 2000 ms`
  - `flushReturnsImmediatelyWithoutTouchingSMB`：`java.lang.AssertionError: P0-1：退出 flush 必须立即返回（实测 100ms），不能等 SMB / 协程锁`
- **恢复后**：定向全绿（102 tests / 0 failures / 0 skipped）。

## 全量验证

命令：

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks \
  -Dorg.gradle.jvmargs="-Xmx2g -XX:ReservedCodeCacheSize=64M"
```

- `BUILD SUCCESSFUL in 4m 8s`；`app/build/outputs/apk/debug/app-debug.apk` 产出（43,158,032 bytes）。
- 解析 `app/build/test-results/testDebugUnitTest/*.xml`：**111 XML / 972 tests / 0 failures / 0 errors / 1 skipped**（基线 969 + 新增 3；唯一 skipped 为 `NasInteropTest.readIosRecordAndWriteBackOverSmb`）。
- `git diff --check` 无输出；无 `hs_err_pid*.log`。

## 未测项 / 限制

- 未跑模拟器 / 真机、未连真实 SMB NAS 做端到端验证；仅 JVM 单测。
- 未修 P2-3（`reconcilePullStates` 非原子）、P2-4（`BookRecordSyncer` 内部状态）、P2-5（20ms 计时阈值抖动）；上述变异中的两条计时失败即 P2-5 表现。
- P1-1 新测试中「恢复 0」分支与 0.42 分支共用同一守卫，变异时首个断言即失败，未单独计红。
