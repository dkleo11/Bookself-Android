# Android 阅读页「跳转返回」按钮：左上角 → 左下角统一报告

日期：2026-12-10 · 设备：模拟器 `bookself35`（Pixel 6 / Android 15，1080×2400，density 420，竖屏；只复用未 kill）
构建：`export JAVA_HOME=$(cat ~/.android-java-home-x64); export ANDROID_HOME=$HOME/Library/Android/sdk; ./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` → BUILD SUCCESSFUL in 47s
APK：`app/build/outputs/apk/debug/app-debug.apk`，`adb install -r` 覆盖安装（保留应用数据），未 commit。

## 1. 改动

只改 `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`，新增一个测试文件。

- **删除页眉左上角跳转返回钮**（原 1587–1593 行）：页眉 Row 现在只有 `关闭` + 权重 Spacer + `书签`，
  不再有 `jumpBackStack.isNotEmpty()` 时插入的 `ArrowBack` 和 `Spacer(8.dp)`。
  `ArrowBack` import 保留，因为页脚新按钮继续使用。
- **页脚左槽位统一为回退入口**（1436–1462 行）：固定 48dp `Box` 内按
  `footerLeadingAction(jumpBackStack.isNotEmpty(), showRewind)` 三态渲染：
  - `JumpBack` → `ArrowBack`，label「回到链接跳转前的位置」，`onClick = ::jumpBack`；
  - `Rewind` → 原有 `Undo`（「回到快速翻页前」/「回到拖动前的位置」），行为不变；
  - `None` → 空槽位。
  跳转返回优先于快速翻页撤销，两态互斥，同一槽位不会同时出现两个按钮；槽位尺寸固定，
  进度条、页码与右侧「更多」的布局和命中区不变。
- **目录跳转也记录来路**（1948–1963 行）：目录章节行点击在 `goToReadingPage` 前把当前页压入
  `jumpBackStack`（目标在本屏可见时不压栈，避免无位移也出现返回钮）。内部链接原本就走同一
  `jumpBackStack` 路径，因此链接/目录两种跳转共用左下角返回钮。
- **测试**：`app/src/test/java/com/leo/bookself/ui/screens/ReaderJumpBackControlTest.kt`，
  5 个纯函数用例覆盖跳转返回、撤销、空槽位、跳转优先与穷举互斥。

`chromeVisible` 的门控逻辑未改：页眉仍由原来的 `AnimatedVisibility(chromeVisible && page != null)` 控制；
页脚左槽位与原有 `Undo` 一样属于常驻页脚，不随页眉隐藏。

## 2. 构建与单测

- `:app:assembleDebug :app:testDebugUnitTest --rerun-tasks`：**BUILD SUCCESSFUL**。
- 单测：**641 tests / 0 failures / 0 errors / 1 skipped**（87 个 suite）；新增
  `ReaderJumpBackControlTest` 5/5 通过。

## 3. 模拟器验收（uiautomator bounds + 截图）

流程：书库 → 伦敦蒙难记 → 继续阅读（第 230/598 页）→ 更多 → 目录 → 第一章 革命事由。

| 状态 | 页面 | 左下角节点 | 页眉节点 |
| --- | --- | --- | --- |
| 跳转前 baseline | 第五章 · 230 / 598 | 无（空槽位） | `关闭` [64,181][127,244]、`书签` [954,181][1017,244] |
| 目录跳转后 | 第一章 · 68 / 598 | `回到链接跳转前的位置` **[79,2222][142,2285]** | 仅 `关闭`、`书签`，**无任何左上返回钮** |
| 点左下返回后 | 第五章 · 230 / 598 | 无（按钮消失） | 仅 `关闭`、`书签` |

三种状态下进度条节点完全一致：`阅读进度` [205,2190][875,2316]；`更多` [939,2222][1002,2285]；
页码行同一纵向带（`230 / 598` [469,2225][612,2351]，`68 / 598` [478,2225][604,2351]，
宽度差仅来自数字本身居中）。即进度条/页码/右侧按钮的布局与命中区未移动。

### 互斥与 chromeVisible

- 连续 12 次快速横滑后，左槽位出现 `回到快速翻页前`（Undo，原行为保留）；
  此时再从目录跳到第一章，dump 中只剩 `回到链接跳转前的位置`，**没有** `回到快速翻页前`；
  点左下返回后又只剩 `回到快速翻页前`。两态互斥已在真机 UI 上验证。
- 点正文中央隐藏 chrome：页眉 `关闭`/`书签`/`更多` 全部消失，左下返回钮与进度条保留
  （与原有 Undo 的页脚常驻行为一致）；再点一次页眉恢复。页眉显隐行为未变。

诚实说明：本轮 UI 验收覆盖目录跳转（任务指定流程）；内部超链接与目录共用同一
`jumpBackStack`，未在模拟器上单独点中一个超链接。视觉 OCR 额度返回 429，截图保留供人工复核，
上述位置结论均来自 `uiautomator dump` 的语义节点与 bounds。

## 4. 证据文件

截图（`docs/agent-backbtn/`）：

| 文件 | 内容 |
| --- | --- |
| `01-toc-jump-bottom-left-back.png` | 首次目录跳转后，左下返回钮 |
| `02-after-jump-back.png` | 点击返回后回到原页，按钮消失 |
| `03-toc-jump-chrome-visible.png` | 第二次目录跳转（第一章），整屏 |
| `03-header-2x.png` / `03-footer-2x.png` | 页眉 / 页脚 2 倍放大 |
| `04-chrome-hidden.png` | 隐藏 chrome：页眉消失，左下返回钮仍在 |
| `05-chrome-visible-again.png` | chrome 恢复 |
| `06-after-second-jump-back.png` | 第二次返回原页 |
| `07-rewind-only.png` | 12 次快翻后仅 Undo |
| `08-jumpback-beats-rewind.png` | 撤销可用的同时目录跳转：只显示返回 |
| `09-back-to-rewind-state.png` | 返回后 Undo 恢复 |
| `10-final-toc-jump.png` / `11-final-after-return.png` | 最终干净复跑：跳转 / 返回 |

uiautomator dump（`docs/agent-backbtn/dumps/`）：

- `01-reader-baseline-no-back.xml`（content-desc：书签/关闭/更多/阅读进度）
- `02-toc-jump-back-bottom-left.xml`（多出「回到链接跳转前的位置」，无「返回上一处」）
- `03-after-jumpback-returned.xml`（恢复 baseline）

## 5. 边界

- 源码只改 `ReaderScreen.kt`；新增测试 `ReaderJumpBackControlTest.kt`；新增本报告与 `docs/agent-backbtn/` 证据。
- 未改 iOS，未 `git commit`；仓库中其它文件的既有改动（其它任务遗留）未触碰。
