# 分页结果落盘缓存与 E-Ink 分页收紧

基线：`docs/eink-baseline.md`（首次分页 **5449 ms 中位**，整本 1230 页一次算完；开书要等分页完成才能翻；PSS 174–178 MB；目标设备掌阅 Neo3 = 4 核 / 2GB / 无 GPU）。

本轮改动只覆盖三件事：分页结果落盘缓存、E-Ink 分页参数收紧、`BookFileParser.pageCache` 硬上限。

## 1. 分页结果落盘缓存（`services/PaginationCache.kt`）

### 1.1 缓存什么

缓存是**分页蓝图**，不是正文：

| 字段 | 含义 |
|---|---|
| `chapterKey` | 章节稳定 key（spine 归一化路径 / `pdf/<页>` / `idx/<章下标>`） |
| `start` | 页在本章文本里的起始 UTF-16 偏移 |
| `length` | 页文本长度 |
| `wholeChapter` | 整章页标记。**写入端恒为 false**；读取端遇到 true 直接当损坏（整章一页只允许是「分页进行中」的临时状态） |
| `imagePage` | 图片页标记（该页是独立插图页） |
| `imageOffset` / `images` | 图片页的章内偏移 + 页内插图尺寸（分页时算好的值，渲染照用） |

正文永远按 `(chapterKey, start, length)` 从**当前**解析出的章节文本 `substring` 切出来，因此不会出现「缓存文本与最新解析文本」两套真相；正文解析口径变化时，页范围不再首尾相接覆盖整章 → 自动 miss。

### 1.2 key

`PaginationCache.Key` = 书文件身份 + 全部会改变行布局的参数：

- bookID（`chaptersFor(file, format, bookId)` 传入；不传时用「文件绝对路径」的稳定 SHA-256 前缀，同一本书稳定、不同书不串）
- 字号 `textSizePx`、页宽 `widthPx`、页高 `heightPx`
- 字体标识 `fontIdentity` + `fontVersion`：优先调用方给的 `fontId@version`；没给时按字体度量算指纹（探针串宽度 + `fontMetrics` 的 raw bits）
- 行距 `lineSpacingMultiplier`、字距 `letterSpacingEm`、两端对齐 `justify`
- `hyphenationFrequency`、`breakStrategy`、`captionTextSizePx`（图注字号）
- `eInk`（E-Ink 下实际参数已被收紧，单独记一位，避免与普通模式混用）
- `imagesMeasured`（分页时有没有插图读取器：能测图与不能测图排出来的页不同）
- `algorithmVersion`：改页划分 / 链接换算 / 图片排页时手工 +1，旧结果整体失效

以上**任一项变化即 miss**：文件名由「书 + 排版参数」摘要决定（`fileStem()`），文件头再逐项核对（双重保险）。同一本书换 mtime/大小会命中同一个文件名，但文件头核对失败 → miss 后**覆盖写回**，不会留下「每种 mtime 一份」的垃圾。

### 1.3 书文件变化：为什么不是 mtime

`BookCache.cachedFile(key, ext, touch=true)`（`services/BookCache.kt:135`）每次命中都会
`file.setLastModified(System.currentTimeMillis())` 做 LRU。服务器书（下载到本机缓存）**每开一次 mtime 都变**，
按 mtime 判失效会永久 miss。所以 `PaginationCache.FileIdentity` 用的是：

- `sizeBytes`：文件大小；
- `contentStamp`：首 64KB + 尾 64KB + 大小的 CRC32（整本读只要毫秒级，大 PDF 也只读 128KB）；
- `lastModified` 只保留诊断输出，**不参与相等判定**。

书被替换（大小或内容变化）→ miss；只是 LRU 触碰 mtime → 仍命中。单测覆盖这两种情况。

### 1.4 文件与上限

- 目录：app 私有 `filesDir/pagination/`，由 `BookFileParser` 构造时 `BookPaginator.configurePaginationCache(...)`（Repository 在 App 启动时就建它，早于第一次打开阅读器）。
- 后缀 `.pag`，UTF-8 文本、逐行、字段用 TAB/逗号分隔（章节 key / 条目名 / 图注做 `%XX` 转义）。
- 总上限 **20 MB**；写盘后 `prune()` 按文件 mtime（最久未使用）逐个删除直到回到上限内；命中时刷新 mtime。
- 单文件上限 8 MB（1230 页约 60 KB，正常书远达不到）；写临时文件再 rename，中途被杀不会留半个坏文件。
- 读取任何异常（损坏 / 截断 / 版本不符 / key 不匹配 / 页范围对不上）都是 miss，绝不抛。

### 1.5 二次打开路径

`BookPaginator.paginate()`：

1. `cacheKeyFor(chapters, w, h, style, imageSource)` → `PaginationCache.load(key)`；
2. 命中 → `restoreSnapshot(chapters, snapshot)` → **不创建 StaticLayout**，正文按偏移 substring、链接按同一规则重新裁剪、插图尺寸直接用缓存值；
3. miss → `paginateFresh(...)`（原来的测量流程）→ 成功后 `cache.save(...)`。

现算与还原共用 `assemblePages()`（链接页号换算、`chapterStartPage`、`pagesInChapter` 都在同一处），
两条路径产出的 `ReaderPage` 逐项一致。还原端还会校验：

- 章节数一致、章节 key 唯一；
- 页按章节顺序出现（不跳章、不回退）、每章至少一页；
- 文本页范围首尾相接、从 0 开始、到 `chapter.text.length` 结束（每个字都在某一页上）；
- 非空章节没有空文本页；
- 插图页偏移处不能是 `U+FFFC`（那是文本页内嵌图），文本页的页内插图必须正好落在 `U+FFFC` 上；
- 整章页标记 true → 视为损坏。

### 1.6 不落盘的情况

- `Result.degraded == true`：任何一章退到「保守估算切页」兜底，整份结果不写缓存（避免把一次坏测量固化）。
- 任一章是退化整章页（一章只有一页、页文本等于整章、字数超过估算单页容量 2 倍）：不写缓存。
- `chapters` 没有 `source`（手写示例正文 / 单测）或混了多个来源。
- 页为空。

## 2. E-Ink 分页参数收紧

`PageTextStyle` 增加 `eInk`（默认取 `EInkMode.isBootEnabled`，E-Ink Mode 现在**重启生效**，整个进程内是常量，天然没有「本会话切开关 → 分页与渲染分叉」的窗口）。

`BookPaginator.tightenTypography(eInk, ...)` 是唯一入口，`PageTextStyle` 的四个 effective 属性由它算：

| 参数 | E-Ink 关闭 | E-Ink 开启 |
|---|---|---|
| `letterSpacingEm` | 用户字距 | **0** |
| `lineSpacingMultiplier` | 用户行距 | **1.8（固定）** |
| `justify` | `allowJustify && 两端对齐` | **false（JUSTIFICATION_MODE_NONE）** |
| `hyphenationFrequency` | 用户/默认 | **NONE** |

`buildLayout()`（分页测量）与 `applyTo(view)`（正文渲染）都只读这四个 effective 属性，`layoutKey()` 与
`PaginationCache.Key` 也存 effective 值 —— 单边改参数（测量紧、渲染松）从结构上不可能发生。
`EINK_LINE_SPACING_MULTIPLIER = 1.8f` 与 `HYPHENATION_NONE = 0` 定义在 `BookPaginator`。

> 注意：如果以后把 E-Ink 改回「运行期立即生效」，必须同时把 `eInk` 加进阅读器重排
> `LaunchedEffect` 的 key（`ReaderScreen.kt`），否则旧页是按旧参数量的、渲染按新参数画，
> 会出现页底裁字。当前「重启生效」语义下不需要改 ReaderScreen。

## 3. `BookFileParser.pageCache` 上限

`ChapterTextCache`（`services/BookFileParser.kt`）：

- `maxEntries = 3` 本；
- `maxBytes = 12 MB`（按 UTF-16 常驻估算：`Σ 每页字符数 × 2`）；
- `accessOrder = true` 的 `LinkedHashMap`，超上限按最久未用淘汰，直到两条上限都满足；
- 单本超过总上限时不缓存（否则它会把别的书全挤掉、自己还一直占着内存）。

原实现只有 `size > 3` 一条判据，单本 5MB EPUB 解出来 10MB+ UTF-16 字符串，连开三本长篇就是 30MB+ 常驻（目标设备 2GB RAM）。

## 4. 验收

- 构建（2026-12-09 实测）：`./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks`
  → **BUILD SUCCESSFUL**；全量 **505 tests / 0 failed / 0 errors / 1 skipped**（跳过的是既有的
  `NasInteropTest.readIosRecordAndWriteBackOverSmb`，需要真实 SMB 凭据，与本轮无关）。
- 新增单测 35 项（5 个测试类，全部通过）：
  - `PaginationCacheTest`（10）：命中 / 每个 key 项逐项 miss / 文件大小与内容指纹变化 miss / 仅 mtime 变化仍命中 / 整章页标记格式保真 / 损坏与截断 / 章节 key 特殊字符转义 / 20MB LRU 淘汰 / clear / `identityFor` 身份计算。
  - `PaginationRestoreTest`（5）：还原正文+链接+插图逐项一致；存→读→还原与来源章节切片一致；10 类不一致快照必须 miss；**1230 页还原全链路 23–58 ms（JVM 多次实测，断言 <500 ms）**；合法单页章节仍可还原。
  - `PaginationWiringTest`（7）：`paginate` 真实接线（persist→cached 命中并逐页一致）；字号/页宽/页高/E-Ink/字体标识变化逐项 miss；书文件指纹变化 miss；降级结果不落盘；退化整章页不落盘；无书身份 chapters 不缓存；未配置目录时读写都关掉。
  - `ChapterTextCacheTest`（6）：3 本上限、12MB 上限、单本超限不缓存、重写替换、remove、字节估算。
  - `EInkTypographyTest`（7）：四个参数收紧、普通模式不动用户设置、effective 值唯一来源、layoutKey / cacheKey 逐项失效、字体标识回退。

## 5. 未验证项

- 真机（掌阅 Neo3）/ 模拟器上的**二次打开实际耗时**：本轮只做了 JVM 模拟（还原阶段 23–58 ms），
  未计入 `EpubParser.chapters(...)` 的解析时间（每次打开仍要解析章节结构）；设备上还需
  `logcat BookselfPager` 打印 `cache-hit` 与开书耗时做一次实测。
- 页底裁字像素级验收（`scripts/verify_reader_pagination.py` 三组字号 × 10 页）未在本轮执行
  （模拟器由父代理持有，任务书禁止 boot/kill）。
- E-Ink 重启生效语义下的整套阅读器行为（翻页、页脚、选区）未装机复测。
- 邻页预取已接线（`ReaderScreen.kt`，见 `docs/reader-prefetch-eink-preview.md`）：普通模式 ±1 页、E-Ink 1 页；
  E-Ink 设置面板「自订主题」预览也已改走 `PageTextStyle.effective*`（字距 0 / 行距 1.8），
  不再按滑杆原值示意。
- 真实书（《猫的多元宇宙》）的缓存文件大小与命中率未采集。
