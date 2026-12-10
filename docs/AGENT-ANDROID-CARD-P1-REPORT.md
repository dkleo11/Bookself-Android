# AGENT-ANDROID-CARD-P1 报告：首页继续阅读卡大字号标题压缩

- 日期：2026-12-10（CST）
- 范围：只修 `docs/REVIEW-ANDROID-IMAGE-PERCENT.md` 的 **P1-1**（首页卡片在大字号下标题被压成一行）
- 结论：已修。卡片高度改由 `LocalDensity.fontScale` 驱动，默认 1.0 高度不变（249×92 / 280×96），1.3 时标题恢复两行，2.0 时作者行、进度行与「图书 · N%」均完整；横屏、平板 280dp 宽均通过 uiautomator bounds + 像素墨迹带复核。
- 文件边界：只改 `app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt` 与新增 JVM 单测；未改 iOS、未动在同步的 repository/sync 文件、未 git commit。

## 1. 根因

百分比修复把卡片从 80/84dp 抬到 92/96dp，但高度仍是**固定 dp**，而卡片内三行文字都是 **sp**：

| 行 | 字号/行高 | 1.0 实测高 | 1.3 预期高 | 2.0 预期高 |
|---|---|---|---|---|
| 标题 2 行 | 15sp / 17sp | 38.9dp | 50.6dp | 77.8dp |
| 作者 1 行 | 13sp / 15sp | 19.0dp | 24.7dp | 38.0dp |
| 进度 1 行 | 12sp / 14sp | 17.1dp | 22.2dp | 34.2dp |
| 行距 2×1dp | — | 2dp | 2dp | 2dp |
| **合计** | | **77.0dp** | **≈100dp** | **≈152dp** |

卡片内容区只有 80dp（平板 84dp），1.3 时文字块已约 100dp，标题的 `weight(1f, fill = false)` 只剩约 40dp，被压成 1 行；2.0 时约 152dp，标题连一行都放不下。百分比行没被裁，是标题替它让的位。

## 2. 修法

高度不再写死，改为**实测文字块 × fontScale + 固定内边距 + 原有 3dp 余量**：

`app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt`

- `:325-332`：常量
  - `CardVerticalPaddingDp = 12f`（6dp 上 + 6dp 下内边距）
  - `CardTextBlockBaseDp = 77f`（上表 1.0 实测合计）
  - `CardTextSlackDp = 3f`（原 92dp 卡内容区 80dp − 文字 77dp 的既有余量）
- `:334-351`：纯函数 `continueReadingCardHeightDp(isWide, fontScale)`

  ```kotlin
  val base = if (isWide) 96f else 92f
  val scale = if (fontScale.isFinite() && fontScale > 1f) fontScale else 1f
  val scaledTextDp = CardTextBlockBaseDp * scale + CardTextSlackDp
  return maxOf(base, CardVerticalPaddingDp + scaledTextDp)
  ```

- `:369-371`：用 `LocalDensity.current.fontScale` 取当前系统字号，`.dp` 后作为卡片高度。
- `:360`：宽度仍 `249dp / 280dp`，与其它卡片横向对齐不变。
- `:409`：标题仍保留 `weight(1f, fill = false)`，只作为极端字号（>3.0 等）下保护「图书 · N%」的最后一道闸；正常 1.0/1.3/2.0 由高度直接保证两行。
- `:79-81` KDoc 与 `:406-408` 注释同步改写，避免文档继续声称“固定 92/96dp”。

各档计算结果：

| fontScale | 手机高 | 内容区 | 需要文字块 | 平板高 |
|---|---|---|---|---|
| 1.0 | 92dp（不变） | 80dp | 77dp | 96dp（不变） |
| 1.3 | 115.1dp | 103.1dp | 100.1dp | 115.1dp |
| 2.0 | 169dp | 157dp | 154dp | 169dp |

> 平板 1.3 起与手机同高，因为此时文字块（≈100dp）已高于平板基础高 96dp；宽度仍 280dp。

**为什么不用 `wrapContentHeight()` / 只给 `heightIn(min)`**：同一 LazyRow 里 1 行标题与 2 行标题的卡片会各自 wrap 成不同高度，破坏“同一行卡片同高”。按 fontScale 算出的统一高度对同一字号下所有卡片都相同，行内对齐由构造保证。

## 3. 验证

### 3.1 构建与测试

```bash
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
cd /Users/leo/Desktop/Bookself-Android
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

- 结果：`BUILD SUCCESSFUL in 1m 4s`，`41 actionable tasks: 41 executed`，exit code 0。
- XML 解析：`app/build/test-results/testDebugUnitTest/*.xml` 共 **83 个文件、603 tests、0 failures、0 errors、1 skipped**。
- 新增 `ContinueReadingCardHeightTest`：**5 tests、0 failures、0 errors**（`app/src/test/java/com/leo/bookself/ui/screens/ContinueReadingCardHeightTest.kt`）。
  - 锁 1.0 保持 92/96dp；
  - 锁 1.0/1.3/2.0 内容区 ≥ 77×fontScale；
  - 锁 1.3 = 115.1dp、2.0 = 169dp 且单调增；
  - 锁同一 fontScale 下重复取高一致（行内同高）；
  - 锁 fontScale < 1.0 / NaN / ∞ 不缩小卡片。
- 红绿验证：把生产函数临时改回 `return base`（固定高度）后，定向跑该测试类为 **5 tests、2 failures**：
  - `heightGrowsWithFontScale`：`expected:<115.1> but was:<92.0>`
  - `contentAreaFitsTwoLineTitleAtEverySupportedScale`：`fontScale 1.3: content 80.0dp must fit 100.1dp text block`
  - 恢复修复后重跑全量：603/0/0/1，绿。

### 3.2 装机截图（font_scale 三档 + 横屏 + 平板）

设备：模拟器 `bookself35`（Pixel 6，1080×2400，density 420，1dp=2.625px），保持运行未 kill；每档 `settings put system font_scale` 后 force-stop/start 重启 App。截图目录 `docs/agent-card-p1/`，对应的 uiautomator dump 存在 `docs/agent-card-p1/dumps/`。

| # | 场景 | 截图 | 卡片实测 | 标题实测 | 标题行数 | 作者 | 进度行 |
|---|---|---|---|---|---|---|---|
| 01 | 1.0 竖屏首页 | `01-fontscale-1.0-home.png` | 654×242px = 249.1×92.2dp（与修复前 92dp 完全一致） | 414×102px = 157.7×38.9dp | 2 | 50px = 19.0dp | 135×45px `图书 · 58%` / `图书 · 1%` |
| 02 | 1.0 长标题卡 | `02-fontscale-1.0-longtitle.png` | 654×242px = 249.1×92.2dp | 414×102px = 157.7×38.9dp | 2 | 50px = 19.0dp | 135×45px，完整 |
| 03 | 1.3 竖屏首页 | `03-fontscale-1.3-home.png` | 654×302px = 249.1×115.0dp | 414×134px = 157.7×51.0dp | 2 | 65px = 24.8dp | 196×58px `图书 · 58%`，完整 |
| 04 | 1.3 长标题卡 | `04-fontscale-1.3-longtitle.png` | 654×302px = 249.1×115.0dp | 414×134px = 157.7×51.0dp | 2 | 65px = 24.8dp | 172×58px `图书 · 1%`，完整 |
| 05 | 2.0 竖屏首页 | `05-fontscale-2.0-home.png` | 654×444px = 249.1×169.1dp | 414×182px = 157.7×69.3dp | 2 | 94px = 35.8dp | 310×92px `图书 · 58%`，完整 |
| 06 | 2.0 长标题卡 | `06-fontscale-2.0-longtitle.png` | 654×444px = 249.1×169.1dp | 414×182px = 157.7×69.3dp | 2 | 94px = 35.8dp | 272×92px `图书 · 1%`，完整 |
| 07 | 2.0 横屏长标题 | `07-fontscale-2.0-landscape.png` | 654×444px = 249.1×169.1dp | 414×179px | 2 | 94px = 35.8dp | 272×92px，完整；卡片底 469px，进度底 434px |
| 08 | 2.0 平板 280dp | `08-fontscale-2.0-tablet-280dp.png` | 735×444px = **280.0×169.1dp** | 495×182px | 2 | 94px = 35.8dp | 272×92px，完整 |

- 平板档用 `wm size 1600×2560`（density 420 → smallestScreenWidthDp≈609）临时模拟，验完已 `wm size reset`，设备恢复 1080×2400；不是物理平板。
- 平板截图里左侧加缪卡与右侧伦敦卡 `top=723`、`height=444px`，两卡同高，证明同一 LazyRow 对齐。
- 横屏 2.0：卡片 y=25–469，进度行底 434 < 内容区底 453.25，未溢出。

### 3.3 像素墨迹带（不是只看 accessibility bounds）

对截图按行扫描非白/深色像素（阈值 L<160，行内 ≥3 px 记为墨迹），确认标题第二行与进度行真的画出来了：

| 截图 | 标题墨迹带（px） | 作者 | 进度 | 卡片内容区底 / 进度墨迹底 |
|---|---|---|---|---|
| 04（1.3 长标题） | 643–692、703–751（两条，间距 10px） | 779–821 | 845–883 | 895.25 / 883 |
| 06（2.0 长标题） | 769–836、851–918（两条，间距 14px） | 953–1014 | 1051–1109 | 1142.25 / 1109 |
| 07（2.0 横屏） | 80–147、162–229 | 264–325 | 362–420 | 453.25 / 420 |
| 08（2.0 平板） | 778–845、859–927 | 962–1023 | 1060–1118 | 1151.25 / 1118 |

进度行墨迹横向宽度：1.3 为 167px（节点 172px）、2.0 为 263px（节点 272px）、平板 263px，均等于该档完整字符串宽度，不是省略号截断。

## 4. 限制

- 仅在模拟器 `bookself35`（Pixel 6，Android 15）验收；平板档是 `wm size` 覆盖，不是物理平板；未测折叠屏/分屏。
- `font_scale` 用系统 `settings put system font_scale 1.0/1.3/2.0` + 重启 App；Android 14+ 的 per-app 字号界面路径未单独点测，但 App 消费的是 `LocalDensity.fontScale`，与该设置的合成结果同源。
- 本机视觉 OCR 额度返回 429，未用 OCR 读图；证据为 uiautomator 文本节点 bounds + 截图像素墨迹带，两者相互核对。截图本身可人工复核。
- 只修继续阅读卡；`待读/已读完` 封面卡（`HomeShelfTile`）在 2.0 下同样可能被压，但不在 P1-1 范围，未改。
- 标题仍 `maxLines = 2`，超长标题在 2 行后按设计省略；2.0 下也保持 2 行可读，不新增行数。
- >3.0 的极端 fontScale 未截图；公式线性外推，且 `weight(1f, fill=false)` 仍保留为进度行兜底。
- 未 git commit；未改 iOS；未触碰 `MainActivity`、`LibraryRepository`、`RecordSyncCoordinator`、`LocalRecordStore`、`ReadingTimeSync`、`SettingsScreen`、`LibrarySync` 等在途 sync 文件。

## 5. 文件变更

- `app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt`
  - 新增 import `androidx.compose.ui.platform.LocalDensity`（`:53`）
  - 新增常量与 `continueReadingCardHeightDp`（`:325-351`）
  - `ContinueReadingCard` 改用 fontScale 高度（`:369-371`），注释/KDoc 同步（`:79-81`、`:406-408`）
- `app/src/test/java/com/leo/bookself/ui/screens/ContinueReadingCardHeightTest.kt`（新增，5 个 JVM 纯函数测试）
- `docs/agent-card-p1/01..08-*.png`（8 张截图）
- `docs/agent-card-p1/dumps/ui-*.xml`（8 份 uiautomator dump）
