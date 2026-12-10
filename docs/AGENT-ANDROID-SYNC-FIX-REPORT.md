# Android 同步审查 P0-1 / P1-1 / P1-2 修复报告

日期：2026-12-10（CST）
对象：`docs/REVIEW-ANDROID-SYNC.md` 的 P0-1、P1-1、P1-2
约束遵守：未改 `ui/screens/HomeScreen.kt`；未改 iOS；未 `git commit`；
`LibraryRepository.kt` / `ReaderScreen.kt` 本次无需改动（退出 flush 调用链已足够）。

---

## 结论

- P0-1 已修：`pullRecords` 成功时同步写回本机 mirror；planner 增加「mirror 比 baseline 旧
  时不得 Push」的保护。开书同步不再把旧进度以当前时间推回服务器。
- P1-1 已修：`pushAllPending` 统一扫描 `mirror != baseline` 的遗漏改动（无 pending 也能
  补推）；flush 通过每本书的信号打断 1.2s 防抖。
- P1-2 已修：`reading-plan.json` 改为「临时文件 + rename」原子写；rename 不可用时降级
  「旧文件备份 .bak + 直接覆盖」；读取在半份/坏 JSON 时回退 `.bak`，写前仍重读远端合并，
  字段契约未变。
- 编译/单测：`BUILD SUCCESSFUL`，`xml=83 tests=608 failures=0 errors=0 skipped=1`（跳过为
  既有用例）。
- 模拟器实测：P0「pull 后开书 NAS 未回写、mirror 收敛」；P1「退出阅读约 1.0s 后 NAS
  updatedAt 变化」；P1-2「90 字节半份 plan 在启动同步后恢复为有效 JSON、目标/天数不丢」。
  证据见 `docs/agent-sync-fix/evidence.md`。

---

## P0-1 拉取后本机旧镜像在开书时被推回

### 根因
`pullRecords` 只 `meta.writeBaseline(key, remote)`，不更新 mirror；`prepareOnOpen` 看到
mirror 有内容即 `syncNow`；planner 把「mirror != baseline、remote == baseline」判为
只改本机 → `Push(mergeRecords(remote, local))`，写入时 `updatedAt = now()`，旧进度覆盖
服务器。

### 修法
1. **拉取成功即写 mirror** — `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt:638-647`
   - `writeBaseline` 后读取该 key 的 mirror；仅当 mirror 为空、或 mirror 不比远端新时
     `writeMirror(namespace, key, remote)`。
   - 若 mirror 更新（尚未入队的本机改动），保留 mirror，交给下一轮 planner 按
     `updatedAt` 决胜，不丢本机进度。
2. **planner 旧镜像保护** — `app/src/main/java/com/leo/bookself/services/SidecarStore.kt:674-709`
   - 新增 `effectiveLocal`：远端未变且 `base.updatedAt` 比 `local.updatedAt` 新时，local
     不是「新改动」；集合相同则直接用 `base`（收敛为 `UpToDate` / `Pull`），集合不同则用
     `mergeRecords(local, base)`（保留本机独有书签/笔记，但标量用基线）。远端也变了时
     不静默丢弃本机，仍走「两端都改」冲突判定。
   - 后续 `localChanged`、冲突判定、`localSide` 全部基于 `effectiveLocal`：旧 mirror
     不会触发 Push；远端未变时直接收敛为服务器版本；远端也变时进入正常的「两端都改」
     冲突判定（不静默丢本机）。
3. 两处互为兜底：即使 `pullRecords` 写 mirror 前进程被杀，下一次开书 planner 也会收敛到
   服务器版本，而不是回推旧值。

### 测试（`app/src/test/java/com/leo/bookself/services/RecordSyncCoreTest.kt`）
- `staleMirrorAfterPull_pullsInsteadOfPushingBackOldProgress`：baseline/remote=0.9，
  mirror=0.3（旧 `updatedAt`）→ `Synchronized`、`wroteRemote=false`、`saveCount=0`、
  baseline/远端仍 0.9、返回记录 0.9。
- `planner_staleMirrorOlderThanBaseNeverPushes`：planner 对同一输入不返回 `Push`，
  收敛记录进度 0.9。
- `staleMirrorWithLocalBookmark_keepsCollectionWithoutProgressRegression`：旧 mirror
  带本机独有书签 → 书签保留，但进度仍是 0.9，不把 0.3 推回。

---

## P1-1 退出只保证 mirror，远端未确认时无 pending 可补推

### 根因
`pushAllPending` 只看 pending 文件与内存队列，不扫描 mirror；3 分钟被动同步 / 手动同步
因此漏掉「mirror 已落盘、远端未写成功、进程被杀」的进度。`drain` 的 `delay(1200)` 也不能
被 flush 打断。

### 修法
1. **扫描 mirror != baseline** — `RecordSyncCoordinator.kt:557-563`、`:918-928`、`:953-971`
   - `pushAllPending` 对每本书在「无 pending、无 queued」时再检查
     `mirrorNeedsPush(mirror, baseline)`；有内容且与基线不同即调用 `syncNow(automatic)`。
   - `mirrorNeedsPush` 是纯函数（`RecordSyncCoordinator.kt:959`）：空记录不算改动，
     缺基线算首次同步，比较忽略 `updatedAt/deviceName`，与 `seed` 的「尚未同步」判定同口径。
   - `seed` 同步复用该判定（`:689-694`），状态图标与补推口径一致。
2. **flush 绕过防抖** — `RecordSyncCoordinator.kt:111`、`:428-440`、`:444-468`
   - 每本书一个 `Channel<Unit>(CONFLATED)` 唤醒信号；`flush=true` 入队时 `trySend`。
   - `drain` 的防抖等待改为 `withTimeoutOrNull(DEBOUNCE_MS) { wakeup.receive() }`：
     退出/后台 flush 立即醒来，不再等满 1.2 秒。
   - worker 退出时与 worker/bookLock 一起清理信号，避免按书增长。
3. 退出仍先同步落 mirror（既有 `runBlocking + NonBlocking IO` 不变）；远端未确认时，
   下一次启动的 `pushAllPending`（被动启动即一次 / 每 3 分钟 / 手动同步）会用镜像差异补推。

### 测试（`app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorTest.kt`）
- `mirrorOnlyProgressIsDetectedAsMissingPush`：新 mirror 与基线不同 → true；旧 mirror
  也算需要处理（planner 会拉取）；相等 / null → false；缺基线 → true；空记录 → false。

### 实测
`docs/agent-sync-fix/evidence.md` P1 节：局外人 218→219 页后立即返回，按键后约 1.0s
（含 SMB 往返）NAS `updatedAt` 由 `06:43:07Z` 变为 `07:33:37Z`；mirror/base 均更新，
pending 为空。1.0s 内完成说明 flush 未等满 1.2s 防抖。

另外 P0 第二轮实测中，启动被动 `pushAllPending` 在无 pending 的情况下发现了
mirror(0.90) 与 baseline(0.95) 的差异，并正确收敛为远端 0.95、NAS 完全未写——
同时验证了 P1-1 的扫描路径。

---

## P1-2 reading-plan.json 远端非原子写

### 根因
`SmbClient.writeFile` 用 `FILE_OVERWRITE_IF` 直接流式覆盖；`saveReadingPlan` 读-合并-直写
之间无锁。另一设备读到半份 JSON → `null` → 用本机 plan 重建覆盖，可能丢
`goalUpdatedAt` / 其它设备 days。

### 修法
1. **原子写** — `app/src/main/java/com/leo/bookself/services/SmbClient.kt:361-438`
   - 新增 `writeFileAtomically`：同目录唯一临时文件（`<target>.tmp-<10hex>`）→
     以 `GENERIC_WRITE + DELETE` 打开、写完在句柄未关时 `rename(target, replace=true)`。
   - rename 失败（服务器不支持 / 无 DELETE 权限）→ 读旧目标整份写 `.bak` → 直接覆盖目标；
     无论成败 `finally` 删除临时文件。
   - 原 `writeFile` 改为复用内部 `writeBytesInternal`，行为不变。
2. **读取回退 .bak** — `SidecarStore.kt:461-484`、解码纯函数 `:534-547`
   - `loadReadingPlan`：主文件读失败/空/半份 JSON 解码失败 → 读 `reading-plan.json.bak`
     再解码；两者都不可用才返回 null。主文件正常时不产生额外 SMB 读。
   - `saveReadingPlan`（`:499-517`）保持「写前重读最新远端 + `ReadingPlanRecord.merged`
     （目标 LWW、每日每设备 max）」后调用 `writeFileAtomically`。
   - 未改 `ReadingPlanRecord` 字段、路径或 JSON 契约。

### 测试（`app/src/test/java/com/leo/bookself/services/ReadingPlanSyncTest.kt`）
- `halfWrittenPlanDecodesToNullAndBackupRecoversLastGoodCopy`：半份/极短/null/空白
  JSON → null；完整 `.bak` 文本可恢复 `dailyGoalMinutes=45`、`goalUpdatedAt` 与 days。

### 实测
`docs/agent-sync-fix/evidence.md` P1-2 节：
- 正常计划写入后 `reading-plan.json` 有效、`.bak` mtime 未变（rename 成功，没有走
  直接覆盖回退）、无 `.tmp-*` 残留。
- 人为截断成 90 字节后半份文件，重启应用触发计划同步：3 秒内恢复为 784 字节有效
  JSON，`goalUpdatedAt=2026-12-10T06:27:02Z`、2026-12-10 的 peer/本机秒数均保留。

---

## 验证

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

- 结果：`BUILD SUCCESSFUL`（完整 `--rerun-tasks`，最终一次 54s；此前 43s / 1m 01s）。
- JUnit XML：`xml=83 tests=608 failures=0 errors=0 skipped=1`（唯一 skip 为既有用例）。
- 重点套件：`RecordSyncCoreTest 16/0/0`、`RecordSyncCoordinatorTest 5/0/0`、
  `ReadingPlanSyncTest 13/0/0`、`LibrarySyncTest 5/0/0`。
- 设备：`emulator-5554`（AVD `bookself35`，sdk_gphone64_arm64），`adb install -r` 覆盖安装，
  未重启/未 kill 模拟器；未使用 `adb kill-server`/`emu kill`。最终包（含上面的保守条件）
  已在测试后再次 `install -r` 并启动。
- 实测两项（任务要求）：
  1. pull 后开书不回退：NAS record mtime/updatedAt 保持原值，mirror 收敛为远端进度
     （三轮：0.90、0.95、最终包 0.97）。
  2. 退出阅读后 NAS updatedAt 变化：218→219 页退出，约 1.0s 后 NAS
     `updatedAt=2026-12-10T07:33:37Z`、progress 0.584，pending 目录为空。

## 改动文件

- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt`
- `app/src/main/java/com/leo/bookself/services/SmbClient.kt`
- `app/src/test/java/com/leo/bookself/services/RecordSyncCoreTest.kt`
- `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorTest.kt`
- `app/src/test/java/com/leo/bookself/services/ReadingPlanSyncTest.kt`
- `docs/AGENT-ANDROID-SYNC-FIX-REPORT.md`（本文件）
- `docs/agent-sync-fix/evidence.md`

## 限制 / 未覆盖

- P1-2 仍未引入跨设备锁或 CAS：两台设备同时「读→合并→rename」时，rename 本身原子，
  但最后 rename 的一方仍可能覆盖另一方刚写的目标（窗口已从「半文件」缩到「读与 rename
  之间」，且读永远得到完整旧/新文件）；`.bak` 是尽力而为的上一次完整副本。字段契约不变。
- 本 NAS 支持 rename，实测走的是原子 rename 路径；「rename 失败 → .bak + 直接覆盖」降级
  分支只做了代码路径，未在真实服务器上强制触发。
- `pushAllPending` 每轮多做每本书的本地 mirror/baseline 读（当前 274 份基线，均为小
  JSON）；无差异时不会产生额外 SMB 往返。
- P1-1 的「进程被杀在 mirror 落盘、远端未确认之间」用「启动时存在 mirror-only 差异」的
  实测等价覆盖，没有对进程执行 SIGKILL 注入；flush 绕过防抖用退出到 NAS 变化的 1.0s
  时间差验证。
- P0 实测的 `你一生的故事` 远端 0.90/0.95/0.97 是人为构造，测试后已恢复原 record/
  baseline/mirror；`局外人` 的 218→219 是真实退出阅读产生的进度，保留。
