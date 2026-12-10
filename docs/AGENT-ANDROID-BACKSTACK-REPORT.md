# Android 返回栈：来路改存 locator + 标注/搜索记来路

- 日期：2026-12-10 22:4x（CST）
- 范围：`docs/REVIEW-ANDROID-BACKBTN.md` 的 **P2-1**（`jumpBackStack` 存裸页号，重排后不重映射）与 **P2-2**（标注/笔记/书签/搜索结果不记来路；压栈逻辑重复两份）。
- 未改动：sync 相关文件、iOS 工程；未 `git commit`。
- 工作区状态：`ReaderScreen.kt`、`ReaderSession.kt` 为 M（含其它代理在途改动），本报告只描述返回栈相关 diff。

---

## 改动

### 1) 栈元素改存 locator（P2-1）

`app/src/main/java/com/leo/bookself/ui/screens/ReaderSession.kt`（纯逻辑，JVM 可测）：

- `JumpBackMark(pageIndex, locator)`：来路 = 压栈时的页号 + 该页页首 locator（`ep:<章节 key>:<章内偏移>:0:<片段>`）。无章节 key（示例文本 / 老解析器）时 `locator == null`，页号兜底。
- `jumpBackMarkFor(pageIndex, page, locator)`：构造来路；`page == null` 或 locator 空时只留页号。
- `pushJumpBackMark(stack, mark)`：栈顶是同一段文字（locator 相等；退化时页号相等）就不重复压。
- `resolveJumpBackPage(mark, chapters, anchors, pageCount)`：**返回时**按 locator 在当前排版重解析（`pageForRecordLocator` → 章节 key + 章内偏移 + 片段校验）；解析不出才用压栈页号并夹进范围；无页返回 null。
- `remapJumpBackStack(stack, previousPages, newPages, chapters)`：**重排时**整条栈跟着挪——有 locator 的重解析，没有的按旧页「章节 key + 章内起点」走 `restoreAfterRepagination` 同口径，最后夹进新页范围。
- 本次补齐了这两个文件缺的 `ParsedChapter` / `ReaderPage` import（前序中断的改动没编译过）。

`app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`：

- `jumpBackStack` 类型 `List<Int>` → `List<JumpBackMark>`（`:541`）。
- 新增唯一压栈入口 `pushJumpBack(target, spread)`（`:677-693`）：同屏可见（双页右页算同屏）不压；其余统一 `pushJumpBackMark`。
- `openInternalLink` 改为调 `pushJumpBack`；`jumpBack()` 改为 `resolveJumpBackPage(...)` 后落页（`:695-710`）。
- 重排分支（`:1083-1087`）在 `pages = result.pages` 后立即 `remapJumpBackStack(...)`，与 `restoreAfterRepagination` 同帧完成。
- 页脚左槽 `footerLeadingAction(jumpBackStack.isNotEmpty(), showRewind)` 不变，`jumpBackStack` 语义仍是「有来路」。

### 2) 标注 / 笔记 / 书签 / 搜索记来路（P2-2）

| 入口 | 位置（当前行号） | 改动 |
|---|---|---|
| 目录章节行 | `:1975` | 原内联压栈 → `pushJumpBack(start, spreadLayout)` |
| 高亮行 | `:1997` | 新增 `pushJumpBack(it, spreadLayout)` 后再跳 |
| 笔记行 | `:2017` | 同上 |
| 书签行 | `:2042` | 同上 |
| 搜索结果行 | `:2104` | 新增 `pushJumpBack(globalIndex, spreadLayout)` 后再跳 |

### 3) 压栈逻辑去重

原来 `:691`（内链）与 `:1954-1961`（目录）各写一份 `lastOrNull() != pageIndex`，现只剩 `pushJumpBack` 一处；判重也从「页号」升级为「locator 优先」。

---

## 验证

### JVM 单测（新增）

`app/src/test/java/com/leo/bookself/ui/screens/ReaderJumpBackStackTest.kt`，11 个真断言，覆盖：

- 压栈带上页首 locator；无章节 key 时只留页号；
- 栈顶同段文字不重复压（重排后页号变了也不压）；
- 同排版解析回原页；
- **改字号后按 locator 落到新排版页**（旧页 1 → 新页 2），而不是旧页号；
- locator 不可用 → 页号兜底并夹取；无页 → null；
- `remapJumpBackStack` 保留 locator 并把无 locator 的条目挪到新页；新排版无页时清空。

```
./gradlew :app:testDebugUnitTest --rerun-tasks
→ BUILD SUCCESSFUL，89 suites / 681 tests / 0 failures / 0 errors / 1 skipped
ReaderJumpBackStackTest：tests=11 failures=0 errors=0 skipped=0
```

构建：`./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks` → **BUILD SUCCESSFUL**（APK 22:05:35 打包，22:10 装机 `adb install -r` 成功）。

### 装机实测（emulator-5554 / bookself35，复用未 kill）

测试机：`com.leo.bookself` debug APK。截图见 `docs/agent-backstack/`（本地 OCR 逐图核对页眉章节与页码）。

**A. 目录跳转 → 左下返回 → 回原页（合成验收书，88 页）**

| 步骤 | 证据 | 读数 |
|---|---|---|
| 基线 | `01-synthetic-book-ch3-p32-of-88.png` | 第3章 · 10/11，32/88，页脚左槽空 |
| 目录跳第1章 | `02-toc-jump-ch1-p1-of-88-back-button.png` | 第1章 · 1/11，1/88，**左槽出现返回钮** `(47,2190)-(173,2316)` |
| 点返回 | `03-back-returned-ch3-p32-of-88.png` | 第3章 · 10/11，**32/88**，左槽返回钮消失（栈已空） |
| 目录跳第8章 | `04-toc-jump-ch8-p78-of-88.png` | 第8章 · 1/11，78/88 |

**B. 改字号后返回仍在原文字附近（伦敦蒙难记，真实 EPUB）** ← P2-1 核心

| 步骤 | 证据 | 读数 |
|---|---|---|
| 跳转前（来路） | `05-origin-ch4-p202-of-598.png` | 第四章 · 1/28，**202/598** |
| 目录跳第五章 | `06-jump-ch5-p230-of-598-back-button.png` | 第五章 · 1/34，230/598，**左槽返回钮出现** |
| 改字号 20→22 sp | `07-font-sheet-20sp.png` / `08-font-sheet-22sp.png` | 面板显示「字号 20 sp」→「字号 22 sp」 |
| 重排完成 | `09-after-reflow-ch5-p278-of-733.png` | 第五章 · 1/41，**278/733**（总页数 598→733），返回钮仍在 |
| 点返回 | `10-back-after-font-change-ch4-p244-of-733.png` | **第四章 · 1/34，244/733** —— 按 locator 落在新排版的同一段文字；旧页号 202 属于旧排版，未被直接采用；返回钮消失 |

如果栈里还是裸页号，这一步会落到新排版的 202/733（约第三章），而不是第四章开头。

**C. 标注行 / 搜索结果记来路（P2-2）**

| 步骤 | 证据 | 读数 |
|---|---|---|
| 目录 → 高亮 → 第 1 条 | `11-highlight-jump-back-button.png` | 第一章 · 2/86，84/733，**左槽返回钮出现** |
| 点返回 | `12-back-from-highlight-copyright-page.png` | 版权页 · 1/2（跳转前位置） |
| 更多 → 搜索书籍 → "London" → 第 1 条 | `13-search-jump-back-button.png` | 译者前言 · 47/66，61/733，**左槽返回钮出现** |
| 点返回 | `14-back-from-search-copyright-page.png` | 版权页 · 1/2 |

同一槽位互斥（返回 vs 撤销）与页眉无返回钮的行为未变（沿用前一份审查的结论与截图）。

### 设备侧遗留

- 测试结束时把该书的阅读字号留在了 **22 sp**（`主题与设定` 面板可改回 20 sp）；这是本次测试唯一改动的设备设置。
- 模拟器全程与其他代理共享，实测按新规则用 `/tmp/bookself-android-emu.lock`（原子 `mkdir`）串行化，未 kill / 未 shutdown / 未 uninstall。

---

## 已知取舍

- 栈仍然只在内存里（`remember`），离开阅读页即清空——与 iOS 行为一致，本次不改。
- `resolveJumpBackPage` 在 locator 解析失败时用「压栈时的页号」兜底；若此时排版已变，兜底页号可能偏，但只在章节 key 缺失/片段校验失败时发生（示例文本、极旧解析结果）。
- `remapJumpBackStack` 会遍历整条栈；栈深度实际很小（每本书几次跳转），开销可忽略。
