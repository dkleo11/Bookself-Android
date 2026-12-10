# Android 1.1.0 发布前最终验收（只读）

日期：2026-12-10 22:40–22:45 CST
范围：`/Users/leo/Desktop/Bookself-Android`，**未改任何源码/测试，未 git commit，未启停模拟器，未使用 adb**。
本文件是本次唯一新增文件。

命令（原样执行）：

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
cd /Users/leo/Desktop/Bookself-Android
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

## 1. 构建结果

| 项 | 值 |
|---|---|
| BUILD | **BUILD SUCCESSFUL in 1m**（`41 actionable tasks: 41 executed`，exit code 0） |
| 编译告警 | 仅 deprecation（`Theme.kt:66/67`、`FolderBrowserKeyboard` 图标、`ImeSupport.kt:54`）+ 测试里 `RecordDeletionMergeTest` 的 Json 实例复用提示，无错误 |
| APK | `app/build/outputs/apk/debug/app-debug.apk`，35,714,610 bytes，22:41 |

## 2. 测试结果（JUnit XML 实测）

解析 `app/build/test-results/testDebugUnitTest/*.xml`：

| 指标 | 值 |
|---|---|
| suite 文件 | 89 |
| tests | **681** |
| failures | **0** |
| errors | **0** |
| skipped | **1**（`NasInteropTest.readIosRecordAndWriteBackOverSmb`，需真实 NAS） |

关键套件（与近期报告口径一致）：

| 套件 | tests/failures/errors/skipped |
|---|---|
| `InlineImageLayoutTest` | 11/0/0/0 |
| `ContinueReadingCardHeightTest` | 5/0/0/0 |
| `BookProgressTextTest` | 8/0/0/0 |
| `ReaderJumpBackStackTest` | 11/0/0/0 |
| `ReaderJumpBackControlTest` | 5/0/0/0 |
| `RecordSyncCoordinatorChainTest` | 23/0/0/0 |
| `RecordSyncCoreTest` | 22/0/0/0 |
| `RecordSyncCoordinatorTest` | 5/0/0/0 |
| `FileSyncMetaStoreTest` | 6/0/0/0 |
| `SidecarStorePlanTest` | 8/0/0/0 |

## 3. 抽查核对表（当前代码 vs 报告宣称）

### 3.1 图片 58% / 85% 策略

| 宣称 | 代码现状 | 结论 |
|---|---|---|
| 行内图与正文同页 ≤ 58%，图+图注 ≤ 70% | `BookPaginator.kt:1626` `INLINE_IMAGE_MAX_HEIGHT_FRACTION = 0.58f`、`:1630` attachment `0.70f`，`inlineImageHeightBudget(..., allowFullPage=false)`（`:1597-1623`） | 一致 |
| 真正独占一页的图放宽到 85%，图+图注 ≤ 85% | `:1635` `FULL_PAGE_INLINE_IMAGE_MAX_HEIGHT_FRACTION = 0.85f`、`:1642` attachment `0.85f` | 一致 |
| 判定靠「先按 58% 排 → 用真实页范围反推纯图页 → 只放大这些页 → 复核只收不放」，最多 3 轮 | `layoutChapterText` `:690-729`；`fullPageImageOffsets` `:1718`；`pageShowsOnlyImages` `:1696`；`FULL_PAGE_IMAGE_LAYOUT_PASSES = 3` `:1644` | 一致 |
| 测量与渲染共用同一份尺寸，不再二次放大 | 分页侧 `inlinePlaceholderImages`→`fitInlineImageBox`（`:1224`）产出 `InlineImage.widthPx/imageWidthPx/imageHeightPx/attachmentHeightPx`；渲染侧 `BitmapBoxSpan` 直接读 `image.widthPx/image.imageWidthPx/image.imageHeightPx/image.heightPx`（`ReaderScreen.kt:3087-3099`） | 一致 |
| 行距倍数被 StaticLayout 再乘一次，图片行高被放大 | `imageLineAscentPx(boxHeight, lineSpacingMultiplier)`（`BookPaginator.kt:1747`），分页 `MeasuredImageSpan`（`:1868-1878`）与渲染 `BitmapBoxSpan`（`ReaderScreen.kt:3575`）都先折算 | 一致 |
| 分页缓存版本升到 3 | `PAGINATION_ALGORITHM_VERSION = 3`（`:366`） | 一致（IMAGE 报告写 1→2、IMG-POLICY 写 2→3，当前终值 3） |
| 纯图页不再预留 2 行余量，正文页仍预留 | `lastFittingLine`（`:1373-1408`）：`hasTextLine` 决定 `limit = height - 2*maxLineHeight` 或 `height`；`lineHasVisibleText` 跳过 U+FFFC/空白/零宽 | 一致 |
| 小图不放大到版心宽 | `fitInlineImageBox` 宽度取 `min(原图宽, 版心宽)`；测试 `smallDeclaredImageIsNeverUpscaledToColumnWidth` 通过 | 一致 |

### 3.2 首页卡片高度自适应 + `<1%`

| 宣称 | 代码现状 | 结论 |
|---|---|---|
| 高度 = max(基准 92/96, 12 + 77×fontScale + 3)，1.0 仍 92/96 | `HomeScreen.kt:326/329/332` 常量，`:346-351` `continueReadingCardHeightDp`，`:369-372` 读 `LocalDensity.current.fontScale` | 一致 |
| 标题 `weight(1f, fill=false)` 作为极端字号最后一道闸 | `HomeScreen.kt:409` | 一致 |
| 进度文案四态 + `<1%` + half-up 舍入 | `Book.kt:60-77`：`isFinished→已读完`、非有限/≤0→未读、`floor(x*100+0.5)`，`percent<=0→"<1%"` | 一致（与 iOS 的 `0%` 差异已在注释与 UI-DEV-NOTES 登记） |
| 文档尺寸已同步 92/96 + fontScale 说明 | `docs/UI-DEV-NOTES.md:69` 已是 249×92 / 280×96 并写明 1.0/1.3/2.0 自适应 | 一致（无文档漂移残留） |

### 3.3 返回栈存 locator（改字号后回原文字）

| 宣称 | 代码现状 | 结论 |
|---|---|---|
| 栈元素 `JumpBackMark(pageIndex, locator)`，locator 为页首 `ep:<key>:<offset>:0:<片段>` | `ReaderSession.kt:293-298`、`jumpBackMarkFor` `:299-305` | 一致 |
| 压栈去重按 locator 优先 | `pushJumpBackMark` `:309-319` | 一致 |
| 返回时按当前排版重解析，失败才用页号并夹取；无页返回 null | `resolveJumpBackPage` `:323-334`（`pageForRecordLocator` 优先） | 一致 |
| 重排时整栈按 locator 重映射，同帧完成 | `remapJumpBackStack` `:340-356`；`ReaderScreen.kt:1086` 紧跟 `pages = result.pages` | 一致 |
| 单一压栈入口 + 双页同屏不压 | `ReaderScreen.kt:684-693` `pushJumpBack`，`isPageVisibleOnScreen` 前置返回 | 一致 |
| `jumpBackStack` 类型改为 `List<JumpBackMark>` | `ReaderScreen.kt:541` | 一致 |
| 「改字号后落到新排版同一段文字」有 JVM 断言 | `ReaderJumpBackStackTest.resolveAfterFontChangeFollowsTextNotStalePageNumber`，11/11 通过 | 一致 |

### 3.4 标注/笔记/书签/搜索行记来路

| 入口 | 代码现状 | 结论 |
|---|---|---|
| 目录章节行 | `ReaderScreen.kt:1975` `pushJumpBack(start, spreadLayout)` | 一致 |
| 高亮行 | `:1997` `page?.let { pushJumpBack(it, spreadLayout); goToReadingPage(...) }` | 一致 |
| 笔记行 | `:2017` 同上 | 一致 |
| 书签行 | `:2042` 同上 | 一致 |
| 搜索结果行 | `:2104` `pushJumpBack(globalIndex, spreadLayout)` 后再跳 | 一致 |
| 页脚三态互斥（跳转返回 / 快速翻页撤销 / 空槽） | `:1463` `footerLeadingAction(jumpBackStack.isNotEmpty(), showRewind)` | 一致 |

### 3.5 同步 P0-1 / P1-1 / P1-2 + 第三修 4 项

| 项 | 代码现状 | 结论 |
|---|---|---|
| P0-1 `staleMirror` 只用 mtime 证据 | `SidecarStore.kt:757` `val staleMirror = !localTrusted`；planner 注释 `:752-756` | 一致 |
| P0-1 第二修：pending 也算可信 | `RecordSyncCoordinator.kt:962-972`：`readPending(bookKey) != null || mirrorModifiedAtOrAfterBaseline(...)` | 一致 |
| P0-2 保留较新镜像分支写序：镜像确认 → pending 落盘回读 → baseline 回读 → touch+mtime 校验 | `RecordSyncCoordinator.kt:783-840`（写序与 `Unconfirmed` 返回齐全） | 一致 |
| P1-1 镜像缺失不判 trusted；`syncNow` 用 baseline 重建 | `:1016-1026` `if (!mirror.isFile) return !baseline.isFile`；`baselineRecord()` `:445-449`；兜底链 `:599-605` | 一致 |
| P1-2 writeBaseline/writePending 返回 Boolean，且「写成功 且 回读内容一致」才算确认 | `SidecarStore.kt:674/679`；`LocalRecordStore.kt:223-231`（`writeJson` 返回 `isSuccess`，日志自带 runCatching）；确认点 `:805-815`、`:821-829`；`sameSyncContent` `:1034-1037` | 一致 |
| P1-3 `pullRecords` 保留分支不再用严格 `updatedAt` | `:778-783` 用 `bodyDiffers` + `mirrorModifiedAtOrAfterBaseline` | 一致 |
| P1-4 flush 也持 `bookLock`；`drain` 不移锁 | `:484-503`（flush）、`:510`（非 flush）、`:553-563`（只清 workers/debounce），`bookLocks` 仅 `getOrPut`（`:1214`） | 一致 |
| 回归用例存在且通过 | ChainTest 23/0/0/0（含 `syncNow_missingMirrorWithBaseline_*`、`pullRecords_baselineWriteFailureIsNotConfirmed`、`flushDuringPull_waitsForBookLockAndKeepsNewestPage`） | 一致 |

### 3.6 工作树编译无断链

`git status` 有 54 项改动（14 个 M 源码/测试、多份新增源码与 docs 报告/截图），全量 `assembleDebug` + `testDebugUnitTest --rerun-tasks` 在本工作树上 **BUILD SUCCESSFUL**，无 `Unresolved reference`、无 `<<<<<<<` 冲突标记。

说明：SYNC-FIX5 报告记录的 `ReaderSession.kt` 未解析 `ReaderPage/ParsedChapter` 是当时并行编辑的瞬时态，当前已不缺 import，编译通过。

### 3.7 版本号

| 位置 | 当前值 | 发布所需 |
|---|---|---|
| `app/build.gradle.kts:16` | `versionCode = 3` | 4 |
| `app/build.gradle.kts:17` | `versionName = "1.0.2"` | `"1.1.0"` |
| `docs/source.json:14/17` | `version 1.0.2`、`.../v1.0.2/Bookself-1.0.2.apk` | 1.1.0 及对应 Release 资源 |
| `buildTypes.release` | 无 `signingConfig`（release APK 需另行签名） | 发布流程确认 |

## 4. 不一致 / 风险清单

### P1（发布前必须处理）

1. **版本号未升**：`versionCode=3` / `versionName=1.0.2`，`docs/source.json` 仍指向 v1.0.2。按当前树打出的 APK 无法作为 1.1.0 发布，也无法触发端内更新提示。（本次按要求不改。）
2. **`docs/source.json` 与 Release 资源未更新**：版本、`downloadURL`、`size` 需与新 APK 对齐；`release` 构建类型没有 `signingConfig`，发布需在流水线里显式签名，本次只验证了 debug 构建。

### P2（可带入 1.1.0，建议登记/后续处理）

1. `commitSynced` 仍忽略 `writeBaseline` 返回值（`SidecarStore.kt:950`、`RecordSyncCoordinator.kt:859`）。P1-2 之后写失败已能上报，但普通 pull 路径仍可能「报 UP_TO_DATE 而 baseline 未推进」；镜像已是远端内容，下一轮自愈，不丢数据（FIX5 已登记）。
2. `<1%` 与 iOS `0%` 的分歧仍在（Android 单边先行，`Book.kt` KDoc 与 UI-DEV-NOTES 已登记，待 iOS 对齐）。
3. 85% 只对「按 58% 排完就已只剩这张图」的页生效；夹在正文段落之间的大图版（如《猫的多元宇宙》的 1490×2668 图）永远 58%，若产品期望这类也走整页 85% 需另立规则（IMG-POLICY 已登记）。
4. `jumpBack()` 先 `dropLast(1)` 再 `resolveJumpBackPage`；解析返回 null 时来路被静默丢弃、无提示（`ReaderScreen.kt:709-716`）。极端情况下「返回」无反应。
5. `localTrusted` 里 `readPending` 用 `runCatching{...}.getOrNull()`；读 pending 抛异常时静默退回 mtime 证据，可能把可信本机改动判为 stale（`RecordSyncCoordinator.kt:967-971`）。
6. 设备侧证据时效：图片 58/85%、卡片 fontScale、返回栈的截图均来自各报告当时的构建，本次受约束未用 adb/模拟器复验；返回栈报告自述未单独点中内部超链接。JVM 侧均有对应断言通过。
7. 工作树 54 项未提交（含源码改动 + 大量 `docs/agent-*` 截图/报告 + 根目录 `hs_err_pid*.log`）。发布前需明确提交范围，避免把排查产物带进发布提交。

## 5. 结论

- 代码与测试状态：**通过**。当前工作树 debug 构建成功，681 tests / 0 failures / 0 errors / 1 skipped（仅需真实 NAS 的用例），近期报告宣称的图片 58%/85% 策略、卡片高度自适应与 `<1%`、返回栈 locator、同步 P0-1/P1-1/P1-2 及第三修 4 项在代码里均能对上，无回归。
- 发布 1.1.0：**暂不可直接发布**——阻塞项只有版本号与发布源（`versionCode 4` / `versionName 1.1.0` / `docs/source.json` 及签名、Release 资源），属发布动作而非代码缺陷。升版并更新源后，本验收结论可直接沿用（无需改源码）。
- 建议：升版后重跑一次 `assembleDebug` + 全量单测确认，并在模拟器上复验图片/卡片/返回栈三条主路径（本次受约束未做）。
