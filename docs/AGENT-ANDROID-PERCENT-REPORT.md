# Android 首页「继续阅读」卡片进度行被裁 — 复现与修复报告

日期：2026-12-10 · 设备：模拟器 `bookself35`（1080×2400，density 420，fontScale 1.0，竖屏）
构建：`./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` → BUILD SUCCESSFUL

## 1. 复现

模拟器上继续阅读第一张卡是第一本标题占两行的书：

> 伦敦蒙难记：我被伦敦中国公使馆拘押和释放的经历 (全面还原孙中山在伦敦被绑架的细节) · 38%

修复前截图：`docs/agent-percent/01-before-portrait-2line-38-clipped.png`（整屏）
卡片 2 倍放大：`docs/agent-percent/08-before-card-2x.png`

修复后截图：

| 场景 | 文件 |
| --- | --- |
| 竖屏 · 两行标题 · 38% | `docs/agent-percent/02-after-portrait-2line-38.png` |
| 竖屏 · 两行标题 · 100% | `docs/agent-percent/03-after-portrait-2line-100.png` |
| 横屏 · 两行标题 · 38% | `docs/agent-percent/04-after-landscape-2line-38.png` |
| 横屏 · 两行标题 · 100% | `docs/agent-percent/05-after-landscape-2line-100.png` |
| 平板档 280×96 · 100% | `docs/agent-percent/06-after-tablet-280x96-100.png` |
| 字号 1.3 · 38%（附加） | `docs/agent-percent/07-after-fontscale-1.3-38.png` |
| 修复后卡片 2 倍放大 | `docs/agent-percent/09-after-card-2x.png`、`10-after-card-100-2x.png` |

## 2. 量出来的裁法：垂直截断，不是 ellipsis，也不是菜单遮挡

修复前（`uiautomator dump` bounds + 截图像素扫描，单位 px，density 2.625 → 1dp = 2.625px）：

- 卡片：`[84,577][738,787]` = 654×210px = 249×80dp；Row 内边距 6dp → 内容区底部 y=771。
- 标题：`[245,593][659,695]`，2 行完整（102px = 38.9dp）。
- 作者：「家庭服务器」`[245,698][422,748]`，50px = 19.0dp。
- 进度行：「图书 · 38%」`[245,751][399,771]`，节点只剩 20px 高；像素扫描里字形墨迹只有
  `y=760–770` 共 11px，而同一张卡上 12sp 中文行正常墨迹高 30px（如作者行 32px）——
  **字形被从下往上切掉约 2/3，只剩上半截**。

排除另外两种猜测：

- **不是水平 ellipsis**：进度文本墨迹宽 154px（58.7dp），可用文本宽
  249−24(内边距)−37(封面)−12(间距)−18(右侧留白) = 158dp = 414px，横向远没占满，
  也没有省略号；被裁的是高度。
- **不是右上 overflow 菜单遮挡**：菜单点击区 `[639,551][765,677]`，进度行在 y=751–771，
  两者纵向不重叠；菜单在卡片右上，进度行在卡片底部。

## 3. 根因

卡片高度 80dp（平板 84dp）是照 iOS 点值抄来的；iOS 用 SF 字体时「标题 2 行 + 作者 +
进度」在 80pt 卡片减去 12pt 内边距后的 68pt 里放得下。Android 上中文字体（Noto Sans CJK）
的行盒是字号的约 1.4 倍，三段实测需要：

```
标题 2 行 38.9dp + 作者 19.0dp + 进度 17.1dp + 行距 2×1dp = 77.0dp
```

而卡片只给文字列 80−12 = **68dp**，差 9dp。`Column` 没有任何高度预算/弹性，三段按声明
高度依次排下去，第三段被排到父级内容区之外，最后由父级裁剪——所以是硬裁（clip），
不是 ellipsis，也不会自己让位。只要标题占两行，进度行就必然被裁；标题只有一行时
（如「酒徒」）三段合计约 60dp，才碰巧不触发。

## 4. 修复

`app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt`

- `ContinueReadingCard`（324 行起）
  - 330 行：宽度保持 `249dp / 280dp` 两档不变（与其它卡片横向对齐）。
  - 337 行：卡片高度按文字列真实所需给足：竖屏 `92dp`（内容区 80dp，装下 77dp 文字块、
    留 3dp 余量）、平板 `96dp`。注释写明了 80dp 是 iOS 点值、Android 中文字体行盒更高的
    原因（331–336 行）。
  - 370–373 行：标题加 `Modifier.weight(1f, fill = false)`。`Column` 先量作者行和进度行，
    标题只吃剩下的高度：以后卡片再变矮、系统字号再放大，被压缩的是标题（最多 2 行），
    「图书 · N%」在结构上不可能再被挤出卡片。
  - 381–392 行：作者行、进度行保持原字号/行高/单行 ellipsis 不变。

没有改 `services/ReaderScreen`（未回退另一任务的改动），没有改 iOS，没有 git commit。

### 试过但否掉的方案

- `includeFontPadding = false`：中文字体的自然行盒（15sp ≈ 21.7dp）反而比声明的
  `lineHeight = 17sp` 大，两行标题从 38.9dp 涨到 43dp，更放不下（实测标题掉成 1 行）。
- 只加 `weight`、高度仍 80dp：进度行能保住，但两行标题被压成 1 行——等于用标题残缺
  换进度可见，不是修好。
- 加宽卡片：与「保持 249/280 与其它卡片对齐」冲突，且横向本来就没溢出。

## 5. 验证结果（模拟器截图 + uiautomator bounds）

| 场景 | 卡片尺寸 | 进度行 bounds | 完整可见 |
| --- | --- | --- | --- |
| 竖屏 1080×2400 · 两行标题 · 38% | 249×92dp `[84,577][738,819]` | `[245,755][399,800]` 45px=17.1dp | ✅ 墨迹 764–793（30px 全高） |
| 竖屏 · 两行标题 · 100% | 249×92dp | `[245,755][417,800]` 45px | ✅ 宽 172px，无省略号 |
| 横屏 2400×1080 · 38% | 249×92dp `[84,512][738,754]` | `[245,690][399,735]` 45px | ✅ 墨迹 699–728（30px） |
| 横屏 · 100% | 249×92dp | `[245,690][417,735]` 45px | ✅ |
| 平板档（wm size 1600×2560 → sw=609dp）· 100% | 280×96dp `[105,512][840,764]` | `[266,695][438,740]` 45px | ✅ |
| 字号 1.3 · 38%（附加） | 249×92dp `[84,609][738,851]` | `[245,774][832]` 58px | ✅ 底 832 < 内容区底 835 |

100% 用例的做法：临时把 `files/library.json` 里「伦敦蒙难记」的 `progress` 改成 1.0
（`isFinished` 保持 false，仍是继续阅读），截图后已恢复原文件（38%）。横竖屏用
`settings put system user_rotation` 切换后已复位 `0`；平板档 `wm size` 已 `reset`；
font_scale 已复位 1.0；模拟器保持运行。

## 6. 构建与测试

```
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
BUILD SUCCESSFUL in 49s
41 actionable tasks: 41 executed
```

解析 `app/build/test-results/testDebugUnitTest/*.xml`：81 个文件、**593 tests，0 failures，
0 errors，1 skipped**。

## 7. 变更文件

- `app/src/main/java/com/leo/bookself/ui/screens/HomeScreen.kt`：卡片高度 80/84 → 92/96dp
  （331–337 行）、标题 `weight(1f, fill = false)`（370–373 行）、顶部度量注释同步（78–79 行）。
- `docs/AGENT-ANDROID-PERCENT-REPORT.md`（本文件）与 `docs/agent-percent/*` 截图。

未改 `model/Book.kt`（`progressText` 的 0%/38%/100% 输出经 UI 验证本来就正确）。
`docs/UI-DEV-NOTES.md` 里仍写着「249×80 卡片（平板 280×84）」，本次按文件边界没有改它，
需要的话由文档维护任务同步成 249×92 / 280×96。
未改 `ReaderScreen.kt` / `BookPaginator.kt`（工作区里那两处是其它任务的在途改动），
未改 iOS，未 commit。