# Android 同步改造报告（2026-12-10）

范围：`/Users/leo/Desktop/Bookself-Android`，Android 端同步链路与设置页接线。
侧车真数据：`/Volumes/personal_folder/Books/.bookself`（records / reading-plan.json / home.json / collections-v1.json / reading-time-v1）。
未改 iOS，未 `git commit`。

## 逐需求结论

### 1) 设置页「立即同步」+ 上次同步时间/结果 — 完成

- 设置页新增「同步」卡片：`立即同步` 按钮、`上次同步` 时间、结果摘要；摘要与时间持久化到
  SharedPreferences（`bookself.sync.lastFullSyncAt` / `bookself.sync.lastFullSyncSummary`），重启后仍显示。
- `立即同步` 走 `LibraryRepository.fullSync()`：刷新服务器书库列表 → 推送本机队列/断网 pending 记录 →
  阅读计划 → home.json → 全量拉取服务器记录 → 读取收藏夹；任何一步失败都不阻断后续步骤。
- 位置：
  - `ui/screens/SettingsScreen.kt:121`（收集 `syncStatus`）、`:495-562`（同步卡片与上次同步 UI）
  - `data/LibraryRepository.kt:930-1038`（`fullSync()` / `performFullSync()`）
  - `data/LibrarySync.kt:20-66`（`FullSyncReport` 与 iOS 同口径 summary）、`:68-76`（`SyncStatus`）
- 实测（真侧车 + 模拟器）：
  - 点「立即同步」后 UI 显示 `书库 279 本 · 记录推送 0 · 拉取 272 · 阅读计划已同步 · 收藏夹 3 个`，
    上次同步 `12月10日 14:15`；SharedPreferences 写入 `lastFullSyncAt=1796883345185`、同摘要。
  - 最终包 14:48 再点一次：`lastFullSyncAt=1796885291445`，摘要 `拉取 268`。

### 2) 退出阅读 / 进后台立即上传进度与时长 — 完成

- 阅读器退出与 `ON_STOP` 共用 `settleReadingTime()`；每次结算把当次秒数写入本机
  `readingPlan.addSeconds()`，并立即 `requestReadingPlanSync(force=true, delayMs=0)`，
  不再依赖阅读页的 `rememberCoroutineScope`。
- 进度仍走 `repo.saveRecordAsync(book, record, flush = true)`：Repository 长生命周期 scope，
  先原子写本机镜像，再由 `RecordSyncCoordinator` 的串行队列同步；网络失败由 `BookRecordSyncer`
  落 `Records/SyncMeta/<namespace>/pending/<bookKey>.json`，下次自动重试。
- 位置：`ui/screens/ReaderScreen.kt:818-826`（时长+计划同步）、`:660-662`（flush）、`:825-852`（onDispose/ON_STOP）；
  `data/RecordSyncCoordinator.kt:379-431`（`enqueueSave(flush)`）、`:434-464`（串行 drain）、
  `services/SidecarStore.kt:828-840`（失败写 pending）。
- 实测（真书《加缪作品精装版：局外人》，服务器 `records/ea1febdd723b9e3b8fbc2ee4.json`）：
  - 翻到第 215 页后退出前：`progress=0.5733, page=215, updatedAt=2026-12-10T06:30:09Z`
  - 翻一页后立刻按返回（<1.2s 防抖窗口）：`progress=0.576, page=216, updatedAt=2026-12-10T06:30:36Z`
  - 同一时刻 `reading-plan.json` 的 `updatedAt=06:30:35Z`，本机当天秒数 `47565→47634`，服务器同步为 `47634.0`。

### 3) App 前台每 ~3 分钟被动同步；启动即一次；先推后拉 — 完成

- `MainActivity.onStart/onStop` 调 `LibraryRepository.setForegroundActive(true/false)`；
  仓库内 loop 等 `library.json` ready 后立即跑一次，之后每 `180_000ms` 一次。
- 顺序：`pushAllPending(books)` → `syncReadingPlanNow(force=true)` → `syncHomeIndexNow()` →
  用 home.json 筛候选书 → `pullRecords(candidates)`（最多 10 本，iOS 同口径）。
- 自动路径没有冲突面板：只有状态图标（`RecordSyncCoordinator.handle(automatic=true)`），
  失败/冲突落 pending；只有用户手动点卡片才进 `LibraryScreen.startSync` 弹面板。
- 位置：`MainActivity.kt:41-50`；`data/LibraryRepository.kt:854-913`（loop/passive）、`:1042-1120`（home 同步）；
  `data/LibrarySync.kt:112-155`（`passivePullCandidates` 纯函数）；`data/RecordSyncCoordinator.kt:532-568`（push）、`:569-642`（pull）、`:751-801`（自动冲突落 pending）。
- 实测（真侧车反向改文件）：
  - 06:18:06 把服务器 `records/88282...json` 的 `progress` 改为 0.4242、`page=200`，同时改 home.json 条目；
    Android 在 **14:19:55**（约 1 分 49 秒内）把书架该书的 progress 变为 `0.4242`、currentPage `200`，
    且本机 baseline 拉到了 2 个 highlights + 1 个 bookmark。
  - 06:20:16 把服务器恢复为 0.3046 / page 166；Android 在 **14:23:34** 自动拉回 `0.3046` / page 166。
  - 06:24:42 把服务器 `reading-plan.json` 目标改为 55（`goalUpdatedAt=06:24:42Z`）；
    Android 在约 14:26:24 自动把 SharedPreferences 目标变为 55，服务器文件未被反向覆盖。
  - 启动即一次：安装/启动后 06:12:55Z（当地 14:12:55）`reading-plan.json` 被合并写入，
    当时尚未点过手动同步。

### 4) 「从服务器刷新书库」复用同一链路 — 完成

- 设置页「从服务器刷新书库」行改为调用 `library.fullSync()`，不再调用只刷新列表的
  `refreshRemoteLibrary()`；该行在 `syncStatus.running` 时显示转圈并禁用。
- 位置：`ui/screens/SettingsScreen.kt:660-692`；共用链路 `data/LibraryRepository.kt:930-1038`。
- 实测：点该行后 `bookself.sync.lastFullSyncAt` 从 `1796883345185` → `1796884577996`，
  摘要从 `拉取 272` 变为 `拉取 268`，证明它执行了完整同步而不只是列表刷新。

### 5) 阅读计划接通 `reading-plan.json`（身份绑定 / LWW / 每日每设备 max / 失败重试）— 完成

- 阅读目标仍以 SharedPreferences 为本机 UI 状态，但服务器真相是 `.bookself/reading-plan.json`：
  - 读远端 → `ReadingPlanRecord.merged(local, remote)`（`goalUpdatedAt` LWW、同秒取较大分钟；
    每天每设备 `max(seconds)`）→ 有变化才写回 → `applyPlan` 回写本机目标与其他设备 peer 秒数；
  - 同步元数据（`plan/base.json`、`plan/pending.json`）按服务器身份命名空间落在
    `Records/SyncMeta/<identityHash>/plan/`，切换服务器/目录不会串数据；
  - 失败先写 pending，下一轮前台同步 / 手动同步重放；旧 `reading-time-v1` 快照在 `runPlan` 中吸收，
    同设备按 max 合并不翻倍；成功后把本机设备时长写回旧目录。
- 位置：`data/RecordSyncCoordinator.kt:136-243`（计划同步、身份闸门、pending、旧快照回写）、
  `services/ReadingTimeSync.kt:176-204`（`runPlan` 返回 `PlanRunOutcome`）、
  `services/SidecarStore.kt:454-494`（`reading-plan.json` 读写/合并，既有契约未改）、
  `ui/screens/SettingsScreen.kt:195`（目标改动 0.8s 防抖触发同步）、`:780-808`（「同步阅读计划」按钮）。
- 实测：
  - Android 端把目标 45→50：服务器 `dailyGoalMinutes=50`，`goalUpdatedAt=2026-12-10T06:24:25Z`。
  - 服务器端把目标改为 55（新 `goalUpdatedAt`）：Android 目标自动变 55；随后 Android 改回 45，
    服务器 `goalUpdatedAt=2026-12-10T06:27:02Z`、目标 45。
  - 旧阅读时长吸收：服务器 `reading-time-v1/12fc...json` 的 2026-12-10 秒数 539.81 与计划中旧的
    268.43 合并后，`reading-plan.json` 保留 `539.8119560480118`（同设备 max，不翻倍）。
  - 失败重试：飞行模式下退出阅读后生成 `plan/pending.json`（当天 47675 秒）和
    `pending/ea1feb....json`（page 217 / progress .5786，reason 含 `SMB 操作失败`）；恢复网络后
    下一轮被动同步清空两个 pending，服务器记录变为 `progress=0.5786, page=217`、
    计划 `updatedAt=06:34:06Z`、当天秒数 47675。

### 6) 自动路径冲突不弹面板（落 pending + 图标）；删除墓碑不变 — 完成

- `SyncOutcome.Conflict` 在自动路径（阅读器保存 / retryPending / pushAllPending / prepareOnOpen）
  不产生任何 UI 弹窗；`handle(automatic=true)` 把本机一份写成
  `PendingEdit(reason="两端进度冲突，等待选择")`，并在卡片发布 `BookSyncState.CONFLICT` 图标。
  手动路径（书库卡片更多菜单）仍打开冲突对话框，选择后写回。
- 位置：`data/RecordSyncCoordinator.kt:469-486`（`syncNow(automatic)`）、`:751-801`（自动冲突落 pending）、
  `ui/screens/LibraryScreen.kt:202-228`（只有手动 `startSync` 才设置 `conflictPrompt`）。
- 实测：
  - 离线时本机 pending：`progress=0.5813, page=218, updatedAt=06:39:44Z`；
    随后把服务器记录改为 `progress=0.9, page=337, updatedAt=06:40:00Z`。
  - 网络恢复后的自动同步：pending 文件 reason 变为 `两端进度冲突，等待选择`，
    本机副本 `updatedAt=06:41:42Z`，服务器仍是 0.9 / 337（没有被覆盖）；详情页无对话框，
    书库卡片出现 `处理进度冲突` 图标。
  - 手动点「处理进度冲突」：弹出「阅读进度冲突」面板（本机 58%·218 页 vs 服务器 90%·337 页），
    选择「采用本机进度」后服务器变为 `progress=0.5813, page=218, updatedAt=06:43:07Z`，pending 清空。
- 删除墓碑：本轮没有改 `BookRecord.deletions`、合并/清洗、`RecordDeleteTombstoneTest` /
  `RecordDeletionMergeTest` 相关代码；全量测试包含两条墓碑用例且通过。

## 验证命令与结果

```bash
cd /Users/leo/Desktop/Bookself-Android
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果：`BUILD SUCCESSFUL`。解析 `app/build/test-results/testDebugUnitTest/*.xml`：
`xml=82 tests=598 failures=0 errors=0 skipped=1`；唯一 skip 为 `NasInteropTest.readIosRecordAndWriteBackOverSmb`
（需要真 SMB 凭据的既有 opt-in 用例）。

装机与 UI / 侧车核对：

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.leo.bookself/.MainActivity
adb shell uiautomator dump /sdcard/ui.xml
# NAS 真数据（宿主机直接读挂载）
cat /Volumes/personal_folder/Books/.bookself/reading-plan.json
python3 - <<'PY'
# 读 records/<key>.json、home.json 的 progress/updatedAt/deviceName 对比
PY
```

模拟器：`emulator-5554` / `bookself35`，`sys.boot_completed=1`，测试结束后保持运行；
飞行模式已恢复关闭（`airplane_mode_on=0`）。

## 已知限制

1. 首次「立即同步」在没有任何 baseline 的新装机上会读全部记录（本机 305 本 / 服务器 547 份记录），
   实测约 65 秒；后续有 baseline 后按记录修改时间跳过，约 35 秒。iOS 同样按 baseline+2s 跳过。
2. 前台被动拉取按 iOS 口径只取 home.json 里「另一台设备刚读过 / 进度变了」的最近 10 本；
   从未进过 home.json 的书记录只能靠手动全量同步拉取。
3. 被动拉取的触发信号是 home.json；若另一台设备只改 `records/<key>.json` 而不更新 home.json，
   3 分钟轮询不会发现，需手动同步。
4. `lastFullSyncAt/Summary` 只由手动「立即同步/从服务器刷新书库」更新；前台被动轮询不更新该行文案
   （与 iOS 一致，避免把后台轮询伪装成用户主动同步）。
5. 进程被杀后没有 WorkManager 后台同步；pending 要等下次前台启动 / 被动轮询 / 手动同步重试。
6. `ReadingPlan.syncReadingTime`（旧 `reading-time-v1` 单文件同步）仍留在类里但设置页不再暴露，
   新链路统一走 `reading-plan.json`；下次可删除该遗留入口。
7. 测试期间检测到另一台 iOS 客户端（`deviceName=macbook-pro.local`）在同一 NAS 上并发写 home 条目，
   测试时间线里有一次 home.json 的 progress 被 iOS 较新条目覆盖；这是跨端多客户端并发，不是 Android
   同步代码路径的异常，Android 未出现崩溃或数据丢失。

## 改动文件

- 新增 `app/src/main/java/com/leo/bookself/data/LibrarySync.kt`
- 修改 `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt`
- 修改 `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`
- 修改 `app/src/main/java/com/leo/bookself/services/ReadingTimeSync.kt`
- 修改 `app/src/main/java/com/leo/bookself/services/LocalRecordStore.kt`
- 修改 `app/src/main/java/com/leo/bookself/ui/screens/SettingsScreen.kt`
- 修改 `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`
- 修改 `app/src/main/java/com/leo/bookself/MainActivity.kt`
- 新增 `app/src/test/java/com/leo/bookself/data/LibrarySyncTest.kt`
- 新增本报告 `docs/AGENT-ANDROID-SYNC-REPORT.md`

工作区另有此前任务留下的 `BookPaginator.kt`、`HomeScreen.kt` 等未提交改动，不属于本轮同步改造。
