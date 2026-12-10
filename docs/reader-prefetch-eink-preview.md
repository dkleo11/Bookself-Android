# 阅读器接线：邻页插图预取 + E-Ink 设置面板预览（ReaderScreen）

本轮只改 `ui/screens/ReaderScreen.kt`（+ 两个新测试文件），不碰分页算法、解析器、`BookImages.kt`、`EInkMode.kt`。

## 1. 邻页预取接线

`BookImages.BookImageSource` 的 `prefetch(page: PageImage)` 此前没有调用点，等于「能力存在但不生效」。现在：

- **触发点**：`ReaderScreen.kt:776-798` 的 `LaunchedEffect(pages, pageIndex, imageSource, eInk, paginationPending)`。
  `pageIndex` 在 `goToReadingPage` 提交（滑动/淡化动画滑完、E-Ink 直切落页、跳页/目录/进度跳转）后才变化，
  所以是「翻页落定后」触发；重排进行中（`paginationPending`）不预取。
- **后台执行**：解码在 `withContext(Dispatchers.IO)` 里，主线程只启动协程，不阻塞翻页帧。
- **页范围**（`prefetchNeighborPages`，`ReaderScreen.kt:273`）：
  - 普通模式 `[下一页, 上一页]`（±1 页；下一页排前面，因为缓存只有 2 张、当前页已占 1 张，先保证往前读命中）；
  - E-Ink 模式只返回 `[下一页]`，即只预取 1 页；最后一页无下一页 → 空列表。
  - 越界（第一页无上一页 / 最后一页无下一页）直接剔除，不夹取端点页。
- **尺寸一致性**：调用 `prefetch(page)` 的 `PageImage` 重载，内部取值
  `imageWidthPx.takeIf { >0 } ?: widthPx`、`imageHeightPx.takeIf { >0 } ?: heightPx`，
  与渲染路径 `buildSpannable` → `bitmap(entry, inline, …)`（`ReaderScreen.kt:2788-2789`）完全同一映射，
  因此 render key 一致，翻到该页命中同一 Bitmap 实例、不二次解码。
- **缓存满跳过**：不重复实现内存策略，`BookImageSource.prefetch` 内部就是
  `ImageDecodeCache.isFull()` → 返回 null、不触发解码，也不会把当前页挤出 2 张缓存。
  阅读器侧 `prefetchPageImages`（`ReaderScreen.kt:293`）只按计划点名真实插图，无图页 / 无效尺寸自然跳过。

## 2. E-Ink 设置面板预览

`CustomThemeSheet` 的预览 `TextView` 原来用滑杆原值：

```kotlin
view.setLineSpacing(0f, lineMultiplier)
view.letterSpacing = charSpacing / fontSize
```

而 E-Ink 正文在 `PageTextStyle.effective*` 里强制字距 0、行距 `EINK_LINE_SPACING_MULTIPLIER = 1.8`，
预览与正文是两套排版。现在：

- `readerPreviewTypography`（`ReaderScreen.kt:325`）直接构造同一份
  `BookPaginator.PageTextStyle(eInk = eInk)` 并读 `effectiveLetterSpacingEm` /
  `effectiveLineSpacingMultiplier`，预览只读这一个来源，不复制常量判断。
- `CustomThemeSheet` 预览改用该结果（`ReaderScreen.kt:3156-3175`）；
  E-Ink 下额外显示提示「E-Ink 模式固定排版：字距 0、行距 1.8（预览即正文实际效果，字距/行距滑杆不改变正文）」
  （`ReaderScreen.kt:3177-3188`）。
- `ReaderSettingsSheet` 的 E-Ink 提示同步补上排版口径（`ReaderScreen.kt:3042`）。
- 正文 `PageTextStyle` 构造显式传 `eInk = eInk`（`ReaderScreen.kt:880-892`），与预览同源。

## 3. 测试（新增 16 项）

- `ReaderPrefetchTest`（13）：
  - 普通 ±1 / 下一页优先；E-Ink 只 1 页；不预取当前页；
  - 第一页无上一页、最后一页无下一页、单页书、非法页号 → 空计划；
  - 只预取计划页的真实插图；无图页 / 无效尺寸不触发；
  - 缓存满（2 张）时第二次邻页预取不解码；满缓存整轮零解码且不挤掉已有条目；
  - 预取 + 渲染同 key 复用同一实例、只解码一次。
- `ReaderPreviewTypographyTest`（3）：
  - E-Ink 预览 == 正文 effective（字距 0、行距 1.8，`fixedByEInk`）；
  - 非 E-Ink 预览保留滑杆值；
  - 字距 0–10 / 行距 1–3 / 字号 14/20/32 / E-Ink 开关全组合逐组一致。

## 4. 验收

```
export JAVA_HOME=$(cat ~/.android-java-home-x64); export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果：**BUILD SUCCESSFUL**；**531 tests / 0 failed / 0 errors / 1 skipped**（跳过项为既有
`NasInteropTest.readIosRecordAndWriteBackOverSmb`，需要真实 SMB 凭据）。

## 5. 未验证项

- 真机 / 模拟器上的实际预取命中率与翻页帧时间（本轮只做 JVM 逻辑与缓存语义验证，未 boot 模拟器）。
- E-Ink 下预览的像素级观感（字距 0 / 行距 1.8 已按同一 `PageTextStyle` 参数写入 TextView，未截图比对）。
- 双页（平板横屏）模式仍按 ±1「页」预取，未按「屏」扩展。
