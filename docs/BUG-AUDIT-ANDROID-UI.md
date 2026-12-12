# Bookself Android UI 屏幕层 Bug 审计（只读）

> **Superseded by `9a5041a`（发布源写死为官方地址）**：本文件 P0-2 给出的「增加两行可编辑软件源 / 发布页、空源不请求」修法已被后续决定取代，现行契约见 `docs/PARITY.md` 的「软件更新检查」一节。以下内容仅作历史记录保留，不再作为实现依据。

- 审计对象：`app/src/main/java/com/leo/bookself/ui/screens/`（Home / Library / Search / Detail / Settings / FolderBrowser / Reader / ImeSupport）与 `ui/components/`、`design/`。按要求未审计 `ReaderSession.kt` / `ReaderGestures.kt` / `ReaderRewind.kt` 的内部实现，但检查了 `ReaderScreen.kt` 对它们的调用。
- 代码快照：2026-12-09 13:35–13:40 CST。审计期间工作区正被并行修改（`LibraryScreen.kt` 13:28、`SearchScreen.kt` 13:30、`SettingsScreen.kt` 13:30、`ReaderScreen.kt` 13:07、`LibraryRepository.kt` 13:25 更新过）；下列行号以该快照磁盘内容为准。
- 方法：只读 `grep` / `read_file`，未修改源码、未运行 `gradlew`、未操作模拟器。
- 说明：本报告在“当前已经修好的项”之外重新核对了已知坑。`LibraryScreen` 的服务器加载态、`needsDownload` 的 `coverName` key、搜索点击结果写入最近搜索、`downloadBook` 只定向更新封面等已在快照前修好，不再作为缺陷列出。

---

## P0（数据丢失 / 串库 / 崩溃 / 契约不一致）

### P0-1 导入由页面级协程执行，离开书库页会留下“有文件、无书目”的孤儿书

- 位置：`app/src/main/java/com/leo/bookself/ui/screens/LibraryScreen.kt:320-352`（关键 325 `scope.launch`、327 `importUris`、328 `upsertImported`）；配套 `app/src/main/java/com/leo/bookself/services/ImportService.kt:25-41`、`:43-63`。
- 用户可见后果：用户点「从「文件」导入」选完 EPUB/PDF 后，导入可能要数秒（大 PDF 更久）。在这段时间切到首页/搜索、旋转屏幕、或从书库打开一本书导致书库离开组合，`rememberCoroutineScope()` 随组合销毁被取消：`importUris` 已经在 `withContext(Dispatchers.IO)` 里把文件 `Files.move` 到 `filesDir/Books/<id>-<name>`，但 `withContext` 在退出时会因作业已取消而抛出 `CancellationException`，`library.upsertImported(result.imported)` 永远不会执行，`importNotice` 也不会弹出。结果：磁盘上可能已经有书文件，`library.json` 里却没有这条书，书库/首页看不到，用户以为“导入失败/书丢了”；同一文件重导才会重新生成同 id 覆盖并重新入库。
- 根因：把“长写操作 + 必须落库”绑定在屏幕的 `rememberCoroutineScope` 上。`importUris` 是带 `withContext(IO)` 的 suspend 函数，但循环体内部没有挂起点、也不检查 `ensureActive()`；取消只会在 `withContext` 返回时生效，因此“文件已复制完、结果被丢弃”是最坏且最常见的竞态。
- 具体修法：把导入变成一个仓库生命周期的方法，例如 `LibraryRepository.importIntoLibrary(uris, onDone)`，内部用仓库的 `scope`（`Dispatchers.IO`，`SupervisorJob`）执行，并在**同一个 IO 块内**完成 `importUris` + `upsertImported`（或 `withContext(IO + NonCancellable)` 只保护落库段），结果通过 `StateFlow<ImportUiState>` 回传 UI；或者让 `importUris` 接受一个 `onImported` 回调在移动文件后立即入库。UI 只负责显示进度/结果，不再持有写生命周期。
- 修复风险：中。需要给导入加持久进度/结果状态，避免重复导入同 id；同时要保证 `upsertImported` 在主线程更新 StateFlow（仓库可 `scope.launch` 回主线程或用 `MutableStateFlow.update`，StateFlow 线程安全）。不要用 `GlobalScope`，否则进程退出仍会丢结果。

### P0-2 设置页没有“软件源/发布页”地址，更新源硬编码且无条件请求，违反 PARITY 契约

- 位置：`app/src/main/java/com/leo/bookself/ui/screens/SettingsScreen.kt:170`（注释“软件源与发布页硬编码，不可在此更改”）、`:811-919`（「关于」只有版本、自动检查、立即检查、状态行）；`app/src/main/java/com/leo/bookself/services/UpdateChecker.kt:170-178`（`OFFICIAL_FEED_URL` / `OFFICIAL_RELEASE_PAGE_URL`）、`:225-231`（`feedUrl` / `releasePageUrl` 只有硬编码 getter）；`app/src/main/java/com/leo/bookself/MainActivity.kt:41-46`（每次 `onResume` 调 `checkIfDue`）。
- 用户可见后果：用户无法在设置页看到/修改软件源和发布页；状态行只能显示硬编码源的检查结果；不存在“未配置更新源”的状态。只要「自动检查更新」为开（默认开），启动/回前台就会向 `https://dkleo11.github.io/Bookself-Android/source.json` 发请求，即使使用者根本不想使用这个更新源。`docs/PARITY.md:94-98` 明确要求“可配置的「软件源 / 发布页」地址与状态行”“未配置软件源时不发请求，状态行显示「未配置更新源」”，当前实现与该契约不一致。
- 根因：`UpdateChecker` 在后续提交里被简化成官方源硬编码（`git log` 的“更新源硬编码为官方地址”），而设置页仍按旧契约没有源地址字段；`checkIfDue`/`checkNow` 没有空白源的分支，`runCheck` 直接 `fetch(feedUrl)`。
- 具体修法：在「关于」增加两行可编辑地址（源 / 发布页），写入 SharedPreferences；`feedUrl`/`releasePageUrl` 变成读配置；`checkIfDue` 与 `checkNow` 在 `feedUrl.isBlank()` 时直接返回 `ManualResult.Failed("未配置更新源")` 并只更新状态行，不发网络；发布页为空时更新弹窗不显示「前往下载」。若产品最终决定坚持硬编码，则必须同步修正 `docs/PARITY.md` 和任务契约，并在设置页至少**展示**当前源地址，避免“不可见地访问第三方地址”。
- 修复风险：中。涉及更新检查的 UI 状态、URL 合法性、旧配置迁移与弹窗按钮可见性；需要单测覆盖“空源不发请求”。

---

## P1（功能静默失效 / 难以察觉的错误行为）

### P1-1 「下载到本机」在页面协程里执行：离开详情页即取消，且整本书的缓存写入在主线程

- 位置：`ui/screens/DetailScreen.kt:91`（`rememberCoroutineScope()`）、`:98-112`（`needsDownload` / `startDownload`）；`data/LibraryRepository.kt:813-841`；`services/RemoteLibrary.kt:18-27`；`services/BookCache.kt:101-120`。
- 用户可见后果：点「下载到本机」后返回、旋转或打开别的页面，`DetailScreen` 离开组合，下载协程被取消：`smb.readFile` 的 `withContext(IO)` 在挂起点被取消，`downloadBook` 捕获 `Exception` 后返回 `Result.failure`，但页面已销毁，失败信息没人显示；用户回来看不到下载的书，也没有任何提示。即使不取消，`RemoteLibrary.download()` 在 `smb.readFile` 返回后仍运行在调用方（主线程）上下文，`BookCache.store()` 的 `temp.writeBytes(data)`、`Files.move` 和 `evict()` 的目录扫描/删除都在主线程执行，大 PDF 会造成明显卡顿，极端情况触发 ANR。
- 根因：下载是“用户明确发起、必须存活到结果”的写操作，却绑在 `rememberCoroutineScope`；仓储层 `downloadBook` 是普通 `suspend` 函数，只把网络读放进 IO，没有把缓存写也切到 IO，也没有仓库级的 per-book 下载任务/状态。
- 具体修法：`BookCache.store` 的调用包进 `withContext(Dispatchers.IO)`（并让 `evict` 在 IO 执行）；把下载入口改成仓库方法（如 `LibraryRepository.startDownload(book)`），用仓库 `scope` 启动并按 `book.id` 去重，暴露 `StateFlow<DownloadState>`（下载中/成功/失败原因）给详情页；页面只观察状态，离开页面不取消任务。若不想做长任务队列，至少在 `startDownload` 里用 `withContext(NonCancellable)` 保护 `cache.store` 并给用户一个“下载已取消/失败”的持久提示（例如写 `syncFailed` 类标记或全局 Snackbar）。
- 修复风险：中。要处理重复点击、同一本书并发下载、缓存清理与下载并发、以及下载成功后 `update` 封面（现在已改成只改封面字段，不要再退回旧快照整条 update）。

### P1-2 阅读器亮度滑杆是“无状态受控值”，拖动时滑块不回跟手，控制看起来坏了

- 位置：`ui/screens/ReaderScreen.kt:1449`（`brightness = activity?.window?.attributes?.screenBrightness ?: -1f`）、`:1452-1457`（`onBrightness` 只改 window attributes，不写任何 Compose state）；`ReaderSettingsSheet` 的 `brightness` 参数与 `Slider` 在 `:2508-2546`（尤其 `:2516`、`:2541-2546`）。
- 用户可见后果：打开「主题与设定」，拖动「亮度」滑杆时屏幕亮度会随 `onBrightness` 的值变化，但滑杆拇指停在原位/每次重组跳回旧值，用户以为滑杆失灵；也没有百分比/当前值可读。因为 `brightness` 只有在其他状态触发重组时才会重新从 window attributes 读一次，读数还会在拖动字号等操作后突然跳变。
- 根因：`Slider` 是受控组件（`value = if (brightness < 0f) 0.5f else brightness`），而 `onBrightness` 只操作 `activity.window.attributes`，没有更新任何 `mutableStateOf`，因此 Compose 不会以新值重组；窗口属性本身也不是 Compose 可观察状态。
- 具体修法：在 `ReaderScreen` 增加 `var brightness by remember { mutableFloatStateOf(initial) }`（`initial` 从 window 读，`-1` 映射为 0.5），`onBrightness` 先 `brightness = value` 再写 window attributes；`ReaderSettingsSheet` 传这个 state；在 `DisposableEffect`/`onDispose` 恢复 `originalBrightness`。给滑杆加 `Text("${(brightness*100).roundToInt()}%")` 或 `stateDescription`。
- 修复风险：低。注意 `-1f`（跟随系统）与 `0.05..1f` 的映射，避免一拖动就把系统亮度钉成绝对值。

### P1-3 内置文件夹浏览器在根目录按系统返回会直接弹出设置页，丢掉服务器编辑草稿

- 位置：`ui/screens/FolderBrowserScreen.kt:72-74`（`canGoBack` 与 `BackHandler(enabled = canGoBack, onBack = parent)`）；嵌入位置 `ui/screens/SettingsScreen.kt:364-373`（`ServerView.Browse`）。
- 用户可见后果：在设置里编辑服务器 → 「浏览…」进入文件夹选择器 → 如果当前目录是初始目录或已点到共享根目录（`canGoBack == false`），按系统返回键时 `FolderBrowserScreen` 的 `BackHandler` 是禁用的，事件落到 NavHost，直接把整个 `settings` 路由弹出；`SettingsScreen` 里的 `serverView` 是普通 `remember`，随页面销毁，刚编辑的服务器地址/密码/文件夹草稿全部丢失，回到上一个 Tab。顶部左上角的返回箭头却会走 `onBack` 回到编辑页，导致“同一个返回动作两种结果”。
- 根因：`BackHandler` 只在“还能向上走”时注册，没有覆盖“选择器自己要退出到编辑页”的情况；`FolderBrowserScreen` 同时被独立路由和设置内嵌两种方式使用，但缺少一个始终消费返回并回调 `onBack` 的兜底。
- 具体修法：把返回统一为 `BackHandler { if (canGoBack) parent() else onBack() }`（始终 enabled，`onBack` 在嵌入时回到 `ServerView.Edit`，独立路由时 `popBackStack`）；或者在 `SettingsScreen` 的 `ServerView.Browse` 分支外包一层 `BackHandler`。同时把 `canGoBack` 的定义改成“能回到初始目录才向上”，允许在初始目录之上时也先回到初始目录。
- 修复风险：低。需要确认独立 `folders` 路由的行为不重复消费返回（该路由目前实际没有被 `onBrowseFolders` 使用，见 P2）。

### P1-4 收藏夹的创建/加入/移出是服务器写操作，却绑在书库页协程上；离开页面没有结果反馈

- 位置：`ui/screens/LibraryScreen.kt:262-297`（`toggleCollection` / `createCollection` 的 `scope.launch`）、`:253-272`、`:274-298`。
- 用户可见后果：点「新建收藏夹」或菜单里的「加入/移出收藏夹」后立刻切页，页面协程被取消。`ShelfCollectionStore.save()` 内部的 SMB 写是阻塞 IO，可能在取消生效前已经写完，也可能根本没开始；两种情况下 `applyCollections(updated, requested)` 都不会执行，`showCreateCollection` 也不会关闭。用户回来看到的列表可能已变（服务器已写）也可能未变（没写），没有任何“成功/失败”提示；在离线或慢网下再次点同一个“加入/移出”还可能把刚写成功的状态又切回去。
- 根因：`toggleCollection` / `createCollection` 是持久化写，`ShelfCollectionStore` 的 `load/toggle/create/save` 都是 suspend 且网络 IO 不可协作取消，但调用方是页面级 `rememberCoroutineScope`；UI 只依赖协程返回后更新，没有“写结果状态”。
- 具体修法：把收藏夹写操作移到 `LibraryRepository` 的 `scope`（或新增 `collectionsStore` 的串行队列），用 `StateFlow` 回传 `busy/结果/错误`；页面只发起请求并观察状态。至少对 `create/toggle` 用 `withContext(NonCancellable)` 保护“读-改-写”整段并保证 UI 状态回写，避免“服务器写了但界面没写”。
- 修复风险：中。收藏夹是多设备共享文件，重复/并发 toggle 需要串行化；要确认收藏夹 key（相对路径）与当前目录快照不被切目录后的新请求污染。

---

## P2（健壮性 / 性能 / 细节）

### P2-1 首页没有服务器书库的自动刷新/加载态，冷启动空书架会一直空到用户去书库页

- 位置：`ui/screens/HomeScreen.kt:109-126`、`:148-160`；唯一的自动刷新在 `ui/screens/LibraryScreen.kt:368-374`。
- 用户可见后果：`booksForCurrentServer` 为空且 `remote == Idle` 时，只有进入书库页才会触发 `refreshRemoteLibrary()`。如果用户上次停在首页（`bookself.selectedTab` 持久化）、服务器已配置但本机 `library.json` 里没有该服务器的书（首次配置离线失败、换到一个空目录、清过数据），首页会一直显示「书库还没有图书 / 在书库中导入 EPUB 或 PDF」，不会提示正在载入，也不会自动拉取；搜索页同样只读缓存。用户可能以为服务器是空的。
- 根因：刷新触发逻辑写在 `LibraryScreen` 的 `LaunchedEffect(usingServer)` 里，而不是应用/仓库启动逻辑；首页只读 `accessibleBooks()` 快照。
- 具体修法：把“已配置 + 当前来源为服务器 + 当前服务器组为空 + remote Idle → refresh”提到 `BookselfRoot`/`LibraryRepository` 初始化，或在 `HomeScreen` 增加同样条件的 `LaunchedEffect`（与书库页去重，仓库已有 `refreshMutex`）。首页空态在 `RemoteState.Loading` 时显示「正在载入服务器书库…」。
- 修复风险：低。注意不要在每次重组重复触发；用 `LaunchedEffect(uiState.source, settings.isConfigured, books.size, remote)` 或在仓库里只跑一次。

### P2-2 首页有书时完全隐藏服务器刷新失败；错误态与书库页口径不一致

- 位置：`ui/screens/HomeScreen.kt:126`、`:148-160`（`failure` 只在 `books.isEmpty()` 分支显示）；书库页有 `ServerFailureBanner`（`LibraryScreen.kt:561-565`）。
- 用户可见后果：服务器刷新失败但本机/旧服务器还有书时，首页看起来一切正常，用户不知道列表可能是旧的；只有进书库页才看到红字。
- 根因：首页只把 `failure` 用在空态标题里，没有非空列表的失败 banner。
- 具体修法：在首页顶部（标题行下）加与书库页同文案的 `ServerFailureBanner`，或复用组件；点击可跳到设置/触发刷新。
- 修复风险：低。

### P2-3 书库筛选与收藏夹选中态是 `remember`，切 Tab/旋转后静默重置

- 位置：`ui/screens/LibraryScreen.kt:147`（`filter by remember`）、`:164`（`selectedCollectionId by remember`）、`:140-142`（`isList` 从 prefs 恢复，反而比它们持久）。
- 用户可见后果：用户选了「已读完」或某个收藏夹，切到首页再回来，筛选标签消失、列表回到全部；滚动位置由 LazyGrid 的 saveable state 恢复，但列表内容变了，视觉上会停在不同的书附近。旋转同理。
- 根因：筛选/收藏夹选中态是纯 UI 状态，没有 `rememberSaveable`，也没有像 `source` 那样进 `LibraryUiState` 持久化。
- 具体修法：`rememberSaveable` 保存 `filter.name` 与 `selectedCollectionId`（enum 用字符串），或把 filter/collection 放进 `LibraryUiState` 并与 `bookself.library.source` 一样写入 prefs。
- 修复风险：低。注意枚举后续增删时对旧字符串做兼容。

### P2-4 收藏夹加载用 `runCatching` 吞掉 `CancellationException`

- 位置：`ui/screens/LibraryScreen.kt:314`（`val result = runCatching { collectionStoreFor(null).load() }`）、`:315-317`。
- 用户可见后果：切换来源/目录时旧 `LaunchedEffect` 被取消，`ShelfCollectionStore.load()` 的 SMB 读取以 `CancellationException` 结束，`runCatching` 把它当普通失败，随后 `if (sourceTag() != requested) return` 可能因捕获的 `usingServer` 是旧组合值而通过，进入 `onFailure` 把“收藏夹读取失败：...”写进新页面（或取消状态下写已销毁组合）。异常被静默吞掉还会掩盖真正的取消传播。
- 根因：`runCatching` 捕获 `Throwable`，没有先重抛 `CancellationException`。
- 具体修法：与同文件 `startSync` 一致：`try { load() } catch (e: CancellationException) { throw e } catch (e: Exception) { ... }`；并在 `applyCollections` 的 source 校验里用**当前** `uiState.source`/`settingsNow()` 重新计算，而不是组合捕获的 `usingServer`。
- 修复风险：低。

### P2-5 收藏夹错误提示显示在主页面、不在新建对话框内，且无重试入口

- 位置：`ui/screens/LibraryScreen.kt:284-297`（`createCollection` 失败只写 `collectionError`）、`:518-525`（错误显示在标题行下）、`:717-760`（对话框仍在最上层）。
- 用户可见后果：新建收藏夹失败时，对话框不会关，错误文字被遮罩挡在后面的书库页顶，用户只看到“创建”按钮恢复可点，不知道为什么失败；读收藏夹失败也只有一行 12sp 灰字，没有重试。
- 根因：错误状态是页面级 `collectionError`，没有传进 `AlertDialog`/底部 sheet，也没有错误重试动作。
- 具体修法：新建对话框内显示 `collectionError`（error 色），失败时保持对话框并提供「重试」；读取失败的在 `collectionError` 旁的“重试”按钮（重新触发加载 effect 或调用加载函数）。
- 修复风险：低。

### P2-6 导入文件选择器的 MIME 过滤会挡掉 MIME 不标准的有效 EPUB/PDF

- 位置：`ui/screens/LibraryScreen.kt:459-461`（`OpenMultipleDocuments` 只接受 `application/epub+zip` 与 `application/pdf`）。
- 用户可见后果：不少 DocumentProvider 把 EPUB 报成 `application/octet-stream`、`application/zip` 或空 MIME，文件在选择器里变灰/不可选；`ImportService` 其实已按扩展名 + 文件头兜底（`ImportService.kt:54-57`），但用户根本选不到。
- 根因：启动器层过滤与实际解析能力不一致。
- 具体修法：改为 `arrayOf("*/*")`，在 `ImportService` 内继续按扩展名/文件头校验；若担心选择器体验，可再附加 `application/zip`、`application/octet-stream`。
- 修复风险：低。

### P2-7 导入过程没有任何可见进度，菜单关闭后用户不知道还在跑

- 位置：`ui/screens/LibraryScreen.kt:323-352`（`isImporting` 只用于菜单项文案 `:452`，菜单在 `:458` 立即关闭）；导入结束才弹 `importNotice`。
- 用户可见后果：选完文件后界面无 spinner/横幅，大 PDF 要等很久；用户以为没反应，重复操作或切页（切页又会触发 P0-1）。
- 根因：没有把导入状态提升为页面级可见 UI（只有被关闭的 DropdownMenu 读它）。
- 具体修法：在书库标题下或空态处显示「正在导入 N 本…」的行内进度/禁用导入入口；导入完成后 Snackbar/Dialog。与 P0-1 的仓库级状态一起做。
- 修复风险：低。

### P2-8 搜索实际搜索“本机 + 当前服务器”，但注释和空态文案都写“只来自本地书库”

- 位置：`ui/screens/SearchScreen.kt:79-80`（`local-only search over the library`）、`:109-117`（`library.accessibleBooks()` 无参，含 `booksForCurrentServer`）、`:341-347`（空态文案“结果只来自本地书库”）。
- 用户可见后果：书库来源选「本机」时，搜索仍会列出当前服务器书；点进去是详情页的「下载到本机」流程，用户以为自己选的是本机书库。文案与行为矛盾。
- 根因：搜索复用了首页的 `accessibleBooks()`，没有按 `uiState.source` 过滤，也没有更新注释/文案。
- 具体修法：明确产品口径：若要跟随书库来源，使用 `sourceBooks` 同款过滤（`source == SERVER ? booksForCurrentServer : local`）；若搜索始终跨来源，把空态和注释改成“本机与当前服务器”。两者选一，不要保留“只来自本地”的假承诺。
- 修复风险：低。

### P2-9 搜索结果用普通 Column 一次性组合全部命中，几百本时首屏卡顿

- 位置：`ui/screens/SearchScreen.kt:203-224`。
- 用户可见后果：查询一个常见字时命中数百本，`results.forEachIndexed` 在 `verticalScroll` 的 Column 里一次性组合所有 `SearchResultRow`（每个含 BookCover/AsyncImage），首帧掉帧、内存抖动。
- 根因：结果列表没有使用 `LazyColumn`，与 `RecentSearches` 共用滚动容器。
- 具体修法：把结果区改为 `LazyColumn`（外层 Column 不再 `verticalScroll`，或用固定高度的 LazyColumn）；给 `items(results, key = { it.id })`。
- 修复风险：低。注意与最近搜索/标题的滚动嵌套，最好整页改成 LazyColumn 的 header + items。

### P2-10 搜索索引的 `remember` key 只看 `uiState.books`，值却依赖当前服务器配置

- 位置：`ui/screens/SearchScreen.kt:109-117`。
- 用户可见后果：`foldedIndex` 的值来自 `library.accessibleBooks()`（受 `settingsStore.settings` / active profile 影响），但 key 只有 `uiState.books`。切换当前服务器但刷新失败时，`books` 内容可能结构相等、`activeServerID` 变化不足以让这个 `remember` 失效，索引继续保留旧服务器的书；搜索会给出已经不在 `accessibleBooks()` 里的结果，点进 `detail/{id}` 时 `repository.bookById` 返回 null（`App.kt:133-147` 只在该非空时组合），出现空白详情页。
- 根因：`remember` 的 key 与计算依赖不一致（漏了 `settingsStore.settings` / `uiState.activeServerID`）。
- 具体修法：把 `activeServerID`、`serverURLText`、`normalizedFolderPath()`、`isConfigured` 纳入 key，或在刷新成功/切换 profile 时显式重建索引；更稳妥是把索引放到仓库层按 `books + activeServerID` 派生。
- 修复风险：低。

### P2-11 搜索框和清除按钮缺无障碍标签，清除按钮触摸区只有 24dp

- 位置：`ui/screens/SearchScreen.kt:258-286`（`BasicTextField` 没有 `semantics { contentDescription }` / 关联 label，占位符“你的书库”只是视觉 Text）、`:287-301`（24dp `Box` + `clickable(onClickLabel=...)`，图标 `contentDescription = null`）。
- 用户可见后果：TalkBack 读输入框时只有“编辑框”，没有“搜索书库”的可读名称；清除搜索的触摸目标 24dp，低于 48dp 最小触控，手指容易点不中。
- 根因：BasicTextField 的 `decorationBox` 占位符不参与编辑框语义；清除按钮用固定 24dp 容器。
- 具体修法：给 BasicTextField `Modifier.semantics { contentDescription = "搜索书库" }`（或 `TextField` 的 label 语义）；清除按钮外层 48dp 命中、内部图标 24dp，或 `Modifier.minimumInteractiveComponentSize()`。
- 修复风险：低。

### P2-12 设置页每 800ms 轮询一次 SharedPreferences，且一直跑到页面销毁

- 位置：`ui/screens/SettingsScreen.kt:237-250`（`LaunchedEffect(settingsStore) { while (true) { delay(800); ... } }`）。
- 用户可见后果：设置页停留期间持续唤醒主线程（比较 profiles 列表、data class 拷贝），墨水屏/低端机上增加耗电与无谓重组；用户并没有外部改动时也会每秒检查一次。
- 根因：`ServerSettingsStore` 没有可观察状态，用轮询替代；而内嵌文件夹选择器写 store 后需要刷新。
- 具体修法：给 `ServerSettingsStore` 增加 `StateFlow`/监听回调（`onChanged` 已有），设置页 `collectAsState`；或至少用 2–3s、并在页面 `ON_STOP` 停止。`onChanged` 在 setter/activate/updateProfile 里已调用，可改成 Flow。
- 修复风险：低-中。需要确保 `setPassword`、`deleteProfile` 也发通知；避免在回调里重入写。

### P2-13 删除服务器配置没有二次确认，误触即删除密码与当前选择

- 位置：`ui/screens/SettingsScreen.kt:1205-1215`（删除 IconButton 直接 `onDelete(profile)`）、`:311-320`（`settingsStore.deleteProfile` 立即删除 profile 与 secure password）。
- 用户可见后果：在「管理服务器」里误点垃圾桶，配置和密码立刻删除（书仍在 `library.json` 里但不可访问）；没有撤销/确认。当前服务器被删时还会自动切到第一台并触发刷新。
- 根因：删除入口直接执行，没有确认对话框。
- 具体修法：`AlertDialog` 确认（显示 profile 名称与“只删除本机配置，服务器文件不动”）；删除后如需可提供短时撤销（保存被删配置到临时变量 5s）。
- 修复风险：低。

### P2-14 「测试连接」结果不会随编辑字段失效，且 `runCatching` 把取消当连接失败

- 位置：`ui/screens/SettingsScreen.kt:1402-1449`（尤其 `:1406-1419`）。
- 用户可见后果：先测试连接成功，随后改地址/共享名，旧的“连接成功，共 N 个文件”仍留在下方，用户以为新地址已验证；离开编辑页时协程取消，`runCatching` 把 `CancellationException` 当失败（若页面仍在组合）显示“连接失败：StandaloneCoroutine was cancelled”。
- 根因：`status` 没有在 `host/share/username/port/folderPath` 变化时清空；`runCatching` 捕获所有 Throwable。
- 具体修法：各字段 `onValueChange` 里清空 `status`；`try { smb.list } catch (e: CancellationException) { throw e } catch (e: Exception) { ... }`。
- 修复风险：低。

### P2-15 阅读目标里的「同步阅读时长」在未配置服务器时是灰按钮且无就地原因；失败文案无错误色

- 位置：`ui/screens/SettingsScreen.kt:693-714`。
- 用户可见后果：未配置服务器时按钮 disabled，用户不知道为什么不能点（要回看上面的服务器段落）；失败时 `readingTimeStatus` 用默认正文色显示，不像错误。
- 根因：`enabled = settings.isConfigured && !readingTimeBusy` 没有说明；`readingTimeStatus` 没有 `isError` 状态。
- 具体修法：未配置时显示一行「先在服务器设置里填写地址才能同步」；失败状态用 `MaterialTheme.colorScheme.error`，并保留成功/失败标记。
- 修复风险：低。

### P2-16 设置页在每次 IME 动画帧读 `isImeVisibleNow()`，整页重组

- 位置：`ui/screens/SettingsScreen.kt:387`（`.then(if (isImeVisibleNow()) Modifier.imePadding() else Modifier)`）；`ui/screens/ImeSupport.kt:60-62`。
- 用户可见后果：编辑服务器密码时键盘弹出/收起的动画每一帧都让 `WindowInsets.isImeVisible` 变化，触发整个设置页（含 profile 列表、卡片、AppIconSection）重组，低端机/墨水屏输入卡顿。
- 根因：在组合阶段直接读 `WindowInsets.isImeVisible` 决定 Modifier 链，而不是用 `derivedStateOf`/始终 `imePadding()`。
- 具体修法：设置页直接 `.imePadding()`（IME 不可见时为 0，不会多留空），或把可见性读取放进 `derivedStateOf` 并只影响底部 spacer；不要在每个输入页面都整页读 inset。
- 修复风险：低。

### P2-17 阅读器字号/行距滑杆每动一格就整本重排，且 `BookPaginator` 不响应取消

- 位置：`ui/screens/ReaderScreen.kt:794-818`（`LaunchedEffect(chapters, textWidthPx, ..., fontSize, lineMultiplier, ...)` → `withContext(Dispatchers.Default) { BookPaginator.paginate(...) }`）。
- 用户可见后果：在「主题与设定」拖动字号 14→32，每个值都取消上一个 effect 并启动新一次整本分页；`BookPaginator.paginate` 是阻塞函数、没有 `ensureActive()/yield()`（全文件无匹配），被取消的旧任务仍会在 Default 线程跑完。600+ 页书会连续堆叠多次全量排版，CPU 长时间打满、发热、后续翻页卡顿；中间尺寸（旋转/窗口过渡）也会触发同样的重排。
- 根因：滑杆值是即时生效的 `fontSize` state，没有防抖/“应用”按钮；分页器没有协作取消。
- 具体修法：把“滑杆临时值”和“已应用排版值”分开（`pendingFontSize` vs `appliedFontSize`，滑杆松手/停止 200–300ms 后再赋值），或用 `snapshotFlow { fontSize }.debounce(250)`；在 `BookPaginator` 的分章/分页循环里加 `coroutineContext.ensureActive()`。`paginationMemo` 已能缓存同参数结果，但挡不住连续不同参数。
- 修复风险：中。需要调整设置面板的交互与分页器的取消语义；单测要覆盖取消后不写 `pages`。

### P2-18 旋转/配置变更会丢掉全部阅读器 UI 状态，重新读记录 + 重解析 + 重分页

- 位置：`ui/screens/ReaderScreen.kt:332-368`（`chapters/pages/pageIndex/record/...` 全是普通 `remember`）、`:578-650`（`LaunchedEffect(book.id)` 重新 load 记录/解析文件）、`:794-818`（分页 memo 随组合生命周期）。
- 用户可见后果：旋转屏幕（或系统字体缩放导致 configuration 变化）时整个 Reader 重建：先显示“正在排版…”，重新从 SMB 读记录、重新解析 EPUB/PDF、重新分页；对 600 页书是数秒空屏。若离开时 `saveRecordAsync` 的镜像/flush 还没完成，新组合读到的可能是稍旧的页码，出现回跳一页。
- 根因：阅读器把“会话状态”全放在组合内，没有 ViewModel/会话对象；`paginationMemo` 也随组合释放。
- 具体修法：把 `ReaderScreen` 的书籍/记录/分页结果提升到 `ViewModel`（或仓库持有的 ReaderSession，带 `SavedStateHandle`），旋转时只重建 UI；至少把 `paginationMemo` 放到按 `bookId` 缓存的对象里（内存有上限）。`pageIndex/pageScrollOffset` 用 `rememberSaveable`，先恢复再异步校准记录。
- 修复风险：中-高。要处理退出释放、内存上限、记录最终一致；不建议只加大 memo。

### P2-19 重排时 `onScrollOffset(0)` 会把 `userMovedPage` 标脏，程序化落页仍可能写进度

- 位置：`ui/screens/ReaderScreen.kt:860`（重排后 `pageScrollOffset = restoredScroll`）、`:1062-1068`（`onScrollOffset` 中 `if (offset != pageScrollOffset) userMovedPage = true`）、`:448-452`（`persistProgress` 的闸门）。
- 用户可见后果：从普通分页切到「一章一页」（或反向）且新页可滚动时，`restoredScroll > 0`，`PageText.update` 里 `scrollMemory.pageIndex != pageIndex` 先 `view.scrollTo(0,0)` 并回调 `onScrollOffset(0)`，0 != restoredScroll → 把 `userMovedPage` 置 true。之后退出/后台会按新排版的页号写 progress，正是注释里说“旋转/改字号重排一律不写”想避免的情况；进度百分比可能跳变，`repo.markOpened` 也会刷新首页排序。
- 根因：判断“用户动作”的比较基准是 `pageScrollOffset`（已经预置为恢复目标），而布局清零回调也是同一个 state；无法区分“程序化清零”和“用户滚回页首”。
- 具体修法：给 `onScrollOffset` 加一个 `fromUser: Boolean`（`reportVisibleOffset`/用户滚动传 true，`update` 里的程序化清零传 false），或用一个 `applyingRestore` 标志在程序化 scroll 期间忽略回调；`persistProgress` 的 gate 只由用户触摸/翻页/跳转置位。
- 修复风险：中。要避免漏掉真实的“用户把整章页滚回顶部”导致位置不保存。

### P2-20 正文解析失败时错误页标题仍写「尚未下载到本机」

- 位置：`ui/screens/ReaderScreen.kt:646`（`unavailable = "正文解析失败。"`）、`:726-727`（错误页固定标题「尚未下载到本机」）。
- 用户可见后果：EPUB/PDF 损坏、解析失败时，用户看到“尚未下载到本机”，按提示回详情页下载（文件其实已在本机），误导排查。
- 根因：`unavailable` 只有字符串，没有错误类别；UI 标题写死。
- 具体修法：给 `unavailable` 增加枚举/`UnavailableReason`（`NotDownloaded` / `ParseFailed` / `MissingLocalFile`），按类别显示标题与下一步动作（解析失败提供“重新解析/返回”，不提示下载）。
- 修复风险：低。

### P2-21 页码行不随工具栏显隐；横屏双页没有进度拖动区和页码/章节预览

- 位置：`ui/screens/ReaderScreen.kt:1328-1357`（`if (!spread)` 的页码/章节行在 footer 外层，始终显示；顶部章节标签 `:1163-1175` 才受 `chromeVisible` 控制）；`:1231-1233`（`spread` 时中心是 `Spacer(weight(1f))`，没有拖动区）。
- 用户可见后果：点中间隐藏工具栏后，顶部章节标签消失但底部页码/预览仍在，和 `docs/PARITY.md:71`“页眉/页码随工具栏显隐”不一致；平板横屏双页时用户完全不能拖动进度，也看不到页码/章节预览，只能靠顶部小字。
- 根因：页码行和 spread 分支是固定布局，没有跟随 `chromeVisible` / 没有为 spread 保留拖动区。
- 具体修法：页码行放进 `AnimatedVisibility(chromeVisible)`；spread 分支保留两侧 48dp 按钮 + 中央可拖动进度条（轨道可用整屏宽度，页码行仍显示），或至少提供顶部页码。与 `scripts/verify_reader_footer.py` 的边界断言同步。
- 修复风险：低-中。横屏宽度变化会影响分页、触摸几何与现有布局测试。

### P2-22 横屏双页时书签按钮总是标记左页，不标记用户正在看的右页

- 位置：`ui/screens/ReaderScreen.kt:1377-1399`（`pageIsBookmarked(pageIndex)`、`toggleBookmark(... pageIndex ...)`）。
- 用户可见后果：双页显示第 4/5 页时，用户在看右页第 5 页，点书签后加在左页第 4 页；图标状态也按左页显示，翻到下一页时书签位置不符合预期。
- 根因：书签 UI 使用外层 `pageIndex`（spread 的左页起点），而不是当前可见焦点页；跨排版 locator 也只取左页。
- 具体修法：spread 时按“用户最后交互/可见的右页”维护 `focusedPageIndex`（或提供左右页各自的快速书签），书签/标注按钮用该索引；至少在双页时点击书签询问/标记两页。
- 修复风险：中。要同步 `isPageBookmarked`、`bookmarkPage` 与 locator 的页锚点。

### P2-23 笔记编辑无法删除；把已有笔记清空再保存只是关闭对话框，旧笔记仍在

- 位置：`ui/screens/ReaderScreen.kt:1744-1770`（`trimmed.isNotEmpty()` 才更新，空串直接 `noteDialog = null`）。
- 用户可见后果：用户打开已有笔记，全选删除后点保存，以为删掉了，实际记录未变；没有“删除笔记”入口。
- 根因：保存逻辑只处理非空文本，且没有区分“新建空内容”与“编辑清空=删除”。
- 具体修法：对已有 note 且 `trimmed.isEmpty()` 执行删除（从 `record.notes` 移除并 `persistRecordNow()`，提示“已删除笔记”）；新建时空内容禁用保存/提示。
- 修复风险：低。

### P2-24 书内搜索弹窗会继承上次“选区搜索”的词，打开就显示旧结果

- 位置：`ui/screens/ReaderScreen.kt:1096-1099`（`onSearchInBook` 写 `searchDraft`）、`:1638-1639`（`var query by remember { mutableStateOf(searchDraft) }`）、菜单「搜索书籍」`:1313`。
- 用户可见后果：用户先对一段选区点「搜索」，关闭弹窗后从「更多」再点「搜索书籍」，弹窗预填上次的词并立即显示旧结果，像是新搜索已经执行；用户需要手动清空。
- 根因：`searchDraft` 同时承担“选区带入”和“弹窗初始值”，菜单入口没有把它清空。
- 具体修法：菜单「搜索书籍」打开前 `searchDraft = ""`；仅 `onSearchInBook` 设置非空初始词；或让弹窗持有独立 `query` 的 saveable 状态，按入口参数初始化。
- 修复风险：低。

### P2-25 重点标示颜色选择器无可读名称/选中语义（36dp 色块）

- 位置：`ui/screens/ReaderScreen.kt:1700-1725`（`HighlightPalette.forEach { (hex, name) -> Box(...clickable...) }`，`name` 未使用，`contentDescription` 无）。
- 用户可见后果：TalkBack 用户只能听到一串无名称的可点击区域，无法知道黄色/粉色/蓝色；色块 36dp，触摸目标也偏小；色盲用户没有文字辅助。
- 根因：颜色块只画背景，没有把 `name` 暴露为语义/文字。
- 具体修法：给色块加 `semantics { contentDescription = "标示颜色：$name"; role = Role.RadioButton }` + `selected`，或改成带颜色名的小列表；触摸目标至少 48dp。
- 修复风险：低。

### P2-26 自订主题预览用的字体/颜色与实际阅读不一致

- 位置：`ui/screens/ReaderScreen.kt:2683-2698`（预览色固定 `MaterialTheme.colorScheme.onSurfaceVariant`；typeface 用 `BookPaginator.typefaceFor(fontFamily)`），而 `BookPaginator.typefaceFor` 只识别 `songti/serif`，其他一律 `SANS_SERIF`（`services/BookPaginator.kt:557-560`）；实际阅读用 `ReaderTypefaces.load(...)`（`ReaderScreen.kt:778-780`）。
- 用户可见后果：预览里“当前：仓耳今楷04/已导入字体”却显示成系统 sans；深色/纸张主题下预览文字颜色也不对。用户按预览调完参数，回到正文发现字体/对比度不同。
- 根因：预览没有复用 `ReaderTypefaces` 的 `Loaded.typeface` 和阅读器的 `textColor`。
- 具体修法：把 `appliedFont.typeface` 与当前 `textColor`/`background` 传进 `CustomThemeSheet`，预览用同一 Typeface 与颜色；`BookPaginator.typefaceFor` 只用于分页/系统字体的旧路径。
- 修复风险：低。

### P2-27 `PageText` 在组合期解码插图位图（主线程）

- 位置：`ui/screens/ReaderScreen.kt:1940-1958`（`remember(...){ buildSpannable(...) }`）、`:2333`（`imageSource.bitmap(...)` 在 `buildSpannable` 内）。
- 用户可见后果：含大幅插图/图版的页第一次显示时，BitmapFactory 解码（即便降采样）发生在主线程组合中，翻到插图页有明显停顿/掉帧，低端机更明显。
- 根因：`BookImageSource.bitmap` 是同步解码，`buildSpannable` 在 Compose 组合的 `remember` 里调用；没有把解码放到 IO/Default 后回填。
- 具体修法：先用占位 `InvisibleSpan`/低分辨率缩略图同步显示，再用 `produceState`/`LaunchedEffect` 在 `Dispatchers.IO` 解码并按页缓存；或预取下一页图片（配合 `BookImageSource` 的 LRU）。不要在组合内做 BitmapFactory。
- 修复风险：中。要处理页面快速翻过时的解码取消、内存上限与 ImageSpan 宽度一致性。

### P2-28 详情页 `needsDownload` 每次重组都在主线程探文件，并顺带刷新缓存 LRU

- 位置：`ui/screens/DetailScreen.kt:98-100`（`library.parser.fileFor(current)` 在组合中调用）；`services/BookFileParser.kt:24-27`（`cachedFile` 默认 `touch = true` → `file.setLastModified`）。
- 用户可见后果：详情页任意重组（下载状态、对话框、主题/重组）都会做 `File.isFile` + 对缓存文件 `setLastModified` 的主线程磁盘写；大列表/慢闪存下有轻微卡顿，且“打开详情”被误算成一次 LRU 访问，真正最近读过的书可能被提前淘汰。
- 根因：`needsDownload` 是组合期计算的派生值，没有 `LaunchedEffect + Dispatchers.IO`，且用了会 touch 的 `fileFor`。
- 具体修法：用 `produceState(book.id, book.remotePath, book.coverName)` 在 IO 里算一次 `cachedFile(touch=false) == null`；或在 `BookFileParser` 提供 `hasCachedFile` 不 touch。不要在主线程 `setLastModified`。
- 修复风险：低。

### P2-29 `BookCover` 在组合期做主线程文件存在性检查，每个可见封面/每次重组一次

- 位置：`ui/components/CommonCover.kt:43-57`（`CoverStore.coverFileExists(context, coverName)` 与 `File(CoverStore.fileFor(...))` 都在组合中）；`services/CoverStore.kt:12-15`。
- 用户可见后果：书库/首页滚动、每次重组都对每个可见封面做 `File.exists` 和路径拼接；虽然单次便宜，但在快速滚动/封面拉取频繁更新时会叠加主线程 IO。封面文件后来生成时也没有除重组外的通知。
- 根因：把文件存在性当成组合派生值，直接查磁盘。
- 具体修法：把 `coverFileExists` 结果按 `coverName` 缓存在内存（或在 `Book` 更新封面时写一个 `coverReady` 标志）；`AsyncImage` 直接加载文件，失败时用 `SubcomposeAsyncImage` 的 error 槽回退 `GeneratedCover`，避免组合期 `exists`。
- 修复风险：低。要处理缓存清理后封面文件消失的失效。

### P2-30 `BookOverflowMenu` 等自绘点击区没有可读名称，触摸目标低于 48dp

- 位置：`ui/components/CommonComponents.kt:232-245`（`Box(size(touchWidth,touchHeight).clickable(onClickLabel="更多操作"))`，内部 `Icon(contentDescription = null)`）；调用方把尺寸设成 24×20（`LibraryScreen.kt:949-950`）、24×24（`HomeScreen.kt:323-325`）、28×32（`LibraryScreen.kt:1026-1027`）；`SheetCloseButton` 32dp（`CommonComponents.kt:143-157`）；`ActiveFilterChip` 关闭 30dp（`LibraryScreen.kt:861-865`）。
- 用户可见后果：TalkBack 只会说“双击以更多操作”，没有控件名称；手指/残障用户难以点中 20–32dp 的更多/关闭/清除按钮，和 M3 48dp 最小触控不一致。
- 根因：`onClickLabel` 只是动作标签，不是节点名称；图标把 `contentDescription` 设为 null；自绘 Box 未用 `minimumInteractiveComponentSize`。
- 具体修法：给点击容器 `semantics { contentDescription = "更多操作" ; role = Role.Button }` 或对 Icon 设非空 `contentDescription`；外层至少 48dp（视觉图标可保持小），用 `Modifier.minimumInteractiveComponentSize()` 包一层。
- 修复风险：低。会改变列表行高，需要核对书库列表/首页卡片的视觉。

### P2-31 同步状态图标把“动作”当内容描述；冲突选项不是单选语义

- 位置：`ui/components/RecordSyncDialogs.kt:109-114`（`contentDescription = syncMenuLabel(state)`，失败时读“重试同步”，但图标不可点）；`:200-207`（`ConflictOption` 只 `clickable`，没有 `Role.RadioButton`/`selected`）。
- 用户可见后果：TalkBack 用户听到“重试同步”会尝试点击一个不可点的状态图标；冲突对话框的两个进度选项不会被读成单选组/已选状态，只能靠“已选择”文本。
- 根因：状态图标复用了菜单动作文案；选项没有 `selectable` 语义。
- 具体修法：`syncBadgeIcon` 配独立的 `stateDescription`（“同步失败”“有冲突”）；`ConflictOption` 用 `Modifier.selectable(selected, role = Role.RadioButton)`。
- 修复风险：低。

### P2-32 应用图标切换用页面协程，离开设置页可能“已换图标但界面不知道”

- 位置：`ui/components/AppIconPicker.kt:67`（`rememberCoroutineScope`）、`:72-85`（`withContext(IO) { controller.select(option) }` 后重置 `pendingId`/`currentId`）。
- 用户可见后果：用户在图标切换的瞬间返回，协程取消：底层 activity-alias 可能已切换成功，但 `currentId`/`pendingId` 没更新（组合已销毁无所谓），下次进入设置 `currentId()` 重新读实际值会正确；失败时错误文案也不会显示。属于短暂不一致，不是数据丢失。
- 根因：写操作绑页面协程；没有把“切换结果”落库/回传。
- 具体修法：把 `select + 校验` 放进 `AppIconController` 的进程级 scope，页面只观察结果；失败信息用页面级状态。
- 修复风险：低。

### P2-33 书籍被服务器刷新移除后，详情路由是整块空白，没有错误/返回入口

- 位置：`app/src/main/java/com/leo/bookself/App.kt:133-147`（`val book = repository.bookById(bookId); if (book != null) DetailScreen(...)`，`else` 无内容）。
- 用户可见后果：从搜索结果/详情页进入 `detail/{id}` 后，如果该书因服务器刷新、切换目录或 profile 而不再可访问，路由内容为空、底栏也因 `showTabs` 隐藏，界面只剩背景；系统返回可退出，但屏幕上没有任何“书已不在书库/返回”提示。
- 根因：详情路由没有空态；`DetailScreen` 内部的 `?: book` 兜底因为父级已不组合而永远不生效。
- 具体修法：`else` 分支显示 `EmptyShelf` 风格错误 + 「返回书库」按钮（`nav.popBackStack()`），或保留进入时的 `Book` 作为 fallback 传给 `DetailScreen` 并明确标“已不在书库”。
- 修复风险：低。

### P2-34 `folders` 独立路由与 `SettingsScreen.onBrowseFolders` 是死入口；独立路由会直接写 active profile

- 位置：`app/src/main/java/com/leo/bookself/App.kt:159-171`（`folders` 路由的 `onSelect` 直接 `repository.settingsStore.settings = settings.copy(folderPath = path)`）；`ui/screens/SettingsScreen.kt:117`（`onBrowseFolders` 参数从未使用）。
- 用户可见后果：设置页实际用内嵌 `FolderBrowserScreen`（只在服务器编辑页），`onBrowseFolders` 是死参数；独立 `folders` 路由从设置页主屏无法进入。若未来误接，它会在编辑**非当前**服务器时改到 active profile 的目录，造成串配置。
- 根因：两套文件夹选择入口并存，独立路由没有携带 profile 上下文。
- 具体修法：删除未使用的 `onBrowseFolders` 参数与 `folders` 路由，或把它改成接收 profileID 的草稿编辑入口；不要在独立路由直接写 active settings。
- 修复风险：低。

### P2-35 主题只改状态栏图标明暗，不改导航栏图标；浅色下手势条可能不可见

- 位置：`design/Theme.kt:61-69`（只 `isAppearanceLightStatusBars = !dark`，没有 `isAppearanceLightNavigationBars`；navigationBarColor 设透明）。
- 用户可见后果：浅色主题、透明导航栏下，系统导航条图标可能仍按默认浅色（白色），在白色页面底部几乎不可见；切换 `appearanceMode` 时不会重设导航栏图标。
- 根因：SideEffect 只处理状态栏；`enableEdgeToEdge` 的初始样式不随应用内 appearance state 更新。
- 具体修法：同时设置 `isAppearanceLightNavigationBars = !dark`（API 26+ 用 `WindowInsetsControllerCompat`），并在 appearance 改变时重新应用；检查 3-button/gesture 两种模式。
- 修复风险：低。

### P2-36 全部界面文案硬编码在 Kotlin 字符串，未用 `stringResource`/资源

- 位置：示例 `LibraryScreen.kt:103`、`:313`、`:421-422`、`:539-548`；`SearchScreen.kt:176`、`:197`、`:278`、`:343`；`SettingsScreen.kt:456`、`:474`、`:843`、`:912`；`DetailScreen.kt:306-308`；`ReaderScreen.kt:718`、`:726`；`FolderBrowserScreen.kt:114`、`:207`。
- 用户可见后果：无法本地化（英文系统仍全中文）、无法由系统字体缩放/语言环境覆盖；文案改动需要改代码；测试难以按资源 id 断言。
- 根因：项目把 iOS 中文文案直接内联到 Compose。
- 具体修法：迁移到 `res/values/strings.xml`（先中文，保留同文案），Compose 用 `stringResource(R.string...)`；若短期不迁移，至少在 `docs/PARITY.md` 明确“仅中文、无 i18n”的产品约束。
- 修复风险：中。量大，容易在拼接文案（书名/页码）处引入格式错误；分批迁移。

---

## P0 清单（最终）

1. **P0-1** `LibraryScreen.kt:320-352`：导入绑定页面协程，离开/旋转后文件已落盘但 `upsertImported` 未执行，产生孤儿书（用户感知为导入丢失）。
2. **P0-2** `SettingsScreen.kt:811-919` + `UpdateChecker.kt:170-178/225-231` + `MainActivity.kt:41-46`：设置页没有可配置/可见的软件源与发布页，更新源硬编码且启动/回前台无条件请求；与 `docs/PARITY.md:94-98` 的“可配置 + 未配置不发请求”契约不一致。

统计：P0 2 条，P1 4 条，P2 36 条。未发现可复现的崩溃路径；P0-1 是唯一已确认的数据丢失路径（P0-2 是契约/隐私行为不一致）。P1-1 的主线程整书缓存写入在大文件下存在 ANR 风险，需优先按 P1 修。

> 备注：审计期间 `LibraryScreen.kt`、`SearchScreen.kt`、`SettingsScreen.kt`、`ReaderScreen.kt` 正被并行修复；`LibraryScreen` 的“正在载入服务器书库…”、`needsDownload` 的 `coverName` key、搜索结果写入最近搜索、`downloadBook` 只定向更新封面等已在该快照前修复，未重复列为缺陷。若后续代码继续变动，请以变更后的行号重新核对本报告引用。
