# 只读审查：Android 图片占位与首页百分比

审查日期：2026-12-10（CST）
审查对象：
- 图片：`docs/AGENT-ANDROID-IMAGE-REPORT.md`、`services/BookPaginator.kt`、`ui/screens/ReaderScreen.kt`、`services/InlineImageLayoutTest.kt`
- 百分比：`docs/AGENT-ANDROID-PERCENT-REPORT.md`、`ui/screens/HomeScreen.kt`、`model/Book.kt`

约束：只读审查，未修改任何源码、测试或既有报告；`BookPaginator.kt` / `HomeScreen.kt` / `ReaderScreen.kt` 的图片与百分比 hunk 是本次对象。工作区里同时有另一代理在改 sync 相关文件（`MainActivity`、`LibraryRepository`、`RecordSyncCoordinator`、`LocalRecordStore`、`ReadingTimeSync`、`SettingsScreen`、`LibrarySync` 等），**本结论不覆盖这些文件**；`ReaderScreen.kt` 里另有一处 `settleReadingTime` 的 sync 改动，也未纳入图片结论。

---

## 结论

图片主症状（第五章开头肖像单独占页、页面大片空白）已解决，且截图可复核：图片本身前后都是约 567×732px，修复改变的是被行距乘数撑高的行盒，不是图片尺寸。首页“图书 · N%”在默认字号、横屏、平板档和 1.3 字号下都能完整显示。

但首页修复有一个 P1 副作用：卡片固定 92dp，标题用 `weight(1f, fill=false)` 先让位；系统字号 1.3 时两行长标题已经被压成单行（截图 07 的 OCR 为“伦敦蒙难记：我…”），按约束推算 2.0 时标题只剩不到一行的高度，存在标题不可读/压到作者行的风险。百分比保住了，但代价落在标题上，需要产品确认或改为随 fontScale 自适应卡片高度。

其余为 P2：58% 行内图上限是**全局**行为（会影响其它书的整页插图）而报告只说明了 data-URI 图版保留 85%；6 个单测只测纯函数，测不到 StaticLayout/TextView 的真实接线；`UI-DEV-NOTES.md` 仍写 249×80/280×84 与 HomeScreen 注释矛盾；以及报告里若干只有 logcat/临时 dump、仓库内没有物证的读数。

---

## P0

无。未发现崩溃、数据损坏、分页/渲染尺寸口径再次分叉或 U+FFFC 字符契约变化。

---

## P1

### P1-1 首页大字号下标题被压缩（本次百分比修复引入的可访问性回归）

- 位置：`app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt:337`（`height = if (isWide) 96.dp else 92.dp`）、`:373`（`Modifier.weight(1f, fill = false)`）。
- 证据：`docs/agent-percent/07-after-fontscale-1.3-38.png` 的 OCR 标题只有一行“伦敦蒙难记：我…”（默认字号 `02-after-portrait-2line-38.png` 是两行“伦敦蒙难记：我被伦敦 / 中国公使馆拘押和释…”）；同一张截图里“图书 · 38%”完整可见，证明是标题让位换来的百分比。
- 量化风险：卡片内容高 80dp；fontScale 2.0 时作者行 15sp→30dp、进度行 14sp→28dp、间距 2dp，固定部分约 60dp，标题最多只剩约 20dp，而 17sp 的一行在 2.0 下约 34dp——标题连一整行都放不下，可能出现裁切/与作者行重叠。此条为静态约束推算，未在 2.0 下截图。
- 影响：百分比不再溢出，但长标题在 1.3 已丢失第二行，2.0 可能不可读；这与报告“只加 weight、80dp 仍会压标题所以否掉”的理由相同，只是把问题推迟到了大字号。
- 建议：卡片高度按 `LocalDensity.fontScale` 计算（或在 `92dp` 基础上加 `(fontScale-1)` 的补偿），并保持 LazyRow 同一行卡片同高；至少不要用固定 dp 与可缩放 sp 直接对撞。

---

## P2

### P2-1 58% 行内图上限是全局行为，其它书的整页插图也会缩小

- 位置：`app/src/main/java/com/leo/bookself/services/BookPaginator.kt:1484-1495`（`inlineImageHeightBudget` 与 58%/70% 常量）、`:1518`（`fitInlineImageBox`）、`:1139-1146`（所有 U+FFFC 行内图都走这里）。
- 事实：报告只把“真正的整页图版（无 U+FFFC 的 data URI 图）”列为仍走 `planImagePages` 的 85% 预算；但 EPUB 的普通条目图（含 `<p><img></p>` 的整页图）通常正是 U+FFFC 行内图，会统一被压到 58%。报告自己的抽查已经把 `text00011` 的 784×1300 缩成 656×1089，说明这不是《伦敦蒙难记》单本行为。
- 风险：如果其它书依赖整页插图/地图/图表，现在会明显变小并和正文挤在同一页；没有其它书的 before/after 截图或纯图章测试。建议至少补一张“其它书整页条目图”的前后对比，或在产品上确认“行内图一律 58%”。

### P2-2 图注预算口径从“85% 页高”改成“100% 页高”，可能连带缩小带图注的图片

- 位置：`BookPaginator.kt:1134`（`captionBlockHeight(it, maxWidth, maxHeight)` 现在收到 `safeHeight`）与 `PageTextStyle.captionBlockHeight` 的 45% 封顶（`:203-208`）。
- 事实：修改前 `inlinePlaceholderImages` 收到的是 `maxImageHeight = imagePageHeightBudget(safeHeight)`（85%），图注最多占 45%×85%≈38% 页高；修改后是 45%×100%=45% 页高，再叠加 70% 的附件上限。带长图注的图片会比以前更小。报告只写了“图注高度仍并入同一附件”，没有说明这个放大后的图注预算对图片尺寸的影响。
- 影响：不是错误，但属于未在报告中量化的行为变化；建议补一条带长图注的尺寸用例/截图。

### P2-3 6 个 JVM 单测是真实的，但覆盖不到真实 StaticLayout/TextView 接线

- 位置：`app/src/test/java/com/leo/bookself/services/InlineImageLayoutTest.kt:26-123`。
- 事实：6/6 真实通过（我 14:12 全量重跑和 14:21 定向重跑均为 6 tests、0 failures）。但测试只调用纯函数 `fitInlineImageBox` / `inlineImageHeightBudget` / `imageLineAscentPx`；`spannedChunk` 是否把 `effectiveLineSpacingMultiplier` 传给 `MeasuredImageSpan`、`BitmapBoxSpan` 是否收到同一倍数、TextView 的 `setLineSpacing` 是否与分页 layout 一致，均无断言。把生产代码里的 `lineSpacingMultiplier` 参数删掉，这 6 个测试仍会全绿。
- 影响：测试声明“6/6”不假，但不能当作“根因已被自动化锁住”的证据；本次根因仍主要靠截图和代码审查。
- 另：`smallDeclaredImageIsNeverUpscaledToColumnWidth` 测的是 intrinsic 164×220，不是 HTML 声明 164×220；旧 `fitImageBox` 本来也不会放大，所以这个用例不是本次修复的回归锁。

### P2-4 文档尺寸与代码矛盾

- `HomeScreen.kt:78-79` 已改成“Metrics follow docs/UI-DEV-NOTES.md: 249×92 cards (280×96 on tablets)”，但 `docs/UI-DEV-NOTES.md:69` 仍写“249×80dp 卡片（平板 280×84）”，`:113` 也写“280×84（iPhone 为 249×80）”。
- 百分比报告第 119 行自己也承认了这个 drift，但没有更新；现在 KDoc 指向的文档反而是旧数字。
- iOS 对照：`/Users/leo/Desktop/Bookself/Bookself/Features/Home/HomeView.swift:24` 是 280×84/249×80，`:211` 注释同样。Android 现在高 12dp（+15%/+14%），宽度/圆角/字号不变。属于中文行盒的必要补偿，但“与 iOS 不一致”是事实，需在 parity 文档中登记，而不是留下两份互相矛盾的 Android 文档。

### P2-5 百分比“三态”只截到了 38/100/0%，未读/已读完在继续阅读卡上不可达

- `model/Book.kt:59-67` 的 `progressText` 逻辑未改：`isFinished` → 已读完、progress≤0 → 未读、否则 round 百分比。
- `model/HomeShelf.kt:72-73` 的 continueReading 过滤是 `progress > 0.0 && !isFinished`，所以“继续阅读”卡结构上既不会出现“未读”，也不会出现“已读完”。截图里的第二张卡“图书 · 0%”实际是 progress>0 但四舍五入到 0% 的书（`Book.kt:66` 的 `round(...)`），不是“未读”。
- 报告写“`progressText` 的 0%/38%/100% 输出经 UI 验证本来就正确”可以成立，但“三态”并未全部 UI 验证；建议补 `isFinished=true`/`progress=0` 的模型单测或明确说明该卡只覆盖 0%/N%/100%。

### P2-6 报告行号与部分读数不可复跑/不精确

- `docs/AGENT-ANDROID-IMAGE-REPORT.md:55-67` 的函数行号（1477-1554）与当前 `BookPaginator.kt:1484-1555` 有偏移；`ReaderScreen.kt:3042` 当前为 `:3047`（且 sync 在途改动还会继续移行）。不影响结论，但报告的行号不是当前快照的精确值。
- `AGENT-ANDROID-IMAGE-REPORT.md:126` 写“像素测量肖像约 566×731px”；我对 `before-ch5-p2-image-only.png` 和 `after-ch5-p1-image-with-text.png` 的像素扫描都是 x151–717、宽 567，y294–1025 / y568–1299、高 732。差 1px 可解释为白色内边距/取整，但报告数字不是逐像素精确值。
- `AGENT-ANDROID-IMAGE-REPORT.md:24-26` 的 `page=229 ... paginatedLines=7 ... lastLineBottom=1561`、`:122` 的“第 2 页从正文偏移 57 开始，173 字”、`:134-135` 的 `text00011 656×1089` 都只存在于报告文字，仓库没有 logcat/dump/截图物证；不能据此单独复核。
- `AGENT-ANDROID-PERCENT-REPORT.md` 的 uiautomator bounds 也没有保存 dump；但截图/像素扫描能支持其主要结论（见验收表），不是虚假声明。

### P2-7 图片“占位过大”若指图片本身，则未改

- 前后截图中图片的可见 ink bbox 都是 567×732；修复只是把 761px 图在 2.0 行距下被 StaticLayout 乘成约 1522px 的行盒抵消掉，让图片和正文同页。如果用户的“占位过大”包含“希望这张肖像更小”，本修复没有满足；报告把它解释为“页面大片空白/独占页”的症状，这与截图一致。

---

## 逐项验收表

### 图片

| 验收项 | 结论 | 证据/说明 |
|---|---|---|
| 根因是否属实（行距乘数把 U+FFFC 行撑高） | 已解决/成立 | `before-ch5-p2-image-only.png` 只有 2/39、266/661 的标题+肖像，肖像 bbox 567×732，肖像下方到页脚整片空白；`after-ch5-p1-image-with-text.png` 同一张肖像 bbox 567×732，但同页出现 3 行正文，页脚 230/598、1/34。图片尺寸没变，变化的是行盒/分页。 |
| 第五章图片不再单独占页 | 已解决 | 同上；before 页 2/39 无正文，after 页 1/34 标题+肖像+正文。 |
| 图片占位过大 | 部分 | 独占页/空白已解决；图片本身仍是 567×732，未缩小。 |
| 其它行距 | 已解决（代码路径） | `BookPaginator.kt:1233` 把 `style.effectiveLineSpacingMultiplier` 传给测量 span；`ReaderScreen.kt:3047` 传同一值给渲染 span；`imageLineAscentPx` 对 1.0/2.0/0/NaN 有单测。截图只覆盖 2.0；1.8 E-Ink 没有真机截图。 |
| 其它字号 | 代码一致，未截图 | `safeHeight` 随字号变化，58% 上限按页高缩放；没有不同字号的阅读器截图。 |
| 图注 | 已解决 | `after-ch1-caption-same-page.png` 的 OCR 显示第一章 2/72 同页有正文+图注“1912年5月25日…”；图注与图共享 `attachmentHeightPx`，不会拆页。 |
| 短图不放大/不失真 | 已解决（代码/单测） | `fitImageBox` 取 `min(intrinsicWidth,maxWidth)`；`fitInlineImageBox` 不放大；测试 2、3 断言 164×220 与 1000×3000 的比例。渲染按 intrinsic 宽高等比算出的目标尺寸解码，按同一比例铺满 box；没有额外放大路径。 |
| 超高长图 | 已解决 | `fitInlineImageBox` 高度封顶 58% 后等比缩窄；测试 3 得到 363×1089，比例误差 <0.002。 |
| 纯插图页 | 保持原逻辑，未新验 | 无 U+FFFC 的 data URI/`planImagePages` 仍用 85% 预算（`BookPaginator.kt:1561-1595`）；本次只对 TextView 的图片行做 ascent 补偿，理论上更稳，但没有纯图页截图/单测。 |
| 分页与渲染尺寸是否共用同一函数 | 已解决 | 尺寸只在 `inlinePlaceholderImages` 里用 `fitInlineImageBox` 算一次，写入 `PageImage`；分页 span 用同一 `attachmentHeightPx`，渲染 `BitmapBoxSpan` 直接读 `PageImage`。行高补偿两边都调用 `imageLineAscentPx`。没有再次在渲染层重算 58%/70% 预算。 |
| U+FFFC / locator 字符数 | 未变 | diff 未触碰 `EpubParser`、章节文本、`ReaderLocator`；只改尺寸/分页与 span ascent。 |
| 6/6 测试 | 已验证 | 14:12 全量 593 tests、0 fail、0 err、1 skip；14:21 定向 `InlineImageLayoutTest` 6/6。测试为真断言，但只测纯函数（见 P2-3）。 |
| 前后截图可信 | 可信 | 见上；before/after 图片 bbox 完全一致，页眉/页脚页码从 2/39、266/661 变为 1/34、230/598，像素与 OCR 均可复核。 |

### 首页百分比

| 验收项 | 结论 | 证据/说明 |
|---|---|---|
| 38% 不再被裁 | 已解决 | `08-before-card-2x.png`（1308×420=2×249×80dp）底部墨迹 band 仅 y369–387、高 19px，OCR 只剩“吲十”；`09-after-card-2x.png`（1308×484=2×249×92dp）底部 band y377–433、高 57px，OCR 为“图书．38％”。 |
| 100% | 已解决 | `03-after-portrait-2line-100.png` OCR“图书．100%”；`10-after-card-100-2x.png` 同样完整；无省略号。 |
| 卡片高度/其它 Home 布局 | 已解决 | 外屏 `Column` 是 `verticalScroll`，高度增加只增加滚动内容；`HomeCoverShelf`/`HomeShelfTile` 未改；LazyRow 自身按内容高度。截图 02 的“待读”从 y0.600 移到 y0.587，正好对应卡片 +12dp，布局顺序未乱。 |
| 超长标题换行 | 部分（P1） | 默认字号仍 2 行（02）；1.3 字号被压成 1 行（07 OCR“伦敦蒙难记：我…”）；2.0 静态推算不足一行。 |
| `weight(1f, fill=false)` | 有副作用 | 结构上保证进度行优先，但标题可被压到 1 行/不足 1 行；不是传统意义的“换行异常”，是标题内容被牺牲。 |
| 横屏 | 已解决 | `04-after-landscape-2line-38.png` OCR 有“图书 38%”，`05` 有“图书．100%”；卡片仍 249×92，`isWideLayout()` 按 smallestScreenWidthDp>=600，Pixel 6 横屏仍是手机档。 |
| 平板 | 已解决 | `06-after-tablet-280x96-100.png` OCR 同时可见“图书．100%”“图书．14%”“图书．0%”，卡片 280×96；sw=609dp 走 wide 档。 |
| 字号缩放 | 部分 | 1.3 的进度行完整（报告 bounds 底 832 < 内容区底 835，截图 OCR 也可见 38%），但标题丢第二行（P1）。 |
| 100%/已读完/未读三态 | 部分 | 100%、0%（实际是 progress>0 四舍五入）、38% 截图已见；继续阅读卡过滤 `progress>0 && !isFinished`，未读/已读完不会出现在该卡；`Book.progressText` 逻辑未改。 |
| 与 iOS 卡片一致性 | 不一致但属补偿 | iOS `HomeView.swift:24` 249×80/280×84；Android 249×92/280×96，高 +12dp。宽度/圆角/字号一致；中文行盒需要更高，但 parity 文档需登记。 |
| 测试/构建 | 已验证 | 全量测试 593/0/0/1（14:12）；图片 6/6；没有为 Home 卡片新增自动化测试，卡片效果靠截图/像素扫描。 |

---

## 测试与截图复核方法

- 测试：`JAVA_HOME=$(cat ~/.android-java-home-x64)`、`ANDROID_HOME=$HOME/Library/Android/sdk`，`./gradlew :app:testDebugUnitTest --offline --rerun-tasks`；解析 `app/build/test-results/testDebugUnitTest/*.xml`。
- 截图：用 Pillow 扫描像素（非白 ink bbox、逐行 ink band），用 macOS Vision OCR 读取页眉/页脚/正文；没有用模拟器，也没有修改设备。
- 图片 bbox 复核：
  - before p2: x151–717（567px），y294–1025（732px）
  - after p1: x151–717（567px），y568–1299（732px）
- 百分比像素复核：
  - before 2x: 1308×420，底部墨迹 y369–387（19 行）
  - after 2x: 1308×484，底部墨迹 y377–433（57 行）
  - 全屏 before 01 的“图书”行 OCR 缺失；after 02/03 分别读到 38%/100%。

---

## 虚假/不可复跑声明清单

- **没有发现虚假测试声明**：`InlineImageLayoutTest` 6/6、全量 593 tests/0 failures/0 errors/1 skip 与我重跑一致（14:12；随后 sync 在途改动可能改变全量数字，图片定向 14:21 仍 6/6）。
- **不可复跑/无物证**：图片报告里的 logcat `page=229/paginatedLines=7/lastLineBottom=1561`、第 2 页 offset 57/173 字、`text00011 656×1089`；百分比报告的 uiautomator dump 本身没有留存（截图与像素扫描能支持其主结论）。
- **数字不精确**：报告 566×731 vs 实测 567×732（1px 级，不影响结论）；报告 46s/41 tasks 的 assemble 组合我只重跑了 test（42s/22 tasks），没有保存完整构建日志，不能单独复核 46s 这个数。
- **表述过宽**：报告把“图片不放大”列为修复点，但旧 `fitImageBox` 本来就不放大；真实变化是行距补偿 + 58% 上限。百分比报告说“0%/38%/100% 经 UI 验证”成立，但“三态”未全部覆盖（未读/已读完在 continue 卡不可达）。
