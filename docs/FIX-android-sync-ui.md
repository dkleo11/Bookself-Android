# Bookself Android UI 层同步修复报告（P1-1 / P1-2 / P1-3 / P2-5 / P2-9）

- worktree：`/Users/leo/Desktop/.bookself-wt/android-sync-ui-fix`
- 分支：`fix/android-sync-ui`（基线 `f764fe0`，本次未 push、未触碰主仓库、未启动/杀模拟器）
- 依据审计：`docs/AUDIT-android-sync-ui.md`（只读副本审计分支 `android-sync-ui-audit`）
- 代码白名单：`SettingsScreen.kt`、`LibraryScreen.kt`、`DetailScreen.kt`、`CommonComponents.kt`、`RecordSyncDialogs.kt`、`LibraryRepository.kt`（仅 P1-1/P2-5 的 scope 与取消摘要）、`app/src/test/`、本文件。`RecordSyncCoordinator.kt` / `SidecarStore.kt` 未改。

## 验证总览

全量命令（按任务指定环境变量 / JVM 参数）：

```bash
export JAVA_HOME="/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
GRADLE_OPTS="-XX:ReservedCodeCacheSize=64M" \
  ./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks \
  -Dorg.gradle.jvmargs="-Xmx4g -XX:ReservedCodeCacheSize=64M"
```

- `:app:assembleDebug`：BUILD SUCCESSFUL
- JVM 单测（解析 `app/build/test-results/testDebugUnitTest/*.xml`，111 个 XML）：
  - 基线：956 tests / 0 failures / 1 skipped
  - 修复后：**969 tests / 0 failures / 0 errors / 1 skipped**
  - 新增：`app/src/test/java/com/leo/bookself/ui/SyncUiFixTest.kt` 共 13 条，全部通过
- 所有变异均使用同一测试类（13 tests）取得真实红灯与断言文本，随后 `git checkout` 恢复并全绿。

## P1-1 设置页同步改由仓库长生命周期 scope 启动 + 取消语义

- **文件:行（修复后）**
  - `data/LibraryRepository.kt:1431-1433`：新增 `fun startFullSync() { scope.launch { fullSync() } }`，由仓库 `scope`（`SupervisorJob() + Dispatchers.IO`，`LibraryRepository.kt:204`）持有全量同步。
  - `data/LibraryRepository.kt:146-177`：新增可 JVM 单测的取消收尾纯函数：
    - `SYNC_CANCELLED_SUMMARY = "同步已取消"`
    - `fullSyncStatusAfter(current, report, cancelled, finishedAt)`：取消时仅 `running = false` + `lastSummary = "同步已取消"`，**保留旧 `lastSyncAt`**；正常完成才写 `lastSyncAt = finishedAt`、`lastSummary = report.summary`。
    - `fullSyncPrefsAfter(cancelled, report, finishedAt)`：取消时返回 `(null, "同步已取消")`，持久化只写摘要、不覆盖 `KEY_LAST_SYNC_AT`。
  - `data/LibraryRepository.kt:1444-1475`：`fullSync()` 增加 `var cancelled = false`；`catch (CancellationException)` 置位后重抛；`finally` 统一走 `fullSyncStatusAfter` / `fullSyncPrefsAfter`，取消时不再把半成品 `report.summary` 写进「上次同步」。
  - `ui/screens/SettingsScreen.kt:492`（「立即同步」）、`:657`（「从服务器刷新书库」）：由 `scope.launch { library.fullSync() }` 改为 `library.startFullSync()`；页面离开/旋转只销毁组合，不再取消同步。
- **改法**：页面只触发，不持有同步协程；仓库收尾区分取消与正常完成，取消态可跨重启保留「同步已取消」摘要而不伪造同步时间。
- **变异（真实结果）**
  - M1a：`fullSync` 收尾改回无条件写 `lastSyncAt/report.summary`，且设置页两处改回 `scope.launch { library.fullSync() }` → **红 2 条**：
    - `settingsScreenTriggersRepositoryScopedSync`：`设置页「立即同步」+「从服务器刷新书库」都应调用 library.startFullSync() expected:<2> but was:<0>`
    - `repositoryRunsFullSyncAndRefreshOnItsOwnScope`：`fullSync 取消分支必须记录 cancelled 并走可测收尾函数`
  - M1b：`fullSyncStatusAfter` / `fullSyncPrefsAfter` 改回无条件写时间与 `report.summary`（忽略 `cancelled`）→ **红 3 条**：
    - `cancelledFullSyncWritesCancelledSummaryAndKeepsLastSyncTime`：`取消不更新 lastSyncAt，保留上次成功时间 expected:<1700000000000> but was:<1800000000000>`
    - `cancelledFullSyncNeverFabricatesLastSyncTime`：`从未成功同步过，取消后也不能凭空出现上次同步时间 expected null, but was:<42>`
    - `cancelledFullSyncPrefsDoNotOverwriteLastSyncAt`：`取消时不得持久化新的 lastSyncAt expected null, but was:<500>`
  - 恢复后：13/13 全绿。
- **未测项**：未在模拟器/真机上做「点同步 → 切 Tab/旋转」的端到端验证；取消语义通过纯函数 + 源码接线断言覆盖，未构造 Android `Context` 驱动真实 `LibraryRepository.fullSync()` 协程取消。

## P2-5 配置切换后的 `refreshRemoteLibrary` 改由仓库 scope 执行

- **文件:行（修复后）**
  - `data/LibraryRepository.kt:1236-1245`：新增 `fun startRefreshRemoteLibrary(ensureContainerFor: Pair<ServerSettings, String>? = null)`；在仓库 `scope.launch` 中先（如传入）`runCatching { SidecarStore(...).ensureContainer() }`，再 `refreshRemoteLibrary()`。
  - `ui/screens/SettingsScreen.kt:316`（`onActivate`）、`:325`（`onDelete`）、`:356-358`（`onSave`，传 `ensureContainerFor = draft to secret`）、`:574`（主屏 profile 点击）：全部改为 `library.startRefreshRemoteLibrary(...)`，不再用页面 `rememberCoroutineScope`。
  - `ui/screens/LibraryScreen.kt:457`：书库页自动刷新 `LaunchedEffect` 也从页面内 suspend 调用改为 `library.startRefreshRemoteLibrary()`（同类页面取消问题一并收敛）。
- **改法**：配置切换/保存后的容器确保与列表刷新都在仓库长生命周期 scope 完成，离开设置页不取消，新服务器不会静默停在旧列表。
- **变异（真实结果）**
  - `SettingsScreen` 四处改回 `scope.launch { library.refreshRemoteLibrary() }`（`onSave` 恢复 ensureContainer + refresh 页面协程）→ **红 1 条**：
    - `settingsScreenTriggersRepositoryScopedSync`：`设置页不得再用页面 scope 启动 refreshRemoteLibrary`
  - 恢复后：13/13 全绿。
- **未测项**：未在模拟器验证切换服务器后立即切 Tab 的实际刷新完成时序；`ensureContainer` 的真实 SMB 调用未在 JVM 测试中执行（仅源码接线断言）。

## P1-2 UI 统一读取 `Book.isFinishedResolved`

- **文件:行（修复后）**
  - `ui/screens/LibraryScreen.kt:105-116`：`ShelfFilter` 改为 `internal` 便于单测；`FINISHED -> book.isFinishedResolved`、`UNFINISHED -> !book.isFinishedResolved`（筛选与「藏书」sheet 计数 `LibraryScreen.kt:1301-1306` 共用 `matches`）。
  - `ui/screens/DetailScreen.kt:72-85`：新增 `detailActionTitle(book, downloading)` 与 `shouldOfferMarkFinished(book)`，内部一律读 `book.isFinishedResolved`；`:118` 主按钮改用 `detailActionTitle`；`:272` 收尾提示改用 `shouldOfferMarkFinished`；`:392-411` 头部勾选图标/无障碍文案/着色统一读 `val finished = current.isFinishedResolved`。
  - `ui/components/CommonComponents.kt:216-220`：新增 `toggleFinishedMenuLabel(book)`（读 `book.isFinishedResolved`）；`:264` 卡片「更多」菜单改用该函数。
- **改法**：书库筛选/计数、详情按钮与提示/头部图标、更多菜单全部改为归一化字段，与 `Book.progressText`（100% 有打开证据显示「已读完」）不再自相矛盾；对照 iOS 1.1.2 的 `normalizedFinished` 口径。
- **变异（真实结果）**
  - 上述读点全部改回裸 `.isFinished`（LibraryScreen filter、DetailScreen 两个 helper + 头部、CommonComponents helper）→ **红 3 条**：
    - `shelfFilterUsesResolvedFinishedForHundredPercentBook`：`100% 有打开证据必须落进「已读完」筛选`
    - `detailAndMenuReadResolvedFinished`：`expected:<[重新]阅读> but was:<[继续]阅读>`
    - `uiReadsResolvedFinishedInsteadOfRawFlag`：`ui/screens/LibraryScreen.kt 仍裸读 isFinished：[.isFinished, .isFinished]`
  - 恢复后：13/13 全绿。
- **未测项**：未做 Compose UI 渲染测试（项目无 Robolectric/Compose UI test 依赖），详情页/菜单/筛选实际视觉通过纯函数与源码读点断言覆盖；占位 100%（0 页且从未打开）保持「100% / 未读完」口径已有原测试覆盖。

## P1-3 书库「从服务器刷新书库」与设置页对齐

- **文件:行（修复后）**
  - `ui/screens/LibraryScreen.kt:563-573`：`+` 菜单「从服务器刷新书库」由 `scope.launch { library.refreshRemoteLibrary() }` 改为 `library.startFullSync()`，与设置页同名入口共用仓库级全量同步（刷新书库 + 推/拉记录 + 阅读计划 + home.json + 收藏夹），并在 `syncStatus.running` 时禁用菜单项。
  - `ui/screens/LibraryScreen.kt:165`：收集 `library.syncStatus` 供菜单禁用判断。
- **改法**：两处同名入口行为统一，且都跑在仓库 scope。
- **变异（真实结果）**
  - 菜单改回 `scope.launch { library.refreshRemoteLibrary() }` → **红 1 条**：
    - `libraryRefreshMenuUsesRepositoryFullSync`：`书库「从服务器刷新书库」菜单必须调用 library.startFullSync()`
  - 恢复后：13/13 全绿。
- **未测项**：未在设备上实际点击菜单验证全流程；行为由源码接线断言约束。

## P2-9 冲突弹窗 `syncProgressText` 口径与保护

- **文件:行（修复后）**
  - `ui/components/RecordSyncDialogs.kt:65-82`：`syncProgressText(record)` 重写：
    - `!progress.isFinite()` → `"未读"`（NaN/±Infinity 不再传给 `roundToInt` 抛 `IllegalArgumentException`）；
    - `progress >= 1.0` → `"已读完"`（不再显示「已读 100%」）；
    - `<= 0` → `"未读"`；
    - `0 < progress < 1` 用 `floor(clamped * 100 + 0.5).toInt()`（与 `Book.progressText` 同一 half-up 口径，`<1%` 显示 `已读 <1%`），有页码时追加 ` · 第 N 页`。
  - 导入由 `roundToInt` 换成 `kotlin.math.floor`（`RecordSyncDialogs.kt:46`）。
- **变异（真实结果）**
  - 改回旧实现 `(progress.coerceIn(0.0,1.0)*100).roundToInt()` → **红 3 条**：
    - `conflictProgressShowsFinishedInsteadOfReadHundred`：`expected:<已读[完]> but was:<已读[ 100% · 第 100 页]>`
    - `conflictProgressGuardsNonFiniteAndUnread`：`java.lang.IllegalArgumentException: Cannot round NaN value.`
    - `conflictProgressMatchesMainUiRoundingAndPageSuffix`：`expected:<已读 [<1]% · 第 3 页> but was:<已读 [0]% · 第 3 页>`
  - 恢复后：13/13 全绿。
- **未测项**：未做冲突弹窗 Compose 渲染截图验证；文案与边界由 JVM 纯函数测试覆盖。

## 新增测试清单

`app/src/test/java/com/leo/bookself/ui/SyncUiFixTest.kt`（13 条）：

- P1-1：`cancelledFullSyncWritesCancelledSummaryAndKeepsLastSyncTime`、`cancelledFullSyncNeverFabricatesLastSyncTime`、`completedFullSyncUpdatesTimeAndSummary`、`cancelledFullSyncPrefsDoNotOverwriteLastSyncAt`、`repositoryRunsFullSyncAndRefreshOnItsOwnScope`、`settingsScreenTriggersRepositoryScopedSync`
- P1-2：`shelfFilterUsesResolvedFinishedForHundredPercentBook`、`detailAndMenuReadResolvedFinished`、`uiReadsResolvedFinishedInsteadOfRawFlag`
- P1-3：`libraryRefreshMenuUsesRepositoryFullSync`
- P2-9：`conflictProgressShowsFinishedInsteadOfReadHundred`、`conflictProgressGuardsNonFiniteAndUnread`、`conflictProgressMatchesMainUiRoundingAndPageSuffix`

## 边界与未覆盖

- 未改 `RecordSyncCoordinator.kt` / `SidecarStore.kt`（属 `fix/android-sync-check`，已固定）；本报告不涉及 P1-4 / P2-1 等协调器内部问题。
- 未启动/杀模拟器，无真机 UI 交互、旋转、切 Tab 端到端冒烟；这些由「仓库 scope 启动 + 源码接线断言 + 纯逻辑单测」间接保证。
- 未修改 `App.kt` / `HomeScreen.kt` 中其它 `refreshRemoteLibrary()` 调用（白名单外），仍由各自页面/应用 scope 启动。
