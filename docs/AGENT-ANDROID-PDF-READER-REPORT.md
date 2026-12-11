# Android PDF 阅读器实现与实测报告

分支：`feat/android-pdf-reader`（base commit `40dc17f` = `integration/android-latest`）
范围：把 PDF 从「抽文本后按 EPUB 排版」改成真正的整页渲染 PDF 阅读器；新增两种阅读方式、文本层高亮与扫描件手划、标注跨端同步。
本报告由收尾验证会话补全：先验盘未提交代码，再编译/单测/`emulator-5554` 实测，修掉文本层高亮基线与退出 ANR 两个实测问题后提交（不 push）。

## 1. 实现范围

### 1.1 渲染：`services/PdfRenderService.kt`

- `android.graphics.pdf.PdfRenderer` 按屏宽渲染每一页为 `ARGB_8888` Bitmap（`RENDER_MODE_FOR_DISPLAY`），
  高度按 PDF 页宽高比换算；`PdfRenderer` 非线程安全且同一时刻只能 open 一页，全部渲染过 `Mutex` 串行并在 IO 线程执行。
- 打开时枚举每页 `width/height`（PDF 点）供占位比例与「超长页缩到适合高度」使用。
- `PdfPageBitmapCache`：
  - `LruCache<Key(page, 屏宽), Bitmap>` 按字节数限额（`max(32MB, heap/5)`，上限 96MB）；旋转后屏宽变化自动重渲染。
  - 淘汰不立刻 `recycle`：进 `retired` 队列，**正在显示的位图 pin 住**、离屏 1.2 秒后再回收，避免翻页动画期间出现
    `Canvas: trying to use a recycled bitmap`。
  - 阅读器每 2 秒 `purgeRetired()`，屏幕退出 `clear()` 全部回收。
- 文本层：`PdfTextLayerLoader` 用 PDFBox-Android 按页提取 `TextPosition`（字符级 quad），
  按显示坐标重排成「先上后下、同一行从左到右」再聚行；只在第一次切到「文本高亮」时打开 `PDDocument`，按页惰性提取并缓存最近 24 页。
  支持页面旋转/竖排文字的坐标换算（见 `normalizePdfCharRect`，按 `dir` 90/270 交换页宽高归一化分母）。
- 页数/尺寸查询与渲染失败（损坏/加密）返回 null，UI 显示「页面渲染失败」或「无法打开这本 PDF」，不静默吞错。

### 1.2 阅读器 UI：`ui/screens/PdfReaderScreen.kt`

- 两种模式，菜单切换并记忆（`bookself.pdf.readMode = pager|vertical`）：
  - **单页翻页**：`HorizontalPager`，左右滑；适合宽度优先，页面比视口高时等比缩到适合高度
    （不在 Pager 页内放 `verticalScroll` —— 会抢掉翻页手势，实测确认过）。
  - **竖向连续**：`LazyColumn` 每页一张 Bitmap，页面间 6dp 间隔，滚动即翻页。
  - 切换模式后按「切换前页码」程序化落位；期间不写进度。`modeReady` 闸门保证新容器先落到目标页再恢复页码跟踪。
- 顶部栏：返回、书名、`当前页/总页数`、菜单；点按页面显隐工具栏。
- 底部进度条：自绘轨道 + 拖动预览，轨道局部坐标 `x/width` clamp 0..1 换算页号，松手才跳页
  （Pager 用 `scrollToPage`，竖向用 `scrollToItem`）。
- 不存在 EPUB 的分页/排版/章节/双页逻辑；PDF 只按真实页渲染。

### 1.3 划线

- **文本层高亮**：切到「文本高亮」后每页按需提取字符；长按（`awaitLongPressOrCancellation`，未超触摸阈值才触发，普通滑动仍翻页）
  选词，拖动扩选；松手生成 `PDFMark(type=highlight)`，`rects` 按行合并，`text` 为选中文字。
  字符矩形由 `TextPosition.getXDirAdj()/YDirAdj()/WidthDirAdj()/HeightDir()` 归一化到页面 0..1。
  **基线口径修正**（本次实测修）：PDFBox 的 `getYDirAdj()` 是基线，不是字框上沿。
  旧实现直接把它当 top，实测高亮色块整体偏下半个字（「论持久战」高亮压到下一行）。现在正排横排（dir=0）
  用 `top = yDirAdj - heightDir`，倒排（dir=180）仍以基线为 top，竖排维持列左边界口径；与 iOS PDFKit
  `selection.bounds` 的整行矩形对齐。
- **扫描件手划**：`ink` 模式按下即消费触摸，单指采集归一化折线点，松手生成 `PDFMark(type=ink)`；
  颜色可选（6 色 palette），线宽 `0.004`（归一化到页宽）。
- **点按删除**：浏览模式点按命中已有划线（highlight 矩形带 12dp 容差 / ink 折线距离）弹确认框删除。
- 标注层用 Compose `Canvas` 叠在页面位图上；选择预览、手划过程都实时绘制。
- 颜色选择持久化（`bookself.pdf.highlightColor` / `bookself.pdf.inkColor`）。

### 1.4 数据 schema（与 iOS 同一线格式）

`model/BookRecord.kt` 新增可选字段：

```kotlin
var pdfMarks: List<PDFMark> = emptyList()
```

`model/PdfMark.kt` 元素格式（全部字段都有默认值，旧侧车 JSON 仍能解码）：

```json
{
  "id": "89d79fa9-1111-2222-3333-444444444444",
  "page": 0,
  "type": "highlight",
  "color": "#FFD54F",
  "text": "选中文字",
  "rects": [{"x":0.1,"y":0.2,"w":0.3,"h":0.05}],
  "points": [],
  "lineWidth": 0.004,
  "createdAt": "2026-12-11T05:04:41Z"
}
```

- 坐标归一化到页面宽高 `0..1`，`page` 0 基；`highlight` 用 `rects`，`ink` 用 `points`。
- 解码兼容：侧车/本机记录/仓库使用的 `Json` 均为 `ignoreUnknownKeys = true`（`SidecarStore` / `LocalRecordStore` / `LibraryRepository`），
  旧端读到 `pdfMarks` 直接忽略；旧记录没有该字段也能解码（单测覆盖）。
- `cleanRecord` 的 `cleanPdfMarks`：丢空 id、空几何、非法颜色（按类型回退默认色），矩形/点夹到 0..1，页码归 0。
- **id 大小写统一**（本次补）：iOS 的 `UUID` 写回是大写，Android 默认 uuid 是小写。`mergeRecords` / `cleanPdfMarks` /
  删除墓碑 filters 全部按小写归一，避免同一条划线被并集成两条或删除后复活；iOS `UUID(uuidString:)` 大小写均可解码，
  线格式仍兼容。
- `mergeRecords` 新增 `pdfMarks` 按 id 并集，同 id `createdAt` 较新者胜、同刻按内容确定性裁决；`RecordSyncCoordinator.hasBody`、
  `mirrorNeedsPush` 与 `BookRecordSyncPlanner.collectionsEqual` 都把 `pdfMarks` 当记录内容，保证「只改划线」也会触发同步。

### 1.5 进度与同步

- 打开时沿用现有「服务器记录优先」逻辑：`repo.prepareRecordOnOpen(book)` → `chooseRecordOnOpen`，本机只贡献集合并集；
  连不上服务器退回本机副本。
- 落页：`page = index + 1`，`progress = (index+1)/pageCount`，`locator = "pdf:<page>"`；
  保存走 `repo.saveRecordAsync(book, record)`（服务器书进 `RecordSyncCoordinator` 队列：先落本机镜像，防抖后 SMB 写；
  退出/后台 `flush=true`），并 `requestImmediatePassiveSync()`。
- 新增/删除划线都会写一次记录（`updatedAt` 更新）。
- **开书落页改用 progress 优先**：旧版 Android 把 PDF 当文本流排版，服务器 `page` 是旧排版页号，与真实 PDF 页数对不上；
  `progress` 是跨版本稳定标量，且新阅读器写出的 page/progress 严格对应。只有 `progress<=0` 才退回 `page` 字段。
- 避免「打开即退出」改写进度：只有用户真正翻页/划线/跳页后才置 dirty；模式切换、程序化跳页期间抑制页码追踪。
- **退出不阻塞主线程**（本次实测修）：返回书架时 Compose `onDispose` 在主线程执行，旧实现 `persistCurrent(flush=true)`
  会在 `RecordSyncCoordinator.enqueueSave` 里 `runBlocking` 等 `bookLock`（后台 SMB 同步持锁时可达数秒），
  实测触发过 `Input dispatching timed out` ANR（14:42:49，点击坐标 540,1594）。现改为 onDispose 只做非阻塞入队
  （仓库长生命周期 scope 先落本机镜像），真正退后台的 ON_STOP 仍走阻塞 flush 保证落盘。

### 1.6 大文件下载：流式落盘（本次补）

- `SmbClient.downloadToFile()`：按 256KB 缓冲边读边写，返回字节数，不再整本读成 `ByteArray`。
- `BookCache.newTempFile()` / `storeFromFile()`：先写缓存同盘的 `Tmp/` 临时文件，完成后原子 move 到目标缓存。
- `RemoteLibrary.download()` 改用上述流式路径，`finally` 清理临时文件；异常仍转 `SmbError`，UI 提示不变。
- 动机：实测书库里有 171MB 的 433 页 PDF（精神分析诊断），旧路径 `readBytes()` 一次性分配整本字节数组，真机/低内存模拟器有 OOM 风险。

### 1.7 路由

`App.kt` 的 `reader/{bookId}` 路由按 `book.format` 分流：`pdf` → `PdfReaderScreen`，EPUB 仍走 `ReaderScreen`。
`PdfReaderScreen` 内对非 PDF 也防御性回退 `ReaderScreen`。

## 2. 验证

### 2.1 构建与单测（收尾会话实跑）

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-pdf-reader
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug
```

结果：`BUILD SUCCESSFUL`。测试统计：**97 suites / 783 tests / 0 failures / 0 errors / 1 skipped**（跳过为既有用例）。

PDF 相关新增/扩展单测 **25 条**：

- `model/PdfMarkRecordTest.kt`（10）：线格式 round-trip、旧记录兼容、未知字段忽略、按 id 并集/同刻确定性、
  remote 为底不洗掉本机划线、清洗越界矩形/非法颜色/空 id、空几何丢弃、**iOS 大写 UUID 与小写视为同一条**、
  **清洗把 id 归一为小写**。
- `model/PdfMarkGeometryTest.kt`（11）：横排/旋转/倒排文字归一化、**基线→字框上沿换算（本次新增）**、非法输入、选词边界、
  按行合并矩形、选中文本、最近字符、矩形/折线命中、进度与轨道映射、progress↔page 281 页逐页往返。
- `services/PdfMarkSyncTest.kt`（4）：`collectionsEqual` 能发现只改划线、planner 只改划线也 Push、sidecar 合并保留双端标记。

### 2.2 emulator-5554 实测（AVD bookself35，1080×2400，Android 15 / SDK 35）

测试书（均为书库服务器 PDF，首次打开自动下载到本机缓存）：

| 书 | 页数 | 缓存大小 | 说明 |
| --- | --- | --- | --- |
| 精神分析诊断 理解人格结构 | 433 | 171MB | 高分辨率扫描版，无文本层 |
| 《毛主席语录》1966年版 | 281 | 1.28MB | 有文本层，可长按选词 |
| 社会的麦当劳化 | 356 | 7.3MB | 扫描版，页面带扫描仪黑边 |

实测步骤与结果：

1. **真实页面渲染（非文本重排）**：三本书打开后都是整页位图：保留原书页码、章节标题、引文缩进、图片水印（毛主席语录
   「毛泽东博览」红字）与扫描黑边；页面计数器分别显示 `147/433`、`7/281`、`71/356`。logcat 有
   `pdf_document_jni: Creating FPDF_DOCUMENT from fd` / `Deleting Document` 生命周期日志。
2. **单页翻页**：左右滑在 433 页书上 `147→148→…→156` 连续翻页；快速连续滑 5 页（`147→152`）无崩溃。
   `uiautomator dump` 的页面 content-desc 与顶栏页号同步变化（如 `PDF 第 239 页` / `239 / 433`）。
3. **竖向连续模式**：滚动后可视页从 `235/236` 变为 `236/237`，再滑到 `238/239`，顶栏/进度条页码跟随；
   页面之间 6dp 间隔，可跨页滚动。
4. **模式切换**：竖向 `238/433` 切「单页翻页」后仍停在 238；切回竖向仍在 238，不写中间页。重启 App 后保持上次模式。
5. **进度条跳页**：单页模式从 239 拖到约 75%，跳到 `323/433`；再从当前页拖到 143（毛主席语录）准确落页
   （注意：从 x≈27dp 起手会被系统手势导航当成返回，实测踩到过一次，起手点移开后正常）。
6. **进度恢复**：精神分析 `147/433` 退出重开仍落 147；毛主席语录 `143/281` 重启 App 后仍落 143（progress 优先）。
7. **文本高亮（毛主席语录 第 143 页）**：菜单切「文本高亮」→ 长按正文 → 拖动扩选 → 松手出现黄色高亮 +「已添加高亮」。
   新标注落库 `page=142, type=highlight, text="第二卷第五零一页"`，色块与文字同一行；
   `uiautomator` 看不到瞬时 hint，但截图确认。修复前同一操作色块明显压在下一行，修复后对齐。
8. **扫描件手划（精神分析 第 147 页）**：菜单切「手划」→ `adb input swipe` 画红色折线 →「已添加手划」；
   落库 `page=146, type=ink, points=39, lineWidth=0.004`。浏览模式点按折线弹「删除这条手划？」→ 删除后折线消失，
   记录 `pdfMarks` 移除该条，`bookself.pdf.deletedMarks.<bookKey>` 写入小写 id 墓碑；重启后不再出现。
9. **无文本层扫描页提示**：精神分析 147 与 323 页长按都提示「本页没有文本层（扫描页），请切到「手划」划线」，
   符合扫描书的预期，不误判整本。
10. **大文件**：171MB / 433 页 PDF 完整下载并打开、翻页、跳页、切模式均正常；无 `OutOfMemoryError`，
    内存 PSS 约 385MB（Native heap 242MB，含 PDFBox 文本层与位图缓存），未触发低内存杀进程。
11. **稳定性**：logcat 全程无 `FATAL EXCEPTION` / `OutOfMemoryError` / `Canvas: trying to use a recycled bitmap`。
12. **ANR 回归**：修掉 onDispose 阻塞 flush 后，执行「开书→翻页→立即返回→再开书」流程，logcat 不再出现
    `ANR in com.leo.bookself`；返回时最后一页 `156/433` 仍由异步镜像写入落盘（mirror `updatedAt` 随之更新）。

截图（仓库内，均为本次实测重拍）：

| 截图 | 内容 |
| --- | --- |
| `docs/assets/android-pdf-reader/01-pager-highlight.png` | 单页翻页模式，毛主席语录 `143/281`，文本层黄色高亮（旧/新标注） |
| `docs/assets/android-pdf-reader/02-vertical-continuous.png` | 竖向连续模式，多页堆叠、可滚动，高亮随页显示 |
| `docs/assets/android-pdf-reader/03-ink-highlight.png` | 手划模式，红色折线 +「已添加手划」+「翻页请用进度条」提示 |
| `docs/assets/android-pdf-reader/04-scan-356p.png` | 社会的麦当劳化 `71/356`，扫描页面原样渲染（含扫描黑边） |
| `docs/assets/android-pdf-reader/05-large-433p.png` | 精神分析诊断 `147/433`，433 页 / 171MB 大文件真实渲染 |

关键 logcat（收尾会话）：

```text
D/pdf_document_jni: Creating FPDF_DOCUMENT from fd: 119
D/pdf_document_jni: Deleting Document: ...
E ActivityManager: ANR in com.leo.bookself (com.leo.bookself/.MainActivity)
E ActivityManager: Reason: Input dispatching timed out ... pointers=[0: (540.0, 1594.0)]
  at com.leo.bookself.data.RecordSyncCoordinator.enqueueSave(RecordSyncCoordinator.kt:486)
  at com.leo.bookself.data.LibraryRepository.saveRecordAsync(LibraryRepository.kt:1585)
  at com.leo.bookself.ui.screens.PdfReaderScreenKt.PdfReaderBody$persistCurrent(PdfReaderScreen.kt:375)
```

（上述 ANR 为修复前证据；修复后同一路径复测无 ANR。）

本机记录镜像内容（毛主席语录，确认落库）：

```json
{"page":143,"progress":0.5088967971530249,"locator":"pdf:143",
 "pdfMarks":[
   {"id":"55ee5377-...","page":142,"type":"highlight","color":"#FFD54F",
    "text":"军队须和民众打成一片，使军队","rects":[{"x":0.234,"y":0.377,"w":0.531,"h":0.0137}]},
   {"id":"137c89a0-...","page":142,"type":"highlight","color":"#FFD54F",
    "text":"第二卷第五零一页","rects":[{"x":0.5065,"y":0.5118,"w":0.212,"h":0.0098}]}
 ]}
```

精神分析记录（确认退出后最后一页落盘）：`page=156, progress=0.3603, updatedAt=2026-12-11T07:12:27Z`。

### 2.3 与 iOS `pdfMarks` 字段一致性

对照 `ios-pdf-reader/Bookself/Models/PDFMark.swift`：

| 字段 | iOS | Android | 兼容性 |
| --- | --- | --- | --- |
| `id` | `UUID`（编码大写） | `String`（清洗/合并归一为小写） | 双方解码均接受大小写；Android 以 lowercase 做并集/墓碑 key |
| `page` | `Int` 0 基 | `Int` 0 基 | 一致 |
| `type` | `highlight` / `ink` | `highlight` / `ink` | 一致 |
| `color` | `"#RRGGBB"` | `"#RRGGBB"` | 一致；iOS 4 色、Android 6 色但都是 hex 字符串 |
| `text` | `String?` | `String?`（默认 null） | 一致 |
| `rects` | `x/y/w/h` 0..1，y 向下 | 同左 | 一致；Android 本次改按基线→字框上沿，贴近 iOS 行框 |
| `points` | `x/y` 0..1，y 向下 | 同左 | 一致 |
| `lineWidth` | `Double` 默认 0.004 | `Double` 默认 0.004 | 一致 |
| `createdAt` | ISO-8601 UTC 无小数秒 | `iso8601Now()` 同口径 | 一致 |

说明：iOS `normalizedRect` 基于 PDFKit `selection.bounds`（y 向上坐标 → 归一化时翻转），Android 基于
PDFBox `TextPosition` 字符框；本次修正后两者都是「页面左上角为原点、y 向下」的整行/字框，跨端显示位置一致。
唯一有意的行为差异：**开书落页 iOS 先看 `record.page`，Android 先看 `progress`**——历史 Android EPUB 文本流
页号污染了服务器 PDF `page`，`progress` 才是稳定标量；新阅读器写出的 page/progress 严格对应，后续可再统一。

## 3. 未完成 / 已知限制

- **跨端删除不会同步**：schema 没有 PDF 划线的删除墓碑（现有 `RecordDeletion.Kind` 只有 bookmark/note/highlight，
  iOS 旧端遇到未知 enum 值会解码失败），因此删除只在本机生效：本机用 `bookself.pdf.deletedMarks.<bookKey>` 记录 id 并过滤并集结果。
  另一端（或服务器旧副本）仍保留该划线；双端后续补删除字段后才能跨端删除。新增划线本身跨端并集正常。
- 双页（平板横屏）、缩放/平移、PDF 目录/搜索、页面旋转菜单、书签/笔记未做（本次范围只要求阅读 + 划线）。
- **扫描书的文本层**：精神分析诊断、社会的麦当劳化没有可用文本层，长按会提示「本页没有文本层，请切到手划」；这是预期路径。
  高亮高度用 PDFBox `heightDir`（字高），可能比 iOS PDFKit 的整行 bounds 略窄，跨端看会有细微高度差。
- 文本层坐标按 PDFBox `CropBox` 口径；若某 PDF 的 `MediaBox != CropBox`，高亮矩形可能与 PdfRenderer 画面有偏移（测试书正常）。
- PDFBox 加载整本 `PDDocument` 对大体积扫描书可能吃内存；已做「第一次用文本高亮才加载 + 按页提取 + 24 页缓存」，
  但 100MB+ 加密扫描件仍是风险点（精神分析 171MB 实测通过，但文本层未启用）。
- 页宽/页高在打开时逐页 openPage 枚举，超大页数（数千页）首次打开会有可感知延迟。
- 删除墓碑 id 集合当前只增不减（每书一个 SharedPreferences StringSet），长期使用可加数量上限/清理策略。
- 测试书的服务器记录曾被旧版本「文本流页号」污染（毛主席 `page=281, progress=0.46`、麦当劳
  `page=1, progress=0.2` 却标已读完）；本次以 progress 优先已规避落错页，但历史 `page` 字段不会再被修正。
- 返回书架时改为异步镜像写（避免 ANR）；极端情况下「翻页后立刻返回并被系统秒杀」可能丢最后一页，
  退后台的 ON_STOP 阻塞 flush 仍保证正常路径落盘。

## 4. 风险与处理

1. **Bitmap 生命周期**：LruCache 淘汰 + Compose 仍显示同一页会崩（实测曾出现 `Canvas: trying to use a recycled bitmap`）；
   已改为 pin/unpin + 1.2s 宽限回收，并修复了 `IdentityHashMap` 迭代器 `remove` 后读 `entry.key` 导致的
   `IllegalStateException: Entry was removed`（`trimRetired`/`clear` 均先取 key 再 remove）。
2. **文本层 loader 生命周期**：`DisposableEffect(textLoader)` 的 `onDispose` 曾读取状态变量把「刚创建的新 loader」关掉，
   表现为所有页 chars=0；已捕获 key 当时的实例，单测/实测日志确认修复。
3. **Pager 手势**：页内 `verticalScroll` 会抢掉 HorizontalPager 的横向滑动（实测无法翻页）；已改为适合高度缩放，
   Pager 页内不再放垂直滚动。
4. **进度污染**：打开/退出/切模式都可能把程序化落页写进记录；已加 dirty + suppressPageTracking + modeReady，
   实测重启后页码不漂移。
5. **大 PDF OOM**：整本 `readBytes()` 171MB 会一次性放大内存；改为 SMB 256KB 流式落盘 + 临时文件原子 move，
   实测 171MB 下载/打开/翻页无 OOM。
6. **退出 ANR**：onDispose 里 `flush=true` 的 `runBlocking` 等 bookLock 会卡主线程；已改为 onDispose 非阻塞入队，
   ON_STOP 才阻塞 flush，复测无 ANR。
7. **高亮偏移**：`getYDirAdj()` 是基线不是字框上沿；已按 dir 修正 top，实测黄色色块与文字同线。

## 5. 文件清单

新增：

- `app/src/main/java/com/leo/bookself/model/PdfMark.kt`
- `app/src/main/java/com/leo/bookself/model/PdfMarkGeometry.kt`
- `app/src/main/java/com/leo/bookself/services/PdfRenderService.kt`
- `app/src/main/java/com/leo/bookself/ui/screens/PdfReaderScreen.kt`
- `app/src/test/java/com/leo/bookself/model/PdfMarkRecordTest.kt`
- `app/src/test/java/com/leo/bookself/model/PdfMarkGeometryTest.kt`
- `app/src/test/java/com/leo/bookself/services/PdfMarkSyncTest.kt`
- `docs/assets/android-pdf-reader/*.png`（5 张）

修改：

- `app/src/main/java/com/leo/bookself/model/BookRecord.kt`（`pdfMarks` 字段 / 合并 / 清洗；id 小写并集）
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt`（`collectionsEqual` 纳入 pdfMarks）
- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`（`hasBody` / `mirrorNeedsPush` 纳入 pdfMarks）
- `app/src/main/java/com/leo/bookself/App.kt`（reader 路由按 format 分流）
- `app/src/main/java/com/leo/bookself/services/BookCache.kt`（`newTempFile` / `storeFromFile` 流式缓存）
- `app/src/main/java/com/leo/bookself/services/SmbClient.kt`（`downloadToFile` 流式下载）
- `app/src/main/java/com/leo/bookself/services/RemoteLibrary.kt`（下载改流式）
- `app/src/main/java/com/leo/bookself/model/PdfMarkGeometry.kt`（基线→字框上沿修正）
- `app/src/main/java/com/leo/bookself/ui/screens/PdfReaderScreen.kt`（modeReady、id 小写、退出非阻塞 flush）
- `app/src/test/java/com/leo/bookself/model/PdfMarkRecordTest.kt`（+2 id 大小写用例）
- `app/src/test/java/com/leo/bookself/model/PdfMarkGeometryTest.kt`（基线用例、倒排用例）
