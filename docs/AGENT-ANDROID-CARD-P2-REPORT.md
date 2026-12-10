# Android 首页卡片遗留小项（P2）报告

日期：2026-12-10（CST）
任务：`docs/REVIEW-ANDROID-IMAGE-PERCENT.md` 里的首页遗留项——文档尺寸漂移（审查编号 P2-4）、百分比三态/单测（审查编号 P2-5，任务称 P2-2/P2-3）。

范围：只改 `docs/UI-DEV-NOTES.md`、`model/Book.kt`、新增 `BookProgressTextTest.kt` 和本报告。未改 `ReaderScreen.kt`、sync 相关文件、iOS 工程；未 `git commit`。`HomeScreen.kt` 本轮无需修改（进度文案由 `Book.progressText` 提供，卡片高度/`weight` 已是上一轮 P1 的 fontScale 方案，未回退）。

---

## 1. 文档尺寸漂移（P2-4）

`docs/UI-DEV-NOTES.md` 两处仍写旧高度，与 `HomeScreen.kt:80` 的 KDoc（249×92 / 280×96）矛盾：

| 位置 | 原 | 现 |
|---|---|---|
| `docs/UI-DEV-NOTES.md:69` | 249×80dp 卡片（平板 280×84） | 249×92dp（平板 280×96），并注明 `continueReadingCardHeightDp()` 随 `fontScale` 自适应（1.0→92/96、1.3→约 115、2.0→约 169），同一 `LazyRow` 同高 |
| `docs/UI-DEV-NOTES.md:114`（原 113） | 继续阅读卡片 280×84（iPhone 为 196×294 / 249×80） | 继续阅读卡片 280×96（iPhone 为 196×294 / 249×92，高度随 `fontScale` 自适应） |

同时补了一行进度文案四态说明（见下节）。其余文档（`docs/AGENT-ANDROID-PERCENT-REPORT.md` 等历史报告）保持原样：它们是当时快照，不属于“当前产品文档”。

iOS 对照仍是不一致但有意为之：`Bookself/Features/Home/HomeView.swift:24` 为 280×84 / 249×80，Android 高度 +12dp（中文行盒补偿），文档句子里已明确写出 iOS 数值和原因，不再留两份互相矛盾的数字。

## 2. `progressText`：极小正进度不再显示「0%」

### iOS 现状（先核对）

`/Users/leo/Desktop/Bookself/Bookself/Models/Book.swift:82`：

```swift
if isFinished { return "已读完" }
let clamped = progress.isFinite ? min(max(progress, 0), 1) : 0
if clamped <= 0 { return "未读" }
return "\(Int((clamped * 100).rounded()))%"
```

即：`0 < progress < 0.5%` 时 iOS 会输出 `0%`；`progress` 为 NaN/±inf 时归 0 →「未读」。继续阅读卡的过滤条件是 `progress > 0 && !isFinished`（`model/HomeShelf.kt`），所以这张卡上出现的 `0%` 永远不是「未读」，而是一本确实读了一点点的书——两端原来的行为都把这种书显示成 `0%`，在卡片上与未读不可区分。

### 本次选择

- 保持 iOS 的边界与四舍五入：`isFinished` →「已读完」，`progress <= 0` / 非有限值 →「未读」，其余按百分比。
- 唯一有意差异：`percent == 0`（即 `0 < progress < 0.5%`）时输出 `<1%`，不再输出 `0%`。
- 顺带修正 `.5` 舍入：原实现用 `kotlin.math.round`（ties-to-even），与 Swift `.rounded()`（正数 .5 向上）在 `0.045 → 4% vs 5%`、`0.125 → 12% vs 13%` 处分叉；现改为 `floor(x + 0.5)`，两端同值。
- 未采用「最小 1%」：那会把 0.1% 说成 1%，夸大进度；`<1%` 是真实值。

**两端一致性结论**：除 `<1%` 这一档外，Android 与 iOS 现在完全一致；这一档是 Android 单边先行（约束要求不改 iOS），已在 `Book.kt` KDoc 与 `docs/UI-DEV-NOTES.md:70` 登记，建议 iOS 后续对齐为 `<1%` 后删除差异说明。

### 行为表

| progress | isFinished | 输出 |
|---|---|---|
| 0.0 | false | 未读 |
| 0.004 / 1e-9 / 0.001 | false | `<1%` |
| 0.005 | false | 1% |
| 0.045 | false | 5% |
| 0.5 | false | 50% |
| 0.999 | false | 100% |
| 1.0 | false | 100% |
| 任意 | true | 已读完 |
| NaN / ±inf / <0 | false | 未读 |

`0.999 → 100%` 但未标已读完仍显示数字而非「已读完」，这是 iOS 原有语义，未改。

## 3. 新增单测

`app/src/test/java/com/leo/bookself/model/BookProgressTextTest.kt`，8 个用例，覆盖任务点名的 0、0.004、0.005、0.5、0.999、1、已读完，另加 ties 舍入、NaN/±inf、超范围 clamp。结果：8 tests / 0 failures / 0 errors。

## 4. 验证

命令（`JAVA_HOME=$(cat ~/.android-java-home-x64)`、`ANDROID_HOME=$HOME/Library/Android/sdk`）：

```
./gradlew :app:testDebugUnitTest --offline --rerun-tasks
```

结果：`BUILD SUCCESSFUL`，89 个 suite、**681 tests / 0 failures / 0 errors / 1 skipped**；`BookProgressTextTest` 8/8。

过程说明（如实记录）：第一次普通 `testDebugUnitTest` 在 `compileDebugUnitTestKotlin` 失败，报 `InlineImageLayoutTest.kt` 找不到 `allowFullPage` / `fullPageImageOffsets` / `pageShowsOnlyImages`。原因不是源码缺失（`BookPaginator.kt:1201/1602/1696/1718` 都有），而是增量编译拿旧主类输出对编译；单独跑 `:app:compileDebugKotlin` 重新编译主代码后，`InlineImageLayoutTest` 正常编译通过，随后 `--rerun-tasks` 全量测试 681/0/0/1。该文件属图片任务，本轮未改。

## 5. 改动文件

- `app/src/main/java/com/leo/bookself/model/Book.kt` — `progressText` 四态 + `<1%` + half-up 舍入 + KDoc
- `app/src/test/java/com/leo/bookself/model/BookProgressTextTest.kt`（新增）
- `docs/UI-DEV-NOTES.md` — 69 / 114 行尺寸，新增进度文案说明
- `docs/AGENT-ANDROID-CARD-P2-REPORT.md`（本报告）

未提交 git；未触碰 `ReaderScreen.kt`、`RecordSyncCoordinator.kt` 等 sync 在途文件与 iOS 仓库。
