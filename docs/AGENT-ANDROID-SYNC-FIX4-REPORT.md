# AGENT-ANDROID-SYNC-FIX4：第三修审查 4 项 P1 修复报告

日期：2026-12-10（CST）
对象：`docs/REVIEW-ANDROID-SYNC-FIX3.md` 的 **P1-1 / P1-2 / P1-3 / P1-4**（重跑；上一代理 524 中断）。
范围：`RecordSyncCoordinator.kt`、`LocalRecordStore.kt`、`SidecarStore.kt`（仅接口签名，继承上一代理的半成品）、
sync 单测。未改 `HomeScreen.kt` / `ReaderScreen.kt` 的 sync 之外部分，未改 iOS 工程，未 `git commit`，
未启动/重启模拟器、未使用 adb。

## 结论

| 项 | 结论 | 一句话证据 |
|---|---|---|
| P1-1 镜像丢失 + baseline 存在时 stub 被当可信 | **已修** | `mirrorModifiedAtOrAfterBaseline` 在「镜像不存在且 baseline 存在」时返回 `false`（`:1019-1024`）；`syncNow` 用 baseline 重建本机记录而不是 `stubRecord`（`:586-596`、`:445`）。链路测试断言远端 `page/locator` 不被清空。 |
| P1-2 baseline（与 pending）回读确认空转 | **已修** | `SyncMetaStore.writeBaseline/writePending` 返回 `Boolean`（`SidecarStore.kt:674/679`），`FileSyncMetaStore.writeJson` 不再吞异常（`LocalRecordStore.kt:223-231`）；保留分支的确认改成「写入成功 **且** 回读内容一致」（`:809`、`:822`，`sameSyncContent` `:1034`）。补 baseline/pending 写失败用例。 |
| P1-3 `pullRecords` 仍用严格 `updatedAt` 判本机更新 | **已修** | 判据改成与 planner 同口径：本机 mtime 证据 + 内容确实与基线不同（`:778-783`），不再比 `updatedAt`。同秒本机翻页的链路测试断言保留 0.95 并补推。 |
| P1-4 `enqueueSave(flush=true)` 不持 `bookLock` | **已修** | flush 与非 flush 的镜像/pending 写入都在 `bookLock(book.id)` 内（`:479-506`、`:507-511`）；`drain` 收尾不再 `bookLocks.remove`（`:558`），否则同一本书会同时存在两把 Mutex。并发链路测试：pull 持有锁时 flush 被阻塞，最终盘上是退出页 0.96。 |
| 回归 | **未见破坏** | 全量 657 例 0 失败（原 650 例 + 7 例新增）。 |
| 构建 | **通过** | `assembleDebug` + `testDebugUnitTest --rerun-tasks`：`BUILD SUCCESSFUL in 1m 10s`。 |

## 上一代理留下的半成品（先修编译）

接手时 `:app:compileDebugUnitTestKotlin` **编译失败**（上一代理 524 中断）：

- `SidecarStore.kt:674/679` 已把 `writeBaseline/writePending` 改成返回 `Boolean`，`FileSyncMetaStore`
  也返回写入成功；但测试里的 `SyncMetaStore` 实现（`RecordSyncCoreTest.MemMeta`）还是 `Unit` 签名 → K2 报错。
- 已在 `MemMeta` 补 `: Boolean`（返回 `true`）。
- `writeJson` 的失败日志直接调 `android.util.Log.e`：纯 JVM 单测里会抛 `RuntimeException: Method e in
  android.util.Log not mocked`，把「写失败」变成另一种异常，反而吃掉返回 `false` 的语义。已用
  `runCatching { Log.e(...) }` 包住（`LocalRecordStore.kt:229`）。

## P1-1：镜像缺失不再被当成「可信本机改动」

**问题**：`mirrorModifiedAtOrAfterBaseline` 里 `if (!mirror.isFile) return true`，在 baseline 已存在时也成立。
卡片菜单「同步阅读记录」（`syncNow`）此时拿到的是 `stubRecord`（只有书架 `progress`、`page/locator=null`、
`updatedAt=1970`），planner 认为这是真实本机改动 → `Push` → 远端 `page/locator` 被清空。

**修法（两层）**：

1. `RecordSyncCoordinator.kt:1014-1026`：镜像缺失时，只有「连 baseline 也没有」（真首同步）才返回 `true`；
   baseline 存在 → `false`，planner 按基线收敛。
2. `RecordSyncCoordinator.kt:583-596` + `:445-450`：`syncNow` 的兜底顺序改为
   `queued ?: 镜像 ?: pendingConflict ?: baseline 重建 ?: stubRecord`。新增 `baselineRecord(book)`
   用 baseline 重建本机记录（含 `page/locator`），stub 只留给首同步。

**用例**：

- `syncNow_missingMirrorWithBaseline_doesNotClearRemotePageOrLocator`：只有 baseline、镜像被删 →
  `saves == 0`、远端 `page=90`/`locator=page:90` 不变，镜像按基线重建。
- `syncNow_noMirrorAndNoBaseline_convergesInsteadOfClobberingRemote`：收紧后首同步不被误伤
  （无镜像无基线 → 仍以远端/合并收敛，0 远端写）。

## P1-2：baseline / pending 的「回读确认」改成真确认

**问题**：`writeBaseline` 走 `writeJson`，异常被 `runCatching` 吞掉只打日志；P0-2 的确认
`meta.writeBaseline(...); meta.readBaseline(key) != null`。保留分支**必然已有旧 baseline**，写失败时旧文件
同样非空 → 确认通过，随后 touch 用**旧 baseline 的 mtime** 比较也通过 → 分支报成功。

**修法**：

1. 存储层失败必须可见：`SyncMetaStore.writeBaseline/writePending` 返回 `Boolean`；`writeJson` 返回
   `runCatching { AtomicJsonFile.write(...) }.isSuccess`（`LocalRecordStore.kt:223-231`）。
2. 调用层确认改成「写入成功 **且** 回读内容一致」：
   - pending：`:803-812`，比对 `readPending(key).record` 与要暂存的镜像；
   - baseline：`:818-829`，比对 `readBaseline(key)` 与 `remoteRecord`。
   比对用 `sameSyncContent`（`updatedAt` + 标量 + 集合，忽略 `deviceName` 等元数据，`:1028-1036`）。
3. 任一步不通过 → `PullReadResult.Unconfirmed`：计入 `failed`、发布 `NOT_SYNCED`、baseline 不推进、
   pending 保留（下一轮可重试）。

**用例**：

- `pullRecords_baselineWriteFailureIsNotConfirmed`：baseline 目录只读 → `failed=1`、`NOT_SYNCED`、
  baseline 停在 0.4、镜像 0.95、pending 0.95。下一轮按「两端都改」显式冲突（用户可选），
  **本机 0.95 与 pending 都在**、远端 0.9 未被擅自覆盖 —— 与旧实现的差别是上一轮已如实上报
  「未确认」，而不是假装成功后让用户莫名撞见冲突。
- `pullRecords_pendingWriteFailureDoesNotAdvanceBaseline`：pending 路径被目录占住 → `failed=1`、
  baseline 仍 0.4、0 远端写。
- `FileSyncMetaStoreTest.writeFailureIsReportedAndOldContentStaysReadable`：`writeBaseline` 返回
  `false`，旧基线仍完整可读；权限恢复后写入成功。

## P1-3：`pullRecords` 保留分支与主 planner 同口径

**问题**：`mirrorIsNewer` 仍要求 `isRecordNewer(mirror.updatedAt, remoteRecord.updatedAt)`。同秒、或本机
时钟慢但 mtime 可信的 mirror-only 改动，走到 `pullRecords` 会被远端整份覆盖。

**修法**（`RecordSyncCoordinator.kt:776-783`）：删掉 `updatedAt` 比大小，改成
「本机 mtime 证据（镜像在 baseline 之后写过）」+「内容与基线不同（`bodyDiffers`，无 baseline 时比对远端）」。
与 `BookRecordSyncPlanner.plan` 的 `localTrusted`/`localChanged` 同一判据：同秒真实翻页保留并补推，
`updatedAt` 偏慢但 mtime 可信的真实进度也保留；旧副本（mtime 早于 baseline）仍被覆盖。

**用例**：`pullRecords_sameSecondLocalProgressIsKeptAndPushed`：镜像 0.95 与远端 0.9 **同一秒** →
镜像保留 0.95、`onPulled` 收到 0.95、状态 `NOT_SYNCED`、随后 `pushAllPending` 推出 0.95。

## P1-4：退出 flush 与 pull 共用 `bookLock`

**问题**：`pullRecords` 在锁内读 mirror（0.95），`enqueueSave(flush=true)` 不持锁写 mirror+pending（0.96），
pull 再用 0.95 覆盖 mirror/pending → 进程在 drain 前被杀就丢这一页。

**修法**：

1. `RecordSyncCoordinator.kt:479-506`：flush 的「镜像落盘 + pending 落盘」整体放进
   `bookLock(book.id).withLock { ... }`（顺序仍为 `bookLock → mirrorLocks`）。
2. `:507-511`：非 flush 的异步镜像写入也走同一把锁（同一类丢页窗口）。
3. `:552-566`：`drain` 收尾**不再** `bookLocks.remove(book.id)` —— 删掉 map 条目后，并发的 pull / 退出 flush
   会拿到另一把新 `Mutex`，串行化彻底失效。条目数上限即书架同步书的数量。

**用例**：`flushDuringPull_waitsForBookLockAndKeepsNewestPage`：远端读被挂住（pull 持锁）→ 另起线程
`enqueueSave(flush=true)` 400ms 内**必须未返回** → 放行 pull → flush 完成 → 盘上 mirror/pending 都是 0.96
（旧实现是 0.95）。

## 验证

```bash
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果（2026-12-10 20:24 CST）：`BUILD SUCCESSFUL in 1m 35s`（41 tasks executed）；JUnit XML
`xml=87 tests=657 failures=0 errors=0 skipped=1`（结果文件 mtime 20:24:39）。

| 套件 | tests/failures/errors |
|---|---|
| `RecordSyncCoordinatorChainTest` | 23/0/0（17 → 23，+6） |
| `FileSyncMetaStoreTest` | 6/0/0（+1） |
| `RecordSyncCoreTest` | 22/0/0 |
| `RecordSyncCoordinatorTest` | 5/0/0 |
| `SidecarStorePlanTest` | 8/0/0 |

唯一 skip：`NasInteropTest.readIosRecordAndWriteBackOverSmb`（需真实 NAS）。

**新增用例是真回归用例**：把四处修复逐一临时回退（镜像缺失 `return true` 且去掉 baseline 重建、
`updatedAt` 严格比较、`readBaseline != null`、flush 不持锁）后重跑同一套件，
`flushDuringPull…`、`pullRecords_sameSecond…`、`pullRecords_baselineWriteFailure…`、
`syncNow_missingMirrorWithBaseline…` **全部失败**（23 tests / 4 failed）；恢复修复后全绿。源码回滚前后
`shasum` 一致。

## 遗留（不在本次范围）

1. **baseline 写失败后下一轮会显式冲突**（非 P1-2 的「空转确认」）：baseline 确实没推进，planner 看到两端都改。
   数据安全（pending 保留、不静默覆盖），但会多一次用户选择；彻底解法仍是 server-stamp/fingerprint。
2. **pending 常驻的状态噪声**（fix3 P2-1）、`PullSummary.pulled` 语义（P2-3）：未改。
3. **`commitSynced` 仍忽略 `writeBaseline` 的返回值**：失败时 mirror 已是远端内容，下一轮 `UpToDate/Pull`
   自愈，不会丢数据；若要做到「每步确认」全覆盖，可后续把 `commitSynced` 也改成失败上报。
4. 时钟回拨（`mtime` 方案固有上限）、同秒双端编辑在 `pullRecords` 单独入口的裁决，仍建议 server-stamp。

## 变更文件

- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`
- `app/src/main/java/com/leo/bookself/services/LocalRecordStore.kt`
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt`（`SyncMetaStore` 接口返回值，接手自上一代理）
- `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt`（+6 例）
- `app/src/test/java/com/leo/bookself/services/FileSyncMetaStoreTest.kt`（+1 例）
- `app/src/test/java/com/leo/bookself/services/RecordSyncCoreTest.kt`（`MemMeta` 签名补齐）
