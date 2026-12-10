# 《伦敦蒙难记》章节开头插图独占页修复报告

日期：2026-12-10 · 平台：Android（Pixel 6 模拟器 `bookself35`，1080×2400 / 420dpi）

## 1. 复现结果（修复前，真机实测）

参考书：《伦敦蒙难记》`OEBPS/text00009.html`（第五章「朋友们的营救」）开头肖像
`Image00052.jpg`，HTML 声明 164×220，实际位图 **570×761**。

同一排版参数：版心宽 `784px`、版心高 `1879px`、字号 `52.5px`、行距倍数 `2.0`（E-Ink 关闭）。

从落盘分页快照（旧算法 v1，661 页）读到的章节 5 页记录：

| 章内页 | 文本范围 | 文本内容 | 插图 |
|---|---|---|---|
| 1/39 | 0..12 | 只有章节标题 + 2 个换行（整页空白） | 无 |
| 2/39 | 12..14 | `\uFFFC\n`（2 个字符） | Image00052 570×761 |
| 3/39 | 14..178 | 正文 | 无 |

截图：
- `docs/agent-image/before-ch5-p1-title-only.png` —— 第 1 页只有标题，下方全空。
- `docs/agent-image/before-ch5-p2-image-only.png` —— 第 2 页只有肖像，图下方整片空白。

关键读数：旧构建 logcat
`page=265 ... paginatedLines=2 ... lastLineBottom=1610`（第 2 页文本只有 `\uFFFC\n`，
但布局末行底边是 1610px）。图片实际显示高度记录是 761px，说明**图片行高被放大成了
约 1522px**，而不是图片本身被放大（宽度 570 < 版心 784）。

## 2. 根因

**不是 `planImagePages`，也不是图片被放大到版心宽。** 图片走的是正文内 `U+FFFC`
占位路径（`EpubParser` 在条目型图片处插入 1 个 `\uFFFC`），分页/渲染都按
`PageImage 570×761` 绘制。

根因是 **`StaticLayout` / `TextView` 会对包括图片占位符在内的每一行再乘一次
`lineSpacingMultiplier`**：

1. `MeasuredImageSpan` / `BitmapBoxSpan` 只把 `fm.ascent` 设为 `-761`；
2. 当前行距倍数 2.0，`StaticLayout` 把该行行高算成 `761 × 2 ≈ 1522px`；
3. 页首还有标题行（约 336px），图片行底边约 1858px > 分页可用高度（1879 - 2 行
   页底余量 ≈ 1543px），所以第 1 页在图片前就切页；
4. 第 2 页图片行占 1522px，扣除 2 行页底余量后已经放不下任何正文行，只能排成
   `\uFFFC\n` 两个字符——表现就是「图片单独占一页 / 页面大片空白」。

次要问题：行内图沿用了插图页的 **85% 版心高度预算**。行距修正后，大图仍可能占据
近整页、把正文挤到下一页；本次同时收紧为行内图 ≤ 58% 页高。

## 3. 修复内容

### `app/src/main/java/com/leo/bookself/services/BookPaginator.kt`

- `:365`：`PAGINATION_ALGORITHM_VERSION` 1 → 2。旧落盘分页（v1）整体失效，
  升级后不会继续复用「图片独占页」的旧页蓝图。
- `:633`：行内图测量改为传入**正文版心高度**（`safeHeight`），不再用插图页 85% 预算。
- `:1121-1190`：`inlinePlaceholderImages` 改用新的 `fitInlineImageBox(...)`：
  - 图片高度 ≤ 页高 58%；图 + 图注附件 ≤ 页高 70%；
  - 宽度按原图像素等比、绝不放大（`min(原图宽, 版心宽)`），大图按高度封顶后
    自动缩窄；
  - 图注高度仍并入同一个 `attachmentHeightPx`，图片和图注共享一个
    `ReplacementSpan`，结构上不会被拆页。
- `:1477-1554`：新增纯函数
  - `inlineImageHeightBudget(contentHeightPx, captionHeightPx)`
  - `fitInlineImageBox(...)`
  - `imageLineAscentPx(boxHeightPx, lineSpacingMultiplier)` —— 把 span 的
    ascent 先除以行距倍数，抵消 `StaticLayout` 的再次相乘。
- `:1670-1700`：`MeasuredImageSpan` 接收 `lineSpacingMultiplier`，`ascent` 使用
  `imageLineAscentPx`。分页测量不再把 761px 图量成 1522px 行。
- `:1233`、`:1263-1285`：`spannedChunk` 把正文实际行距传给测量 span。

### `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`

- `:3042`：`BitmapBoxSpan` 传入 `effectiveLineSpacingMultiplier`。
- `:3505-3557`：`BitmapBoxSpan` 同样按 `imageLineAscentPx` 折算 ascent；绘制起点
  从旧的 `y - boxHeight` 改为 `top`（行顶），行距乘过之后图片仍准确占满分页盒高，
  不会画到上一行/页外。

### `app/src/test/java/com/leo/bookself/services/InlineImageLayoutTest.kt`（新增）

6 个 JVM 单测：
- `smallChapterStartImageKeepsNaturalSizeAndLeavesRoomForText` —— 570×761 肖像保持
  原尺寸、高度 ≤ 58% 页高且给正文留 ≥ 30% 页高；
- `smallDeclaredImageIsNeverUpscaledToColumnWidth` —— 164×220 小图不被放大到 1000px 版心；
- `oversizedImageIsCappedAtPageHeightShareAndKeepsAspectRatio` —— 1000×3000 缩到
  363×1089，保持长宽比；
- `captionAndImageShareOneAttachmentAndNeverSplit` —— 图 + 图注附件高度 = 图高 + 图注高，
  且 ≤ 70% 页高；
- `imageLineAscentCancelsLineSpacingMultiplier` —— 761px 图在 2.0 行距下折算为
  ascent 381（最终行高约 762），不再 1522；
- `invalidIntrinsicSizeFallsBackToInvisiblePlaceholder` —— 坏图仍走隐形占位。

**未改动**：`U+FFFC` 契约、章节字符数、章节文本解析、iOS 仓库。没有 git commit。

## 4. 验证结果

### 构建 / JVM 测试

执行（工作目录 `/Users/leo/Desktop/Bookself-Android`）：

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果：`BUILD SUCCESSFUL in 46s`（41 tasks 全部执行）。

解析 `app/build/test-results/testDebugUnitTest/*.xml`：
- 81 个 XML，**593 tests，0 failures，0 errors，1 skipped**（`NasInteropTest` 网络跳过）。
- 新增 `InlineImageLayoutTest`：6 tests，0 failures，0 errors。

### 模拟器装机验收（同一台 `bookself35`，最终 APK）

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.leo.bookself/.MainActivity
```

打开《伦敦蒙难记》，通过目录跳到第五章第 1 页：

- 修复前：`第五章 朋友们的营救 · 1/39`，正文只有标题；第 2 页 `2/39` 只有肖像。
- 修复后：`第五章 朋友们的营救 · 1/34`，**第 1 页 = 标题 + 肖像 + 3 行正文**；
  第 2 页从正文偏移 57 开始，173 字。全章 34 页，全书 598 页（旧 661 页，均为图片
  与正文合并后的正常页数减少）。
- 最终页 logcat：`page=229 ... paginatedLines=7 ... lastLineBottom=1561 viewport=1879 fits=true`，
  图片行不再 1522px。
- 像素测量：肖像显示区域约 566×731px（原始 570×761，实际绘制高度约 39% 版心高），
  图片下方有正文，页面不再只有图。

截图：
- `docs/agent-image/after-ch5-p1-image-with-text.png` —— 第五章第 1 页：标题 + 肖像 + 正文同页。
- `docs/agent-image/after-ch1-caption-same-page.png` —— 第一章第 2 页：图片 + 两行图注 +
  正文同页，图注未被拆到下一页/页脚。

其他抽查：`text00011.html` 的 784×1300 大图，新分页记录为 **656×1089**
（58% 页高封顶、等比缩窄），且与 48 个字符的正文/图注同页；不再是整页大图。

## 5. 已知限制

- 行内图宽度不放大，但也不强制居中：无图注的短图仍从正文行首开始绘制（与修复前
  及现有段落对齐行为一致）。有图注时附件取整栏，图注居中。
- 图注高度仍沿用既有的「最多 45% 页高、超出裁剪」规则；极长图注会被裁剪（本次
  未改变该既有行为）。
- 58% / 70% 是**行内图**预算；真正的整页图版（无 U+FFFC 的 data URI 图）仍走
  `planImagePages` 的 85% 插图页预算，行为不变。
- 行距折算使用向上取整，图片行可能比计划高度多 1px；不会压到下一行。
- 分页缓存算法版本升到 2，首次打开旧书会重新分页一次（这是避免继续使用旧
  「图片独占页」结果的必要代价）。
