# Android 同步审查遗留修复（P1 / P2-1 / P2-2）

依据：`docs/REVIEW-android-sync-gaps-1.1.2.md`（审查对象 `47d810a`；本 worktree 分支 `fix/android-sync-gaps3`，基线 `aa414e9`）。
范围：仅修审查报告中的 P1（取消事实 `progress=1.0` 仍被判已读完）、P2-1（`HomeIndex.combine` 拼接 1.0 进度）、P2-2（注释/文档对照说明）。

验证环境：`JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`，`ANDROID_HOME=$HOME/Library/Android/sdk`，`GRADLE_OPTS` 与 `-Dorg.gradle.jvmargs` 均为 `-Xmx2g -XX:ReservedCodeCacheSize=64M`。

## P1 取消事实 `progress=1.0` 仍被 `isFinishedResolved` 判为已读完

- **位置**：`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt:2678-2700`（`shelfBookAfterRecord`，取消分支后的位置写入）。
- **根因**：取消分支已把 `statusBook.isFinished=false`、`progressBeforeFinish=null`，但位置写入仍无条件使用 `clamped=1.0`；`!record.isCancelFact` 只阻止完成归一，返回对象仍是 `isFinished=false, progress=1.0`，而 Android `isFinishedResolved` / `progressText` 按「100% 即已读完」归一，`normalizeShelfFinished` 下次载入还会把 `isFinished` 翻回 true。
- **改法**：`record.isCancelFact && clamped >= 1.0` 时按取消恢复口径落 `<1` 进度：`restoredProgressAfterCancel(snapshot = book.progressBeforeFinish, fallback = book.progress, remoteProgress = null)`；无合法 `<1` 值时兜底 `0.0`；同时按恢复后的进度重算页码（`recordPageForProgress`），不保留异常完成记录的末页页码。
  ```kotlin
  val cancelFullProgress = record.isCancelFact && clamped >= 1.0
  val effectiveProgress = if (cancelFullProgress) {
      restoredProgressAfterCancel(
          snapshot = book.progressBeforeFinish,
          fallback = book.progress,
          remoteProgress = null,
      )
  } else clamped
  ```
- **新增/加强测试**：`app/src/test/java/com/leo/bookself/data/FinishedBadgeTest.kt:1035` `cancelRecordWithFullProgressStaysUnfinished` 在原有 `isFinished` 断言上补：
  - `after.progress < 1.0`（回退到取消前进度 0.5）；
  - `!after.isFinishedResolved`、`after.progressText != "已读完"`；
  - `normalizeShelfFinished(listOf(after))[0].isFinished == false`；
  - 已知更早状态（`afterKnown`）同组断言；
  - 取消前本身 100% 且无合法 `<1` 回退值 → 恢复 `0.0` 并保持未读完。
- **变异（改回旧实现：`cancelFullProgress = false && ...`，即进度仍写 `clamped=1.0`）**：定向 `FinishedBadgeTest` 41 tests，**1 红**：
  - `cancelRecordWithFullProgressStaysUnfinished`：`java.lang.AssertionError: 取消事实 + progress=1.0 必须恢复 <1 进度`（`FinishedBadgeTest.kt:1050`）
- **恢复后**：全量 982 tests / 0 failures（见下）。

## P2-1 `HomeIndex.combine` 把陈旧完成条目的 1.0 进度拼进取消条目

- **位置**：`app/src/main/java/com/leo/bookself/services/SidecarStore.kt:91-110`（`HomeIndex.combine`）。
- **根因**：合并时位置块取 `lastOpened` 更晚的陈旧完成条目（`progress=1.0`），状态块取取消条目（`isFinished=false`），结果成为 `progress=1.0, isFinished=false`；全新设备没有本机状态时间，`applyHomeIndex` 的陈旧完成守卫不生效，应用后重新归一为已读完。
- **改法**：合并后若状态为未读完、位置进度经 clamp 后 `>= 1.0`，且位置条目的状态字段与合并后的状态不同（来自陈旧完成条目），不采用位置的 1.0 进度，改取状态获胜（取消）条目的 `<1` 进度；取消条目也没有合法 `<1` 值时兜底 `0.0`。条件基于条目状态字段而非参数顺序，保持合并结果与参数顺序无关（原有边界 clamp 测试保持通过）。
  ```kotlin
  val positionStateDiffers = position.isFinished != entry.isFinished ||
      (iso8601Parse(position.updatedAt) ?: Instant.MIN) !=
      (iso8601Parse(entry.updatedAt) ?: Instant.MIN)
  val progress = if (!entry.isFinished && positionProgress >= 1.0 && positionStateDiffers) {
      if (stateProgress < 1.0) stateProgress else 0.0
  } else {
      positionProgress
  }
  ```
- **新增测试**：`app/src/test/java/com/leo/bookself/data/FinishedBadgeTest.kt:1082` `combinedHomeIndexWithCancelAndStaleFullProgressStaysUnfinishedOnFreshDevice`：取消条目（`updatedAt=05, progress=0.42, isFinished=false`）+ 陈旧完成条目（`lastOpened=06, progress=1.0, isFinished=true`），断言合并结果 `isFinished=false`、`progress=0.42<1.0`、正反参数顺序一致；再用全新书（`lastOpened=null, finishedUpdatedAt=null`）`homeIndexBookAfter` 应用，断言 `isFinished=false`、`!isFinishedResolved`、`progressText="42%"`、`progress<1.0`。
- **变异（改回旧实现：`val progress = if (entry.progress.isFinite()) entry.progress.coerceIn(0.0, 1.0) else 0.0`）**：定向 `FinishedBadgeTest` + `HomeIndexSyncTest` 52 tests，**1 红**：
  - `combinedHomeIndexWithCancelAndStaleFullProgressStaysUnfinishedOnFreshDevice`：`java.lang.AssertionError: 陈旧完成条目的 1.0 进度不能拼进合并结果`
- **恢复后**：全量 982 tests / 0 failures（见下）。

## P2-2 注释 / 文档 iOS 对照说明

- **位置**：`LibraryRepository.kt:2544-2545` 注释；`docs/FIX-android-sync-gaps.md` P1-1 改法段。
- **改法**：把「对齐 iOS `applyHomeIndex` 的陈旧完成条目守卫」改为「参照 iOS `applyReadingRecord` 的 `staleHundredRecord` 模式并补齐 home 通道（iOS 1.1.2 的 `applyHomeIndex` 本身没有这条守卫）」。
- **变异**：纯注释/文档修改，无可执行行为，不适用「改回即红」测试变异；已用 `git diff` / grep 核对文本。

## 全量验证

命令：

```bash
export JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
export GRADLE_OPTS="-Xmx2g -XX:ReservedCodeCacheSize=64M"
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks \
  -Dorg.gradle.jvmargs="-Xmx2g -XX:ReservedCodeCacheSize=64M"
```

- `BUILD SUCCESSFUL in 1m 32s`；`app/build/outputs/apk/debug/app-debug.apk` 产出（43,158,032 bytes）。
- 解析 `app/build/test-results/testDebugUnitTest/*.xml`：**113 XML / 982 tests / 0 failures / 0 errors / 1 skipped**（基线 981 + 新增 1 个测试方法；唯一 skipped 为 `NasInteropTest#readIosRecordAndWriteBackOverSmb`）。
- `git diff --check` 无输出；无 `hs_err_pid*.log` / `replay_pid*.log`；提交前工作区仅包含本报告与上述 4 个修改文件。

## 未测项 / 限制

- 未跑模拟器 / 真机、未连真实 SMB NAS；仅 JVM 单测与编译。
- P2-2 为文档说明修正，无行为测试；P1 / P2-1 均做了单点回退变异并记录真实失败断言。
