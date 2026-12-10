# Android UI 开发笔记（首页 / 书库 / 搜索 / 详情 / 设置）

> 范围：仅 `ui/screens/*` 与 `ui/components/Common*.kt`。未触碰 `model/`、`data/`、`services/`、`design/`、`ui/reader/`、`MainActivity.kt`、`App.kt`、`build.gradle.kts`、`AndroidManifest.xml`、`res/`。
> 本任务未自行执行构建；父代理的并发 Gradle 构建已成功产出 `app-debug.apk`，且五个 `*ScreenKt.class` 均由 Kotlin 编译生成（屏幕代码通过编译）。

## 文件清单

| 文件 | 内容 |
| --- | --- |
| `ui/components/CommonComponents.kt` | 平板判定、34sp 大标题行、22sp 区块标题、48dp 圆钮、32dp 关闭钮、空态/失败态、书籍 ellipsis 菜单 |
| `ui/screens/HomeScreen.kt` | 首页：继续阅读卡片、待读/已读完横向书架、阅读目标环 + 阅读计划 sheet |
| `ui/screens/LibraryScreen.kt` | 书库：2…6 列自适应网格 / 列表、排序/显示菜单、藏书 sheet、就地服务器错误条 |
| `ui/screens/SearchScreen.kt` | 搜索：40dp 搜索框、最近搜索（4 条 + 清除）、实时本地搜索 |
| `ui/screens/DetailScreen.kt` | 详情：封面渐变背景、胶囊阅读按钮、简介、格式/进度/加入日期信息卡 |
| `ui/screens/SettingsScreen.kt` | 设置：外观、服务器、阅读目标、缓存 |
| `docs/UI-DEV-NOTES.md` | 本文件 |

## 屏幕签名（父代理按此接线）

```kotlin
@Composable
fun HomeScreen(
    library: LibraryRepository,
    onOpenBook: (Book) -> Unit,
    modifier: Modifier = Modifier,
)

@Composable
fun LibraryScreen(
    library: LibraryRepository,
    onOpenBook: (Book) -> Unit,
    modifier: Modifier = Modifier,
)

@Composable
fun SearchScreen(
    library: LibraryRepository,
    onOpenBook: (Book) -> Unit,
    modifier: Modifier = Modifier,
)

@Composable
fun DetailScreen(
    book: Book,
    library: LibraryRepository,
    onBack: () -> Unit,
    onRead: (Book) -> Unit,
    modifier: Modifier = Modifier,
)

@Composable
fun SettingsScreen(
    library: LibraryRepository,
    appearanceMode: String,
    onAppearanceChange: (String) -> Unit,
    onBrowseFolders: () -> Unit,
    modifier: Modifier = Modifier,
)
```

- 五个屏幕都是纯内容区，不含 `Scaffold`、`bottomBar`、系统栏 inset。父代理的 `Scaffold` 请通过 `innerPadding` 或 `Modifier` 传入状态栏/底部导航留白；屏幕自身底部只留 24dp 呼吸位（父代理的 `Scaffold` 已预留 NavigationBar 高度，所以没有照搬 iOS 悬浮 tab 的 140pt）。
- `library` 必须是全局共享的同一 `LibraryRepository` 实例，否则 `state` 不会互相同步。
- `BookCover(book: Book, modifier: Modifier)` 已由父代理在 `com.leo.bookself.ui.components.CommonCover.kt` 中落地；本实现直接 import，所有封面尺寸都由调用方传 `Modifier`，其内部负责 6dp 圆角、真封面/生成封面。

## 已完成的行为

### 首页
- 大标题「首页」+ 右上 34dp 阅读目标环（外圈 44dp 点击区），点击弹出「阅读计划」底部 sheet（今日分钟 / 目标 / 还差多少分钟）。
- 「继续阅读」= `progress > 0 && !isFinished`，按 `lastOpened` 倒序；249×92dp 卡片（平板 280×96）、圆角 14、封面 37×56、`图书 · 18%`、右侧 ellipsis（菜单只有标记已读完/未读）。卡片高度随系统 `fontScale` 自适应（`continueReadingCardHeightDp()`：1.0 时为 92/96dp，1.3 约 115dp，2.0 约 169dp），保证两行标题、作者行、进度行在大字号下都不被裁；同一 `LazyRow` 内高度一致。iOS 仍为 80/84pt（中文行盒更高，属有意补偿，见 `docs/AGENT-ANDROID-CARD-P2-REPORT.md`）。
- 「待读」= `progress == 0 && !isFinished`；「已读完」= `isFinished`；两行均为 112dp 封面 + 13/11sp 文字。
- 进度文案 `Book.progressText` 有四种：`已读完` / `未读` / `<1%` / `N%`。`0 < progress < 0.5%` 显示 `<1%`（iOS 同场景仍是 `0%`，Android 有意先改，避免继续阅读卡上的 `0%` 与「未读」混淆）；其余百分比与 iOS 同样四舍五入（`.5` 向上）。
- 空态：`books.vertical` 对应 Material `Book` 图标 + 「书库还没有图书」；服务器失败时显示警告图标、`remote.failed.message` 和检查服务器提示。
- 阅读计划通过 `SharedPreferences.OnSharedPreferenceChangeListener` 监听 `bookself.readingPlan.*`，阅读器/Settings 写入后会刷新圆环。

### 书库
- 标题行两个 48dp 圆钮：排序/显示菜单、藏书 sheet。没有导入「+」和「新增藏书…」（原因见偏离点）。
- 排序菜单：显示方式（网格/列表）+ 排序方式（最近阅读/书名/作者/添加日期）；`listMode` 持久化在 `bookself.library.listMode`。
- 网格：手机固定 2 列；平板按实测宽度 `(可用宽+24)/(167.5+24)` 向下取整，2…6 列；间距 24dp；封面 1.38 比例；下方 12sp 进度 + ellipsis。
- 列表：52×78 封面、书名 16sp semibold、作者 13sp、进度 12sp、ellipsis，分隔线 leading 66dp（搜索 64dp）。
- 筛选完全使用父代理的 `LibraryFilter`：ALL/READING(想读)/FINISHED/EPUB(图书)/PDF；`library.filtered(uiState.books, uiState.filter)`。选中后立即应用并关闭 sheet；非 ALL 时标题下显示胶囊筛选条，点 × 回到全部。
- 藏书 sheet：标题「藏书」+ 右上关闭；四行带真实数量；分隔线；「我的合集」+「还没有合集」空态。无「编辑」「新增藏书」假入口。
- `remote.failed` 就地显示：列表非空时显示「服务器书库刷新失败：…」banner；书库为空时直接在空态中显示 message + 检查服务器提示。

### 搜索
- 大标题「搜索」；40dp 高、12dp 圆角、`surfaceVariant` 搜索框，放大镜 + 占位「你的书库」，无麦克风按钮；有输入时显示清除 ×。
- 最近搜索读写 `SharedPreferences("bookself")` 的 `bookself.search.recents`，JSON 数组，最多 4 条（任务要求 4；iOS 代码是 6），大小写去重。
- 无输入：20sp Bold「最近搜索」+ 右侧「清除」+ 历史词（历史图标 + 分隔线）；无历史时显示引导文案。
- 有输入：实时 `library.search(trimmed)`；结果行 52×78 + 书名 15sp + 作者 13sp + 进度 11sp；无结果文案带原查询词。
- 平板内容最大宽度 760dp 居中（iOS 行为）。

### 详情
- 背景：`BooksTheme.cardTint` 主色 → 透明的纵向渐变（浅色 α0.32 / 深色 α0.50，在 42% 高度淡出）。
- 封面 196×294（平板 232×348，同 iOS 代码）、标题 26sp Bold 居中、作者 15sp。
- 胶囊按钮高 50dp、`BooksTheme.accent` 底白字：阅读 / 继续阅读 / 重新阅读（已读完）。
- 简介 20sp Bold + 15sp 正文（行高 22sp）；信息卡 14dp 圆角三行：格式 EPUB/PDF、进度 `progressText`、加入日期 `RefDate.formatDate(dateAdded)`。
- 左上 48dp 返回圆钮调用 `onBack`；右上 48dp 勾选圆钮调用 `library.toggleFinished`，已读完时实心 accent。
- 阅读按钮点击先 `library.markOpened(current)`（更新首页顺序），再 `onRead(current)`（父代理打开阅读器）。

### 设置
- 分组顺序按 iOS：外观 → 服务器 → 阅读目标 → 缓存；每组使用 Material 3 `Card`（浅色白卡/深色 surfaceVariant），整页浅色时 surfaceVariant 底色，深色时纯黑。
- 外观：`SingleChoiceSegmentedButtonRow` 跟随系统/浅色/深色；选择后同时写 `bookself.appearanceMode` 并回调 `onAppearanceChange`。
- 服务器：地址、端口、共享名、用户名、密码（`PasswordVisualTransformation`，初值 `settingsStore.password`，输入即写 store），每项即时写 `library.settingsStore.settings`。图书文件夹显示 `folderDisplay`，点击 `onBrowseFolders`；未配置时该行不可点。配置后显示「从服务器刷新书库」行 + 状态文案（idle/loading/loaded/failed），失败红色；未配置时给出「先填写服务器地址、共享名和用户名，才能刷新书库」，不显示死按钮。
- 阅读目标：每日分钟 5…240，步进 5（`library.readingPlan.dailyGoalMinutes`），并显示今日已读。
- 缓存：上限下拉 `CacheLimitOption.ALL`（选择即 `cache.setLimit` + 刷用量）、已占用 `x · n 个文件`、清除设备缓存（`AlertDialog` 确认后 `cache.clear`）。打开设置时若 `cache.limitBytes` 与 store 不一致会同步一次。
- 平板上设置内容未做最大宽度限制（任务未指定；如需与 iOS Form 一样居中可再包 760dp `widthIn`）。

## 与 iOS 的偏离点

1. **组件层按任务要求改用 Material 3**：`Card`、`DropdownMenu`、`ModalBottomSheet`、`OutlinedTextField`、`SegmentedButton`、`HorizontalDivider`；没有液态玻璃/`UIVisualEffect` 模拟。圆形头部按钮用 `IconButton` + `surfaceVariant` 圆形填充。
2. **搜索框用 `BasicTextField` 包在 Surface 里**，而不是 M3 `TextField`：M3 文本框最小高度 56dp，无法精确做到 iOS 实测的 40dp。输入行为、占位、清除、键盘 Search 动作均一致。
3. **书库没有导入入口**：任务明确只要两个圆钮且不允许死入口，`ImportService` 未在屏幕签名里提供回调，因此未放 iOS 的 `+` 菜单和「新增藏书…」。需要父代理在别处（例如底部导航/FAB/详情页）接 `ImportService.importUris`，否则当前构建无法从 UI 导入本地书。
4. **书库「全部」通过筛选胶囊的 × 恢复**：父代理修正后的 `LibraryFilter` 没有 UNREAD，藏书 sheet 只有 想读/已读完/图书/PDF 四行（与任务一致），没有额外「全部」行；初始为全部。
5. **详情没有「下载到本机」按钮和未缓存弹窗**：Android 文件获取/离线缓存由父代理阅读链路负责，屏幕只暴露 `onRead(book)`，避免再造一套下载状态与死入口。详情也没有「书已不在书库」弹窗（没有删除入口，正常不会出现）。
6. **平板尺寸按 iOS 源码而非任务字面值**：详情封面 232×348、继续阅读卡片 280×96（iPhone 为 196×294 / 249×92，高度随系统 `fontScale` 自适应）；书库列数按实测宽度公式（手机仍固定 2 列）。
7. **搜索历史上限 4 条**：任务要求 4，iOS 源码是 6；key 与 JSON 格式保持不变。
8. **设置页使用「共享名」**：任务字段名；iOS Form 写的是「共享」。其余文案保持 iOS。
9. **设置文件夹显示刷新用 800ms 轮询 `settingsStore.settings`**：`ServerSettingsStore` 没有可观察的 StateFlow，父代理文件夹浏览器写入 store 后屏幕需要感知；轮询只在设置页处于组合期间运行。
10. **首页圆环可点**：为了不出现“看起来能点但不能点”的假入口，补了只读「阅读计划」底部 sheet（iOS 本身也有该 sheet）。首页继续阅读卡片的 ellipsis 也只提供真实存在的「标记已读完/未读」，没有「移出书库」。
11. **已读完 books 也单独成行**：任务说“也可以（iOS 有）”，已实现「已读完」书架。
12. **错误提示均为就地文案**：无全局 Toast/Snackbar；书库错误 banner、空态错误、设置状态行都是内联的。

## 待父代理接线 / 确认

1. **`BookCover` 已由父代理落地**（`ui/components/CommonCover.kt`，签名 `BookCover(book: Book, modifier: Modifier = Modifier)`），本实现已直接 import，无外部依赖缺口。
2. **`App.kt` / `MainActivity.kt`**：父代理已按上述签名接线（全局唯一 `LibraryRepository`、NavHost、Scaffold 内边距）。当前 `App.kt` 已移除早前的未完成 `importResult` 片段；仅剩若干未使用 import（不影响编译）。完整构建状态请以父代理的 Gradle 输出为准。
3. **外观**：`MainActivity` 已把 `bookself.appearanceMode` 提升为 Compose 状态并传入 `BookselfTheme`；`SettingsScreen` 写 prefs + 回调 `onAppearanceChange`，已闭环。
4. **文件夹浏览器**：父代理已新增 `FolderBrowserScreen` 并在 `App.kt` 路由到 `"folders"`，选中后写回 `settingsStore.settings.folderPath` 并刷新；设置页的路径显示会轮询到新值。
5. **阅读器**：`DetailScreen.onRead` 已被 `App.kt` 接到 `"reader/{id}"`；详情已先调用 `library.markOpened`。
6. **导入**：`ImportService` 已存在但 UI 入口仍未落位（书库页未放按钮是任务约束）。父代理 `App.kt` 顶部仍留着 `rememberLauncherForActivityResult` / `ActivityResultContracts` 的未使用 import，看起来导入入口仍在计划中；请决定从哪个父级入口接文件选择器。
7. **构建工具链**：父代理使用 `_j21x64` JDK 21 完成 `assembleDebug`，13:59 生成 `app/build/outputs/apk/debug/app-debug.apk`。最后一批改动（Settings 分段按钮配色）之后又跑了 `:app:compileDebugKotlin --offline`，14:03 `BUILD SUCCESSFUL`（仅父代理文件的 deprecated 警告）。本机默认 Temurin 17 JVM 启动即 SIGBUS（`CodeHeap::allocate`），只是默认 JDK 的问题，与屏幕代码无关。
