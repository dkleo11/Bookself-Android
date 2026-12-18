# Android WS-B 修复报告（AND-P0-02 / AND-P0-03 / AND-P1-09 / AND-P1-10 UI / AND-P1-16 / AND-P2-07 / AND-P1-17 两处）

- Worktree：`/Users/leo/Desktop/.bookself-wt/android-audit-b`，分支 `fix/android-audit-b`，基线 `6bc9f81`
- 构建：`JAVA_HOME=.../_j21x64/jdk-21.0.13.1+2/Contents/Home`、`ANDROID_HOME=~/Library/Android/sdk`、`JAVA_OPTS=-XX:ReservedCodeCacheSize=64M`
- 未运行全量 `testDebugUnitTest` / `assembleDebug` / `--rerun-tasks`（按约定归 WS-C）；未 push。
- 未触碰任何禁止文件（`AndroidManifest.xml`、`res/xml`、`SettingsScreen.kt`、`LibraryRepository.kt`、`SidecarStore.kt`、`SmbClient.kt`、`ReadingPlan.kt`、`BookCache.kt`、`app/build.gradle.kts`、`.gitignore` 等）。

## 提交列表

| commit | 范围 |
|---|---|
| `43f31b2` | AND-P0-02 + AND-P0-03（`PdfRenderService.kt` + 新单测 `PdfRenderLockTest.kt`） |
| `cd435b3` | AND-P1-09 + AND-P1-17（`PdfReaderScreen.kt` + 新单测 `PdfReaderParityTest.kt`） |
| `b6b10ec` | AND-P1-10 UI 侧 · 详情页（`DetailScreen.kt`） |
| `a4dbe66` | AND-P1-10 UI 侧 · 书库页 + AND-P2-07（`LibraryScreen.kt` + 新单测 `LibrarySortMemoTest.kt`） |
| `241fd4c` | AND-P1-16（`HomeScreen.kt` + 新单测 `HomeReadingPlanTest.kt`） |

> 说明：同一文件里交叠的两条问题合成一次提交（P0-02/P0-03 同在 `PdfRenderService.kt`；P1-10 书库页与 P2-07 同在 `LibraryScreen.kt` 的同一段函数），每条问题的改动与证据在下文逐条列出。

## 最终编译 / 测试真实输出（2026-12-18）

```
$ ./gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin --console=plain \
    -Dorg.gradle.jvmargs="-Xmx4096m -XX:ReservedCodeCacheSize=64M -Dfile.encoding=UTF-8"
BUILD SUCCESSFUL in 43s
```

```
$ ./gradlew :app:testDebugUnitTest \
    --tests com.leo.bookself.services.PdfRenderLockTest \
    --tests com.leo.bookself.ui.screens.PdfReaderParityTest \
    --tests com.leo.bookself.ui.screens.LibrarySortMemoTest \
    --tests com.leo.bookself.ui.screens.HomeReadingPlanTest --console=plain
BUILD SUCCESSFUL in 9s
TEST-com.leo.bookself.services.PdfRenderLockTest.xml       executed tests= 7 failures= 0 errors= 0
TEST-com.leo.bookself.ui.screens.HomeReadingPlanTest.xml   executed tests= 2 failures= 0 errors= 0
TEST-com.leo.bookself.ui.screens.LibrarySortMemoTest.xml   executed tests= 3 failures= 0 errors= 0
TEST-com.leo.bookself.ui.screens.PdfReaderParityTest.xml   executed tests= 4 failures= 0 errors= 0
TOTAL executed= 16
```

（用例数取自 `app/build/test-results/testDebugUnitTest/TEST-*.xml` 的 `tests` 属性，非 Gradle 摘要；每次变异回归均核对了 `tests=` 数量。）

---

## AND-P0-02 页位图缓存 AB-BA 死锁（P0）

**改动**
- `app/src/main/java/com/leo/bookself/services/PdfRenderService.kt`
  - `:213` 新增 `internal class PdfPageCacheStore<K, V>`：所有索引/字节预算/淘汰逻辑只在 `indexLock` 内；淘汰回调 `retire` 只在索引锁内触发、且回调本身不再反向拿索引锁；读路径 `get()` 只拿 `indexLock`，不再出现旧实现 `lock → LruCache 内部锁` 与 `LruCache 淘汰回调 → lock` 的 AB-BA 循环。
  - `:145` `PdfPageBitmapCache` 的位图存储改为 `PdfPageCacheStore<Key, Bitmap>`（`maxBytes = min(MAX_CACHE_BYTES, max(MIN_CACHE_BYTES, heap/5))`；`release` 延后 `retireGraceMs = RETIRE_GRACE_MS` 才 `recycle`；`pin/unpin` 保护正在显示的位图；`isReleased = { it.isRecycled }`）；删除 `PdfPageBitmapCache` 自己的 `lock`/`synchronized(lock)` 包装与旧 `LruCache` 用法，所有访问经 store。
  - `PdfPageBitmapCache.clear()` 经 `store.clear()` 统一回收，避免与并发 `put/get` 的死锁。
  - 删除 `import android.util.LruCache`。
- 新增 `app/src/test/java/com/leo/bookself/services/PdfRenderLockTest.kt`
  - `capacityOneStoreFinishesConcurrentGetPutWithoutDeadlock`：容量 1（`maxBytes = 100`，每条 100 字节，每次 put 都触发淘汰回调）8 线程 × 2000 轮混合 `put` / `get→pin→unpin` / `get-or-put`，20s 内必须跑完。
  - `concurrentClearAndPutDoesNotDeadlock`：`clear()/purgeRetired()` 与 `put` 并发。
  - `pinnedPageSurvivesEvictionUntilUnpinned`、`evictionHonoursGracePeriodThenReleases`：宽限期与 pin 语义。
  - 生产类 `PdfPageCacheStore` 是纯 JVM（无 `android.graphics` 引用），测试用假条目 + 假时钟。

**「回退即红」变异证据**
- 变异：把 `PdfPageCacheStore.get()` 改回旧 `bitmapFor` 的加锁顺序 `= synchronized(monitor) { synchronized(indexLock) { ... } }`（此时 `put` 仍为 `indexLock → 淘汰回调 → monitor`，重现 AB-BA）。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.services.PdfRenderLockTest --console=plain`
- 真实结果：`tests= 7 failures= 1`；`capacityOneStoreFinishesConcurrentGetPutWithoutDeadlock` 卡满 20 秒超时，断言失败（`done.await(20, SECONDS)` 返回 false）：
  > `并发 get/put/pin/unpin 卡住超过 20 秒：缓存锁顺序回退成 AB-BA 死锁了（AND-P0-02）`
- 还原后：`tests= 7 failures= 0`，BUILD SUCCESSFUL。

**未测项**
- 没有真机/模拟器 UI 测试去实际渲染 PDF 位图并缩放（纯 JVM 单测覆盖缓存并发契约，不覆盖 Skia/Bitmap 原生部分）。
- `PdfPageBitmapCache.getOrRender` 与 Compose 重组/滚动生命周期的联动未做仪器测试。

---

## AND-P0-03 `close()` 与渲染/文本提取竞态（P0）

**改动**
- `app/src/main/java/com/leo/bookself/services/PdfRenderService.kt`
  - `:369` 新增 `internal class PdfCloseGate`：`isClosed`、`withResource(block): T?`、`close(releaseResources)`——`close` 先置 `closed = true`（新请求直接返回 null），再 `mutex.withLock { releaseResources() }` 等在跑的渲染/提取跑完才释放底层句柄；重复 close 只释放一次；`withResource` 在 gate 释放后返回 null。
  - `:50-110` `PdfRenderService`：`private val gate = PdfCloseGate()`、`isClosed`、`renderPage(...)` 经 `gate.withResource { ... }` 包裹 `renderer.openPage(...).use { render }`；`close()` 走 `gate.close { renderer.close() }`。
  - `:409-492` `PdfTextLayerLoader`：删除 `mutex`/`closed` 字段，改用 `PdfCloseGate`；`pageText()` 的缓存与 `extractPage()` 都在 `gate.withResource` 内；新增 `suspend fun closeAsync() = gate.close { document.close() }`，`override fun close()` = `runBlocking { closeAsync() }`；新增 `import kotlinx.coroutines.runBlocking`。
- 新增测试（同一文件 `PdfRenderLockTest.kt`）
  - `closeWaitsForInFlightRenderBeforeReleasing`：假渲染进入 gate 后阻塞，`close` 在渲染进行中不得执行 release；放行后事件顺序必须为 `[render-start, render-end, release]`，且渲染结果仍返回。
  - `afterCloseNewWorkIsRejectedAndReleaseHappensOnce`：关闭后 `withResource` 返回 null、重复 close 只释放一次。
  - `concurrentRenderAndCloseNeverRunsReleaseInsideWork`：5 线程并发 `withResource` 与 1 次 close 竞争，断言 release 期间 `inFlight == 0`。

**「回退即红」变异证据**
- 变异：把 `PdfCloseGate.close()` 中的 `mutex.withLock { releaseResources() }` 改回旧实现 `releaseResources()`（不等在跑的渲染）。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.services.PdfRenderLockTest --console=plain`
- 真实结果：`tests= 7 failures= 1`；失败断言文本：
  > `渲染进行中不得释放底层句柄（旧 close 不拿互斥锁就 renderer.close() → 崩溃）`
  （`PdfRenderLockTest.kt:202`）
- 还原后：`tests= 7 failures= 0`，BUILD SUCCESSFUL。

**未测项**
- 没有真实 `PdfRenderer` / `PDDocument` 的「渲染中 close」Instrumentation 复现（JVM 无法加载 native 库）；只有互斥语义的确定性/并发契约测试。
- `PdfRenderService.close()` 在 `PdfReaderScreen` `DisposableEffect` onDispose 中的调用路径未做 UI 级测试。

---

## AND-P1-09 `PdfReaderScreen` 计时 / 兜底记录仲裁 / 外观 / E-Ink（P1）

**改动** `app/src/main/java/com/leo/bookself/ui/screens/PdfReaderScreen.kt`
- 计时（`:566-604`）：
  - 新增 `var readingStartedAt by remember { mutableStateOf(System.currentTimeMillis()) }` 与 `fun settleReadingTime()`：`seconds = (now - started)/1000`，`> 0` 时调用 `repo.readingPlan.addSeconds(seconds)` + `repo.requestReadingPlanSync(force = true, delayMs = 0L)`，随后 `readingStartedAt = null`（防重复上报）。
  - `DisposableEffect(lifecycleOwner, book.id)` 的 observer 改为 `for (action in readerLifecycleActions(event.name))`：`SettleReadingTime → settleReadingTime()`、`FlushRecord → if (dirty) persistCurrent(flush = true)`、`StartReadingClock → 仅在 readingStartedAt == null 时重新起表`（与 `ReaderScreen.kt:906-934` 同口径）。
  - `onDispose` 中在 `if (dirty) persistCurrent(flush = false)` 前加 `settleReadingTime()`。
- 兜底仲裁（`:186-193`）：`loadAttempt?.usedLocalFallback == true` 时用 `preferFreshestRecord(loadAttempt.record, repo.localRecordMirror(book))`，否则仍走 `chooseRecordOnOpen(...).record`（对齐 `ReaderScreen.kt:794-798`）。
- 外观（`:148`、`:325`、`:1345-1358`）：删除两处 `val dark = isSystemInDarkTheme()`；新增 `@Composable private fun pdfReaderDark(prefs)`，读 `bookself.reader.appearance`（`"dark" → true`、`"light" → false`、其他 → `isSystemInDarkTheme()`）；外层加载/错误页与正文 `PdfReaderBody` 都用 `pdfReaderDark(prefs)`。
- E-Ink（`:326`、`:686-689`、`:796-799`）：`val eInk = EinkMotion.enabled`；顶栏/底栏 `AnimatedVisibility` 的 `enter/exit` 改为 `if (eInk) EnterTransition.None else fadeIn()` / `if (eInk) ExitTransition.None else fadeOut()`；新增 import `EnterTransition`、`ExitTransition`、`EinkMotion`。
- 新增 `app/src/test/java/com/leo/bookself/ui/screens/PdfReaderParityTest.kt`：4 个源码契约用例（计时 / 兜底 / 外观+E-Ink / P1-17）。

**「回退即红」变异证据**（两条独立变异）
1. 把兜底仲裁改回旧的 `chooseRecordOnOpen(loadAttempt?.record, repo.localRecordMirror(book)).record`：
   - `./gradlew :app:testDebugUnitTest --tests com.leo.bookself.ui.screens.PdfReaderParityTest` → `tests= 4 failures= 1`
   - 失败断言：
     > `兜底开书必须识别 usedLocalFallback（对齐 ReaderScreen）`（`PdfReaderParityTest.kt:59`）
2. 把两处 `AnimatedVisibility` 的 `enter/exit` 改回无条件 `fadeIn()/fadeOut()`：
   - 同上命令 → `tests= 4 failures= 1`
   - 失败断言：
     > `顶栏与底栏都要在 E-Ink 下直切（EnterTransition.None） expected:<2> but was:<0>`（`PdfReaderParityTest.kt:88`）
- 还原后：`tests= 4 failures= 0`，BUILD SUCCESSFUL。

**未测项**
- 计时只能靠源码契约 + 复用 `ReaderSession` 既有 `readerLifecycleActions` 测试；没有模拟时光流逝的 UI 测试验证「退后台 30 秒再回前台不虚增」。
- 外观偏好的读取是 `remember(prefs)` 快照：阅读中在其它界面切换 `bookself.reader.appearance` 后返回该 PDF 会话不会热更新（与 `ReaderScreen` 当前行为一致，下一次进入生效）。
- E-Ink 只关了顶/底栏淡入淡出，未覆盖 Compose 以外的手势动画（无其它动画）。
- `PdfReaderScreen` 的 `prepareRecordOnOpen` 异常处理路径（非取消异常返回 null）未做真机 SMB 断连验证。

---

## AND-P1-10 UI 侧：`needsDownload` 以磁盘命中为准（P1，跨线 WS-A/WS-C）

**改动**
- `app/src/main/java/com/leo/bookself/ui/screens/DetailScreen.kt:124-145`
  - `produceState` 中删除 `if (downloadState == LibraryRepository.DownloadState.DONE) false else ...` 短路，只保留 `originResolved != server → false` 与磁盘 `library.parser.cachedFile(current, touch = false) == null`。
  - 保留 `downloadState` 作为 key（下载完成后重新探测）；加 `// CONTRACT-AND-P1-10: 待主代理接线 cacheGeneration（缓存清除/淘汰后要触发重算）。`
- `app/src/main/java/com/leo/bookself/ui/screens/LibraryScreen.kt:455-461`、`:691-706`
  - 新增 `val downloadStates by library.downloadStates.collectAsState()`；cell 读 `val bookDownloadState = downloadStates[book.id]` 并加入 `LaunchedEffect(book.id, book.remotePath, book.coverName, bookDownloadState)` 的 key，磁盘命中仍为唯一判据 `cachedFile(book, touch = false) == null`。
  - 加 `// CONTRACT-AND-P1-10: 待主代理接线 cacheGeneration` 注释。
- `PdfReaderScreen.kt` 全文没有 `needsDownload`/`downloadState == DONE` 短路（打开前走 `repo.parser.fileFor(book)`，本来就是磁盘文件），本项无额外改动。
- 新增 `app/src/test/java/com/leo/bookself/ui/screens/LibrarySortMemoTest.kt`（含 2 个 P1-10 用例）。

**「回退即红」变异证据**
- 变异：在 `DetailScreen` 的 `needsDownload by produceState` 里恢复 `if (downloadState == DONE) { false } else if (...)`。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.ui.screens.LibrarySortMemoTest --console=plain`
- 真实结果：`tests= 3 failures= 1`
  > `needsDownload 不得再被 downloadState == DONE 短路（缓存被清后按钮要回来）`（`LibrarySortMemoTest.kt:63`）
- 还原后：`tests= 3 failures= 0`，BUILD SUCCESSFUL。

**跨线待接线（主代理 / WS-C）**
- 本 worktree 没有 `LibraryRepository.cacheGeneration` / `clearBookCache` / `notifyCacheChanged`，按契约未引用任何新 API。
- 目标行为需要主代理接线：曲线是在 `LibraryRepository` 暴露缓存版本流（如 `cacheGeneration: StateFlow<Long>`，由 `BookCache.clear/remove/evict/store` 递增），在 `DetailScreen` 的 `produceState` key 与 `LibraryScreen` cell 的 `LaunchedEffect` key 里加入该版本号；目前 `LibraryScreen` 只能通过 {@code library.downloadStates} 变化（WS-C 清掉陈旧 DONE 后）触发重查，**若缓存由 LRU 淘汰且 `downloadStates` 未变，书库角标要等下次 book 字段变化/重组才会回来**。搜索 `CONTRACT-AND-P1-10` 可定位两处接线点与上面的注释。
- WS-A `SettingsScreen.kt:1048` 清缓存需调用 WS-C 统一方法（不在本线范围）。

**未测项**
- 没有 Compose UI 测试/模拟器验证「清缓存 → 详情页按钮重新出现」「清缓存 → 书库云朵角标回来」（依赖 WS-C 的缓存通知，本 worktree 尚不存在）。
- 书库页 `downloadState` 重查路径未做 UI 测试（只有源码契约断言）。

---

## AND-P1-16 首页阅读计划监听同行时长前缀 + 跨零点重算（P1）

**改动** `app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt:106-155`
- 监听器：`key == null || key.startsWith("bookself.readingPlan") || key.startsWith("bookself.readingTime.peerSeconds.")`。
- 日期变更：`var today by remember { mutableStateOf(java.time.LocalDate.now()) }`；`DisposableEffect(prefs, lifecycleOwner)` 内：
  - 动态注册 `BroadcastReceiver`（`ContextCompat.registerReceiver(context, dateReceiver, dateFilter, ContextCompat.RECEIVER_NOT_EXPORTED)`），监听 `Intent.ACTION_DATE_CHANGED`、`ACTION_TIME_CHANGED`、`ACTION_TIMEZONE_CHANGED`，收到即 `today = LocalDate.now(); planTick += 1`；
  - 注册 `LifecycleEventObserver`，`Lifecycle.Event.ON_RESUME` 时校验 `LocalDate.now() != today` 更新并 `planTick += 1`；
  - `onDispose` 反注册 listener、receiver、observer。
- `todayMinutes = remember(planTick, today, readingPlan) { readingPlan.minutesFor() }`、`dailyGoal = remember(planTick, today, readingPlan)`（原来只有 `planTick`）。
- 新增 import：`BroadcastReceiver`、`Intent`、`IntentFilter`、`ContextCompat`、`Lifecycle`、`LifecycleEventObserver`、`LocalLifecycleOwner`（`androidx.lifecycle.compose`）。
- 新增 `app/src/test/java/com/leo/bookself/ui/screens/HomeReadingPlanTest.kt`（2 个用例）。

**「回退即红」变异证据**
- 变异：把监听条件改回只有 `key == null || key.startsWith("bookself.readingPlan")`。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.ui.screens.HomeReadingPlanTest --console=plain`
- 真实结果：`tests= 2 failures= 1`
  > `prefs 监听必须同时响应 bookself.readingTime.peerSeconds. 前缀（同行设备同步时长）`（`HomeReadingPlanTest.kt:31`）
- 还原后：`tests= 2 failures= 0`，BUILD SUCCESSFUL。

**对 WS-C（`model/ReadingPlan.kt`）的建议（本线未改该文件）**
- `ReadingPlan.syncReadingTime` 写 `bookself.readingTime.peerSeconds.*` 的键格式与写入时机由 WS-C 维护；建议在 `ReadingPlan.kt` 暴露常量（如 `const val PEER_SECONDS_PREFIX = "bookself.readingTime.peerSeconds."` 与 `PLAN_PREFS_PREFIX = "bookself.readingPlan"`），`HomeScreen` 的字符串可改为引用它们，避免两处硬编码漂移。
- `minutesFor()` / `dailyGoalMinutes` 目前按 `LocalDate.now()` 读，无需改接口即可支持重算；
- 若 WS-C 在 `ReadingPlan` 内部把 peer 时长合并进今日分钟数缓存，则需保证 `peerSeconds` 写入（`apply()`）后 `minutesFor()` 能立即读到——目前是每次重读 prefs，天然满足。

**未测项**
- 没有 Robolectric/Instrumentation 测动态广播接收与 `ON_RESUME` 实际触发（JVM 单测只锁源码契约）。
- `ContextCompat.registerReceiver` 用的 `context` 是 `LocalContext.current`（Activity）；若未来 HomeScreen 放进非 Activity 的 Preview/测试环境，需换成 applicationContext，本轮未处理。
- 未验证跨时区飞行模式/手工改时间场景下的系统广播实际送达时机（按 Android 文档 `ACTION_DATE_CHANGED` 为 protected broadcast，动态注册可收到）。

---

## AND-P2-07 `LibraryScreen` 每次重组重建 `Collator` 重排整库（P2）

**改动** `app/src/main/java/com/leo/bookself/ui/screens/LibraryScreen.kt:442-457`
- `visibleBooks` 改为 `remember(sourceBooks, filter, uiState.sortOrder, selectedCollectionId, collections) { library.sorted(sourceBooks.filter(filter::matches).filter { ... }, uiState.sortOrder) }`。
- 排序仍委托 `library.sorted`（`LibraryRepository.kt` 归 WS-C，未改），只是把结果按输入 memo，并显式传 `uiState.sortOrder` 确保排序切换时重算。

**「回退即红」变异证据**
- 变异：去掉 `remember(...)`，恢复直接 `val visibleBooks = library.sorted(...)`。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.ui.screens.LibrarySortMemoTest --console=plain`
- 真实结果：`tests= 3 failures= 1`
  > `visibleBooks 必须用 remember(...) 缓存排序结果，不能每次重组都重排整库`（`LibrarySortMemoTest.kt:43`）
- 还原后：`tests= 3 failures= 0`，BUILD SUCCESSFUL。

**未测项**
- 没有基准/性能测试量化重组耗时（需仪器/宏基准，超出本线）；
- `library.sorted` 内部每次仍会 `Collator.getInstance(Locale.CHINA)`（归 WS-C）；若后续 WS-C 在 `LibraryRepository` 内缓存 `Collator`/排序结果，本处 remember 仍安全。报告建议的 key 列表里原写的是 `query`，实际当前 `LibraryScreen` 没有独立的 `query` 状态（只有 `filter: ShelfFilter` 与 `collections`），已按真实输入取 key；若后续引入搜索框，需要把 `query` 加进同一 `remember`。

---

## AND-P1-17 `PdfReaderScreen.kt` 两处吞 `CancellationException`（P1）

**改动** `app/src/main/java/com/leo/bookself/ui/screens/PdfReaderScreen.kt`
- 原 `:159` → 现 `:163-174`：`repo.prepareRecordOnOpen(book)` 从 `runCatching { ... }.getOrNull()` 改为 `try { ... } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }`。
- 原 `:463` → 现 `:483-493`：`PdfTextLayerLoader.open(file)` 同样改为 try/catch 重抛 `CancellationException`，其它异常返回 null。
- 其余位置（如 `:450` 的 `prefs.edit().putStringSet(...)` 同步写入 `runCatching`、`:193` 的 `PdfRenderService.open(file)` 非挂起调用）按任务范围未动；`SidecarStore.kt` / `LibraryRepository.kt` / `SmbClient.kt` 的同类问题归 WS-C。

**「回退即红」变异证据**
- 变异：把 `PdfTextLayerLoader.open(file)` 那处改回 `runCatching { ... }.getOrNull()`。
- 命令：`./gradlew :app:testDebugUnitTest --tests com.leo.bookself.ui.screens.PdfReaderParityTest --console=plain`
- 真实结果：`tests= 4 failures= 1`
  > `PdfTextLayerLoader.open 不得用 runCatching 把 CancellationException 吞成 null`（`PdfReaderParityTest.kt:108`）
- 还原后：`tests= 4 failures= 0`，BUILD SUCCESSFUL。

**未测项**
- 没有用真实协程取消（`job.cancel()` + 挂起函数抛 `CancellationException`）验证该 `LaunchedEffect` 会向上传播取消（Compose 组合体无法在 JVM 单测启动；源码契约断言锁定写法）。
- `runCatching` 内若有 `CancellationException` 被吞导致「取消被当成同步失败」的副作用路径仅做静态检查，未做运行期复现。

---

## 工地清理

- `ls hs_err_pid*` 无输出（无崩溃日志需要删除）。
- 未改动 `gradle.properties`、`local.properties`。
- 未执行全量 `testDebugUnitTest` / `assembleDebug` / `--rerun-tasks`。
