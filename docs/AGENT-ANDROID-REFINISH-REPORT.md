# Android：已读完的书重新阅读时自动取消已读完 — 修复报告

分支：`fix/android-refinish`（base `eb9d162`）
日期：2026-12-11
范围：Android（Kotlin + Compose），未改动 iOS 工程。

## 1. 需求

书被「标记为已读完」后重新打开阅读：

1. 仍能正常记录进度，不被 `isFinished` / 自动完成逻辑拦住，也不会被反复置回 100%；
2. 一旦翻页 / 写进度（`progress < 1`），自动取消已读完：`isFinished=false`、
   `progressBeforeFinish=null`，书库 / 详情立即回到未读完并显示新百分比；
3. 重开已读完的书时，落页优先使用 `progressBeforeFinish`（标记完成前的位置）；
4. 写回记录时 `isFinished=false`，不会被旧的「已读完」状态覆盖。

## 2. 现状排查（修复前）

### 2.1 `markOpened` 只写进度，从不取消已读完

`LibraryRepository.markOpened(book, progress)` 原先只做两件事：

- 刷新 `lastOpened`；
- `progress` 合法时写入 `progress.coerceIn(0, 1)`。

它完全没有检查 `isFinished`。因此：

- 已读完的书重开后翻到 50%，书架 `progress` 确实变成 0.5，但 `isFinished`
  仍是 `true`；
- `Book.progressText` 先判 `isFinished`，界面继续显示「已读完」，书库「已读完」
  筛选仍包含它，详情页主按钮仍是「重新阅读」；
- `progressBeforeFinish` 一直保留旧值，后续再点「标记为未读」会跳回旧位置，
  与用户刚读到的位置不一致。

### 2.2 自动完成判定用的是组合期快照

`ReaderScreen.persistProgress` 里原先：

```kotlin
if (shouldAutoFinish(progress, book.isFinished)) repo.markFinished(book)
```

`book` 是 `remember(bookId) { repo.bookById(bookId) }` 的打开时快照。
重读时 `markOpened` 刚把仓库里的 `isFinished` 清成 `false`，快照仍是 `true`：
一旦读到最后一页，`shouldAutoFinish(1.0, true)` 返回 `false`，书不会再次自动完成。
这是「取消已读完」与「自动完成」两条路径的状态不一致。

### 2.3 重开落页落在末页 / 100%

打开书时阅读器直接使用记录里的 `page / progress / locator`：

```kotlin
initialPageNumber = record?.page
initialProgress = record?.progress ?: 0.0
initialLocator = record?.locator
```

已读完的书记录通常是末页（`page = 总页数`、`progress = 1.0`），所以「重新阅读」
一打开就停在最后一页，`progressBeforeFinish` 根本没有参与落页。

### 2.4 记录写回的状态时间没有刷新

跨端完成状态记录在 `home.json`（`SidecarStore.HomeIndexEntry.isFinished` /
`updatedAt`），合并口径是「`updatedAt` 更晚的状态获胜，同时间未读完获胜」。
取消已读完时如果沿用旧的 `finishedUpdatedAt`，本机写出的 `isFinished=false`
在时间上不比旧记录新，下一轮 `home.json` 合并可能被另一份旧的
`isFinished=true` 覆盖。`records/<bookKey>.json`（`BookRecord`）本身没有
`isFinished` 字段，完成状态只走 `home.json`。

## 3. 修复内容

### 3.1 新增纯状态迁移 `openedBookState`

`app/src/main/java/com/leo/bookself/data/LibraryRepository.kt`

```kotlin
internal data class OpenedBookState(val book: Book, val clearedFinished: Boolean)

internal fun openedBookState(
    book: Book,
    progress: Double?,
    stamp: Double,
    resumeIfFinished: Boolean = true,
): OpenedBookState
```

规则：

- `lastOpened` 总是刷新；
- `progress` 合法时按 0…1 写入；
- 已读完的书写入 `< 1` 的进度且 `resumeIfFinished=true` 时：
  - `isFinished = false`
  - `progressBeforeFinish = null`
  - `finishedUpdatedAt = stamp`（状态时间必须刷新，供 home.json 合并决胜）
  - 返回 `clearedFinished = true`；
- `progress = null`（只是打开书）、`progress = 1.0`、`resumeIfFinished=false`
  （程序化落页）都不会取消已读完。

`LibraryRepository.markOpened` 改为调用该纯函数；服务器书在取消已读完时：

- 立即 `publishLocalHomeIndexChange()`，首页 / 书库分区马上按未读完重组；
- `scheduleHomeSync(0)` 立即写 `home.json`（`isFinished=false`），不再等 3 秒
  翻页防抖；普通翻页仍走 3 秒合并。

`markOpened` 同时保留 `resumeIfFinished` 参数：未来若有程序化写进度的入口，
可以显式传 `false`，不会误取消已读完。

### 3.2 阅读器自动完成改用仓库实时状态

`app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`

```kotlin
repo.markOpened(book, progress)
val liveFinished = repo.bookById(book.id)?.isFinished ?: book.isFinished
if (shouldAutoFinish(progress, liveFinished)) repo.markFinished(book)
```

重读取消已读完后再读到 100%，`liveFinished=false`，会重新自动标记完成；
不会因为打开时的 `book` 快照仍是 `true` 而漏掉。

### 3.3 重开已读完的书优先落 `progressBeforeFinish`

`app/src/main/java/com/leo/bookself/ui/screens/ReaderSession.kt`

新增纯函数：

```kotlin
internal data class ReaderStartPosition(
    val page: Int?,
    val progress: Double,
    val locator: String?,
)

internal fun readingStartForOpen(
    isFinished: Boolean,
    progressBeforeFinish: Double?,
    recordPage: Int?,
    recordProgress: Double,
    recordLocator: String?,
): ReaderStartPosition
```

- `isFinished=true` 且 `progressBeforeFinish` 是 0…1 的有限值 → 只用它作为
  `progress`，同时丢弃记录里的末页 `page` / `locator`；
- 其它情况（未读完、旧数据没有快照）→ 完全沿用原来的记录 `page/progress/locator`。

`ReaderScreen` 首次排版前的落页参数改为：

```kotlin
val currentBook = repo.bookById(book.id) ?: book
val start = readingStartForOpen(
    isFinished = currentBook.isFinished,
    progressBeforeFinish = currentBook.progressBeforeFinish,
    recordPage = record?.page,
    recordProgress = record?.progress ?: 0.0,
    recordLocator = record?.locator,
)
initialPageNumber = start.page
initialProgress = start.progress
initialLocator = start.locator
```

打开书本身不算重新阅读：`markOpened` 不传进度，不会取消已读完；只有用户真的
翻页 / 拖进度条写进度时才取消。

### 3.4 记录写回

- `records/<bookKey>.json`（`BookRecord`）没有 `isFinished` 字段，进度照常按
  `progress < 1` 写入，不涉及完成状态覆盖；
- 完成状态记录 `home.json` 由 `markOpened` 的
  `publishLocalHomeIndexChange()` + `scheduleHomeSync(0)` 写回
  `isFinished=false`，`updatedAt` 使用刚刷新的 `finishedUpdatedAt`；
- `HomeIndex.merged` 已有「`updatedAt` 更晚获胜、同时间未读完获胜」规则，
  所以取消状态能压过旧的 `isFinished=true`，不会被已读完状态覆盖。

## 4. 单元测试（JVM）

新增：`app/src/test/java/com/leo/bookself/ui/screens/RereadFinishedTest.kt`（7 个用例）

| 用例 | 覆盖点 |
| --- | --- |
| `markingFinishedThenTurningPageClearsFinishedAndWritesProgress` | 标记已读 → 重开翻页：`isFinished=false`、`progressBeforeFinish=null`、进度写入、状态时间刷新、显示 50% |
| `reopeningWithoutPageTurnKeepsFinished` | 只是打开（progress=null）不取消已读完 |
| `writingOneHundredPercentKeepsFinished` | 写 100% 不取消已读完 |
| `programmaticProgressWriteDoesNotClearFinished` | `resumeIfFinished=false` 的程序化落页不取消 |
| `reopeningFinishedBookLandsAtProgressBeforeFinish` | 重开落页用 `progressBeforeFinish`（42%），丢弃末页 page/locator，落第 42 页 |
| `unfinishedBookKeepsRecordStart` | 未读完的书仍用记录 page/progress/locator |
| `finishedBookWithoutSnapshotFallsBackToRecordStart` | 旧数据没有 `progressBeforeFinish` 时安全回退 |

全量结果：**99 个测试套件 / 825 个测试，0 failures，0 errors，1 skipped**。

## 5. 验证

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-refinish
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`。按任务要求未启动模拟器，UI 侧只做编译级 + 纯逻辑单测验证。

## 6. 行为总结

| 场景 | 修复前 | 修复后 |
| --- | --- | --- |
| 已读完 → 重开 → 翻到 50% | 进度写入，但仍显示「已读完」 | 自动取消已读完，书库/详情显示 50% |
| 已读完 → 重开落页 | 记录末页 / 100% | 优先 `progressBeforeFinish` |
| 重读取消后读到 100% | 因快照 `isFinished=true` 不再自动完成 | 用仓库实时状态，重新自动完成 |
| 服务器书取消已读完 | home.json 可能被旧状态覆盖 | 刷新状态时间并立即写 `isFinished=false` |
| 只是打开 / 程序化落页 | — | 不取消已读完，不误改状态 |

## 7. 限制与说明

- 跨端完成状态仍是 LWW：另一台设备在本次取消之后又标记已读完（`updatedAt` 更晚）
  时，以对方为准；这是现有 `home.json` 合并契约，不属本次回归。
- `BookRecord`（`records/<bookKey>.json`）没有 `isFinished` 字段；跨端完成状态
  只存在于 `home.json`，本报告已按此契约处理。
- 未做模拟器 UI 验收（任务明确要求不使用模拟器）；建议后续在真机上补一次
  「标记已读完 → 重开翻页 → 返回书库」的手动冒烟。
