# Bookself iOS ↔ Android 功能 / 界面差距审计（只读）

- 审计日期：2026-12-07
- 事实源：`/Users/leo/Desktop/Bookself`（SwiftUI，iOS 17+）
- 移植端：`/Users/leo/Desktop/Bookself-Android`（Kotlin + Compose + M3）
- 方法：只读源码逐文件对照（Home / Library / Search / Detail / Settings / FolderBrowser / Reader / LibraryStore / SidecarStore / BookPaginator / ImportService / Tokens），未修改任何源码，未运行 Gradle / adb / 模拟器。
- 行号说明：以下 `文件:行` 以审计时的文件快照为准；如果两端源码在本轮之后被继续修改，行号可能漂移几行，按函数/常量名定位即可。
- 允许差异：不做液态玻璃；Android 用 Material 3；SF Symbol → Material Icons。其余功能、口径、文案应一致。
- 严重度：**P0** 数据错误 / 打不开书 / 崩溃；**P1** 用户会用到但缺失或明显错误；**P2** 视觉 / 文案 / 次要行为偏差；**P3** 可忽略的差异。

## 结论摘要

| 级别 | 条数 |
|---|---|
| P0 | 2 |
| P1 | 14 |
| P2 | 28 |
| P3 | 20 |

最关键的两条：服务器根目录书的 `remotePath` 少了前导 `/`，导致跨端 `bookKey` / 书 id / 缓存 key 全部不同，**跨设备阅读记录对不上**；服务器书的进度只在 `onDispose` 用已被取消的 `rememberCoroutineScope` 保存，**退出阅读页即丢进度**。

---

# P0 — 数据错误 / 核心功能失效

## P0-1 服务器根目录书的路径少了前导 `/`，跨端 `bookKey` 不同

1. **iOS 行为 / 文件:行**
   - `SMBClient.normalizedPath` 保证任何路径都以 `/` 开头（`Bookself/Services/SMBClient.swift:367-380`）；`list` 用规范化后的 `target` 拼 `item.path`，根目录下即 `/书名.epub`（`SMBClient.swift:228-250`）。
   - `RemoteLibrary.listBooks()` 原样保留 `entry.path`（`Bookself/Services/RemoteLibrary.swift:15-24`）。
   - `SidecarStore.bookKey(forRelativePath:)` 对 `path.trim()` 做 SHA-256 取前 12 字节（`Bookself/Services/SidecarStore.swift:81-85`）；`LibraryStore.stableRemoteID` 对 path 做 SHA-256（`Bookself/Models/LibraryStore.swift:320-328`）；缓存 key 也是 `entry.path`（`RemoteLibrary.swift:39-41`）。
2. **Android 现状 / 文件:行**
   - `SmbClient.list` 拼 `childPath` 时：`if (path == "/" || path.isEmpty()) entry.fileName else ...` ——根目录下 `path` 变成裸文件名 `书名.epub`，没有前导 `/`（`app/src/main/java/com/leo/bookself/services/SmbClient.kt:137-140`）。
   - `LibraryRepository.refreshRemoteLibrary` 直接把 `entry.path` 写进 `remotePath`（`data/LibraryRepository.kt:305-329`）。
   - `SidecarStore.bookKeyForRelativePath(path)` 对 `path.trim()` 取前 24 hex（`services/SidecarStore.kt:32-33`）；`Book.stableRemoteID(path)`（`model/Book.kt:71-75`）；缓存 key 同为 `entry.path`（`services/RemoteLibrary.kt:18-27`）。
   - 默认 `folderPath` 是 `/`（`model/ServerSettings.kt:18`），因此**默认配置就命中**。
3. **用户可见后果**
   - 同一本根目录书：iOS 哈希 `/书名.epub`，Android 哈希 `书名.epub`，两端 `bookKey` 不同 → Android 写 `.bookself/records/<keyB>.json`、iOS 写 `<keyA>.json`。进度、书签、笔记、高亮在另一台设备上**完全读不到**（不会报错，只是“没有记录”）。
   - 书 id 与缓存文件名也不同，同一本书在两端是两条身份；把书从根目录挪到子目录后，Android 的 id 也会变，旧记录成为孤儿。
   - `folderPath` 为非根目录（如 `/Books`）时路径恰好带 `/`，问题不显现——所以这是**只在共享根目录放书时出现**的隐性数据错误。
4. **建议修法**
   - 在 `SmbClient` 增加 `normalizePath(path: String): String`（镜像 iOS：`\`→`/`、补前导 `/`、折叠 `.`/`..`/重复分隔符），`list()` 内 `childPath = normalizePath(rawChild)`；`FolderBrowserScreen` 选择目录时也走同一规范化。
   - `RemoteLibrary.download`、`LibraryRepository` 赋值 `remotePath` 前统一规范化；`SidecarStore.bookKeyForRelativePath` 不再自行 trim，改为接收已规范化 path。
   - 数据迁移：对已存在的 `origin == server && remotePath.startsWith("/") == false` 的书，重算 `id`/`bookKey` 并提供一次性迁移（或明确告知用户需重新刷新、旧 sidecar 不再合并）。

## P0-2 服务器书的进度只在 `onDispose` 写，而协程作用域已被取消

1. **iOS 行为 / 文件:行**
   - 本机书：每翻一页即 `saveProgressToRecord`（`Features/Reader/ReaderView.swift:681-692`）。
   - 服务器书：只在退出 / 进后台时写（`ReaderView.swift:686-691`、`695-700`），且通过 `ReaderRecordQueue`（按 `bookKey` 串行，MainActor）落盘（`ReaderView.swift:1502-1528`），后台还监听 `scenePhase == .background`（`ReaderView.swift:314-325`）。
2. **Android 现状 / 文件:行**
   - `persistProgress` 只更新内存 `record`，保存条件为 `if (!serverBook) { scope.launch { ... } }`（`ui/screens/ReaderScreen.kt:209-228`，判断在 225 行）。
   - `persistRecordNow()` 用 `rememberCoroutineScope()` 启动保存（`ReaderScreen.kt:230-233`）；退出时由 `onDispose` 调用（`ReaderScreen.kt:273-282`，调用在 278 行），书签 / 高亮 / 笔记入口也会调用（445、644、680 行）。
   - `rememberCoroutineScope()` 的 Job 在组合销毁时被取消；`onDispose` 里 `launch` 到 `recordMutex.withLock` 时就会在挂起点因取消而终止，SMB 写不会发生。也没有 `ON_STOP` / 后台落盘处理。
3. **用户可见后果**
   - 读一本服务器书，直接按返回 / 关闭：本次阅读的页码与百分比**不落盘**（除非这次会话里恰好加过书签 / 笔记 / 高亮，那些入口会立即 `persistRecordNow`）。
   - 重新打开回到旧页；另一台设备看不到任何新进度——多设备同步的核心场景失效。
   - 若服务器未配置（本机回退路径），同样因为 `serverBook == true` 而跳过每页保存，只在退出时尝试一次，风险相同。
4. **建议修法**
   - 在 `LibraryRepository` 暴露一个长生命周期 `CoroutineScope`（已有的 `private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)`）与 `fun persistRecordAsync(book, record)`；`ReaderScreen` 的退出 / 后台写走它，不用 `rememberCoroutineScope`。
   - 用 `LifecycleEventObserver`（`ON_STOP`）+ `onDispose` 双保险；本机书保留每页保存，服务器书保持“退出 / 后台”口径（与 iOS 一致）。
   - 保存失败时写 `bookself.reader.syncFailed.<book.id>` 标记，下次打开提示（对齐 iOS `ReaderView.swift:303-306`、`723-733`）。

---

# P1 — 功能缺失 / 语义错误（用户会用到）

## P1-1 藏书「想读」实际筛的是「阅读中」

1. **iOS**：`LibraryShelfFilter.unread` 文案「未读」，`baseBooks` 取 `library.wantToRead`（`progress == 0 && !isFinished`）（`Features/Library/LibraryView.swift:5-30`、`72-82`）；藏书 sheet「想读」计数 `wantToReadCount`、动作 `select(.unread)`（`LibraryView.swift:154-160`、`515-517`）；定义在 `Models/LibraryStore.swift:74-76`。
2. **Android**：`LibraryFilter.READING("想读")` 注释写明“想读 = 读过一点但未读完”，过滤条件 `!isFinished && progress > 0`（`data/LibraryRepository.kt:48-54`、`201`）；藏书行「想读」用 `readingCount` 并选 `READING`（`ui/screens/LibraryScreen.kt:280`、`587-592`）。
3. **后果**：用户点「想读」看到的是**已经开始读的书**；真正 `progress == 0` 的书（iOS 的“想读”）在任何入口都看不到。数量也对不上 iOS。
4. **修法**：`LibraryFilter` 增加 `UNREAD("想读")`（`progress == 0 && !isFinished`），把现有 `READING` 改名 `READING("阅读中")` 或删除；`LibraryScreen` 藏书行选 `UNREAD`，计数用 `library.filtered(books, UNREAD).size`。

## P1-2 藏书「图书」只统计 EPUB，PDF 被排除

1. **iOS**：`bookCount = library.books.count`（注释明确“以前只统计 EPUB，是 bug”），「图书」行选 `.all`（`LibraryView.swift:86-89`、`521-523`）。
2. **Android**：`LibraryFilter.EPUB("图书")` 只保留 `format == epub`（`data/LibraryRepository.kt:48-54`、`203`）；藏书行计数 `visibleCount(..., EPUB)`、点击选 `EPUB`（`ui/screens/LibraryScreen.kt:282`、`599-604`）。
3. **后果**：只有 PDF 的书库在「图书」里显示 0 本；点进去只剩 EPUB，PDF 消失。这与 iOS 已修过的同一个 bug 一致复现。
4. **修法**：藏书「图书」行计数用 `books.size`，点击设 `LibraryFilter.ALL`；`EPUB` 只保留给内部格式判断，不再作为「图书」入口。

## P1-3 书库缺少「全部 / 本机 / 服务器 / PDF」分组筛选

1. **iOS**：`LibraryShelfFilter.groups = [.all, .local, .server, .pdf]`，`filter.isGroup` 时显示分段控件（`LibraryView.swift:21-30`、`97-101`、`237-246`）。
2. **Android**：`LibraryScreen` 没有任何分段控件；`uiState.filter != ALL` 时只显示一枚 `ActiveFilterChip`（`ui/screens/LibraryScreen.kt:209-215`）。`LibraryFilter` 里没有 `LOCAL/SERVER`，`originResolved` 只在刷新时用（`data/LibraryRepository.kt:48-54`、`296`）。
3. **后果**：用户无法只看本机导入的书或只看服务器书；iOS 的列表组织方式缺失，PDF 只能从藏书 sheet 进。
4. **修法**：`LibraryFilter` 增加 `LOCAL/SERVER`（按 `originResolved` 过滤）；`LibraryScreen` 在标题下加 `SingleChoiceSegmentedButtonRow`（全部/本机/服务器/PDF），`filter.isGroup` 时显示、`READING/FINISHED/UNREAD` 时显示 chip（对齐 iOS 的两个分支）。

## P1-4 书库的导入菜单缺「从服务器刷新书库」

1. **iOS**：`+` 菜单两项——「从「文件」导入」与「从服务器刷新书库」（未配置时置灰并显示说明「先在「设置」里配置服务器…」，导入中禁用）（`LibraryView.swift:204-235`）。
2. **Android**：`+` 菜单只有「从「文件」导入」（`ui/screens/LibraryScreen.kt:184-194`），没有刷新项，也没有“正在导入…”提示。
3. **后果**：用户必须离开书库去设置页才能刷新；iOS 的主入口缺失。配置错误的用户也看不到“先去设置”的说明。
4. **修法**：`importMenu` 增加第二项 `DropdownMenuItem("从服务器刷新书库")`，`enabled = settings.isConfigured && remote !is Loading`，调用 `scope.launch { library.refreshRemoteLibrary() }`；未配置时插入一行说明文字（`DropdownMenuItem` 禁用样式）；导入中用 `isImporting` 状态禁用菜单。

## P1-5 设置页缺「测试连接」

1. **iOS**：家庭服务器 section 有「测试连接」按钮：连接中显示 `ProgressView` +「正在连接…」，成功后 `statusText = "已连接 smb://…"`，失败 `error.localizedDescription` 就地红色；未配置 / 连接中禁用（`Features/Settings/SettingsView.swift:143-162`、`164-168`、`351-371`）。
2. **Android**：`SettingsScreen` 的服务器卡片只有五个输入行 + 文件夹行 + 刷新行，**没有测试连接按钮**，也没有连接状态行（`ui/screens/SettingsScreen.kt:260-409`）；`SmbClient` 有连接能力但 UI 不暴露。
3. **后果**：填错地址 / 密码只能等刷新书库失败才知道；首次配置没有任何“先验证再选文件夹”的路径，文件夹浏览也会直接失败。
4. **修法**：在 `SettingsScreen` 服务器卡片底部加一行 `TestConnectionRow`：`scope.launch { runCatching { smb.connect(...) } }`，状态文案（成功 `已连接 ${settings.serverURLText}` / 失败原因）就地显示；`enabled = settings.isConfigured && !testing`；并把 `SmbClient.ensureConnected` 暴露为 `suspend fun testConnection(settings, password)` 以便复用。

## P1-6 搜索折叠缺少“去空格”，拼音连写搜不到

1. **iOS**：`searchKey` 先做大小写 / 音调 / 全半角折叠，再 `.toLatin` 转拼音，最后 `replacingOccurrences(of: " ", with: "")` 去掉所有空格；查询与书名+作者都走同一函数（`Features/Search/SearchView.swift:21-43`）。因此 `zhongguo` 能搜到「中国」。
2. **Android**：`SearchText.fold` 做 NFKC、lowercase、`Han-Latin` 转写、去音调，但**只 `trim()`，不删除内部空格**（`services/SearchText.kt:9-18`）；`LibraryRepository.search` 用 `contains(folded)`（`data/LibraryRepository.kt:186-196`）。ICU 的 `Han-Latin` 按音节输出空格（如 `zhong guo`），英文多词标题本身也含空格。
3. **后果**：输入 `zhongguo` / `atomichabits` 搜不到（iOS 两端都去空格，所以能搜到）；必须输入带空格的分词形式。iOS 的“拼音折叠搜索”在 Android 上只在部分输入下成立。
4. **修法**：`fold` 返回前 `replace(" ", "")`（同时去掉全角空格 `\u3000`）；`search` 对 title / author 分别 fold 后再 `contains`；对英文多词标题也自然支持连写。

## P1-7 书已不在书库时仍可写，且会把书“复活”

1. **iOS**：`openBook` / `presentReader` / `toggleFinished` 都先 `library.books.first(where:)` 守卫，失败弹「这本书已不在书库中」并不写任何状态（`Features/Detail/BookDetailView.swift:244-295`）；`LibraryStore.update` 只替换已存在项（`Models/LibraryStore.swift:121-125`），`toggleFinished` 有 `guard let idx`（`136-153`）。
2. **Android**：`DetailScreen` 的 `current = uiState.books.firstOrNull { it.id == book.id } ?: book`（`ui/screens/DetailScreen.kt:71`）；`library.toggleFinished(current)` 内部 `bookById(book.id) ?: book` 后 `update()`，而 `update()` 在找不到时 `current + book` 追加（`data/LibraryRepository.kt:211-221`、`232-248`）；`markOpened` 同样走 `update()`（`223-230`），详情页阅读按钮先 `markOpened` 再跳阅读器（`DetailScreen.kt:162-165`）。
3. **后果**：服务器刷新把某本书去掉后，用户仍停在详情页点「标记已读完」或「阅读」，Android 会把这本书**重新插回书架**（进度/读完状态被改写），iOS 则只提示不写。书架出现幽灵条目，且与服务器下一次刷新结果冲突。
4. **修法**：`DetailScreen` 里所有写操作先判断 `uiState.books.any { it.id == book.id }`，否则显示就地错误（或在 `LibraryRepository.toggleFinished/markOpened` 改为 `bookById ?: return`，不追加）；`update()` 的“找不到就追加”只保留给 `upsertImported` / 明确的创建路径。

## P1-8 无法移除重点标示

1. **iOS**：点按已高亮文字弹出「移除重点标示」第一行（`Features/Reader/SelectableReaderText.swift:270-307`、`183-192`）；移除时清 span、存档并 toast「已移除重点标示」（`429-447`）。
2. **Android**：长按只弹 `ActionMode` 五项（重点标示 / 加入笔记 / 复制 / 搜索 / 共享…），没有“移除”，也没有点按高亮重开菜单的入口（`ui/screens/ReaderScreen.kt:803-812`）；`buildSpannable` 只画 `BackgroundColorSpan`（`851-879`）。
3. **后果**：用户标错颜色 / 标错段落后**无法撤销**，只能重新选同一段再选一个颜色（仍留着高亮）。这是阅读器的高频操作。
4. **修法**：在 `PageText` 的 `TextView` 上注册 `OnClickListener`（或 `OnTouchListener` 轻点分支）命中 `BackgroundColorSpan`，弹一个底部菜单首行「移除重点标示」；`ActionMode` 增加第 6 项 `移除重点标示`（仅在当前选区已有高亮时显示）；删除时从 `record.highlights` 过滤并 `persistRecordNow()`。

## P1-9 选区「搜索」跳到系统搜索，书内搜索缺失

1. **iOS**：选区菜单「搜索」打开 `ReaderTextSearchSheet`，按全书页文本统计命中并列出「第 N 页 + 前后文」，点击跳页（`SelectableReaderText.swift:294-296`、`476-483`、`1291-1423`）。
2. **Android**：选区「搜索」发 `Intent(ACTION_SEARCH)` + `SearchManager.QUERY`，用 `runCatching` 包住（`ui/screens/ReaderScreen.kt:828-832`）。多数设备没有 ACTION_SEARCH 处理者 → 静默无反应；即使有，也是跳到系统/网页搜索，不是本书。
3. **后果**：用户在正文里选中词点「搜索」没有任何结果（或跳出 App），iOS 的书内命中列表缺失。可视为死按钮。
4. **修法**：复用阅读器已有的 `showSearch` 对话框，预填选区文本并直接展示命中；命中行带前后文片段 + 页码，点击跳页；把 `searchHits` 抽成 `fun findInBook(pages, query): List<Hit>` 供菜单与“搜索书籍”共用。

## P1-10 阅读页没有深 / 浅色切换

1. **iOS**：「主题与设定」面板右侧有半黑半白圆钮，切换书内 `forcedScheme`（`Features/Reader/ReaderView.swift:1828-1840`、`120-126`、`293`）。
2. **Android**：`readerAppearance` 从 `bookself.reader.appearance` 读出后只用于算 `dark`（`ui/screens/ReaderScreen.kt:173-179`），**全仓没有任何写入点**；`ReaderSettingsSheet` 只有主题 / 字号 / 亮度 / 翻页（`896-951`）。
3. **后果**：用户在阅读页无法临时切深色 / 浅色（只能改全局外观，会连书库一起变），iOS 的核心阅读设置缺失。
4. **修法**：`ReaderSettingsSheet` 增加一个 40dp 圆钮（`Icons.Filled.Contrast` 或半圆图标），点击在 dark/light 间切换并写 `bookself.reader.appearance`；`ReaderScreen` 的 `readerAppearance` 改为 `mutableStateOf` + `prefs.edit()`。

## P1-11 分页版心与 iOS 不同（页码、进度、高亮跨端错位）

1. **iOS**：版心上下留白固定 `readerTopInset = 52`、`readerBottomInset = 64`（`ReaderView.swift:83-84`）；分页高度额外让出一整行 `size.height - 52 - 64 - style.lineHeight`（`ReaderView.swift:562`），正文显示高度为 `proxy.height - 52 - 64`（`1024`、`1029`）。
2. **Android**：`topPad = 84.dp`、`bottomPad = 112.dp`，分页高度 `maxHeight - 84 - 112`，不减行高（`ui/screens/ReaderScreen.kt:313-317`）；`PageText` 用同样的 84/112 内边距（`740-746`）。
3. **后果**：同一本书两端每页行数 / 断页位置不同 → 页数不同 → `progress = (page+1)/pages.size` 不同；`locator = page:<0基页号>:<start>:<length>` 的页码指向不同文本，**跨端书签 / 高亮落在别的段**（而 sidecar 是共享的）。Android 正文起点比 iOS 低 32dp，且末行没有 iOS 那一行余量，存在最后一行贴边 / 被裁的风险。
4. **修法**：把 Android 的上下留白改成与 iOS 同源的常量（52 / 64 dp，或按状态栏做显式补偿后再对齐），分页高度再减一行 `lineHeight`（`BookPaginator` 的 `paint.fontMetrics` 行高）；`PageText` 的 padding 必须与分页同值。改完在两端各截同一本书同字号的第 1 页核对断行。**具体差几行待实机核对（见“待核”）。**

## P1-12 平板双页跨页未实现

1. **iOS**：`spread = sizeClass == .regular && 宽 > 高`（`ReaderView.swift:181`）；`spreadBody` 左页永远偶数、右栏留白、中缝 56、每栏页眉与页码（`1046-1080`）；翻页步进 2（`beginTurn` 1341-1359）。
2. **Android**：只有单栏 `BoxWithConstraints` + 单页 `AnimatedContent`（`ReaderScreen.kt:312-396`），没有任何 spread 分支。
3. **后果**：iPad / 平板横屏与 iOS 不是同一形态；用户横屏仍看到被拉宽的单栏。iOS 的双页阅读体验缺失（PARITY.md 已列为已知差距）。
4. **修法**：在 `ReaderScreen` 按 `isWideLayout() && 宽 > 高` 走 `SpreadPage`：左右两栏各 `PageText`，左页索引 `index - index % 2`，右栏在奇数总页时留空；分页宽度改为 `(width - gutter)/2`；`pageIndex` 翻页步进 2。

## P1-13 `library.json` 非原子写，崩溃窗口会丢整库

1. **iOS**：`save()` 用 `data.write(to: fileURL, options: [.atomic])`（`Models/LibraryStore.swift:347-355`），解析失败归档 `library.json.broken-*`（`331-345`）。
2. **Android**：`save()` 先写 `library.json.tmp`，然后 `if (libraryFile.exists() && !libraryFile.delete())`，再 `temp.renameTo(libraryFile)`（`data/LibraryRepository.kt:136-145`）。删除与重命名之间进程被杀 / 磁盘满 → `library.json` 不存在，`load()` 得到空表且 `samplesSeeded == true`，不会重播种。`LocalRecordStore.saveRecord` 同样 delete→rename（`services/LocalRecordStore.kt:33-43`）。
3. **后果**：概率低但不可恢复：整库书目消失（正文文件还在，但书不在书架，阅读记录 key 也找不到入口）。Android 解析失败分支有归档（`110-125`），但“写坏”不会被归档。
4. **修法**：改用 `File.renameTo` 前不删除目标（Java 在同目录 `renameTo` 会覆盖，但不可靠）——推荐 `java.nio.file.Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)`，或写 `library.json.new` 再用 `Files.move`；记录文件同理。启动时若 `library.json` 缺失而 `library.json.tmp` 存在，尝试恢复。

## P1-14 导入 / 下载后的解析与封面提取跑在主线程，大文件会 ANR

1. **iOS**：导入的元数据解析放在 `Task.detached(priority: .userInitiated)`（`ImportService.swift:165-174`），封面提取也是 `await`（`LibraryStore.swift:263-273`、`BookDetailView.swift:335-337`）。
2. **Android**：`LibraryScreen` 用 `rememberCoroutineScope()`（主线程）调用 `library.importer.importUris(uris)`（`LibraryScreen.kt:114-128`）；`ImportService.importOne` 里文件拷贝、`parser.metadata(destination, format)`（EPUB/PDF 解析）与 `CoverStore.makeCover(...)` 全是同步阻塞调用，没有 `withContext(Dispatchers.IO)`（`services/ImportService.kt:36-71`）。`DetailScreen` 的下载完成后也在 `rememberCoroutineScope()` 里同步调用 `library.downloadBook` → `CoverStore.makeCover`（`DetailScreen.kt:157-161`、`LibraryRepository.kt:355-358`）。
3. **用户可见后果**：导入一本几十 MB 的 PDF / 带大量图片的 EPUB 时界面卡死数秒，系统可能弹「应用无响应」；下载大书后封面提取同样卡住。
4. **修法**：`ImportService.importUris` 整体 `withContext(Dispatchers.IO)`；`importOne` 内的 `metadata` / `makeCover` 保持在该 IO 上下文；`downloadBook` 内的 `CoverStore.makeCover` 也 `withContext(Dispatchers.IO)`。UI 只接收进度与结果。

---

# P2 — 视觉 / 文案 / 次要行为偏差

## P2-1 最近搜索 4 条 vs iOS 6 条
1. iOS：`if recents.count > 6 { removeLast(count - 6) }`（`SearchView.swift:203`）。Android：`RECENTS_LIMIT = 4`（`ui/screens/SearchScreen.kt:64`），`loadRecents` 也只取 4（`376`）。2. 后果：历史只留 4 条，第 5/6 条被丢。3. 修法：`RECENTS_LIMIT = 6`（UI-DEV-NOTES 第 85 行记录的“任务要求 4”已被 iOS 事实源覆盖）。

## P2-2 藏书「我的合集」内容不同
1. iOS：`Section("我的合集")` 两行真实筛选（「2026 未读」→ `.unread`、「我的图书」→ `.all`）（`LibraryView.swift:529-536`）。2. Android：只有标题 + 静态文案「还没有合集」（`LibraryScreen.kt:617-629`）。3. 后果：iOS 有可用合集，Android 是空占位。4. 修法：按 iOS 加两行 `CollectionsRow`（映射 `UNREAD` / `ALL`），或与 iOS 一起删掉这两行——不要留下与事实源不同的空态文案。

## P2-3 分组筛选为空时误报「无法载入服务器书库」
1. iOS：`failureMessage` 只在整个书库为空时传入（`library.books.isEmpty ? remoteFailureMessage : nil`，`LibraryView.swift:103-105`、`336-342`）。2. Android：`failure` 只要有 `RemoteState.Failed` 就非空，`EmptyShelf` 在**任何** `visibleBooks` 为空的筛选下都显示「无法载入服务器书库」（`LibraryScreen.kt:135`、`222-235`）。3. 后果：服务器刷新失败后切到 PDF 分组，明明有书却报“服务器载入失败”。4. 修法：`title`/`message` 的失败分支加 `uiState.books.isEmpty()` 条件，否则用普通空态文案。

## P2-4 详情未缓存时只有「下载到本机」，没有「阅读」+ 未缓存提示
1. iOS：主按钮始终是「阅读 / 继续阅读」，未缓存时点它弹「尚未下载到本机」（可转下载）；另有一个独立描边按钮「下载到本机」（`BookDetailView.swift:45-47`、`71-73`、`188-233`、`244-271`、`115-123`）。2. Android：`needsDownload` 时主按钮**直接变成**「下载到本机」（`DetailScreen.kt:88`、`178-186`），没有第二个入口，也没有“未缓存”的说明弹窗。3. 后果：iOS 的两段式交互缺失；用户不知道“为什么没有阅读按钮”。4. 修法：主按钮保持 `actionTitle`，未缓存时点击弹 `AlertDialog`（取消 / 下载到本机）；在其下增加 46dp 描边 `OutlinedButton("下载到本机")`（loading 时显示进度）。

## P2-5 「标记已读完」没有把 progress 置 1
1. iOS：`books[idx].isFinished = true; books[idx].progress = 1`（`LibraryStore.swift:147-151`）。2. Android：`progress = max(existing.progress, 0.0)`，实际不改进度（`data/LibraryRepository.kt:240-245`）。3. 后果：图书馆里显示「已读完」，但记录里的 `progress` 仍是 42%；取消已读完时靠 `progressBeforeFinish` 恢复没问题，但进度百分比、排序、跨端记录都与 iOS 不一致。4. 修法：置 `progress = 1.0`，保留 `progressBeforeFinish = old.progress`。

## P2-6 「最近阅读」排序把未读的书混进前面
1. iOS：`lastOpened ?? .distantPast`，未打开过的书排在最后，同时间用 id 兜底（`LibraryStore.swift:112-117`、`84-86`）。2. Android：`compareByDescending { it.lastOpened ?: it.dateAdded }`，未读的书按“加入日期”排进前面（`data/LibraryRepository.kt:171-173`）。3. 后果：刚导入一堆未读书后，书库“最近阅读”顶部全是未读书，iOS 会沉底。4. 修法：比较器改成 `it.lastOpened ?: Double.NEGATIVE_INFINITY`。

## P2-7 阅读器「主题与设定」面板结构不同
1. iOS：小 / 大 两个胶囊按钮 + 翻页菜单 + 深浅切换；6 个主题 tile（3×2，tile 内含「大小」预览、名称、选中星号与描边）；「自订」胶囊（`ReaderView.swift:1729-1748`、`1772-1798`、`1876-1915`、`1919-1935`）。2. Android：字号滑块、亮度滑块、翻页两个 chip、主题 tile 3+3 行（64×84、只有颜色块+白字，无预览/星号）（`ReaderScreen.kt:911-947`、`955-974`）。3. 后果：面板视觉与信息量明显少于 iOS，字号从“小/大”变成滑块。4. 修法：按 iOS 重排：小/大 胶囊（步进 ±2）+ 6 tile 网格（tile 内「大 小」+ 名称 + 选中描边/星号）+ 自订胶囊；保留 M3 外观即可。

## P2-8 自订主题缺字距 / 直栏 / 自动换行 / 页边参考线 / 实时预览，重设也不全
1. iOS：字号 14-32、行距 1-3、字符间距 0-10、**字距 0-5**、页边 0-0.10；字体 / 粗体 / 辅助使用（自动换行、允许两端对齐、页边参考线）/ 直栏 / 文字对齐；顶部实时预览；「重设主题」还原字体、直栏、对齐与全部开关（`ReaderCustomThemeView.swift:163-174`、`359-383`、`450-495`、`529-549`、`254-301`、`567-576`）。2. Android：只有字号、行距、字符间距、页边、粗体、字体、对齐、允许两端对齐；没有字距、直栏、自动换行、页边参考线、预览；重设只回到字号/行距/间距/页边/粗体（`ReaderScreen.kt:976-1037`、`548-561`）。3. 后果：iOS 的字距与排版选项缺失（PARITY.md 已承认字距不支持），用户无法复现 iOS 的页面观感。4. 修法：优先补 `字距`（`TextView.letterSpacing` 与 `Paint.letterSpacing` 同值，分页同步）；`直栏` 与双页联动；`自动换行` 用 `maxLines`；预览用 `TextView` + 同一 `TextPaint`；重设补全字体/对齐/justify。

## P2-9 阅读页缺「页码 / 总页数」页脚；章节标题常显
1. iOS：chrome 可见时底部是 210×3 进度条，隐藏时显示 `Text("\(pageIndex+1) / \(pages.count)")`（`ReaderView.swift:226-244`）；章节 label 属于 chrome，隐藏时一起消失（`1135-1175`）。2. Android：章节标题 `Text` 不受 `chromeVisible` 控制，永久显示在顶部 46dp（`ReaderScreen.kt:410-419`）；底部只有 chrome 可见时的进度条（`470-477`），隐藏后没有页码。3. 后果：隐藏工具栏后看不到自己在全书的位置；章节名却一直压在上面。4. 修法：把章节 label 放进 `AnimatedVisibility(chromeVisible)`；在 `else` 分支底部画 `"${pageIndex+1} / ${pages.size}"` 12sp。

## P2-10 选完高亮颜色对话框不关闭，也没有反馈
1. iOS：选色后 `applyHighlight` → `dismissSelection()` + toast「已标示」（`SelectableReaderText.swift:414-427`）。2. Android：颜色 `Box.clickable` 里更新 `record` 并 `persistRecordNow()`，但**没有 `colorDialog = null`**，对话框留在屏幕上；无 toast（`ReaderScreen.kt:635-645`）。3. 后果：用户以为没生效，会重复点；只能手动「取消」退出。4. 修法：点击颜色后 `colorDialog = null; showToast("已标示")`；同时显示当前色圆环（`currentHex`）。

## P2-11 目录对话框用 `indexOf` 定位章节，重复章节会跳错
1. iOS：目录按 `chapterStartPage` 直接取，不存在 `indexOf`（`ReaderView.swift:593-599`；iOS 目录入口本身还是 toast 占位）。2. Android：`items(chapterList) { chapter -> chapterList.indexOf(chapter) }`（`ReaderScreen.kt:571-585`）；`ParsedChapter` 是 data class，标题+正文相同的两章 `indexOf` 返回第一个。3. 后果：封面页/版权页这类重复短章会把目录跳转指到别的章。4. 修法：用 `itemsIndexed(chapterList)`，`chapterIndex` 直接来自下标；或建 `chapterStartPage` 映射（`BookPaginator.Result.chapterStartPage` 已有）。

## P2-12 阅读时长按整分钟结算，且后台不停表
1. iOS：`ReadingPlan.recordReading(seconds:)` 按秒累加，`onAppear`/`active` 开始、`onDisappear`/后台停止（`ReaderView.swift:371-380`、`314-325`、`304-320`）。2. Android：退出时 `minutes = ((now - startedAt)/60000).toInt()`，`if (minutes > 0) addMinutes(minutes)`（`ReaderScreen.kt:270-282`），读 59 秒记 0 分钟；`DisposableEffect` 只在销毁时结算，进后台继续计时。3. 后果：短时间阅读永远不计入首页圆环；切后台放一晚会虚增时长。4. 修法：`ReadingPlan` 改为按秒存（`putFloat` 或 `putLong`），`addSeconds`；监听 `Lifecycle.Event.ON_STOP` 结算并重置起点，`ON_START` 重新开始；与 iOS 相同键名（`bookself.readingPlan.<date>`）。

## P2-13 设置页缺「关于」
1. iOS：「关于」section：版本号 + 一句产品说明（`SettingsView.swift:335-347`）。2. Android：`SettingsScreen` 到缓存就结束，没有关于区（`SettingsScreen.kt:475-596`）。3. 后果：用户看不到版本与“只读自己服务器”的说明。4. 修法：末尾加 `SettingsSection("关于")`，版本用 `BuildConfig.VERSION_NAME`，说明文案照抄 iOS。

## P2-14 每日阅读目标上限 240 vs iOS 180
1. iOS：`goalRange = 5...180`，步进 5（`HomeView.swift:237-239`）。2. Android：`coerceIn(5, 240)`（`SettingsScreen.kt:133`、`444`；`model/ReadingPlan.kt:16`）。3. 后果：Android 能设 240 分钟，iOS 会夹回 180，同一“每日目标”在两端不同。4. 修法：改为 `5..180`（步进 5）。

## P2-15 文件夹浏览：失败无重试，加载中仍可「选择」
1. iOS：错误行带「重新加载」与「回到共享根目录」（`FolderBrowserView.swift:123-139`）；「选择此文件夹」在 `isLoading || error != nil` 时禁用（`83-88`）；`didSelect` 防双击（`11-12`、`28-33`）。2. Android：错误只显示一行红字（`FolderBrowserScreen.kt:135-141`），`LaunchedEffect` 只在 path/host/share 变化时重试；右上「选择」永远可点（`96-99`），可能在未加载成功时选错路径。3. 后果：一次 SMB 失败就卡死在该页（只能退出重进）；错误状态仍能保存路径并触发刷新。4. 修法：错误态加「重试」按钮（把 `load()` 抽成可调用函数，重置 `error`）；`onSelect` 按钮 `enabled = !loading && error == null`；加 `didSelect` 防重复。

## P2-16 生成封面文字字号固定，小封面上溢出
1. iOS：字号按封面宽度缩放（`w * 0.115` / `w * 0.072`，最小 11 / 8）（`BooksTheme.swift:134-151`）。2. Android：固定 15sp / 10sp，不管 `modifier` 宽度（`ui/components/CommonCover.kt:74-99`）。3. 后果：112dp 书架 tile 与 52×78 列表缩略图上书名会截断 / 压线；大封面上又偏小。4. 修法：用 `BoxWithConstraints` 按 `maxWidth` 算 `fontSize = max(11, width*0.115)`（dp），作者同理。

## P2-17 导入结束提示与进行中状态
1. iOS：导入中菜单显示「正在导入…」并禁用；失败时标题区分「已导入 N 本，部分文件失败」/「导入失败」，message 列出每个文件（`LibraryView.swift:224-228`、`269-289`、`145-151`）。2. Android：一律 `AlertDialog("导入完成")` +「成功导入 N 本。」再追加失败列表（`LibraryScreen.kt:121-127`、`294-303`）；导入中没有任何进度/禁用状态。3. 后果：0 本成功时也显示“成功导入 0 本”，像成功；大批量导入时用户会重复点。4. 修法：按成功/失败数拼标题；`isImporting` 状态禁用 `+` 菜单并显示「正在导入…」；选择器 mime 只留 `application/epub+zip`、`application/pdf`（去掉 `*/*`）。

## P2-18 导入文件名未清洗，含 `/` 会失败；空文件也进库
1. iOS：`storableName` 把 `/\:` 替换为 `-`、去空白、base 截 80 字符；`byteCount > 0` 才继续（`ImportService.swift:63-80`、`149-159`）。2. Android：`storedName = "${id.take(12)}-$name"` 原样拼，`File(booksDir, ...)`（`services/ImportService.kt:42-56`）；没有空文件检查（`temp.length()` 为 0 也继续）。3. 后果：文件名带 `/`（某些下载器会这样）时临时文件/目标路径非法，导入直接失败；0 字节文件会建一条打不开的书。4. 修法：复用 iOS 的 `storableName` 规则；`if (bytes <= 0) throw IllegalArgumentException("空文件")`；临时文件用固定名 `import.tmp`。

## P2-19 服务器新书作者为空 vs iOS「家庭服务器」
1. iOS：新服务器书 `author: "家庭服务器"`（`LibraryStore.swift:194-198`）。2. Android：`author = old?.author ?: ""`（`data/LibraryRepository.kt:311`），列表显示「未知作者」。3. 后果：同一本书两端作者文案不同。4. 修法：新书默认 `author = "家庭服务器"`。

## P2-20 服务器新书 `dateAdded` 用当前时间，iOS 用服务器 mtime
1. iOS：`if let modified = entry.modified ... book.dateAdded = modified`（`LibraryStore.swift:206-208`）。2. Android：`dateAdded = old?.dateAdded ?: RefDate.now()`（`LibraryRepository.kt:321`）。3. 后果：按「添加日期」排序时与 iOS 不同；详情“加入日期”不是文件真实日期。4. 修法：`RemoteEntry` 增加 `modified`（`SmbClient.list` 可从 `FileIdBothDirectoryInformation.changeTime` 取），新书用它。

## P2-21 本机记录写入不做“较新副本合并”
1. iOS：`LocalRecordStore.save` 先读 existing，若 `existing.updatedAt > record.updatedAt` 则 `SidecarStore.merged`（`LocalRecordStore.swift:84-89`），从备份/服务器拷回的记录不会丢书签。2. Android：`LocalRecordStore.saveRecord` 直接覆盖（`services/LocalRecordStore.kt:33-43`）。3. 后果：用户替换/恢复过记录文件时，本机写入会覆盖掉另一份里更新的书签/笔记。4. 修法：`saveRecord` 先 `loadRecord(record.bookKey)`，较新则 `mergeRecords(record, existing)`，与 sidecar 同规则。

## P2-22 服务器记录写入失败静默回退本机，用户无任何提示
1. iOS：失败写 `bookself.reader.syncFailed.<bookID>`，下次打开 toast「上次的阅读进度未能同步到服务器」；写失败时 toast（`ReaderView.swift:723-733`、`303-306`）。2. Android：`RecordRouter.save` catch 后 `local.saveRecord(...)` 并返回 `false`（`services/RecordRouter.kt:59-66`），`ReaderScreen` 完全忽略返回值，也没有失败标记。3. 后果：用户在 Android 上以为进度已同步，实际只在本机；换设备看不到，且永远没有提示。4. 修法：`RecordRouter.save` 失败时写 `bookself.reader.syncFailed.<book.id>`；`ReaderScreen` 打开时检查并 toast；本机回退文案与 iOS 一致。

## P2-23 未提示「服务器未配置，阅读记录暂存在本机」
1. iOS：`route.usedLocalFallback` 首次提示（`ReaderView.swift:429-432`）。2. Android：`RecordRouter.load` 返回 `LoadResult(record, usedLocalFallback = true)`（`RecordRouter.kt:32-44`），但 `ReaderScreen` 只取 `.record`（`ReaderScreen.kt:236-242`）。3. 后果：服务器密码被清掉后，用户不知道记录已改存本机。4. 修法：保留 `usedLocalFallback`，首次 toast；并在详情/设置显示当前记录位置。

## P2-24 BookCache 冷启动限值硬编码 300MB，不读用户设置
1. iOS：`limitBytes = persistedLimit()` 从 `ServerSettings.cacheLimitBytes` 读（`BookCache.swift:56`、`62-69`）。2. Android：`var limitBytes = 300L * 1024 * 1024`（`services/BookCache.kt:26`），只有打开设置页才 `cache.setLimit(storedLimit)`（`SettingsScreen.kt:148-154`）。3. 后果：用户把上限改 50MB 后重启 App，未进设置前下载仍按 300MB 缓存，直到下次进设置才淘汰。4. 修法：`BookCache` 构造时传入或读取 `ServerSettingsStore.settings.cacheLimitBytes` 初始化。

## P2-25 书 / 书库条目为空时没有兜底界面
1. iOS：详情用 `library.books.first(where:) ?? book`，书被删时用快照并守卫写操作；阅读页从详情进入（`BookDetailView.swift:30-32`）。2. Android：`App.kt` 的 `detail/{bookId}` 在 `bookById == null` 时**什么也不渲染**（`App.kt:122-131`），空白屏无返回；阅读器 `book == null` 时只显示「找不到这本书」，没有返回按钮（`ReaderScreen.kt:152-156`）。3. 后果：书在导航过程中被服务器刷新掉，用户卡在空白页 / 无法退出（只能系统返回）。4. 修法：detail 为 null 时渲染「这本书已不在书库」+ 返回按钮；reader 的 null 分支加返回按钮（`onClose`）。

## P2-26 非 UTF-8 EPUB 会乱码
1. iOS：`String(data:encoding:.utf8) ?? String(data:encoding:.isoLatin1)`（`ImportService.swift:241-243`、`481-483`）。2. Android：`bytes.decodeToString()` 默认 UTF-8（替换非法字节），`services/EpubParser.kt:105-107`、`117-119`。3. 后果：GBK/GB18030 编码的老 EPUB 正文变成 `�`，用户以为书坏了。4. 修法：先尝试 UTF-8 严格解码，失败回退 GB18030 / Latin-1（按 OPF 的 `encoding` 或 `<meta charset>` 判断）。

## P2-27 EPUB spine 未跳过 `linear="no"`
1. iOS：`if linear == "no" { continue }`（`ImportService.swift:649-651`）。2. Android：`readMeta` 的 spine 循环直接 `manifest[idRef]`，不看 `linear`（`EpubParser.kt:78-85`）。3. 后果：封面页、脚注页进入正文与目录，页数变多，目录出现重复短章。4. 修法：`if (el.getAttribute("linear").equals("no", true)) continue`。

## P2-28 无内部链接跳转（EPUB 目录 / 脚注链接全丢）
1. iOS：`ParsedLink` + `ReaderPageLink`，`openInternalLink` 跳页并维护 `jumpBackStack`；页内 `bookself://` 链接可点（`ReaderView.swift:610-670`、`SelectableReaderText.swift:872-876`、`946-963`）。2. Android：`ParsedChapter` 只有 `title/text`，解析时丢弃 `href`；`PageText` 没有链接 span 或点击处理（`services/BookPaginator.kt:10`、`EpubParser.kt:88-99`）。3. 后果：iOS 正文里的蓝色章内链接可跳转/返回，Android 完全没有；用户只能从“目录”按章跳。4. 修法：解析时保留 `links`（range + target chapter + anchor），把 `URLSpan` 或自定义 span 加到 `Spannable`，`MovementMethod` 处理点击，维护返回栈。

---

# P3 — 可忽略差异（记录备查）

> P3 只记录差异与文件定位，不建议本轮投入；若用户要求“像素级完全一致”再逐条处理。每条的“后果”就是观感/文案差异，“修法”即按 iOS 侧参数对齐。

1. **首页卡片 ellipsis 可点**：iOS 是装饰性 `Image(systemName: "ellipsis")`（`HomeView.swift:180-184`），Android 是真实菜单（`HomeScreen.kt:314-323`）。按“无死按钮”原则可保留，但视觉上 iOS 不可点。
2. **首页空态上边距** 40dp vs iOS 72pt（`HomeScreen.kt:156` / `HomeView.swift:30`）。
3. **设置字段文案**「共享名」vs iOS「共享」（`SettingsScreen.kt:285` / `SettingsView.swift:118`）。
4. **设置刷新行有 chevron**，iOS 无（`SettingsScreen.kt:384-391` / `SettingsView.swift:210-223`）。
5. **设置页 800ms 轮询** `settingsStore.settings`（`SettingsScreen.kt:156-167`），iOS 是 `@ObservedObject`。
6. **藏书行图标** iOS `arrow.right.circle / checkmark.circle / book / doc.text`，Android `BookmarkBorder / CheckCircle / Book / PictureAsPdf`（`LibraryView.swift:515-526` / `LibraryScreen.kt:587-610`）。
7. **翻页动画 / 手势**：iOS 是卡片滑动（圆角、投影、令牌收尾，`ReaderView.swift:896-960`），提交阈值 1/4 屏宽（`ReaderView.swift:1275-1284`）；Android 是整页 `slideInHorizontally + fadeIn`（`ReaderScreen.kt:356-369`），横向 60dp 即翻页（`ReaderScreen.kt:783-786`）。手感明显不同。
8. **阅读器菜单** iOS 是 250×250 右下浮层，含「逐行导读」「共享」（共享提示先选文字）；Android 是从按钮弹出的 `DropdownMenu`，含「目录 / 搜索书籍 / 主题与设定 / 共享（整页文字）」（`ReaderView.swift:1620-1680` / `ReaderScreen.kt:454-467`）。
9. **阅读器目录 / 搜索用 AlertDialog**、搜索结果无上下文片段高亮（`ReaderScreen.kt:566-622`）。
10. **阅读器圆钮 48dp vs iOS 44pt**、进度条 bottom 14 vs 8（`ReaderScreen.kt:699-707`、`470-475` / `ReaderView.swift:1194-1204`、`226-244`）。
11. **选区菜单缺「翻译」**（iOS 有，`SelectableReaderText.swift:291-293`）；其余五项一致。
12. **高亮颜色 alpha 0.55**（`ReaderScreen.kt:863-866`），iOS 用原色（`SelectableReaderText.swift:878-881`）。
13. **搜索排序 / 去重**：iOS `localizedStandardCompare` + 大小写/音调/全半角去重（`SearchView.swift:24-27`、`198-203`）；Android `sortedBy { title }` + `equals(ignoreCase)`（`LibraryRepository.kt:195`、`SearchScreen.kt:95`）。
14. **Tab 选中不记忆**：iOS `bookself.selectedTab`（`RootView.swift:11`、`30-35`），Android 每次启动都在首页（`App.kt:90`）。
15. **文件夹浏览器显示 `.bookself`**：iOS 跳过点开头项（`SMBClient.swift:240-243`），Android 只过滤 `.`/`..`（`SmbClient.kt:135`）。
16. **详情日期格式** iOS `.formatted(date: .abbreviated)`，Android `"%d年%d月%d日"`（`DetailScreen.kt:283` / `BookDetailView.swift:361`）。
17. **导入的 `remoteSize`**：Android 把本机书字节数写进 `remoteSize`（`ImportService.kt:65`），iOS 置 nil（`ImportService.swift:92`）。
18. **设备名** iOS `ProcessInfo.hostName`，Android `Build.MODEL`（`SidecarStore.swift:64-66` / `SidecarStore.kt:35`）。
19. **网格列数** iOS `Int(raw.rounded())`，Android `floor(...)`（`LibraryView.swift:55-63` / `LibraryScreen.kt:147-152`），个别平板宽度会差一列。
20. **底部留白** iOS 140pt + `contentMargins`，Android 由 `Scaffold` 承担、内容只留 24dp（`LibraryView.swift:118-124` / `UI-DEV-NOTES.md:61`）——形态差异，不算问题。

---

# 已核对一致（避免重复返工）

- 本机书 id：`SHA256("local|<原文件名>|<字节数>")` 前 16 字节 → UUID（`ImportService.swift:51-60` / `ImportService.kt:48`、`Book.kt:64-68`）。
- 服务器书 id：`SHA256(path)` 前 16 字节（`LibraryStore.swift:320-328` / `Book.kt:71-75`）——公式一致，除 P0-1 的路径前缀问题。
- sidecar 路径 / `bookKey`（24 hex）/ ISO-8601 无小数秒 / 字段名 / 合并策略（标量取较新、集合按 id 并集）（`SidecarStore.swift:78-85`、`135-180` / `SidecarStore.kt:32-33`、`84-99`、`BookRecord.kt:68-83`）。
- 缓存布局 `BookCache/{Books,Covers}/<sha256(key) 前 32 hex>.<小写扩展名>`、mtime LRU、60 秒保护、改上限立即淘汰（`BookCache.swift:98-147` / `BookCache.kt:49-91`）。
- `library.json` 解析失败归档、刷新只替换服务器组、0 本且文件夹变化保留旧书架、样书只播种一次、排序 id 兜底（`LibraryStore.swift:46-56`、`163-230`、`331-345` / `LibraryRepository.kt:110-134`、`276-340`）。
- 首页继续阅读口径 `progress > 0 && !isFinished`、待读 `progress == 0 && !isFinished`、已读完 `isFinished`，以及继续阅读按 `lastOpened` 倒序（`LibraryStore.swift:69-80` / `HomeScreen.kt:109-122`）。
- 阅读器 6 主题（原始 / 低调 / 纸张 / 粗体 / 平静 / 专注）与色值、5 色高亮调色板、`page:<0基>:<start>:<length>` locator、书签 1 基页号、字号 14-32、行距 1-3、字符间距 0-10、页边 0-0.10、翻页 slide/fade、亮度退出还原（`ReaderView.swift:1559-1616`、`SelectableReaderText.swift:561-564`、`629-635` / `ReaderScreen.kt:114-129`、`209-233`、`273-282`）。
- 1/6 点击分区、左右轻扫翻页、未下载服务器书整页提示（`ReaderView.swift:1208-1227`、`445-462` / `ReaderScreen.kt:787-797`、`295-310`）。
- 设计 token：32/40 边距、34 大标题、22 区块标题、48 圆钮、1.38 封面、24 网格间距、12/13 说明字号（`BooksTheme.swift:18-48` / `Tokens.kt:22-35`）。
- 缓存档位 8 档（10MB…2GB，默认 300MB）、密码进加密存储、阅读计划键名 `bookself.readingPlan.*`。

---

# 待核（需实机 / 运行期确认，本轮不做）

1. **P0-2 的实际表现**：`rememberCoroutineScope` 的 Job 取消时机与 `onDispose` 的先后由 Compose 运行时决定，代码路径高度确定但建议在模拟器上“读服务器书 3 页 → 返回 → 重开”复现一次，观察 `.bookself/records/<bookKey>.json` 的 `page` 是否未变。
2. **P1-11 的精确行数差**：iOS 的 52/64 是相对安全区，Android 的 84/112 是相对 `Scaffold` 内容区（已去掉状态栏）；需要同一台设备尺寸上截图数行，才能定“差 1 行还是 2 行”。若 84/112 是为状态栏做的补偿，也应把分页高度的 `- lineHeight` 补上。
3. **`EncryptedSharedPreferences` 首次初始化失败**（部分 ROM/恢复备份后 MasterKey 不可用）会让 `settingsStore.password` 抛异常，需确认设置页是否崩溃。
4. **`EpubParser` 的 `decodeToString()`** 对 GBK 的实际替换行为（是否整段 `�`）需拿一本 GBK EPUB 验证。
5. **Android 平板双页**：`isWideLayout()` 用 `smallestScreenWidthDp >= 600`，与 iOS `horizontalSizeClass == .regular` 不完全等价（大屏手机横屏 iOS 仍可能是 compact），实现双页前需确认。

---

# 建议修复顺序

1. **先修 P0**（P0-1 路径规范化 + 一次性迁移；P0-2 记录保存作用域 / 生命周期），否则跨设备同步与进度都不可信。
2. **书库语义**（P1-1 ~ P1-4、P2-1 ~ P2-3、P2-6）：`LibraryFilter` 增加 `UNREAD/LOCAL/SERVER`，藏书计数与筛选、分组控件、刷新入口、空态条件。
3. **阅读器功能**（P1-8 ~ P1-10、P2-7 ~ P2-12、P1-12）：移除高亮、书内搜索、深浅切换、页脚、主题面板、双页。
4. **分页口径**（P1-11）与**数据健壮性**（P1-13、P2-21 ~ P2-24）。
5. 其余 P2 / P3 按视觉验收逐条收口。
