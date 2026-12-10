# Android 审计（第 4 轮）：分页取消 / 落页闸门 / 滑杆防抖 / 图标切换 / 记录路由 + 全局剩余项

- 仓库：`/Users/leo/Desktop/Bookself-Android`，基线提交 `a2fefe0`，工作区未提交改动即基线（本轮未 checkout/reset/stash/commit/clean）。
- 本轮角色：唯一 Android 改动者；未碰 `build.gradle.kts`、`docs/PARITY.md`、`/Users/leo/Desktop/Bookself`。
- 验证命令：`./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks`（JAVA_HOME=x64 / ANDROID_HOME 本机 SDK）。
- 结果：**587 tests / 0 failures / 0 errors / 1 skipped**（解析 `app/build/test-results/testDebugUnitTest/*.xml`，80 个 XML；基线 578，本轮新增 9 个用例）。
- 方法：只读源码 + 对照 `docs/BUG-AUDIT-ANDROID.md`、`docs/BUG-AUDIT-ANDROID-UI.md`，只改「修法确定且能用 JVM 单测盖住」的项；需真机的 P2-21/P2-22 未动。

---

## P0

**本轮未发现新的 P0（数据丢失 / 串库 / 崩溃 / 跨端契约不一致）。**

下面 P1-2 的「串库读」原本是 P0 级风险（另一台服务器同路径书的记录会被读给本书），本轮已修并加了闸门；按修复前影响面记录在 P1。

---

## P1

### P1-1 删除书签 / 笔记 / 标注不写删除墓碑 → 跨端「删了又出现」（已修）

- **文件:行**
  - 修复前：`ui/screens/ReaderSession.kt:183-216`（`toggleBookmark` 只 `filterNot`，不交出被删 id）；
    `ui/screens/ReaderScreen.kt:1602-1607`（移除书签）、`:2130-2137`（清空笔记 = 删除）、`:2636-2649`（移除重点标示）三处都只改列表；
    全仓 `grep "RecordDeletion("` 在 `app/src/main` 里**只有 model 定义，没有任何写入点**。
  - 修复后：`model/BookRecord.kt:163-180`（`BookRecord.deleting(kind, ids, at)`）；`ui/screens/ReaderSession.kt:183-216`（`BookmarkToggle.removedIds`）；`ui/screens/ReaderScreen.kt:1608-1613`、`:2135-2145`、`:2643-2660`。
- **用户后果**：model 层的合并逻辑（`mergeRecords` → `applyingDeletions`）依赖墓碑压制被删条目；没有墓碑时，`mergeByID` 按 id 做**并集**，另一台设备 / 服务器副本里残留的同 id 条目会被并回来。表现：iPhone 上删掉的标注/笔记，Android 同步后重新出现；Android 删掉的书签，在服务器侧车合并时复活。属跨端数据一致性问题（不是本机丢失，但用户的删除操作静默失效）。
- **修法**：删除时把被删条目 id 写成 `RecordDeletion(kind, deletedAt = now)`，经 `mergeDeletions` 去重（同 id 只留最新墓碑）；`toggleBookmark` 把命中的书签 id 交回调用方；三处调用点统一 `copy(...).deleting(kind, ids, now)`，`updatedAt` 与墓碑共用同一个 `now`。
- **单测**：`app/src/test/java/com/leo/bookself/model/RecordDeleteTombstoneTest.kt`（6 例：写入墓碑后与旧副本合并不再复活、笔记/标注各自 kind、无删除不造墓碑、重复删除只留一条最新墓碑、墓碑不误伤其它 kind/id、删除后用新 id 重建不被旧墓碑压掉）；`ReaderSessionTest` 的书签用例新增 `removedIds` 断言。
- **是否已修**：**是**。

### P1-2 书的服务器身份匹配不到 profile 时，读/写仍会落到「当前激活服务器」→ 同路径记录串库（已修）

- **文件:行**：`services/RecordRouter.kt:46-57`（`load`）、`:81-96`（`save`）、`:129-142`（新增 `bookProfileExists`）、`:119-127`（`profileForBook` 保留 active 回退）。
- **用户后果**：删掉某台服务器的 profile（或书来自一台已不存在的服务器）后打开这本书：`profileForBook` 把路由退回 active，而侧车 key 只由 `remotePath` 派生（`SidecarStore.bookKeyForRelativePath`）。若 active 服务器上恰好有同名同路径的书，`load` 会把**那本书**的进度/书签读给当前书（打开就跳页、书签对不上）；`save` 则会把当前书记录写进另一台服务器的 `.bookself/records/`。读路径由阅读器真实调用（`ReaderScreen.kt:712` → `LibraryRepository.kt:1246`）。
- **修法**：新增纯函数 `bookProfileExists(book, profiles)`：`remoteShelfIdentity == null`（老书）→ true；有身份 → 必须有 `serverIdentityFor(profile)` 完全相等。`load`/`save` 在访问远端前先过闸门，false 时退回本机回退记录（`usedLocalFallback = true`，阅读器已有「连不上服务器，显示本机保存的阅读进度」提示）。`profileForBook` 的 active 回退保持原契约（老书与保存兜底需要它），不参与远端读写决策。
- **单测**：`RecordRouterProfileTest` 新增 `deletedProfileBlocksRemoteReadAndWriteEvenThoughRoutingFallsBack` / `legacyBookWithoutIdentityMayUseTheActiveProfile` / `matchingIdentityAllowsRemoteAccess`；原 5 例保持通过。
- **是否已修**：**是**。

### P1-3 分页取消会不会漏接在途结果 →「永远排版中」（复核结论：不成立）

- **文件:行**：`services/BookPaginator.kt:524-562`（`paginate` / `cancelledResult`）、`:606-700`（`paginateFresh` 的取消检查）、`:866-...`（`restoreSnapshot`）；`ui/screens/ReaderScreen.kt:989-1057`（`LaunchedEffect` + `finally`）、`:1026-1030`；`ui/screens/ReaderSession.kt:62-63`（`acceptPaginationResult`）。
- **复核证据**：
  1. 取消结果**不会**被当成可用排版：`paginate` 在入口/现算入口/每章/每页/装配阶段检查 `isCancelled`，命中抛 `PaginationCancelled`（`CancellationException` 子类），`paginate` 捕获后返回 `cancelled = true` 的空结果；`acceptPaginationResult` 显式要求 `!cancelled && pages.isNotEmpty()`，`ReaderScreen.kt:1026` 直接 `return@LaunchedEffect`——不换页、不 memo、不落盘。
  2. memo/缓存/页蓝图确实未写盘：磁盘缓存只在 `persistPagination`（`BookPaginator.kt:548`、`:585-600`）写；取消路径在 `:543-546` 已 return，走不到。`PaginationMemo.put` 只在 `cached == null && acceptPaginationResult` 后执行（`ReaderScreen.kt:1026-1030`）。`PaginationCancelTest.cancelledResultIsNotWrittenToDisk` 直接断言缓存目录 0 文件。
  3. 新 effect 一定接管 pending：参数变化 → 旧协程被取消 → 新 `LaunchedEffect` 先 `paginationPending = true` 再完成 `finally { if (isActive) paginationPending = false }`；旧协程 `isActive == false` 时不清 pending 是刻意的（避免把新 effect 刚置的 true 抹掉）。正常参数变化不会出现「无人接手」。
  4. 落页只有一条持久化路径：`pageIndex` 只有两处赋值——`goToReadingPage`（`ReaderScreen.kt:643-655`，走 `planPageLanding`）与重排后的 `pageIndex = restoredIndex`（`:1052`，程序化，不写记录、不置 `userMovedPage`）；`OnStop`/`onDispose` 的 `persistProgress(pageIndex)`（`:831`、`:844`）也受 `userMovedPage` 闸门（`:597-599`）约束。**没有第二条绕过 `planPageLanding` 的落页/写进度路径。**
- **残留（P2，未修，见 P2-1）**：effect 有两处「在置 `paginationPending = true` 之前就 return」的早退（`chapters == null`、版心 < 120dp），若它们恰好是最后一次参数变化，`pending` 会停在 true（提示层不消失）。这不是取消漏接，且仅影响提示层、无 JVM 可测路径，本轮不改。
- **是否已修**：不成立（无需修）；残留记 P2-1。

---

## P2

### P2-1 分页 effect 早退可能留下 `paginationPending = true`（未修）

- **文件:行**：`ui/screens/ReaderScreen.kt:996`（`chapters ?: return`）、`:1001`（`pageBoxIsUsable` 早退）、`:1002`（置 true）、`:1057`（只在 `isActive` 时清）。
- **用户后果**：重排途中窗口尺寸跌到不可用（极窄分屏 / 过渡帧）或 `chapters` 变空时，最后一次 effect 没跑到 `finally`，旧页上会一直叠着「正在排版…」提示（不影响翻页与数据）。
- **修法**：在两条早退分支显式 `paginationPending = false`（或把「是否排版中」改成 `pages.isEmpty() || 正在算` 的派生状态）。属 Compose 行为，JVM 单测盖不住，本轮未改。
- **是否已修**：**否**。

### P2-2 `AppIconController` 不是进程单例，"进程级 scope" 只在实例内成立（未修）

- **文件:行**：`services/AppIconController.kt:138`（`switchScope` 为实例字段）、`:140`（`_switchState` 为实例字段）、`:144-155`（`selectAsync`）；`ui/components/AppIconPicker.kt:61`（每次进入设置页 `remember` 新建 controller）；`BookselfApp.kt:24`（启动 `reconcile()`）。
- **用户后果**：① 进程重建后状态从系统 alias 读回**成立**：`currentId()` 读 `PackageManager.getComponentEnabledSetting`，启动 `reconcile()` 会把「0 个入口 / 多个入口 / 旧 `.IconBrown`」收敛成恰好一个。② 失败**不会重复弹提示**：错误只是 `switchState.errorMessage` 的一行文字，下一次 `selectAsync` 会 `copy(pendingId, errorMessage = null)` 清掉，不是 Toast/Dialog，也没有重试逻辑。③ 残留：用户在切换瞬间离开设置页再进入，新 controller 重新读系统值；若旧 controller 的切换在「新 controller 初始化之后」才落定，新实例仍显示旧值（旧 scope 不取消，但没人观察它的 StateFlow）。短暂不一致，非数据问题。
- **修法**：把 controller 提成进程单例（`companion object` 缓存 application-context 实例），页面只 `collectAsState`；无 JVM 单测可盖（依赖 PackageManager），本轮未改。
- **是否已修**：**否**（仅记为 P2）。

### P2-3 设置页 800ms 轮询 SharedPreferences（未修）

- **文件:行**：`ui/screens/SettingsScreen.kt:243-250`（`while (true) { delay(800) ... }`）。
- **用户后果**：设置页停留期间每 0.8s 比较一次 profiles 并可能触发重组，墨水屏/低端机多耗电；页面销毁才停。
- **修法**：`ServerSettingsStore` 已有 `onChanged` 回调，改成 `StateFlow` 让设置页 `collectAsState`（或轮询间隔 ≥2s 且 `ON_STOP` 暂停）。UI/生命周期改动，无 JVM 单测，本轮未改。
- **是否已修**：**否**。

### P2-4 封面在组合期做 `File.exists`（未修）

- **文件:行**：`ui/components/CommonCover.kt:48`（`CoverStore.coverFileExists(context, coverName)`）、`:51`（`File(CoverStore.fileFor(...))` 在主线程组合）。
- **用户后果**：书库/首页快速滚动时每个可见封面、每次重组都查一次磁盘；封面后来生成也不会通知（只能靠重组）。
- **修法**：按 `coverName` 缓存存在性（或在 Book 上带 `coverReady`），改为 `AsyncImage` 的 error 槽回退生成封面。Android API 依赖，无 JVM 单测，本轮未改。
- **是否已修**：**否**。

### P2-5 同步状态图标把「动作」当内容描述；冲突选项仍缺单选语义（未修）

- **文件:行**：`ui/components/RecordSyncDialogs.kt:109-114`（`contentDescription = syncMenuLabel(state)`，失败时读「重试同步」，但图标不可点）；`:193-214`（`ConflictOption` 仍是 `clickable`，没有 `Role.RadioButton` / `selected` 语义）。
- **用户后果**：TalkBack 会读「重试同步」并引导用户点击一个不可点的状态图标；冲突对话框的两个进度选项不会被读成单选组/已选状态，只能靠「已选择」文本。
- **修法**：状态图标配独立 `stateDescription`；`ConflictOption` 改用 `Modifier.selectable(selected, role = Role.RadioButton)`。a11y 语义改动，无 JVM 单测，本轮未改。
- **是否已修**：**否**。

### P2-6 主题只改状态栏图标明暗，不改导航栏（未修）

- **文件:行**：`design/Theme.kt:61-69`（只设 `isAppearanceLightStatusBars = !dark`，`navigationBarColor` 透明）。
- **用户后果**：浅色主题、透明手势导航栏下，系统导航条图标可能仍是白色，在白底页面底部几乎不可见。
- **修法**：同时 `isAppearanceLightNavigationBars = !dark`（两套 bars 都随 `appearanceMode` 重新应用）。无 JVM 单测，本轮未改。
- **是否已修**：**否**。

### P2-7 `folders` 独立路由仍是死入口，且会直接写 active profile（未修）

- **文件:行**：`App.kt:144`（`onBrowseFolders = { nav.navigate("folders") }`，设置页从未使用该参数）、`App.kt:184-...`（`folders` 路由 `onSelect` 直接写 `settingsStore.settings`）。
- **用户后果**：当前不会触发（设置页用内嵌 FolderBrowser）；若将来接上，编辑**非当前**服务器时会改到 active profile 的目录，造成串配置。
- **修法**：删掉未使用的 `onBrowseFolders` 参数与 `folders` 路由，或改成携带 profileID 的草稿入口。路由改动无 JVM 单测，本轮未改。
- **是否已修**：**否**。

### P2-8 `P2-19`（scroll 回调置脏 `userMovedPage`）在当前代码已不适用

- **文件:行**：`ui/screens/ReaderScreen.kt` 已无 `onScrollOffset` / `reportVisibleOffset`（全文件 grep 0 命中）；正文按页切分后页内不再滚动。
- **结论**：原报告条目失效；`userMovedPage` 只由 `planPageLanding` 的 `UserTurn/UserJump` 置位（`:652`）。记为「已随重排移除」。

### P2-9 滑杆防抖的补交路径（复核结论：不成立，无丢失）

- **文件:行**：`ui/screens/ReaderScreen.kt:390-413`（`rememberSliderCommit`：`LaunchedEffect(pending)` 250ms 防抖，`target == appliedNow` 直接 return 避免二次提交）、`:3240-3243`（字号面板：`rememberUpdatedState(commitNow)` + `DisposableEffect onDispose` 补交）、`:3386-3397`（自订主题四滑杆 `commitAll`）。
- **复核证据**：拖动松手 → `onValueChangeFinished = commitNow` 立即提交；面板在 250ms 内被关掉 → `onDispose` 调 `commitNow` / `commitAll` 补交（旋转销毁组合同样走 `onDispose`，`onFontSize` 写的是进程级 SharedPreferences，不随组合丢失）。防抖 effect 醒来时 `target == appliedNow` 直接返回，不会重复应用。`DisposableEffect` 补交会无条件提交四份值，但未动过的值相等、不会触发额外重排，只是多一次同值 prefs 写。
- **仅存残余**：拖动后**不松手**且进程被杀（防抖窗口内）会丢这最后一次值——与「停手才提交」的设计一致，非回归。
- **是否已修**：不成立（无需修）。

### P2-10 全局剩余项状态（对照两份审计文档复核）

| 审计项 | 文件:行 | 当前状态 |
|---|---|---|
| UI P2-4 收藏夹加载吞 `CancellationException` | `LibraryScreen.kt:300-315` 已改为 `library.loadCollections(...)` | 已修（不再页面内 `runCatching`） |
| UI P2-5 收藏夹错误显示位置/重试 | `LibraryScreen.kt:318-334` + 仓库 `collectionRepoState` | 已修（错误随仓库状态回传） |
| UI P2-6 MIME 过滤挡掉有效 EPUB/PDF | `LibraryScreen.kt:488` 已为 `arrayOf("*/*")` | 已修 |
| UI P2-7 导入无可见进度 | `LibraryScreen.kt:157/339-340/477`（`importRunning` 只用在被立即关闭的菜单项里；任务本身已仓库级 `startImport`） | **部分修**：孤儿书/取消问题已修，页面级导入进度仍不可见 |
| UI P2-9 搜索结果一次性组合 | `SearchScreen.kt:223` 已用 `LazyColumn` | 已修 |
| UI P2-12 设置页 800ms 轮询 | `SettingsScreen.kt:243` | 未修（见 P2-3） |
| UI P2-13 删除服务器无二次确认 | `SettingsScreen.kt:1260-1282`（`pendingDelete` AlertDialog） | 已修 |
| UI P2-14 测试连接状态不随字段失效/吞取消 | `SettingsScreen.kt:1370-1405`（各字段 `status = null`）、`:1465-1480` | 已修 |
| UI P2-28 详情页组合期探文件 | `DetailScreen.kt:110`（`produceState`，IO） | 已修 |
| UI P2-29 封面组合期 `File.exists` | `CommonCover.kt:48` | 未修（见 P2-4） |
| UI P2-31 同步图标/冲突单选语义 | `RecordSyncDialogs.kt:111`（状态图标）、`:193-214`（`ConflictOption`） | 未修（见 P2-5） |
| UI P2-34 `folders` 死路由 | `App.kt:144`、`:184` | 未修（见 P2-7） |
| UI P2-35 导航栏图标明暗 | `Theme.kt:65` | 未修（见 P2-6） |
| 数据 P2-4 `catch(Exception)` 吞取消（更新检查/下载） | `UpdateChecker.kt:336` 有 `catch CancellationException throw`；`LibraryRepository.kt:1142-1146` 同 | 已修 |
| 数据 P2-9 RemoteCover EOCD 不校验 comment | `services/RemoteCover.kt:185-196` 已校验 `commentLength` | 已修 |
| 数据 P2-2 迁移结果不落盘（恒假条件） | `LibraryRepository.kt:357-359`（`if (shelf != books) save(immediate = true)`） | 已修 |
| 数据 P2-12 本机记录写失败静默 | `LocalRecordStore.kt:77-85`（置 `syncFailed` 位）；`LibraryRepository.kt:1284-1287` | 已修 |
| 数据 P1-5 坏记录当「没记录」 | `LocalRecordStore.kt:41-58`（归档 `.corrupt-*` + 提示位） | 已修（本机侧） |
| 数据 P1-1（历史坑 7）程序化落页写进度 | `ReaderSession.kt:40-54` + `ReaderScreen.kt:637-655/597-599` | 已修（上一轮 `planPageLanding` 闸门；本轮复核无绕过） |

---

## 五个怀疑点结论（逐个）

1. **分页取消漏接 / 永远排版中**：**不成立**。取消结果带 `cancelled` 标志且被 `acceptPaginationResult` 拒绝；memo/磁盘缓存/页蓝图在取消路径上都走不到写点；新 effect 接管 `paginationPending`；落页只有 `goToReadingPage → planPageLanding` 一条写记录路径，重排后的 `pageIndex = restoredIndex` 是程序化且不写记录。残留 `paginationPending` 早退记 P2-1（提示层，非数据）。
2. **滑杆防抖补交会丢最后一次提交**：**不成立**。`onValueChangeFinished` 与 `DisposableEffect onDispose` 双保险，旋转/关面板都会执行 `commitNow`；防抖 effect 有 `target == appliedNow` 去重，不会二次应用。仅「按住不放时进程被杀」会丢（设计内）。
3. **图标切换进程级 scope + StateFlow**：**部分成立**。进程重建后从系统 alias 读回 + 启动 `reconcile()` 一致（成立）；失败不会重复弹提示（不成立，错误只是状态里一行文字，下次选择即清除）；但 controller 是**每次进入设置页新建的实例**，`switchScope`/`switchState` 并非进程级单例——离开页面再进入时，若旧实例的切换随后才落定，新实例会短暂显示旧值（记 P2-2，未修）。
4. **RecordRouter 非活动 profile 密码 / 静默失败 / 错目录**：密码**可读**（按 `profileID` 分区存于 EncryptedSharedPreferences，`ServerSettings.kt:202-209`）；读不到时**不是静默**（profile 未配置或 SMB 抛错 → `usedLocalFallback` → 阅读器弹「连不上服务器，显示本机保存的阅读进度」）；写**不会**进错目录（阅读器保存走 `RecordSyncCoordinator`，身份 ≠ active 时只写本机镜像并标「属于其他服务器」）；但**读**原先会落到 active 服务器、同路径书存在串库风险——**已修**（P1-2，`bookProfileExists` 闸门）。
5. **全局剩余项（数据完整性优先）**：本轮抓到并修掉最实质的一条——删除书签/笔记/标注**从不写墓碑**，跨端并集合并会把删除复活（P1-1）。书被移除后的状态（详情空路由 P2-33、`update()` 丢弃已移除书）在上一轮已修；`P2-19` 已随「页内不再滚动」失效。其余剩余项集中在 UI/性能/a11y（P2-1..P2-7），均无 JVM 可测路径，本轮只记录不改。

---

## 本轮改动文件

- `app/src/main/java/com/leo/bookself/model/BookRecord.kt`（新增 `BookRecord.deleting`）
- `app/src/main/java/com/leo/bookself/ui/screens/ReaderSession.kt`（`BookmarkToggle.removedIds`）
- `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`（三处删除入口写墓碑）
- `app/src/main/java/com/leo/bookself/services/RecordRouter.kt`（`bookProfileExists` 读写闸门）
- `app/src/test/java/com/leo/bookself/model/RecordDeleteTombstoneTest.kt`（新增 6 例）
- `app/src/test/java/com/leo/bookself/services/RecordRouterProfileTest.kt`（新增 3 例）
- `app/src/test/java/com/leo/bookself/ui/screens/ReaderSessionTest.kt`（2 例补 `removedIds` 断言）
- `docs/AUDIT-ROUND4-ANDROID.md`（本文件）

未改：`build.gradle.kts`、`docs/PARITY.md`、任何需要真机才能验证的阅读器几何（P2-21/P2-22）。
