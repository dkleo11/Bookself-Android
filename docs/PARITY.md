# Bookself iOS ↔ Android 对齐规范

iOS 是功能与界面的唯一事实源：`/Users/leo/Desktop/Bookself`（SwiftUI，iOS 17+）。
Android 是同一产品的 Material 3 移植：`/Users/leo/Desktop/Bookself-Android`（Kotlin + Compose，minSdk 26）。

> **硬规则：每次修改 iOS 版后，必须同步修改 Android 版的同一问题。**
> 同步时先读 iOS 的 diff，再按下表定位 Android 文件；两端都构建通过、Android 模拟器截图核对后，才算完成。

## 文件映射

| iOS（事实源） | Android（对应实现） | 备注 |
|---|---|---|
| `Models/Book.swift` | `model/Book.kt` | 字段/日期编码/id 派生完全对齐 |
| `Models/LibraryStore.swift` | `data/LibraryRepository.kt` | 书架、排序、刷新合并 |
| `Models/ServerSettings.swift` | `model/ServerSettings.kt` | Keychain → EncryptedSharedPreferences |
| `Models/ReadingPlan.swift` | `model/ReadingPlan.kt` | 同 key、同按日累计 |
| `Services/SMBClient.swift` | `services/SmbClient.kt` | AMSMB2 → smbj；路径/错误语义对齐 |
| `Services/RemoteLibrary.swift` | `services/RemoteLibrary.kt` | 列表 + 下载进缓存 |
| `Services/SidecarStore.swift` | `services/SidecarStore.kt` | 跨端记录格式（必须逐字段一致） |
| `Services/LocalRecordStore.swift` | `services/LocalRecordStore.kt` | 本机书记录 + 旧 UserDefaults 种子 |
| `Services/BookCache.swift` | `services/BookCache.kt` | 同布局、同 LRU+60 秒保护 |
| `Services/BookPaginator.swift` | `services/BookPaginator.kt` | TextKit → StaticLayout 分页 |
| `Services/ImportService.swift` | `services/ImportService.kt` + `EpubParser.kt` / `PdfParser.kt` | ZIP/OPF、PDFBox、封面 |
| `DesignSystem/BooksTheme.swift` | `design/Tokens.kt` + `design/Theme.kt` | 尺寸/颜色 token 1:1 |
| `Features/Home/HomeView.swift` | `ui/screens/HomeScreen.kt` | |
| `Features/Library/LibraryView.swift` | `ui/screens/LibraryScreen.kt` | 含「+ → 从文件导入」 |
| `Features/Search/SearchView.swift` | `ui/screens/SearchScreen.kt` | 搜索折叠 + 最近搜索 |
| `Features/Detail/BookDetailView.swift` | `ui/screens/DetailScreen.kt` | 含「下载到本机」 |
| `Features/Settings/SettingsView.swift` | `ui/screens/SettingsScreen.kt` | |
| `Features/Settings/FolderBrowserView.swift` | `ui/screens/FolderBrowserScreen.kt` | |
| `Features/Reader/ReaderView.swift` | `ui/screens/ReaderScreen.kt` | 分页、手势、书签、记录 |
| `Features/Reader/SelectableReaderText.swift` | `ReaderScreen.kt` 内 TextView 选区层 | Android 用原生 ActionMode 菜单 |
| `Features/Reader/ReaderCustomThemeView.swift` | `ReaderScreen.kt` 的 CustomThemeSheet | |

## 跨端共享契约（两端必须逐字一致）

1. **书 id**
   - 本机导入：`UUID(SHA256("local|<原文件名>|<字节数>") 前 16 字节)`
   - 服务器书：`UUID(SHA256(<remotePath>) 前 16 字节)`
   - 同名书靠 id 区分，不靠标题。
2. **记录 sidecar**
   - 路径：`<图书文件夹>/.bookself/records/<bookKey>.json`
   - `bookKey = SHA256(relativePath.trim()) 前 24 个 hex`
   - 日期：ISO-8601，`yyyy-MM-dd'T'HH:mm:ss'Z'`（无小数秒）
   - 字段：`bookKey/relativePath/title/progress/locator/page/bookmarks/notes/highlights/updatedAt/deviceName`
   - 冲突：整体以 `updatedAt` 更新的一方为底；书签/笔记/标注按 `id` 并集，同 id 取时间更晚者
   - 删除书签仅在本地版本更新时传播（无墓碑）；`deleteRecord` 用空文件当墓碑
   - 页面口径：`page` 从 1 开始（旧客户端仍读它做粗略回退）；`locator` 新格式 `ep:<章节稳定 key>:<章内 UTF-16 偏移>:<长度>:<可校验片段>`（进度用长度 0，片段为页首/选区正文折空白后截 32~48 单元）。旧格式 `page:<0 基页号>`（进度/书签）与 `page:<0 基页号>:<start>:<length>`（重点标示/笔记）必须继续解析与渲染。
     - 章节稳定 key：EPUB 为 spine 归一化 zip 路径（解 `%XX`、反斜杠转 `/`、去 `.`/`..`/空段），PDF 为 `pdf/<页下标>`；空 key 退化为 `idx/<章下标>`，两端解析器同口径。
     - key 在 locator 里按 UTF-8 百分号编码，只保留 `[A-Za-z0-9._~/-]`；片段原样（解析只切前四段，片段里可含冒号）。
     - 恢复优先级：`progress`/`page` 是跨端一致的位置权威（书库/详情页显示的百分比由 `progress` 派生）；新 locator 只在 progress 缺失（<=0 / NaN）时兜底，或与 progress 换算页偏差不超过 `max(2 页, 2%×总页数)` 时用于精修落页；偏差更大（章节级锚点、旧排版）一律弃用 locator。解析失败、章 key 不存在或片段对不上同样回退 `page`/`progress`（`ReaderPageLogic` / `resolveReadingPage`）。
3. **缓存布局**：`BookCache/{Books,Covers}/<SHA256(key) 前 32 hex>.<小写扩展名>`；LRU 按 mtime，60 秒内文件不淘汰；改上限立即淘汰。
4. **书架刷新**：服务器组整体替换，本机组保留；0 本且文件夹与上次成功不同 → 保留旧书架并提示。运行时不播种样书（新装为空书架）。
5. **正文定位**：本机书 → `filesDir/Books/<fileName>`；服务器书 → 缓存命中才读；未缓存必须明确提示，不得用示例文本冒充（历史本机样书才允许示例文本 + 提示）。

## Material 3 适配（允许的差异）

- 不做液态玻璃；导航用 `NavigationBar`，圆钮用 `Surface(CircleShape) + IconButton`。
- SF Symbol → Material Icons；中文文案不变。
- 搜索框为 40dp `BasicTextField` 包 Surface（M3 `TextField` 最小 56dp）；不放无功能麦克风。
- 阅读器选区菜单用 Android `ActionMode`，条目保持：重点标示 / 加入笔记 / 复制 / 搜索 / 共享。
- 字体映射：系统→sans、宋体→serif、苹方→sans（Android 无苹方，系统无衬线降级）；圆体→内置寒蝉圆黑体（Chill Round Gothic，SIL OFL 1.1）；导入字体为通用入口（TTF/OTF/TTC，接受任意合法字体，不绑定具体 family）；字距（kerning）暂不支持。

## 本轮已对齐（对应 PARITY-AUDIT）

- P0：服务器路径统一 `normalizePath`（前导 `/`、`..`、反斜杠）；旧库自动迁移 remotePath/id；服务器书进度改为长生命周期串行落盘，失败写 syncFailed 标记。
- 书库：分组筛选（全部/本机/服务器/PDF）、想读=未开始、图书=全部、`+` 菜单含服务器刷新、失败仅在全库为空时显示。
- 搜索：折叠去空格（拼音/英文连写可搜）、最近搜索 6 条。
- 阅读器进度：P2-5「标记已读完」把 `progress` 置 1.0（`progressBeforeFinish` 保留旧值，取消可恢复）；P2-12 阅读时长按秒累加，`ON_STOP` 结算停表、`ON_START` 重新起表，后台不再虚增时长。
- 阅读器界面：P2-10 选完高亮颜色后对话框关闭并提示「已标示」（移除重点标示也有提示）；P2-11 目录改用章节下标 / `chapterStartPage` 定位，重复章节不再跳错；P2-28 正文内部链接与锚点可跳转，带返回栈；分页与渲染参数统一（`BookPaginator` 实测行高、自适应窗口 625 页 6.5s → 0.8s），页底保留 2 行余量。
- 阅读器其他：整页 1/6 点击区、52/64 版心、页眉/页码随工具栏显隐、深浅切换、书内搜索、平板横屏双页（左页偶数、步进 2）。
- 阅读器进度条：水平拖动过阈值后条体平滑加粗（只缩放绘制层，命中区/坐标与页脚位置不变），松手/竖滑取消复原；拖动期间实时显示预览页「第 N 章 · 页码」，EPUB 有真实标题附标题，PDF/无章节元数据只显示页码。两端 `scrubChapterHint` / `scrubPreviewLabel` 同口径（iOS `ReaderPageLogic`、Android `ReaderGestures.kt`），均有纯逻辑单测。
- Android 底部固定三列，左侧仅图标回跳，右侧为更多菜单，两侧均为 48 dp 圆钮。中央拖动区与两侧各隔 12 dp，页码及章节预览在拖动区下方。正文的分页和触摸区域共用同一页脚留白。用 `scripts/verify_reader_footer.py` 核对设备上的控件边界。
- 跨排版续读与标注：新定位串 `ep:<章节 key>:<章内偏移>:<长度>:<片段>` 两端逐字一致（`ReaderLocator.swift` / `model/ReaderLocator.kt`），进度、书签、重点标示、笔记都用它；换字号/换设备按页锚点落回原页，片段校验纠正解析器空白差异；恢复失败与旧 `page:` 记录一律回退页码/进度，存量标注继续按原页渲染；改颜色/写笔记时命中旧 `page:` 标注会保留 id 并升级 locator，不产生重复标注。
- 导入：P2-18 文件名按 iOS `storableName` 清洗（`/ \ :` → `-`、去空白、截 80 字符），空文件导入明确失败；P2-26 非 UTF-8 EPUB 先严格 UTF-8、失败回退 GB18030/GBK；P2-27 spine 跳过 `linear="no"`。
- 服务器与记录：P2-20 服务器新书 `dateAdded` 用 SMB 最后写入时间（epoch 毫秒转 RefDate 编码，null 回退当前时间，已有书保留旧值）；P2-21 本机记录写入前与磁盘较新副本合并；P2-23 未配置服务器时首次提示「阅读记录暂存在本机」；P2-24 `BookCache` 冷启动上限读 `ServerSettings`（不再硬编码 300MB）。
- 详情/设置：未缓存书「下载到本机」入口、测试连接；P2-13 关于（版本号 + 产品说明）；P2-15 文件夹加载失败可重试。
- 书内插图（Android 1.0.1）：`EpubParser` 现在解析 `<img src>`、SVG `<image xlink:href>`、内联
  `style="background-image:url(…)"` 与 data URI（`data:image/…;base64,…`），相对路径按章节目录归一化；
  脚注标记图（`class` 含 footnote 或在 `<a>` 内）跳过。条目型插图在正文里**各占 1 个 U+FFFC**（与 iOS 同口径，
  渲染层原地画图，分页按图片真实高度排；data URI 图两端都不插占位符），图注 `figcaption` 不进正文而是挂到
  图片上、与图片共用一个 attachment（`PageImage.caption` / `imageHeightPx`），分页不可能把图注拆到下一页；
  渲染用 `BitmapBoxSpan` + `BookImageSource` 从 zip 按需解码，显示尺寸 = 版心宽、超高按 85% 版心高封顶、
  保持长宽比（`fitImageBox`）。
- 服务器书封面（Android 1.0.1）：缺封面时按需用 SMB range 读（`SmbClient.readRange`）解析远端 EPUB 的
  中央目录 → OPF → 封面条目（`RemoteCoverExtractor`，与 iOS `RemoteCoverExtractor` 同优先级），
  JPEG 压缩后写 `BookCache/Covers`（key 仍带服务端身份）与 `filesDir/Covers/<bookID>.jpg`。
  只对真正滚到眼前的书拉取；PDF 仍只在 BookCache 命中后渲染首页。
- PDF 首页封面（双端对齐）：`ensureCovers` 的候选只看「正文文件在本机」（本机 `files/Books`
  或 `BookCache` 已下载副本），不再按来源 / 服务端身份过滤——以前服务器 PDF 下载后切 profile、
  清空服务器配置或离线都会命中 skip，永远停在渐变封面。封面由 `PdfParser.extractCover`
  （`PdfRenderer` 首页）渲染；文件名仍是 `filesDir/Covers/<bookID>.jpg`。JVM 单测
  `CoverNeedsExtractionTest` 锁住候选判据与命名契约。
- 书库来源（Android 1.0.1）：`bookself.library.source` 持久化「本机 / 服务器」，页面跳转与冷启动都保持
  用户上一次的选择（以前是 `remember { false }`，一跳页就回「本机」）。
- 数据：原子写 `library.json` 与记录、服务器新书作者「家庭服务器」、导入移到 IO 线程。
- 自动化：`app/src/test` JVM 单测覆盖 id/path/merge/sidecar/ISO8601、缓存上限、导入清洗、记录合并、EPUB 链接/spine、P2-20 日期转换；P2-20 新增 3 条纯函数测试（mtime 精确转换、null 回退、旧值保留），不依赖 Android framework。基线 73 条 0 failed，新增 3 条待随本次合并构建确认。

## 软件更新检查（与 iOS `Bookself/Services/UpdateChecker.swift` 对齐）

- 设置 › 关于：显示 `versionName (versionCode)`、只读的官方「软件源 / 发布页」地址、「自动检查更新」（默认开）、「立即检查更新」与状态行；软件源与发布页固定为官方地址，不提供编辑入口（旧键 `updateFeedUrl` / `updateReleasePageUrl` 升级时清除；旧版「清空软件源」的意图迁移为关闭自动检查）。
- 启动 / 回前台各调一次 `UpdateChecker.checkIfDue()`：2 小时节流（`updateLastCheckAt`），关掉开关完全不请求；手动检查不受节流限制。
- 软件源是 AltStore 兼容 `source.json`：Android 条目用 `androidPackageName`（或显式 `platform: "android"`）匹配，`bundleIdentifier` 条目归 iOS；`versions[0]` 为最新版，`version` / `buildVersion` 允许字符串或数字。
- 判定：版本号按 `.` 分段数值比较（缺位补 0），版本相同再比 `buildVersion` 与 `versionCode`；`updatePromptedVersion = "<version>/<build>"` 保证同一版本只提示一次。
- 软件源与发布页恒为官方常量（软件源 `https://dkleo11.github.io/Bookself-Android/source.json`，发布页 `https://github.com/dkleo11/Bookself-Android/releases/latest`），不存在「未配置软件源 / 空发布页」分支，也没有自定义地址入口；检查失败只提示网络 / 解析错误。自动检查受「自动检查更新」开关与 2 小时节流控制，关掉开关完全不请求。
- 纯逻辑在 `UpdateLogic` / `UpdateFeed`（JVM 单测 `UpdateCheckerTest`）：新/旧版、数值跨位、构建号、一次性提示键、节流与自动关闭、渠道分开匹配。

## 已知差距（待补）

- 阅读器「逐行导读」未实现（iOS 该入口也依赖后续能力）。
- 下载进度只显示「正在下载…」，没有百分比。

## 验收清单（每次同步后跑）

```bash
cd /Users/leo/Desktop/Bookself-Android
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # 必须 x86_64 JDK 21，见 README
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.leo.bookself/.MainActivity
```

- 首页/书库/搜索/详情/设置/阅读页各截一张图；
- 检查：无崩溃（`adb logcat | grep AndroidRuntime`）、无死按钮、错误就地显示、底部导航不遮内容；
- 记录联调：同一 SMB 文件夹放一本书，iOS/Android 各改一次进度，另一端能读到。

## 2026-12-09 数据契约修复（代码审计）

- **服务器身份统一**：`RecordSyncCoordinator.serverIdentity` 改为与 iOS
  `ReaderSyncCoordinator.identity(for:)` 逐字一致
  （`smb://<host 小写>:<port>/<share><SMB 归一化目录>`，port 缺省 445）。
  书 id（`Book.stableRemoteID(identity + "\0" + path)`）与同步命名空间都用它。
  旧的 `serverURLText|folder` 身份由 `migrateLegacyServerIdentities()` 按 profile 反查
  并幂等升级；`Records/SyncMeta/<旧 hash>` 目录由 `migrateLegacySyncNamespaces()`
  一次性改名到新 hash，升级后待重试记录不会被孤儿化。
- **旧 book id 迁移**：`load()` 迁移旧 `remotePath` 时，id 改为
  `stableRemoteID(identity + "\0" + 归一化 path)`（原来只按路径派生，与刷新新书
  不一致）；`adoptLegacyServerIdentity()` 同时把「纯路径派生」的旧 id
  （`isLegacyPathDerivedServerID`）修正到新公式。
- **删除墓碑跨端兼容**：`BookRecord` 增加可选 `deletions`（iOS 1.0.1 起写入），
  `mergeRecords` 按 iOS 语义并集墓碑、压掉 `deletedAt >= 条目时间` 的已删条目；
  `mergeByID` 改为严格比较 + 内容 tieBreak，同秒冲突结果与参数顺序无关
  （原来 `>=` 非对称，两端会每次同步互相覆盖）。`BookRecordSyncPlanner.collectionsEqual`
  把墓碑纳入比较，只有墓碑变化的同步也能被识别。
- 新增 JVM 单测：`ServerIdentityTest`(9)、`LegacyServerIDTest`(4)、
  `LegacyIdentityMigrationTest`(5)、`RecordDeletionMergeTest`(9)；
  全量 353 条 0 failed（1 skip）。

## 2026-12-09 审计后续修复（P0/P1 余项）

- **身份迁移合并**：`migrateLegacyServerIdentities()` 现在同时处理
  「旧身份格式 → 新公式」与「旧 path-only id → 身份+路径 id」，且不依赖
  「当前服务器」条件——每本书用自己 `remoteShelfIdentity` 重算，非当前 profile
  的老书不再停在旧公式（端内两套 id 并存）。
- **程序化落页不写记录**（历史坑 7）：`PageChangeOrigin` 新增 `UserJump`；
  `userMovedPage` 闸门控制 `persistProgress`。启动恢复 / 旋转重排 / 排版补落一律
  不写；目录 / 内链 / 搜索 / 进度条 / 页码 / 回跳 / 页内滚动算用户动作。
- **下载只定向更新封面**：`downloadBook` 不再用调用方旧快照整条 `update`，
  不会把刚同步到的进度覆盖回去。
- **阅读时长聚合容错**：一台设备的坏 JSON 跳过，不再让整次统计失败。
- **正文页缓存上限**：`BookFileParser` 从无上限 `ConcurrentHashMap` 改为最近
  3 本的 LRU（1MB EPUB 解成 String 约 2–4MB UTF-16）。
- **本机记录损坏归档**：`readRecordFile` 解析失败时改名 `.corrupt-<ts>.json`
  保留现场并返回 null，不再把坏文件当「没读过」后被新写覆盖。
- **UI**：服务器书库刷新中显示「正在载入服务器书库…」而不是
  「这里还没有图书」；`needsDownload` 的 `LaunchedEffect` key 带上 `coverName`
  （下载成功后 icloud 角标会刷新）；点搜索结果显示为一次搜索并写入最近搜索；
  服务器编辑页在「原有密码非空但读取失败」时不把空串写回密码库。
- 全量单测 365 条 0 failed（1 skip）。

## 2026-12-09 数据/UI/服务器需求收口（本轮）

- **服务器多套配置 + 自定义名称**：`ServerSettingsStore` 的 `profiles` 多套共存、`profileID` 稳定；
  名称只存本机（`ServerSettings.name` / `displayName`）。设置页主屏只显示「名称 + 地址摘要」，
  用户名/密码在二级编辑页；密码用 `PasswordVisualTransformation`，按 profile 分区存
  EncryptedSharedPreferences，服务器配置 JSON 不含密码。
- **首页随所选服务器**：`HomeScreen` 在 `loaded && isConfigured && 当前服务器组为空 && Idle` 时
  自动 `refreshRemoteLibrary()`，空态先判 `RemoteState.Loading`（「正在载入服务器书库…」）；
  切换 profile 调 `activeServerChanged()` 清上一台加载态并刷新。
- **服务器首页内容记录（离线保留）**：最近阅读写服务器 `<图书文件夹>/.bookself/home.json`，
  同时写本机 `filesDir/Records/Home/<namespace>.json`；`HomeIndex.merged` 按 iOS 同款双字段族
  合并（位置取 `lastOpened` 更晚者、完成状态取 `updatedAt` 更晚者），离线时只更新本机镜像。
- **服务器表单直接浏览共享文件夹**：设置页内嵌 `FolderBrowserScreen`（同一 `NavigationStack` 语义），
  「浏览…」→ 选目录回编辑页保留地址/密码草稿；根目录按系统返回也只回编辑页，不再整页退出丢草稿。
- **收藏夹/导入/下载长生命周期**：`toggleCollection` / `createCollection` / `loadCollections`、
  `startImport`、`startDownload` 全部走 `LibraryRepository` 的 IO scope + 串行 Mutex，
  页面只观察 `StateFlow`，切页/旋转不取消、不产生孤儿书、不丢下载结果。
- **搜索卡顿**：折叠索引在 `Dispatchers.Default` 构建一次（key 含书库来源与 `activeServerID`），
  结果用 `LazyColumn`，输入只做 O(n) contains；结果封面拉取 350ms 防抖。
- **字体导入**：字体面板列出系统字体族 / 内置霞鹜文楷 / 内置寒蝉圆黑体 / 通用「导入字体」；导入入口 `OpenDocument("*/*")`，
  支持 TTF/OTF/TTC，读字体 name 表校验；通用导入接受任意合法字体，主界面固定显示「导入字体（已导入）」，
  真实 family 只进日志、不显示；已导入项可「更换字体文件…」重新走 SAF picker；
  缺文件时明示「未内置 / 文件缺失」，绝不静默换字体。
- **阅读器亮度滑杆**：改为 `mutableFloatStateOf` 受控状态，拖动即时回显；`-1`（跟随系统）映射 0.5，
  `onDispose` 恢复原亮度。

## 2026-12-09 阅读器/解析线收口（本轮）

- **图注与图片同页（补齐渲染）**：`figcaption` 由解析层从正文移除并挂到 `EpubImage.caption`；
  `BookPaginator` 用 `PageTextStyle.captionBlockHeight`（12sp 图注、居中、含半行间距、45% 页高封顶）
  统一测量附件高度，文本页占位图与纯插图页都取「合成宽度 = max(图片宽, 整栏宽)」；渲染层
  `BitmapBoxSpan` 在分页预留的剩余高度里真实绘制图注并裁剪溢出，图注不再只占位不显示（以前图片被拉满
  合成高度、图注文字完全不画）。`EpubCaptionTest` + `ImagePagePaginationTest` 锁住解析与排页契约。
- **直接切页 / E-Ink Mode**：`EInkMode` 开关贯穿阅读器（`instantTurn` 无转场、不排邻页）与搜索（不自动拉远端封面）；
  设置页可切换，阅读器与搜索即时生效。
- **脚注/尾注可点+弹面板**：带注释正文的 noteref 点击只弹面板（`FootnoteSpan` → `FootnotePopupState`），
  面板内再给「跳到注释」；普通内链照旧跳页。图标型 noteref 画书中真实图标，缺图时隐形占位仍可点。
- **目录等待真实 EPUB**：目录对话框在 `chaptersLoading || chapters == null` 时显示「正在读取」，不拿空列表/旧样书标题冒充。
- **目录四段切换**：目录对话框顶部为「章节 / 高亮 / 笔记 / 书签」四个并列胶囊按钮（默认章节，选中用
  `BooksTheme.accent` 底色，文案带数量），点按只切换同一面板的列表区并回到顶部；各段有独立空态
  （`该 PDF 无章节` / `暂无高亮` / `暂无笔记` / `暂无书签`），某段为空不影响其它段显示与切换。
- **一页一章节滚动**：该模式把整章排成一页（`ReaderPage.scrollable = true`），渲染层允许页内滚动并保住
  `contentOffset`；已分页的页仍禁滚。
- **IME 遮挡**：输入型页面统一 `EnsureImeResize()`（钉 `adjustResize`）+ `rememberImeDismiss()`
  （清焦点、主动藏 IME、请求重算 insets），墨水屏 ROM 键盘收起后不再留半屏空白。
- **字体导入**：字体面板列出系统字体族 / 内置霞鹜文楷 / 内置寒蝉圆黑体 / 通用「导入字体」；导入按字体 name 表校验，
  通用项接受任意合法字体且主界面不显示具体 family 名；缺文件时明示「未内置 / 文件缺失」，绝不静默换字体。
- 本轮全量单测 393 条 0 failed（1 skip，`NasInteropTest` 在未挂载/无凭据时跳过）。

## 2026-12-09 首页数据源收口（本轮）

- **首页跟「当前激活服务器」走，不跟书库来源按钮走**：用户原文要求「首页显示的内容跟随
  所选择书库的服务器决定，服务器中应当存一份首页应有的内容的记录文件」。
  `HomeScreen` 三个服务器分区改由 `LibraryUiState.homeIndex` 派生——它只承载当前
  `ServerSettings` profile 的首页记录；`activeServerChanged()` 时先用内存书架快照
  整组替换，再由 IO 协程合并这台服务器的离线镜像 / `home.json`。书库页标题旁的
  「本机 / 服务器」下拉（`LibrarySource`）只是**书库列表的筛选**，只影响
  `LibraryScreen` 的 `sourceBooks`，不影响首页；首页头部固定显示当前服务器名。
- **服务器首页内容记录文件**：`<图书文件夹>/.bookself/home.json`
  （`SidecarStore.loadHomeIndex/saveHomeIndex`）。字段与 iOS 逐字一致，本轮不改
  wire format：`version` / `books[{bookKey,relativePath,title,lastOpened,progress,
  updatedAt,deviceName,isFinished}]` / `updatedAt`。本机离线镜像仍在
  `filesDir/Records/Home/<namespace>.json`。
- **三个分区的派生规则**（`model/HomeShelf.kt` 的 `homeShelfSections`，纯函数、可 JVM 单测）：
  - 继续阅读 = home.json 中 `progress > 0 && !isFinished`，按 `lastOpened` 倒序；
  - 待读（想读）= `progress == 0 && !isFinished`，含从未打开、home.json 无条目的书；
  - 已读完 = home.json `isFinished == true`，按状态 `updatedAt` 倒序；
  - home.json 有条目但书已不在当前服务器书架 → 跳过（无法打开）；
  - home.json 里没有条目的书按「从未打开」处理（进度 0、未读完）。
- **本机书单独分区**：本机书永不进入上面三个服务器分区，固定落在底部「本机」分区；
  这样切服务器时服务器内容整组变化，本机内容保持不变，也不会被误当成服务器书。
- **缺失/离线回退与空态**：首页记录 = `HomeIndex.merged(离线镜像, homeIndexFromBooks)`；
  镜像或 `home.json` 缺失时至少用 `library.json` 书架快照派生，不显示空态；
  `!ready` / 记录未就绪 / 服务器目录尚未返回 → 「正在载入…」；只有服务器确实
  返回空目录（`RemoteState.Loaded`）且没有任何本地回退内容时，才显示
  「书库还没有图书」。
- **已读完但从未打开的书**：`homeIndexFromBooks` 现在也把只有
  `isFinished`/`finishedUpdatedAt`、没有 `lastOpened` 的书写进 home.json 条目
  （`lastOpened` 为空串，旧端/ iOS 解码兼容），否则「已读完」分区在
  home.json 里没有任何依据。
- 新增 `HomeShelfSectionsTest`（11 条）：home.json 派生与排序、无条目视为未读、
  home.json 缺失按书架快照回退、离线镜像优先于旧书架快照、旧路径归一化匹配、
  已删除书残留条目忽略、切服务器三分区整组变化且本机分区不变。

## 2026-12-11 收藏夹删除 / 重命名（对齐 iOS `7caa24c`）

- **Store 写入 = 读 → 改 → 原子写**：`ShelfCollectionStore` 的 `create / toggle / delete / rename`
  不再直接覆盖本机快照，而是写前重读服务器最新 `collections-v1.json`，按意图重放
  （`applyCollectionEdit`，与 iOS `ShelfCollectionMerge.apply` 逐项对应），只改这次操作碰到的收藏夹；
  服务器侧改走 `SmbClient.writeFileAtomically`（`.bak` 保留上一份可解码内容）。
- **重名语义**：交互式重命名撞名 → 拒绝并提示「当前书库已有同名收藏夹，请换一个名称。」
  （与 iOS Store 一致）；写前合并阶段撞名（另一台设备同时改名 / 新建了同名收藏夹）→
  成员取并集并进同名那份、移除原 id，文件里不会留下两份同名。
- **删除当前选中的收藏夹 → 回到「全部」**：选中项由 `LibraryRepository.CollectionUiState` 持有，
  `collectionStateAfterDelete` / `collectionStateAfterRename` 在剩余列表里找不到选中 id 时置空
  （覆盖「删的正是选中项」与「另一台设备删了它」两种来路）。
- **UI**：`CollectionsSheet` 每行行尾「…」菜单提供重命名 / 删除；重命名对话框预填旧名，
  失败（空名 / 超长 / 重名）就地提示且不关闭对话框；删除有确认框，文案说明书不会从书库删除。
- 单测：`ShelfCollectionStoreTest`（18 条：原子写、缺失文件、重名合并、跨设备成员不被覆盖）、
  `CollectionStateTest`（6 条：选中项回退）、`ShelfCollectionTest`（9 条：纯规则）。
- 全量单测 790 条 0 failed（1 skip）。
