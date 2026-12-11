# Android PDF 阅读器实现报告

分支：`feat/android-pdf-reader`（base commit `40dc17f` = `integration/android-latest`）
范围：把 PDF 从「抽文本后按 EPUB 排版」改成真正的整页渲染 PDF 阅读器；新增两种阅读方式、文本层高亮与扫描件手划、标注跨端同步。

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
  - 切换模式后按「切换前页码」程序化落位；期间不写进度。
- 顶部栏：返回、书名、`当前页/总页数`、菜单；点按页面显隐工具栏。
- 底部进度条：自绘轨道 + 拖动预览，轨道局部坐标 `x/width` clamp 0..1 换算页号，松手才跳页
  （Pager 用 `scrollToPage`，竖向用 `scrollToItem`）。
- 不存在 EPUB 的分页/排版/章节/双页逻辑；PDF 只按真实页渲染。

### 1.3 划线

- **文本层高亮**：切到「文本高亮」后每页按需提取字符；长按（`awaitLongPressOrCancellation`，未超触摸阈值才触发，普通滑动仍翻页）
  选词，拖动扩选；松手生成 `PDFMark(type=highlight)`，`rects` 按行合并，`text` 为选中文字。
  字符矩形由 `TextPosition.getXDirAdj()/YDirAdj()/WidthDirAdj()/HeightDir()` 归一化到页面 0..1。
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
  "id": "uuid",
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
- `cleanRecord` 新增 `cleanPdfMarks`：丢空 id、空几何、非法颜色（按类型回退默认色），矩形/点夹到 0..1，页码归 0。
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
  实测旧记录 `page=281/progress=0.464` 时不再错误落在 281/281 末页，而是落到约 46% 处。
- 避免「打开即退出」改写进度：只有用户真正翻页/划线/跳页后才置 dirty，生命周期 flush 只在 dirty 时执行；
  模式切换、程序化跳页期间抑制页码追踪，不把中间页写成阅读进度。

### 1.6 路由

`App.kt` 的 `reader/{bookId}` 路由按 `book.format` 分流：`pdf` → `PdfReaderScreen`，EPUB 仍走 `ReaderScreen`。
`PdfReaderScreen` 内对非 PDF 也防御性回退 `ReaderScreen`。

## 2. 验证

### 2.1 构建与单测

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
cd /Users/leo/Desktop/.bookself-wt/android-pdf-reader
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`。测试统计：97 个 suite / 780 tests / 0 failures / 0 errors / 1 skipped（跳过为既有用例）。

新增单测 22 条：

- `model/PdfMarkRecordTest.kt`（8）：线格式 round-trip、旧记录兼容、未知字段忽略、按 id 并集/同刻确定性、remote 为底不洗掉本机划线、
  清洗越界矩形/非法颜色/空 id、空几何丢弃。
- `model/PdfMarkGeometryTest.kt`（10）：横排/旋转文字归一化、非法输入、选词边界、按行合并矩形、选中文本、最近字符、
  矩形/折线命中、进度与轨道映射、progress↔page 281 页逐页往返。
- `services/PdfMarkSyncTest.kt`（4）：`collectionsEqual` 能发现只改划线、planner 只改划线也 Push、sidecar 合并保留双端标记。

### 2.2 emulator-5554 实测（AVD bookself35，1080×2400，Android 15 / SDK 35）

测试书：书库服务器书《毛主席语录》1966年版 (毛泽东)（PDF，281 页，1.28MB，首次打开自动下载到本机缓存）。

实测步骤与结果：

1. 详情页「继续阅读」→ 自动下载 → 打开 PDF 阅读器；顶部显示书名与 `281/281` 或 `143/281`，页面位图正常渲染。
2. 单页翻页：左右滑动在 280↔281 间来回翻页，页码跟随变化（`settledPage` 落库）。
3. 底部进度条拖动：从约 21% 拖到 50%，跳转到 `143/281`；退出重开仍从 143 页开始（progress 恢复正确）。
4. 文本高亮：菜单选「文本高亮」→ 长按正文 → 向右拖动扩选 → 松手出现黄色高亮 +「已添加高亮」。
   调试日志确认该页文本层提取到 201 个字符（`PdfTextLayer: page=142 positions=201`），裁剪后高亮与文字位置对齐。
5. 手划：菜单选「手划」→ 单指在页面上画红色折线 →「已添加手划」；截图中折线与手指轨迹一致。
6. 删除：浏览模式点按已有折线 → 弹「删除这条手划？」→ 删除后折线消失 +「已删除划线」；重启 App 后该折线不再出现
   （本机删除墓碑按 id 过滤服务端旧副本的并集复活）。
7. 两种模式：菜单切「竖向连续」后多页纵向堆叠、上下滚动页码从 278→280；切回「单页翻页」正常左右滑。
   重启 App 后仍保持上次选择的竖向模式（DataStore/SharedPreferences 记忆）。
8. 稳定性：快速连续翻 5 页后检查 logcat，无 FATAL/AndroidRuntime；页面缓存 2 秒回收协程运行期间无崩溃。

截图（仓库内）：

| 截图 | 内容 |
| --- | --- |
| `docs/assets/android-pdf-reader/01-pager-highlight.png` | 单页翻页模式，`143/281`，文本层黄色高亮，重启后仍显示 |
| `docs/assets/android-pdf-reader/02-vertical-continuous.png` | 竖向连续模式，多页堆叠、可滚动 |
| `docs/assets/android-pdf-reader/03-ink-highlight.png` | 手划模式，红色折线与提示 |

关键日志（调试构建，验证后已移除逐页 debug 日志）：

```text
E PdfReader: loadChars start page=142 loader=16442169
D PdfTextLayer: page=142 positions=201
E PdfTextLayer: pageText page=142 chars=201
D PdfReader: longPress page=142 chars=201 loader=true state=ready
```

本机记录镜像内容（`Records/SyncMeta/.../mirror/9e101d1f...json`）确认落库：

```json
{"page":143,"progress":0.5088967971530249,"locator":"pdf:143",
 "pdfMarks":[{"id":"55ee5377-...","page":142,"type":"highlight","color":"#FFD54F",
   "text":"军队须和民众打成一片，使军队","rects":[{"x":...,"y":...,"w":...,"h":...}]}]}
```

## 3. 未完成 / 已知限制

- **跨端删除不会同步**：schema 没有 PDF 划线的删除墓碑（现有 `RecordDeletion.Kind` 只有 bookmark/note/highlight，
  iOS 旧端遇到未知 enum 值会解码失败），因此删除只在本机生效：本机用 `bookself.pdf.deletedMarks.<bookKey>` 记录 id 并过滤并集结果。
  另一端（或服务器旧副本）仍保留该划线；双端后续补删除字段后才能跨端删除。新增划线本身跨端并集正常。
- 双页（平板横屏）、缩放/平移、PDF 目录/搜索、页面旋转菜单、书签/笔记未做（本次范围只要求阅读 + 划线）。
- 扫描件「无文本层」提示路径只做了代码覆盖：本机可打开的 PDF 有文本层；手划不依赖文本层，已实测可用。
- 文本层坐标按 PDFBox `CropBox` 口径；若某 PDF 的 `MediaBox != CropBox`，高亮矩形可能与 PdfRenderer 画面有偏移（本测试书正常）。
- PDFBox 加载整本 `PDDocument` 对大体积扫描书可能吃内存；已做「第一次用文本高亮才加载 + 按页提取 + 24 页缓存」，
  但 100MB+ 加密扫描件仍是风险点（建议后续按页随机访问或改用 PDFBox 流式）。
- 页宽/页高在打开时逐页 openPage 枚举，超大页数（数千页）首次打开会有可感知延迟。
- 删除墓碑 id 集合当前只增不减（每书一个 SharedPreferences StringSet），长期使用可加数量上限/清理策略。
- 测试书的服务器记录曾被旧版本「文本流页号」污染（`page=281, progress=0.46`）；本次以 progress 优先已规避，
  但历史 `page` 字段不会再被修正（后续保存会覆盖为真实 PDF 页号）。

## 4. 风险与处理

1. **Bitmap 生命周期**：LruCache 淘汰 + Compose 仍显示同一页会崩（实测曾出现 `Canvas: trying to use a recycled bitmap`）；
   已改为 pin/unpin + 1.2s 宽限回收，并修复了 `IdentityHashMap` 迭代器 `remove` 后读 `entry.key` 导致的
   `IllegalStateException: Entry was removed`（`trimRetired`/`clear` 均先取 key 再 remove）。
2. **文本层 loader 生命周期**：`DisposableEffect(textLoader)` 的 `onDispose` 曾读取状态变量把「刚创建的新 loader」关掉，
   表现为所有页 chars=0；已捕获 key 当时的实例，单测/实测日志确认修复。
3. **Pager 手势**：页内 `verticalScroll` 会抢掉 HorizontalPager 的横向滑动（实测无法翻页）；已改为适合高度缩放，
   Pager 页内不再放垂直滚动。
4. **进度污染**：打开/退出/切模式都可能把程序化落页写进记录；已加 dirty + suppressPageTracking，实测重启后页码不漂移。

## 5. 文件清单

新增：

- `app/src/main/java/com/leo/bookself/model/PdfMark.kt`
- `app/src/main/java/com/leo/bookself/model/PdfMarkGeometry.kt`
- `app/src/main/java/com/leo/bookself/services/PdfRenderService.kt`
- `app/src/main/java/com/leo/bookself/ui/screens/PdfReaderScreen.kt`
- `app/src/test/java/com/leo/bookself/model/PdfMarkRecordTest.kt`
- `app/src/test/java/com/leo/bookself/model/PdfMarkGeometryTest.kt`
- `app/src/test/java/com/leo/bookself/services/PdfMarkSyncTest.kt`
- `docs/assets/android-pdf-reader/*.png`

修改：

- `app/src/main/java/com/leo/bookself/model/BookRecord.kt`（`pdfMarks` 字段 / 合并 / 清洗）
- `app/src/main/java/com/leo/bookself/services/SidecarStore.kt`（`collectionsEqual` 纳入 pdfMarks）
- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`（`hasBody` / `mirrorNeedsPush` 纳入 pdfMarks）
- `app/src/main/java/com/leo/bookself/App.kt`（reader 路由按 format 分流）
