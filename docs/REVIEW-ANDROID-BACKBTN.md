# 只读审查：Android 阅读页「链接跳转返回」按钮 左上角 → 左下角

- 审查日期：2026-12-10 19:4x（CST）
- 审查对象：`docs/AGENT-ANDROID-BACKBTN-REPORT.md`、`app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`（未提交工作区改动）、`app/src/test/java/com/leo/bookself/ui/screens/ReaderJumpBackControlTest.kt`、`docs/agent-backbtn/`（13 张截图 + 3 个 uiautomator dump）
- 约束：只读审查；未修改任何源码/测试/既有报告，未 git commit，未启停模拟器、未用 adb；只写本文件。工作区同时有其它代理在改 sync/图片分页相关文件，**本结论只覆盖返回钮相关代码与证据**。
- 参考对照：iOS `Bookself/Features/Reader/ReaderView.swift:2336-2345`（左槽位单按钮、`jumpBackStack` 优先、同样的 label）与 `:1071-1082`（目录/标注/书签共用 `jumpToPageIndex`）。

---

## 结论

**通过。未发现 P0，也未发现 P1。**

四个核心验收点都有代码 + 实测双重证据：

1. **左上角确实不再有链接返回钮**：页眉 Row 现在只有 `关闭` + `Spacer(weight=1)` + `书签`（`ReaderScreen.kt:1603-1638`），整个文件里 `ArrowBack` 只剩页脚一处（`:1443`），`"返回上一处"` 字符串只余一条 KDoc。dump 01/02/03 的 y<400 区域只有 `关闭 [64,181][127,244]` 与 `书签 [954,181][1017,244]`，截图 01/02/03/04/10/11 也一致。
2. **页脚左槽两态互斥且 `jumpBackStack` 优先**：`:1440-1462` 用 `Box(Modifier.size(footerButtonSize))` 里的 `when (footerLeadingAction(...))` 三态渲染，纯函数在 `:275-282`；跳转返回 `onClick = ::jumpBack`，撤销走原 `rewindToBatchStart`。截图 07（Undo）→ 08（跳转后只剩 Back）→ 09（返回后 Undo 恢复）完整走了一遍互斥切换。
3. **底部进度条/页码/更多没有位移**：dump 01/02/03 三种状态下 `阅读进度` 都是 `[205,2190][875,2316]`、`更多` 都是 `[939,2222][1002,2285]`；左槽固定 48dp，出现按钮也不改轨道宽度。页码节点 `[469,2225][612,2351]` ↔ `[478,2225][604,2351]`，同一纵向带，宽度差只来自数字位数。
4. **`chromeVisible` 行为未变**：页眉仍是 `AnimatedVisibility(visible = chromeVisible && page != null)`（`:1603`），页脚返回钮和原 Undo 一样常驻；截图 04 隐藏 chrome 后页眉全消失、左下返回钮仍在（与 iOS footer 行为一致）。

测试是真断言：`ReaderJumpBackControlTest` 5/5 通过（我重跑过），全量 `650 tests / 0 failures / 1 skipped`。但测试只锁纯函数，不锁 composable 接线，见 P2-3。

---

## P0

无。未发现崩溃、布局破坏、翻页/进度写入回归；改动不触碰 `planPageLanding`、`pageChangeCountsForRewind`、进度持久化路径。

---

## P1

无。

---

## P2

### P2-1 `jumpBackStack` 存的是裸页号，重排（字号/旋转/图片分页）后不重映射、不清空

- 位置：`ReaderScreen.kt:541`（`jumpBackStack` 状态）、`:695-699`（`jumpBack` 直接 `goToReadingPage(previous)`）、`:1064-1073`（重排只重算 `pageIndex`，不动栈）。
- 事实：改字号 / 旋转 / 图片就绪都会触发重排，`pages` 与 `pageIndex` 按「章节 key + 章内偏移」恢复（`:1065-1073`），但栈里旧排版的页号原样保留。此后点左下返回，会按**新排版**解释旧页号，落到任意页，并且 `goToReadingPage(..., UserJump)` 会把该页写进进度。
- 性质：这是既有缺陷（内部链接返回钮一直如此，iOS `jumpBackStack` 也没有清空逻辑），本次改动把触发面扩大到「每次目录跳转」。不是本次引入的回归，故列 P2；建议在 `pages` 替换处清空栈（或按 `ReaderAnchor` 重映射），iOS 同步修。
- 触发链：目录跳章 → 更多 → 主题与设定改字号 → 返回 → 点左下返回。

### P2-2 目录里的标注/笔记/书签行、搜索结果不记来路；压栈逻辑重复两份

- 位置：`ReaderScreen.kt:1979`、`:1999`、`:2024`（高亮/笔记/书签行直接 `goToReadingPage` 后关面板）、`:2085`（搜索结果）；对照 `:691`（`openInternalLink`）与 `:1949-1961`（目录章节行）。
- iOS 的 `jumpToPageIndex` 由目录/标注/书签共用（`ReaderView.swift:1071-1082`，注释明写「目录 / 标注 / 书签共用」），Android 只有章节行压栈。后果：
  - 从标注行跳转没有返回钮（栈空时）；
  - 若栈里已有更早的来路，点返回会跳过刚离开的那一页，回到更早的 origin，与按钮语义「回到跳转前」不符。
- 同时 `:691` 与 `:1954-1957` 是同一段 `lastOrNull() != pageIndex` 压栈逻辑的两份拷贝，建议提成一个 `pushJumpBack()`，避免漂移。

### P2-3 测试只测纯函数，`everyCombinationHasExactlyOneWinner` 里有一条恒真断言

- 位置：`ReaderJumpBackControlTest.kt:45-59`。
- 事实：`assertFalse(action == JumpBack && showRewind && !hasJumpBack)` 按 `footerLeadingAction` 的定义永远不可能为真（`!hasJumpBack && showRewind` 必返回 Rewind），是恒真断言；真正有效的是后面的 if/else 三连断言（与用例 1-4 重复）。
- 覆盖缺口：5 个用例只证明纯函数映射正确，**不证明 composable 真的用了它**。若以后有人在左槽同时渲染 Back+Undo、或把页眉返回钮加回来、或把 `jumpBackStack.isNotEmpty()` 换成别的条件，这 5 个测试仍全绿。没有断言「页眉不存在返回钮」的 UI/语义测试。
- 建议：保留纯函数用例，删/改写恒真那条；至少补一个 Compose semantic 测试（或截图回归清单）验证三态下 footer 节点集合与页眉节点集合。

### P2-4 无障碍 label 写「链接」，目录跳转也用它

- 位置：`ReaderScreen.kt:1444`，`"回到链接跳转前的位置"`；`ReaderCircle` 把它传给 `Icon(contentDescription)`（`:2318`）。
- 事实：dump 02 的节点 `content-desc="回到链接跳转前的位置"` 确实存在（`[79,2222][142,2285]`，外层可点 `[47,2190][173,2316]`），读屏可用。但目录章节跳转不是「链接」，label 与场景不符；iOS 用同一句（`ReaderView.swift:2340`），属跨端一致的措辞债。建议改成「回到跳转前的位置」，或按来源区分文案。

### P2-5 截图 01 的内容与报告叙述的「首次目录跳转」不一致；03/05、07/09 是字节相同的图

- `01-toc-jump-bottom-left-back.png` 实际是 **第三章 监禁 · 180 / 598**（页眉 `第三章 监禁 · 1/22`），不是报告表格里的「第一章 · 68 / 598」；`02` 才是回到 `第五章 · 230 / 598`。说明正式记录前还发生过一次未写入报告的目录跳转（第三章）。
- md5 复核：`03-toc-jump-chrome-visible.png` 与 `05-chrome-visible-again.png` 完全相同（`cf5d8f…`）；`07-rewind-only.png` 与 `09-back-to-rewind-state.png` 完全相同（`2b54bd…`）。像素级一致可以解释（隐藏再显示、跳转再返回后状态确实复原），但这两对不构成各自独立的证据；07/09 的差异只能靠时间戳与 08 的对照推断。
- `docs/agent-backbtn/dumps/` 只有 3 个状态（baseline / 目录跳转 / 返回），**隐藏 chrome 与「双态同时可用」两个状态没有 dump**，只有截图；「两态互斥」在真机上的强证据是 07→08→09 的序列，而不是一次直接观测。
- 结论：没有发现合成/伪造图（dump 与截图位置完全对得上），但证据映射有瑕疵，报告应补一句「首跳为第三章、正式流程为第二次跳转」。

### P2-6 报告的全量测试数字已过期（641 → 当前 650），与本次改动无关

- 报告：`641 tests / 0 failures / 0 errors / 1 skipped`，87 suites。
- 我 19:4x 重跑 `:app:testDebugUnitTest --rerun-tasks`：**BUILD SUCCESSFUL**，87 suites、**650 tests / 0 failures / 0 errors / 1 skipped**。suite 数相同而用例多 9 个，说明是其它代理在报告之后往既有 suite 里补了用例（工作区确有在途 sync/图片分页改动）。`ReaderJumpBackControlTest` 单独重跑 `5/5`。报告应注明数字是 19:0x 的快照。

### P2-7 沉浸模式下返回钮常驻，和旧页眉按钮的显隐语义不同

- 旧页眉返回钮随 `chromeVisible` 一起消失；现在左下返回钮与 Undo 一样常驻（`:1440` 不在 `AnimatedVisibility` 内，dump/截图 04 证实隐藏 chrome 后仍在）。这与 iOS footer 行为一致，报告也已披露，属于有意选择；但在「沉浸阅读」下会多出一个可点的返回钮，建议产品确认是否要跟 `chromeVisible` 联动。

---

## 逐项验收表

| 验收项 | 结论 | 证据 |
|---|---|---|
| 左上角无链接返回钮 | **通过** | `ReaderScreen.kt:1603-1638` 仅 `关闭`+`Spacer(weight=1)`+`书签`；`:1443` 是唯一 `ArrowBack` 使用；dump 01/02/03 的 y<400 节点只有 `关闭 [64,181][127,244]`、`书签 [954,181][1017,244]`；截图 03-header-2x 只有 X + 书签。 |
| 页脚左槽两态互斥 | **通过** | `:275-282` 纯函数；`:1440-1462` 单一 `when`；测试 1（两者都真→JumpBack）；08 跳转后只见 Back，09 返回后恢复 Undo（09 与 07 像素一致）。 |
| `jumpBackStack` 优先 `jumpBack()` | **通过** | `footerLeadingAction` 先判 `hasJumpBack`；`:1447` 绑定 `::jumpBack`；测试 1/3/5。 |
| 无跳转时显示 Undo、空槽位 | **通过** | 测试 2/4；07 的 Undo；dump 01 左槽无节点。 |
| 进度条/页码/「更多」未被挤动 | **通过** | dump 01/02/03：`阅读进度` 均 `[205,2190][875,2316]`，`更多` 均 `[939,2222][1002,2285]`；页码 `[469,2225][612,2351]` ↔ `[478,2225][604,2351]` 同一纵向带。 |
| 左右翻页命中区未被挤动 | **通过** | footer 是覆盖层且左槽固定 48dp；正文节点底 2144，footer 顶 2190，二者不重叠；出按钮前后进度轨道起点均为 205。 |
| `chromeVisible` 行为 | **通过** | 页眉仍是原 `AnimatedVisibility(chromeVisible && page != null)`（`:1603`）；截图 04 页眉消失、左下返回钮与进度条保留；与旧 Undo 一致。 |
| 无障碍 label | **通过（措辞 P2）** | `ReaderCircle` 的 `Icon(contentDescription = label)`；dump 02 `content-desc="回到链接跳转前的位置"`。见 P2-4。 |
| 目录跳转记录来路 | **通过** | `:1949-1961` 在 `goToReadingPage` 前压栈，且 `isPageVisibleOnScreen` 挡同屏目标；截图 01/10 跳转后有返回钮。标注/书签行未压栈见 P2-2。 |
| 测试真断言 | **部分通过（P2）** | 5 个 JUnit 真断言（assertEquals 枚举）我重跑 5/5；但只覆盖纯函数，含 1 条恒真断言。见 P2-3。 |
| 构建 | **通过** | 本次审查重跑 debug 单测编译通过（`compileDebugKotlin` UP-TO-DATE/成功）；报告称 `assembleDebug` 成功，未复核 APK 内容。 |
| 文件边界/未 commit | **通过** | `git log` HEAD 仍 `dcbf44c`（11:17），`ReaderScreen.kt` 为 M、测试/报告为 untracked；未触碰 iOS。 |
| 证据真实性 | **通过，映射有瑕** | dump 与截图的位置/文本逐条对得上，不是合成；01 的章节/页码与报告表格不符、两对截图字节相同，见 P2-5。 |

---

## 测试复核

- 环境：`JAVA_HOME=$(cat ~/.android-java-home-x64)`（JDK 21）、本机 Gradle Wrapper，未启模拟器、未用 adb。
- 定向：`./gradlew :app:testDebugUnitTest --tests "com.leo.bookself.ui.screens.ReaderJumpBackControlTest"` → **BUILD SUCCESSFUL**，XML `tests="5" failures="0" errors="0" skipped="0"`。
- 全量：`./gradlew :app:testDebugUnitTest --rerun-tasks` → **BUILD SUCCESSFUL in 31s**，87 suites、650 tests、0 failures、0 errors、1 skipped。
- 结论：报告「5/5 通过」为真；「641 tests」已过期（见 P2-6），当前树全绿。

---

## 虚假 / 不可复跑声明清单

- **未发现虚假测试声明**：`ReaderJumpBackControlTest` 确为 5 个可执行断言，我重跑 5/5；报告的全量数字是过期的快照，不是编造（P2-6）。
- **未发现伪造截图**：dump 02 的 `回到链接跳转前的位置` / `[79,2222][142,2285]`、进度 `[205,2190][875,2316]`、更多 `[939,2222][1002,2285]` 与报告表格逐项一致，截图内容也与 dump 同页（68/598、230/598）。
- **报告未提及的步骤**：截图 01 实为第三章 180/598，正式表格记录的是第二次（第一章 68/598）跳转（P2-5）。
- **报告未声明的风险**：重排后 `jumpBackStack` 旧页号不重映射（P2-1）；标注/书签行不记来路（P2-2）。
- **行号核对**：`:1440-1462`、`:1603-1638`、`:1949-1961`、`:2302-2321`、测试 `:14-59` 均与当前快照对应，未发现上一轮那种行号偏移（报告写的 `1436-1462`、`1948-1963`、`1587-1593` 为旧/近似行号，不影响定位）。

---

## 未覆盖 / 限制

- 未启模拟器、未用 adb：所有设备侧结论来自仓库里的 dump/截图复核（我另用视觉模型逐图核对），没有重新走一遍交互。
- 未验证「内部超链接」点击路径的设备表现（报告已声明）；代码上链接与目录共用 `jumpBackStack`，但标注/书签行不压栈（P2-2）。
- 未覆盖其它代理在途的 sync/图片分页改动；`ReaderScreen.kt` 的 diff 里包含图片行高与 reading-plan 同步的改动，与本审查无关。
- 未复核「641 tests」的历史时点，只能确认当前树 650/0/1。
- 未能在无 commit 的情况下证明截图所用 APK 与当前工作区逐字节一致；但截图/dump 中出现的新 label 与页脚行为只可能来自本次改动，行为层面可认为对应。
