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
     - 恢复优先级：新 locator → 按 key 找章 → 片段校验/纠正章内偏移 → 用当前排版的页锚点（章 key + 页首章内偏移 + 页长）落页；解析失败、章 key 不存在或片段对不上时回退 `page`/`progress`（`ReaderPageLogic` / `restoreReadingPage`）。
3. **缓存布局**：`BookCache/{Books,Covers}/<SHA256(key) 前 32 hex>.<小写扩展名>`；LRU 按 mtime，60 秒内文件不淘汰；改上限立即淘汰。
4. **书架刷新**：服务器组整体替换，本机组保留；0 本且文件夹与上次成功不同 → 保留旧书架并提示。运行时不播种样书（新装为空书架）。
5. **正文定位**：本机书 → `filesDir/Books/<fileName>`；服务器书 → 缓存命中才读；未缓存必须明确提示，不得用示例文本冒充（历史本机样书才允许示例文本 + 提示）。

## Material 3 适配（允许的差异）

- 不做液态玻璃；导航用 `NavigationBar`，圆钮用 `Surface(CircleShape) + IconButton`。
- SF Symbol → Material Icons；中文文案不变。
- 搜索框为 40dp `BasicTextField` 包 Surface（M3 `TextField` 最小 56dp）；不放无功能麦克风。
- 阅读器选区菜单用 Android `ActionMode`，条目保持：重点标示 / 加入笔记 / 复制 / 搜索 / 共享。
- 字体映射：系统→sans、宋体→serif、苹方/圆体→sans（Android 无对应字体）；字距（kerning）暂不支持。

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
- 数据：原子写 `library.json` 与记录、服务器新书作者「家庭服务器」、导入移到 IO 线程。
- 自动化：`app/src/test` JVM 单测覆盖 id/path/merge/sidecar/ISO8601、缓存上限、导入清洗、记录合并、EPUB 链接/spine、P2-20 日期转换；P2-20 新增 3 条纯函数测试（mtime 精确转换、null 回退、旧值保留），不依赖 Android framework。基线 73 条 0 failed，新增 3 条待随本次合并构建确认。

## 软件更新检查（与 iOS `Bookself/Services/UpdateChecker.swift` 对齐）

- 设置 › 关于：显示 `versionName (versionCode)`，「自动检查更新」（默认开）、「立即检查更新」、可配置的「软件源 / 发布页」地址与状态行。
- 启动 / 回前台各调一次 `UpdateChecker.checkIfDue()`：2 小时节流（`updateLastCheckAt`），关掉开关完全不请求；手动检查不受节流限制。
- 软件源是 AltStore 兼容 `source.json`：Android 条目用 `androidPackageName`（或显式 `platform: "android"`）匹配，`bundleIdentifier` 条目归 iOS；`versions[0]` 为最新版，`version` / `buildVersion` 允许字符串或数字。
- 判定：版本号按 `.` 分段数值比较（缺位补 0），版本相同再比 `buildVersion` 与 `versionCode`；`updatePromptedVersion = "<version>/<build>"` 保证同一版本只提示一次。
- 未配置软件源时不发请求，状态行显示「未配置更新源」；发布页留空时弹窗不显示「前往下载」，不写死任何臆造地址。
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
