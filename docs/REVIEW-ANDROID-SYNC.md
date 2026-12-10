# Android 同步改造只读审查

审查日期：2026-12-10（CST）
审查对象：`docs/AGENT-ANDROID-SYNC-REPORT.md` 及 `MainActivity.kt`、`data/LibrarySync.kt`、`data/LibraryRepository.kt`、`data/RecordSyncCoordinator.kt`、`services/ReadingTimeSync.kt`、`services/LocalRecordStore.kt`、`ui/screens/SettingsScreen.kt`、`ui/screens/ReaderScreen.kt`（仅 sync hunk）、`data/LibrarySyncTest.kt`。
约束：只读；未改源码/测试/既有报告；未 commit；`ui/screens/HomeScreen.kt` 是另一代理工作区，未审。
验证：已执行 `./gradlew :app:testDebugUnitTest --rerun-tasks`（JAVA_HOME=`~/.android-java-home-x64`），未启动/重启模拟器、未使用 adb。

---

## 结论

报告描述的“立即同步 / 3 分钟被动同步 / 阅读计划并表 / 自动冲突不弹面板”主方向基本落地，但存在一个可导致**服务器进度静默回退**的 P0：拉取只写 baseline、不更新本机镜像；之后打开同一本书时，`prepareOnOpen` 会把本机旧镜像又推回服务器。该路径不是测试时序里的偶发窗口，而是“先被动/手动拉到其他设备进度，再打开这本书”的常规操作。

另有 P1：进程被杀在“本机镜像已落盘、远端尚未写成功”之间时没有任何 pending 文件，`pushAllPending` 不扫描 mirror，因此前台轮询/手动推送不会自动补传；以及 `reading-plan.json` 在 Android 端用直接覆盖写（iOS 用 `writeAtomically`），存在半文件读取/并发覆盖窗口。

报告中的 JVM 测试数字可复跑；模拟器/侧车实测数字不能在本审查约束下复跑，但侧车残留文件能对上报告后半段的终值（见文末）。

---

## P0

### P0-1 远端进度被拉取后，本机旧镜像在下次开书时被推回，服务器进度静默回退

**位置**
- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt:492-506`：`prepareOnOpen` 只要本机有 pending 或 mirror 有内容（`:504 if (pending == null && !hasBody(mirror)) return null`）就调用 `syncNow(automatic = true)`。
- `RecordSyncCoordinator.kt:481`：`syncNow` 选择本地记录的顺序是 `queuedLatest ?: localMirror(book) ?: pendingConflict?.local ?: stubRecord(book)`；拉取后 mirror 仍是旧进度。
- `RecordSyncCoordinator.kt:569-620`：`pullRecords` 只做 `store.loadRecord(key)` → `meta.writeBaseline(key, remote)`（`:620`），**没有把 remote 写回 mirror**，也只通过 `onPulled`（`LibraryRepository.kt:900-902`、`:1003-1005`）更新书架，不更新 `RecordSyncCoordinator.writeMirror` 的文件。
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt:636-639`：`BookRecordSyncPlanner` 看到“local 与 base 不同、remote 与 base 相同”时直接 `Push(mergeRecords(remote, local))`，没有先判断 local 是否比 base 旧。
- `SidecarStore.kt:798-804`：push 时把 `updatedAt = now()`，于是旧进度以“当前时间”写回服务器。

**可复现场景（全部在真实同步链路内）**
1. 本机曾读某服务器书到 30%，mirror、baseline 均为 0.30；退出时已同步。
2. 另一台设备把同一本书读到 90%，服务器 record 的 `progress=0.90`、文件 mtime 新于 baseline。
3. Android 前台被动同步（或手动“立即同步”）的 `pullRecords` 拉到 0.90：baseline 写成 0.90、书架显示 0.90，但 mirror 仍是 0.30。
4. 用户从书架打开这本书：`ReaderScreen.kt:694` 调用 `prepareRecordOnOpen`；`prepareOnOpen` 看到 mirror 有 body，调用 `syncNow`。
5. planner 以 baseline=0.90、local(mirror)=0.30：`localChanged=true`、`remoteChanged=false` → `Push(mergeRecords(remote, local))`，把 0.30 以 `updatedAt=now` 覆盖回服务器；随后 Reader 才加载记录，打开的也是 0.30 的旧页。

**证据/后果**
- 这不是“两端都改”的冲突，`guardedSave` 的 expectedRemote 仍是 0.90，因此写入会成功，不会触发 Stale/Conflict。
- `seed` 其实已经能看出这个问题：`RecordSyncCoordinator.kt:662-672` 用 `bodyDiffers(mirror, base)` 把陈旧 mirror 标成 `NOT_SYNCED`；但 UI 的“同步阅读记录”正是调用 `syncNow`，会把旧值推上去。
- 影响：跨设备进度/页码回退；随后另一台设备再拉取会继续传播旧值；阅读计划/首页口径不受影响，但阅读记录契约被破坏。
- 建议：`pullRecords` 成功拉取后同步写入 mirror（或至少在 `prepareOnOpen`/`syncNow` 先比较 mirror 与 baseline 的 `updatedAt`，mirror 更旧时走 pull/不回推）；并在 `BookRecordSyncPlanner` 增加“local 比 base 旧”的保护。

---

## P1

### P1-1 “退出/进后台立即上传”只保证镜像落盘，不保证远端；镜像是唯一副本时没有 pending 可重试

- `RecordSyncCoordinator.kt:397-405`：`flush=true` 时用 `runBlocking { withContext(Dispatchers.IO + NonCancellable) { saveMirror(...) } }` 同步写 mirror；之后才入队并由 `drain` 异步做 SMB。**主线程会等待一次本地原子写**（`onDispose` / `ON_STOP` 都在主线程；`ReaderScreen.kt:849-853`、`:836-840`）。
- `RecordSyncCoordinator.kt:434-463`：`drain` 若已在 1.2 秒防抖的 `delay(DEBOUNCE_MS)`（`:454`），新到的 `flushNow` 不会打断 delay，退出到开始 SMB 最坏还要再等约 1.2 秒；真正的 SMB 上传仍是异步的。
- 更关键：如果进程在 mirror 已写、SMB 尚未成功（既没写入 pending）之间被杀，下一次启动 `prepareOnOpen` 只在该书被打开时才补同步；`pushAllPending`（`:539-545`）只检查 pending 文件与内存 `queued`，**不扫描 mirror 与 baseline 的差异**，所以 3 分钟轮询和手动同步都不会补推这份本机进度。`seed` 只把它标成 `NOT_SYNCED`（`:662-672`），不会触发推送。
- `pullRecords` 的跳过条件同样只有 pending/queued（`:597-599`），不检查 mirror，因此这份“仅镜像”的本机进度还可能被远端旧副本的 baseline/书架展示盖住（直至用户打开这本书）。这与需求“失败 pending、下次自动重试”的语义有缺口。
- 证据链之外可验证的事实：`enqueueSave` 的注释称 `flush` 必须“确认镜像真的落盘后才返回”，但没有等待 `drain` 的 SMB 完成；报告把“退出时服务器已更新”当作验收，只覆盖了进程不被杀的情况。

### P1-2 `reading-plan.json` 的远端写入是直接覆盖，存在半文件读取/并发覆盖窗口

- `app/src/main/java/com/leo/bookself/services/SmbClient.kt:360-374`：`writeFile` 用 `FILE_OVERWRITE_IF` 打开后直接 `outputStream.write(bytes)`，没有临时文件 + rename。
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt:480-494`：`saveReadingPlan` 读远端 → 合并 → 直接 `smb.writeFile`。读与写之间没有跨设备锁（iOS 源码里 `createDirectoryIfAbsent`/`reading-plan.lock` 目前也未接线），而 Android 这条链路现在会在每次退出阅读、每 3 分钟、每次手动同步时更频繁地写。
- 另一台设备/另一 Android 客户端在写入中途读到截断 JSON 时，`loadReadingPlan`（`SidecarStore.kt:461-474`）把它当 `null`；`ReadingTimeSync.runPlan`（`ReadingTimeSync.kt:189-195`）随即用本机 plan 重建并写回，可能覆盖对方刚写的 `goalUpdatedAt`/days。days 各设备下次会从本机 prefs 重新贡献，通常可恢复；目标值在极端交错下可能回退到旧值。iOS 端使用 `writeAtomically`（`/Users/leo/Desktop/Bookself/Bookself/Services/SidecarStore.swift:1100`），Android 与之存在写原子性差异。
- 建议：为 plan 文件加“临时文件 + rename”原子写（或至少与 iOS 的 `.bak`/atomic 语义一致），并在并发写失败时保留本机 pending 重试。

---

## P2

### P2-1 手动同步的本地元数据/首页重算在调用方（主线程）执行，存在卡顿风险

`SettingsScreen.kt:130` 的 `rememberCoroutineScope()` 是 Main，`:503` / `:667` 直接 `launch { library.fullSync() }`。`LibraryRepository.performFullSync`（`:964-1019`）没有把整体切到 IO；`RecordSyncCoordinator.pullRecords`（`:569-638`）的 `readBaseline`/`writeBaseline` 是同步文件 IO，`onPulled` 每拉一本都触发 `applyRecordToShelf`（`LibraryRepository.kt:1512-1532`）→ `publishLocalHomeIndexChange`（`:1249-1255`，内部 `homeIndexFromBooks` 遍历全部书并为每本算 SHA-256 bookKey）→ `sorted`。547 本书、200+ 本被拉取时是 O(N²) 的主线程工作；SMB 调用之间的挂起点会让界面断续可响应，但 e-ink/低端设备上应有明显 jank。报告没有给出“手动同步时 UI 可交互”的测量。

### P2-2 手动同步被页面协程取消时仍写“上次同步”时间，摘要可被误读

`SettingsScreen.kt:130` 的 scope 随设置页离开而取消；`LibraryRepository.fullSync` 在 `catch (CancellationException) { throw }` 后仍执行 `finally`（`:946-959`），把 `lastSyncAt` 和摘要持久化。若取消发生在 `refreshRemoteLibrary` 的 SMB 调用中，`report.libraryError` 可能仍为 null，摘要只显示“记录推送 0 · 拉取 0 · 阅读计划未同步”，设置页却显示一个新的“上次同步”时间。建议取消路径不写或明确标“已取消”。另 `FullSyncReport.summary` 不包含 `homeSynced` 失败（`LibrarySync.kt:36-64`），首页同步失败时摘要仍可能看起来全部正常。

### P2-3 自动冲突在重启后退化为 PENDING，不再是 CONFLICT

自动冲突路径在 `RecordSyncCoordinator.kt:764-800` 写 `PendingEdit(reason="两端进度冲突，等待选择")` 并发布 `BookSyncState.CONFLICT`；但 `_ui` 不持久化，冷启动 `seed`（`:658-659`）只按 pending 文件重建为 `PENDING`。图标仍是待重试类，不弹面板，但用户看到的是“上次同步失败”而不是“处理进度冲突”；再点卡片需要一次 SMB 往返后才会弹冲突面板。与报告的“图标”语义只在当次进程内成立。

### P2-4 `drain` 收尾时移除 `bookLocks` 可能破坏同一本“书锁”的互斥

`RecordSyncCoordinator.kt:442-450` 在 worker 判空退出时 `bookLocks.remove(book.id)`；`:479-483` 的 `syncNow` 可能已经拿到同一把旧 Mutex 并在 `bookLock(book.id)` 上等待（`:890-891`）。worker 移除后，新的 `enqueueSave` 会为同一本书创建第二把 Mutex，两个执行流可同时读写同一 book 的 SMB 记录（`writeMirror` 由另一把镜像锁串行，但远端顺序与 baseline 仍可能交错）。`guardedSave` 的 compare-before-write 通常会把其中一个变成 Stale，但这不是确定的串行化。建议不要在有人可能持有/等待时从 map 移除，或改用 `Mutex` 保留到明确空闲期。

### P2-5 `writeMirror` 无条件覆盖，可能把更新的一条镜像写回旧值

`RecordSyncCoordinator.kt:840-861` 的 `writeMirror` 直接 `AtomicJsonFile.write(file, record)`；`perform`/`handle` 会用较早的 `prepared`/`outcome.record` 写 mirror。若用户已翻到下一页并写入较新 mirror，而先前 `drain` 的 SMB 同步完成较晚，`handle` 的 `saveMirror` 会以旧记录覆盖新记录；若此时进程被杀，新页只剩内存队列、没有 mirror/pending。`LocalRecordStore.saveRecord` 对本地书有 `isRecordNewer` 合并，`writeMirror` 没有对应保护。

### P2-6 3 分钟循环的节流/耗电与 ready 等待

- `LibraryRepository.kt:870`：`while (!_state.value.ready) delay(200)` 没有超时；`initialize()` 在极端异常下不置 ready 时，前台会永久每 200ms 唤醒一次。
- `runPassiveSync` 每 180 秒都 `syncReadingPlanNow(force=true)`（`:896`），而 `ReadingTimeSync.runPlan` 每次都会枚举/读取 `reading-time-v1` 并在成功后无条件 `writeLegacySnapshot`（`ReadingTimeSync.kt:184-196`、`:218-227`），即使无任何变化；叠加 `syncHomeIndexNow` 每次读/合并 128KB 的 home.json，前台常驻时会有持续的 SMB/网络活动。iOS 也有 180 秒循环，但这是本改造首次在 Android 常驻，报告未给耗电/流量测量。
- `_syncStatus.value.running` 与 `passiveRunning` 的检查不是同一把锁：手动 `fullSync` 可能和正在跑的被动同步并行（iOS 的 `fullSync` 有 `waitForPassivePull()`，Android 没有），虽有 `bookLock`/`homeSyncMutex`/`planLock` 兜底，但会重复 SMB 往返。

### P2-7 “刷新书库”仍有两条不同链

设置页的“从服务器刷新书库”已改为 `fullSync`（`SettingsScreen.kt:660-692`），但书库页同名菜单项仍是 `library.refreshRemoteLibrary()`（`LibraryScreen.kt:493-498`）。后者现在虽然顺带 `seed`、`retryPending`、`syncHomeIndex`（`LibraryRepository.kt:846-849`），但不做 await 的“先推后拉”，也不拉记录/收藏夹。用户从书库页执行同一文案的操作，行为与设置页不同；需求“刷新书库复用同链路”只完成了一半。

### P2-8 `pullRecords` 缺少 iOS 的 server-stamp/fingerprint；`pull` 成功前写 baseline

- iOS `pullRecords` 在 `RecordSyncUI.apply` 成功后才写 baseline，并用 `writeServerStamp` 记录本次枚举指纹（`/Users/leo/Desktop/Bookself/Bookself/Services/ReaderSyncCoordinator.swift:1020-1035`）；Android 在 `RecordSyncCoordinator.kt:620` 先写 baseline，再在锁外 `onPulled`；若 `onPulled` 抛异常，baseline 已推进、下一轮会跳过修复。
- Android 只用 `modified <= baseline+2s` 跳过（`:604-607`），没有 iOS 的指纹；极端情况下“文件 mtime 未变但内容被重写”会被漏拉。两者字段契约/身份公式（`serverIdentityFor`）仍与 iOS 一致，差异在拉取策略而非格式。

### P2-9 阅读目标 UI 不随被动同步刷新，且存在目标编辑竞争

`SettingsScreen.kt:145` 用 `remember { mutableStateOf(readingPlan.dailyGoalMinutes) }`，`ReadingPlan` 是普通类、没有 Flow；`RecordSyncCoordinator.applyPlan`（`:259-263`）被动拉回远端目标只写 SharedPreferences。设置页已打开时远端目标变化不会重组，用户基于旧值 +1 会把旧值以新 `goalUpdatedAt` 写回，覆盖远端较新的目标。建议用可观察状态或在设置页展示前重新读取。

### P2-10 测试覆盖与报告数字

`LibrarySyncTest.kt` 的 5 个用例只覆盖 `passivePullCandidates` 和 `FullSyncReport.summary`（`:40-110`），没有覆盖 `prepareOnOpen`/`syncNow`/`pullRecords` 的 mirror 交互、`ON_STOP`/`onDispose` flush、plan pending、自动冲突持久化或 180 秒循环；现有同步核心测试（`ReadingPlanSyncTest` 等）是既有用例，不能证明本报告的运行期验收。测试本身有真实断言（精确摘要字符串、候选顺序/limit），不是空跑。

---

## 逐需求验收

| 需求 | 结论 | 证据/说明 |
|---|---|---|
| 设置页「立即同步」+ 上次同步时间/结果 | 已解决（P2-2 边界） | `SettingsScreen.kt:495-562` 卡片、`:930-961` 持久化；正常路径与离线摘要确实显示失败原因。取消路径会写时间/摘要。 |
| 退出阅读/进后台立即上传进度+时长（长生命周期 scope + Mutex，失败 pending） | 部分 | `ReaderScreen.kt:818-826` 结算并 `requestReadingPlanSync`；`RecordSyncCoordinator.kt:379-431` 长生命周期入队，`:397-405` flush `runBlocking`；但远端上传是异步、可被 1.2s 防抖拖延，进程在 mirror 与 pending 之间被杀时没有 pending 自动补推（P0/P1）。 |
| 前台每 3 分钟被动拉记录/计划/home，启动即一次，先推后拉 | 部分 | `MainActivity.kt:41-50`、`LibraryRepository.kt:859-912`；顺序 `pushAllPending → syncReadingPlanNow → syncHomeIndexNow → pullRecords` 确实按序 await。但 push 只覆盖 pending/queued，不覆盖 mirror-only 改动（P1-1）；前台常驻每次还强制写 legacy 时长（P2-6）。 |
| 刷新书库复用同链路 | 部分 | 设置页行已改 `fullSync`（`SettingsScreen.kt:660-692`）；书库页同名菜单仍是 `refreshRemoteLibrary`（`LibraryScreen.kt:493-498`），两条行为不一致（P2-7）。 |
| 阅读计划：reading-plan.json / 身份绑定 / goalUpdatedAt LWW / 每日每设备 max / 重试 | 已解决（数据写入有 P1-2） | `RecordSyncCoordinator.kt:166-233`、`ReadingTimeSync.kt:139-197`、`SidecarStore.kt:126-210/480-494`；单测 `ReadingPlanSyncTest` 覆盖 LWW/max/容错；远端写非原子（P1-2）。 |
| 自动冲突落 pending + 图标、不弹面板 | 已解决（重启后 P2-3） | `RecordSyncCoordinator.kt:764-800` 自动路径写 `PendingEdit`；`LibraryScreen.kt:202-228` 只有手动 `startSync` 设置 `conflictPrompt`；`ReaderScreen.kt:705-706` 仅 toast。冷启动后 `_ui` 变成 PENDING。 |
| 删除墓碑不变 | 已解决 | 本次 diff 未改 `BookRecord.deletions`/合并清洗；`RecordDeleteTombstoneTest` 6 条、`RecordDeletionMergeTest` 9 条重跑 0 失败（XML）。 |
| 手动同步不阻塞 UI、完成文案不误报成功 | 部分 | SMB 本身在 `SmbClient.withShare` 的 IO 调度上，但 `pullRecords` 的本地元数据与逐书首页重算在 Main（P2-1）；取消会写“上次同步”（P2-2）；摘要无 home 失败字段。 |

---

## 报告实测数字复核

- **JVM 测试可复跑**：报告写入时仓库内的 XML 快照为 `xml=82 tests=598 failures=0 errors=0 skipped=1`（最新 mtime 14:46:50，与报告发布时间吻合）。本次执行 `./gradlew :app:testDebugUnitTest --rerun-tasks` 为 `BUILD SUCCESSFUL in 42s`，重跑后 `xml=83 tests=603 failures=0 errors=0 skipped=1`（最新 14:56:54）。多出的 5 条来自另一代理未跟踪的 `InlineImageLayoutTest.kt`（5 个用例），不是同步改造回归；`LibrarySyncTest` 自身 `tests=5 failures=0 errors=0`。因此“报告时点的 598/0/0/1”可复跑，当前工作区总数会因并行任务漂移。
- **模拟器/侧车实测不能按约束复跑**：不能再启动/重启模拟器或用 adb 抢设备；报告中的 06:12/06:18/06:30/06:41/06:43 时间线没有可重复的自动化入口。可静态核对 `/Volumes/personal_folder/Books/.bookself` 终态：`reading-plan.json` 为 `dailyGoalMinutes=45`、`goalUpdatedAt=2026-12-10T06:27:02Z`、`2026-12-10` 的 `12fc...` 秒数 `539.8119560480118`，`records/ea1febdd723b9e3b8fbc2ee4.json` 为 `progress=0.5813333`、`page=218`、`updatedAt=06:43:07Z`，`home.json` 同书 `progress=0.5813333`、`lastOpened=06:39:44Z`。这些终值与报告第 5/6 节的“45 目标、539.81 吸收、0.5813/218、06:43:07 手动解决”一致；中间的 `47675` 等瞬态值现已被后续读数覆盖，不能据此宣称完整复跑。
- **报告未覆盖的验证**：P0 的“拉取后打开同书”场景、P1 的“mirror 已落盘但远端未写时杀进程”、P2 的手动同步主线程卡顿、plan 并发写都没有对应测试或实测记录；报告自述的“完成”不能替代这些路径。

---

## 建议修复顺序

1. 先修 P0：`pullRecords` 成功时把 remote 写进 mirror（并保留 `updatedAt`/deviceName），或在 `prepareOnOpen`/planner 对“mirror 比 baseline 旧”走 pull 而不是 push；补一条纯逻辑单测覆盖“baseline 0.9、mirror 0.3、open 不应把 0.3 推上去”。
2. 再修 P1：`pushAllPending` 增加 mirror-vs-baseline 脏检查；flush 的 `runBlocking` 改为不阻塞主线程的“镜像先落盘 + 可等待的收尾”，并让 flush 立即打断防抖 delay。
3. 最后处理 P1-2/P2：reading-plan 原子写与并发锁、手动同步切 IO、取消不写“上次同步”、重启后 CONFLICT 状态、同文案刷新链路统一。
