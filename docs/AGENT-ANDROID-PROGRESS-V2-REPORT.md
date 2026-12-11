# Android 打开书进度修复报告（progress v2）

分支：`fix/android-progress-v2`（base `40dc17f`）
范围：仅 Android；iOS 同批修复由另一侧负责。未 push、未使用模拟器。

## 1. 症状与根因

同一本书（560 页）服务器记录：

- `progress = 0.6553`（书库/详情页按它显示 **66%**）
- `page = 154`
- `locator = ep:OEBPS/text00012.html:3470:...`（章节级锚点，只有章内字符偏移）

本机 books 表仍是旧进度 2%。打开书后阅读器落到 **13/560 = 2%**，与书库显示的 66% 不一致；
跨端（iOS/Android）打开同一本书位置也不一致。

根因在 Android 首次排版完成后的落页顺序：

- `ui/screens/ReaderScreen.kt:1118`（修复前）：`restoredPageFor(result.pages) ?: restoreReadingPage(...)`。
  locator 解析成功就**无条件优先**，`progress/page` 只在 locator 解析失败时才用。
- Android 当前排版的页锚点本身是**逐页**的：`pageAnchorsOf` 为每一页生成
  `chapterKey + chapterStartOffset + 页长`，`ReaderLocator.pageIndex` 能定位到包含该
  字符偏移的页。问题不在锚点粒度，而在服务器 locator 只记了「章节级锚点」（本书 19 个
  章级锚点之一，偏移落在章首），再叠加恢复顺序让 locator 压过 progress，于是落到章首页。
- 服务器上的 locator 是「章节 key + 章内字符偏移」，只能定位到该章起始页；本书尾部大量
  插图页，页数比例（65.5%）与字符比例（53.7%）不一致，于是 locator 落到第 13 页，
  而 progress 对应的页是第 367 页（65.5%）。
- 恢复链路其余部分已确认是正确的：
  - `RecordSyncCoordinator.prepareOnOpen` → `adoptRemoteRecord` 以**服务器标量为底**
    （`chooseRecordOnOpen` / `mergeRecords`，本机只并集书签/笔记/标注），开书不写远端记录；
  - `prepareOnOpen` 采纳后已通过 `onApplied` 回调把 `progress/page` 回写书架
    （`LibraryRepository.applyRecordToShelf`，会保存 library.json 并刷新 home 索引）；
  - 但 `pullRecords` 在「服务器记录文件指纹未变」时直接 `Skip`，不会把 baseline 里
    已经更新的进度回写书架，导致书架可能长期停在 2%。

## 2. 修复内容

### 2.1 恢复位置：progress/page 优先，locator 仅兜底或小偏差精修

新增纯函数（`ui/screens/ReaderSession.kt`）：

- `locatorProgressTolerance(pageCount) = max(2, ceil(2% × pageCount))`
- `resolveReadingPage(locatorPage, pageNumber, progress, pageCount)`：
  1. 先由 `restoreReadingPage(pageNumber, progress, count)` 得到 progress/page 的页
     （page 只在与 progress 自洽时被采纳）；
  2. progress 缺失（<= 0 / NaN）→ locator 兜底；但 `progress=0 且 page<=1`
     （真正停在开头的老记录）仍落首页；
  3. progress 存在且 `|locatorPage - progressPage| <= 容差` → 用 locator（同一位置的精修）；
  4. 偏差更大 → **弃用 locator**，按 progress 落页。

`ReaderScreen.kt` 首次排版分支改为调用该函数，不再 `locator ?: progress`。

对本案：`locatorPage = 13`、`progressPage = 366`，偏差 353 > 12 → 落 **366/560 = 66%**，
与书库显示的百分比一致。

### 2.2 服务器进度应用回本地 books 表并刷新

开书链路已具备 `onApplied` 回写（`RecordSyncCoordinator.prepareOnOpen` →
`LibraryRepository.applyRecordToShelf`）。本次补充回归测试锁定：

- 服务器 66% + 本机 2%（即使本机 `updatedAt` 更新）→ 开书采纳服务器 66%；
- `onApplied` 收到 0.6553 / page 154，DetailScreen/书库随即显示 66%。

### 2.3 pullRecords：指纹未变也修正书架漂移

`RecordSyncCoordinator.pullRecords` 新增 `PullReadResult.BaselineDrift`：

- 「服务器文件 mtime 不晚于 baseline + 2s」的跳过分支：若 baseline 进度与书架
  `book.progress` 明显不一致（`recordProgressDriftsFromBook`，阈值 0.05%），
  不读远端、不写盘、不推送，直接把 baseline 交给 `onPulled` 回写书架；
- 「远端副本比 baseline 旧」的跳过分支同样处理，避免回退到旧进度但仍修正书架；
- 只在 `record.progress > 0` 时判定：墓碑空文件 / progress=0 的污染记录不会被当成
  「服务器 0%」清零书架；
- 指纹未变场景不计入 `PullSummary.pulled`（没有发生网络拉取），也不改变 pending /
  baseline / mirror 的写序。

### 2.4 墓碑语义

未改动 `prepareOnOpen` / `pushAllPending` / `retryPending` 的墓碑闸门与「一次性压制」
判定；drift 分支只读 baseline 并回调书架，不写 pending、不推进 baseline、不触发远端写。
现有墓碑回归测试全部通过。

## 3. 单测（JVM）

新增/扩展：

- `ReaderSessionTest`
  - `serverProgressWinsOverLocalTwoPercentAndChapterAnchorLocator`
    （local 2% + remote 66% → 66%；章节锚点 locator 13 vs progress 页 366 → progress 优先）
  - `locatorAgreeingWithProgressRefinesTheLandingPage`
  - `locatorDeviatingBeyondToleranceFallsBackToProgress`
  - `locatorIsTheOnlyClueWhenProgressIsMissing`
    （progress 缺失 → locator；progress=0 且 page<=1 → 首页）
- `RecordSyncCoordinatorChainTest`
  - `prepareOnOpen_appliesServerProgressToShelfCallback`
  - `pullRecords_unchangedFingerprintStillAppliesBaselineToShelf`
  - `pullRecords_unchangedFingerprintWithMatchingShelfDoesNotReapply`
  - `pullRecords_remoteOlderThanBaselineStillAppliesBaselineToShelf`

## 4. 验证

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-progress-v2
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`，全量 JVM 单测 **766 个，0 失败，0 错误，1 跳过**
（94 个测试类）。未使用模拟器（emulator-5554 被 PDF 代理占用）。

## 5. 变更文件

- `app/src/main/java/com/leo/bookself/ui/screens/ReaderSession.kt`
- `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`
- `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt`
- `app/src/test/java/com/leo/bookself/ui/screens/ReaderSessionTest.kt`
- `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt`
- `docs/PARITY.md`（恢复优先级说明同步更新）
- 本报告

## 6. 风险与后续

- 未做真机/模拟器 UI 验证；落页逻辑由纯函数单测 + 编译保证。
- locator 与 progress 的容差取 `max(2, 2%×页数)`；若 iOS 侧使用不同容差，需两端再对齐
  （本次按要求实现 Android 侧）。
- `pullRecords` 的 drift 回写不改远端与同步基线，只修书架显示；若用户随后继续翻页，
  `markOpened` 会以新位置正常入队。
- 未 push；提交仅落在本地 `fix/android-progress-v2`。
