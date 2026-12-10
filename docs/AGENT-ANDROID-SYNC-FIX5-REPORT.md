# AGENT-ANDROID-SYNC-FIX5：第三修 4 项 P1 的独立验证

日期：2026-12-10（CST）
范围：`docs/REVIEW-ANDROID-SYNC-FIX3.md` 的 **P1-1 / P1-2 / P1-3 / P1-4**。
性质：**验证任务，未修改任何源码或测试**。接手时 `docs/AGENT-ANDROID-SYNC-FIX4-REPORT.md` 已声称四项全修；
本次逐条对照代码、重跑构建与全量单测，独立确认其成立，不做重复修改。

## 结论

| 项 | 结论 | 独立核对的代码位置 |
|---|---|---|
| P1-1 镜像缺失 + baseline 存在时不得判 trusted / stub 不能 Push | **已修，验证通过** | `mirrorModifiedAtOrAfterBaseline`：`if (!mirror.isFile) return !baseline.isFile`（`RecordSyncCoordinator.kt:1024`）；`syncNow` 兜底链 `queued ?: mirror ?: pendingConflict ?: baselineRecord ?: stubRecord`（`:599-605`），`baselineRecord()` 用 baseline 重建含 page/locator 的记录（`:445-449`）。 |
| P1-2 baseline / pending 写失败必须报错并回读比对 | **已修，验证通过** | 接口返回 `Boolean`（`SidecarStore.kt:674/679`）；`writeJson` 返回 `runCatching{...}.isSuccess` 且日志自身 `runCatching` 包裹（`LocalRecordStore.kt:223-231`）；确认改为「写成功 且 回读内容一致」：pending `:805-815`、baseline `:821-829`，比对用 `sameSyncContent`（`:1034-1037`），失败返回 `Unconfirmed`（计 failed、`NOT_SYNCED`、baseline 不推进）。 |
| P1-3 `pullRecords` 保留分支与主 planner 同口径 | **已修，验证通过** | `localDiffersFromBase = bodyDiffers(mirror, baseline|remote)` + `mirrorModifiedAtOrAfterBaseline`（`RecordSyncCoordinator.kt:778-783`），不再用严格 `updatedAt` 比大小。 |
| P1-4 flush 也走 `bookLock`、`drain` 不移锁 | **已修，验证通过** | flush 的 `saveMirror` + `writePending` 整体在 `bookLock(book.id).withLock` 内（`:484-503`）；非 flush 镜像写入同样持锁（`:510`）；`drain` 收尾只 `workers/debounceSignals.remove`（`:553-563`），`bookLocks` 仅在 `:1214` getOrPut、全文件无 `remove`。 |

四项均有真实取值断言的回归用例（`RecordSyncCoordinatorChainTest.kt`）：
`syncNow_missingMirrorWithBaseline_doesNotClearRemotePageOrLocator`（:692，断言 `saves==0`、远端 `page=90`/`locator=page:90` 不被清空、镜像按基线重建含 90/page:90）、
`syncNow_noMirrorAndNoBaseline_convergesInsteadOfClobberingRemote`（:714，首同步不误伤、0 远端写）、
`pullRecords_baselineWriteFailureIsNotConfirmed`（:736，`failed==1`、`NOT_SYNCED`、baseline 停 0.4、镜像/pending 0.95、下一轮显式 Conflict 且远端 0.9 未被覆盖）、
`pullRecords_pendingWriteFailureDoesNotAdvanceBaseline`（:774，pending 目录被占 → baseline 不推进、0 远端写）、
`pullRecords_sameSecondLocalProgressIsKeptAndPushed`（:809，同秒本机 0.95 保留并补推）、
`flushDuringPull_waitsForBookLockAndKeepsNewestPage`（:842，pull 持锁时 flush 400ms 内必须未返回，放行后盘上 mirror/pending 均 0.96）。
另有 `FileSyncMetaStoreTest.writeFailureIsReportedAndOldContentStaysReadable`（`writeBaseline` 返回 false、旧基线仍可读）。

## 验证

```bash
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 20:52–21:00 CST）：`BUILD SUCCESSFUL in 6m 11s`（41 tasks，`assembleDebug` 产出
`app-debug.apk` 20:52:04）；随后单独复跑 `:app:testDebugUnitTest --rerun-tasks` 亦 `BUILD SUCCESSFUL in 1m 45s`。

JUnit XML：`xml=89 tests=681 failures=0 errors=0 skipped=1`。同步相关套件与 FIX4 报告完全一致：

| 套件 | tests/failures/errors/skipped |
|---|---|
| `RecordSyncCoordinatorChainTest` | 23/0/0/0 |
| `FileSyncMetaStoreTest` | 6/0/0/0 |
| `RecordSyncCoreTest` | 22/0/0/0 |
| `RecordSyncCoordinatorTest` | 5/0/0/0 |
| `SidecarStorePlanTest` | 8/0/0/0 |

唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。
总数 681 高于 FIX4 的 657，是因为并行工作的其他任务同期新增了测试（`ReaderJumpBackStackTest`、
`InlineImageLayoutTest`、`BookProgressTextTest`、`ContinueReadingCardHeightTest` 等），与本次四项无关。

## 过程中的环境问题（非代码问题）

首次构建在 `:app:compileDebugKotlin` 失败，报 `ReaderSession.kt` 的 `Unresolved reference 'ReaderPage'/'ParsedChapter'`。
排查确认这些类仍在 `BookPaginator.kt:28/89`，且该文件 mtime 为构建开始后才被改写（20:41），
`ReaderSession.kt`(20:36)、`ReaderScreen.kt`(20:36) 亦在同期被并发代理编辑 —— 属其他任务正在落盘的中间态，
与本次四项改动无关。等文件 mtime 稳定（>3 分钟无写入）后重跑即 `BUILD SUCCESSFUL`。
另有一次 `app/build/test-results` 被并行 Gradle 运行清空（只留下 1 个 XML），重跑并立即快照结果后得到上述 89/681/0/0/1。

## 未改动项

- 未改 `RecordSyncCoordinator.kt` / `SidecarStore.kt` / `LocalRecordStore.kt` / 任何测试（四项已在
  FIX4 修好，本次纯验证）。`git status` 中这些文件的修改均来自 FIX4 及此前的工作，本次未产生新的 diff。
- 未改 `HomeScreen` / `ReaderScreen` 的非 sync 部分，未改 iOS，未 `git commit`，未启停模拟器、未用 adb。

## 遗留（沿用 FIX4，未扩大）

1. baseline 写失败后的显式冲突（数据安全，但多一次用户选择）；根治仍是 server-stamp/fingerprint。
2. `commitSynced`（普通 pull 分支 `:859`）仍忽略 `writeBaseline` 返回值：镜像已是远端内容，下一轮自愈，不丢数据。
3. pending 常驻状态噪声（fix3 P2-1）、`PullSummary.pulled` 语义（P2-3）。
4. 时钟回拨与同秒双端编辑在 `pullRecords` 单独入口的裁决，仍建议 server-stamp。
