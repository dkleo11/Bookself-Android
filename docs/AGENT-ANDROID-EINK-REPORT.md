# Android E-Ink 分页提速报告

分支：`fix/android-eink-pagination`（worktree `/Users/leo/Desktop/.bookself-wt/android-eink`，基线 `c7eec5e`）
提交：`perf(pagination): eink 排版提速`
改动文件：`services/BookPaginator.kt`、新增 `app/src/test/.../ChapterParallelPaginationTest.kt`、本报告。

## 1. 结论

| 指标（《伦敦蒙难记》637 页，E-Ink 开，22sp，版心 784×1876） | 改造前 | 改造后 |
|---|---|---|
| 冷缓存首次分页（`BookPaginator.paginate` 现算，6 次中位） | **883 ms** | **371 ms** |
| 同上，去掉受干扰样本后的中位 | 883 ms | **363 ms**（5 次） |
| 二次打开（落盘缓存命中，只还原页蓝图） | 39 ms | 40 ms |
| 分页内部两段耗时 | 没有分段读数 | layout（逐章测量）/ assemble（页装配）≈ **347–372 ms / 15–21 ms** |
| 页数 | 637 | 637（日志 `sampleTiny` 逐项相同，见 §4） |

改造后首次分页中位 **883 → 371 ms（约 2.4 倍）**；按单次样本比较的提速区间是 2.0–2.7 倍。
二次打开不变（本来就只读缓存、不跑 StaticLayout）。

> **测量环境声明**：所有耗时都在 AVD `bookself35`（Android 15，4 vCPU / 1.5 GB / 无 GPU）上采集。
> 采集期间（08:54 起）**同一台 AVD 被另一项「Android 字体设备验收」任务共用**，存在互相覆盖安装、
> 抢占 CPU 的可能：改造后 6 次样本里有一次 1335 ms 的离群值（明显是被抢占/重装打断首帧），
> 已剔除并单独列出。**下面的数字仅供参考，不是独占设备下的精确基准**；趋势（约 2.4 倍）与
> 内部相对关系（窗口/线程数对比）在同一次采集内自洽。

## 2. 慢在哪（有测量支撑）

### 2.1 每页都在排 10 倍于自身字数的文本（主因）

`pageRanges` 以前每页固定从 **1200 字符**起步：装得下就翻倍到 2400 再排一次。E-Ink 行距 1.8、
22sp（57.75px）时，一行约 13 字、一页约 25 行 → **一页只有 ~325 字**。于是：

- 1200 字装得下 → 翻倍 → 2400 字再排一次；
- 每页实际排了 **1200 + 2400 = 3600 字 ≈ 11 页的量**，其中 90% 的行根本不参与切页。

这是纯浪费：切页结果只取「装得下的最后一行」，窗口给多大都一样，但窗口越大 StaticLayout 越慢
（成本随**行数**增长：3600 字 ≈ 277 行、450 字 ≈ 35 行，同一页要多排 8 倍的行）。
同一本书单线程实测：**883 ms → 392–450 ms**，只换窗口就有约 2 倍的提速（见 §3.1）。

### 2.2 整本书压在一条线程上

`paginateFresh` 是单线程 `for (chapter) …`，637 页的书全部串行测量。AVD 4 核、设备 4 核，
分页期间有 3 个核闲置（分页本身跑在 `Dispatchers.Default` 的单个协程里）。

### 2.3 行高探针：正常路径原本就只量一次（收益≈0）

`paginateFresh` 先算 `lineHeight = style.lineHeightPx(width)`（一次 StaticLayout）。旧实现的
`pageRanges` **没有** `lineHeightPx` 参数、正常路径从不重排行高探针；只有降级路径
`estimateFallbackRanges` 会为了估算再量一次。本次把已算好的行高沿
`layoutChapterWork → layoutChapterText → measureChapterRanges → pageRanges` 透传，作用是
「避免未来新调用方重复量 / 口径统一」，**不是**可测的提速项——正常路径本来就没有重复探针。

### 2.4 不是问题的部分（已确认）

- **落盘缓存键本来就分开**：`PaginationCache.Key` 含 `eInk` 位与全部排版参数，E-Ink 与非 E-Ink
  结果互不覆盖；同一本书第二次打开命中缓存（实测 39–41 ms），**不会重新分页**。
- **插图章的 3 轮重排**（58% → 85% → 复核）只在该章真有 U+FFFC 占位符插图时才跑；无图章本来就
  只排一次。本次没有改这套逻辑（58% 同页不变量必须原样保留）。
- 解析（`chaptersFor`）与分页有数据依赖（分页要完整章节文本），无法安全重叠，本次不动。

## 3. 改了什么

### 3.1 自适应测量窗口（单线程也提速的主改动）

新增纯函数 `initialPaginationWindow(width, height, textSize, lineHeight)`：

```
每行字数 = 版心宽 / 字号            // 汉字按 1 个字号宽，西文估小 → 只会多一次翻倍，不切错页
每页行数 = (版心高 - 2×行高) / 行高  // 与 lastFittingLine 的 2 行页底余量同口径
初始窗口 = 每行字数 × 每页行数 × 1.2  // clamp 到 [256, 4096]
```

`pageRanges` 里第一页用这个窗口，之后每页按 `max(初始窗口, 上一页字数 × 1.5)` 自适应。

**是否改变页划分**：窗口只决定「一次 StaticLayout 排多少字」，切页仍然取
`lastFittingLine` 的**真实行底**。窗口小于一页时沿用原来的「装得下就翻倍」逻辑（只是起点从
1200 变成一页容量）——在「断行不受 chunk 边界影响」的理想模型里，任何页的 `end` 与改造前
逐字符一致。但 `breakStrategy` 默认 `HIGH_QUALITY`（段级断行优化），chunk 边界会改变被截断
段落的断行输入：**西文/参考文献密集的章可能出现页边界漂移**（页数不变、无丢字）。三本书的
设备实测见《审查后修复》§R3；纯中文书逐页一致。

实测：同一本书单线程 883 ms → 392–450 ms（窗口从 3600 字/页降到 ~450 字/页）。

### 3.2 按章并行测量（受控并发）

- 新增 `mapChapters(count, parallelism, isCancelled, task)`：固定线程池 + 原子游标动态领取章节
  下标（图版章只有几页、正文章几十页，固定切片会让一个线程背最长的章），结果**按下标回填**，
  因此顺序与串行逐章完全一致（页号、链接、anchor 换算都不受影响）。
- 新增 `paginationThreadCount(cores, chapters) = min(3, cores/2, chapters)`。
  **为什么不是「核数 − 1」**：分页时不止测量在跑——阅读器还在画「正在排版…」提示（AVD 无 GPU，
  Compose 软件渲染），ART 的 JIT/GC 线程也要核。实测三种并发度：

  | 线程数 | layout 耗时（3 次） | 说明 |
  |---|---|---|
  | 1 | 432 / 392 / 450 ms | 串行基线（新窗口） |
  | 2 | 350 / 340 / 334 ms | **最快**，稳定 |
  | 4 | 368 / 393 / 474 ms | 与 UI/JIT 抢核，反而更慢 |

  另测：纯 CPU 任务 4 线程约 2.4×，但 `StaticLayout` 4 线程只有 ~1.4×（文本栈自身在多线程下
  扩展性有限），所以章节并行在 4 核机上最多再贡献 1.2–1.4×，不能再多。
- **线程安全**：`PageTextStyle.buildLayout` 每次调用都 `newPaint()` 新建 `TextPaint`，
  `StaticLayout` 也是每次新建；`Typeface` 只读共享；插图尺寸走 `BookImageSource` 内部的锁
  （`intrinsicSize` 有 `synchronized` + 章内缓存）。任务里不写任何共享可变状态，只写下标对应的
  结果槽。
- **取消传播**：`PaginationCancelled` 提到文件顶层（`internal class`，仍是
  `CancellationException` 子类），每个任务开始前、以及调用方等待期间（25 ms 轮询）都检查
  `isCancelled`；取消即抛出，`paginate` 仍然转成 `cancelled` 空结果、不写缓存。
- **异常兜底**：`safeLayoutChapterWork` 把任何未预料的测量异常退化成该章的「保守估算切页」
  并标记 `degraded`（整份结果不落盘），与串行路径原来的降级口径一致。

### 3.3 行高只量一次并显式透传

`lineHeightPx` 从 `paginateFresh` 一算到底，沿 `layoutChapterWork → layoutChapterText →
measureChapterRanges → pageRanges` 传递。旧实现正常路径原本也只在 `paginateFresh` 里量一次
（`pageRanges` 不接收行高、不会重排探针），所以这不是提速项，只是让「行高口径」有单一来源；
降级路径 `estimateFallbackRanges` 仍按老口径自己量（它本来就只为估算服务）。

### 3.4 可复测的耗时常量（debug 日志）

`BookselfPager` 调试日志里新增：

- `paginate elapsedMs=… chapters=…` / `cache-hit elapsedMs=…`：
  `paginate` 从入口到测量结束的耗时（写盘时间不计入）。
- `paginate-phases layoutMs=… assembleMs=… chapters=… pages=… threads=…`：
  逐章测量与页装配分开计时，任何后续调参都能直接看该动哪一段。

开关：`adb shell setprop log.tag.BookselfPager DEBUG`（`Log.isLoggable` 判定，JVM 单测里
`runCatching` 兜底，不会把分页打挂）。

### 3.5 没改的东西（硬约束）

- 不改 E-Ink 观感：行距 `EINK_LINE_SPACING_MULTIPLIER=1.8`、字距 0、禁 justify/hyphenation 原样。
- 不改插图排页：行内图「与正文同页 ≤ 58%」、整页图 85%、复核只收不放、图注合进同一 attachment。
- 不改缓存键：`algorithmVersion` 保持 3（页数一致、无丢字；部分西文/参考文献章的页边界可能
  因 chunk 边界漂移几个到几十个字符，属可接受的视觉页边界漂移，详见《审查后修复》§R3）。
  旧缓存继续有效，升级后不会白丢缓存。
- 不改 `EInkMode` / `EinkMotion` / 任何 UI 视觉参数。

## 4. 正确性验证

### 4.1 单元测试

`./gradlew :app:testDebugUnitTest :app:assembleDebug` → **BUILD SUCCESSFUL**。

- 全量：**689 个测试，0 失败，1 跳过**（跳过项为仓库原有；审查后修复后为 692 个，见 §7.4）。
- 新增 `ChapterParallelPaginationTest`（本提交 8 个；审查后修复新增 3 个终止性/新旧窗口用例，见 §7.1，共 11 个）覆盖：
  - 并行结果与串行**顺序逐项一致**（任务按不同时长返回，防「谁先完成谁先返回」）；
  - 单线程路径与并行路径结果相同；空章节列表；
  - 取消以 `CancellationException` 传出且不会把整本书排完；
  - 任务异常原样上抛；
  - `paginationThreadCount`：4 核→2、6/8 核→3、2/1 核→1、单章→1、脏输入兜底；
  - `initialPaginationWindow`：E-Ink 实测参数下落在 320–560 字（旧实现是 1200 起步），
    版心/字号单调性，以及 0 / NaN / Infinity 的 clamp 兜底。
- 未改任何既有测试的预期。

### 4.2 分页结果一致性（设备读数）

改造前后日志逐项相同（同一本书、同一组排版参数）：

```
pages=637 imagePages=0 tinyPages=47
sampleTiny=ch1/p0:25:￼⏎⏎孙中山1912年1月任中华民国临时大总统⏎:imgs1|ch1/p1:15:￼⏎⏎孙中山流亡欧洲时摄影⏎⏎:imgs1|…
```

渲染侧一致性日志（阅读器每次落页都打）：

```
page=241 … paginatedLines=7 renderedLines=7 … fits=true sameTypeface=true
```

即：分页与 TextView 仍是同一份 `PageTextStyle`/Typeface，页底 `fits=true`（没有裁字），
页数、纯图页数、超短页清单与改造前完全一致。**注意这只是单本书的证据**；三本不同排版书的
新旧逐页对比见《审查后修复》§R3（纯中文书逐页一致；西文/参考文献章有页边界漂移，页数不变）。

## 5. 遗留风险

1. **并行收益受文本栈限制**：AVD 上 `StaticLayout` 4 线程只有 ~1.4× 扩展，章节并行实际只贡献
   1.1–1.3×；换成真机（4 核 / 2GB、无软件渲染）预计略好，但**没有真机数据**，不要按「线性加速」宣传。
   若后续确认 4 线程在真机更快，只改 `paginationThreadCount` 一个纯函数即可（已有单测锁行为）。
2. **章节级负载不均**：本书最大一章占 29.4% 字符（168 页），这决定了并行的理论上限 ≈3.4×；
   章节粒度无法再细分（页边界依赖前文，切分章节会改变页划分，违反不变量）。
3. **西文书可能多一次翻倍重排**：初始窗口按「汉字 1 字号宽」估每行字数，西文实际每行更多字，
   窗口偏小 → 该页会走一次翻倍（多排一页的量）。正确性不受影响，只是西文书的收益比中文书小。
4. **测量噪声**：本次数据在被另一任务共享的 AVD 上采集（见开头声明），建议独占设备后按
   §6 复测一遍再对外报数字。
5. **线程池每次分页新建**（2 线程，~1 ms），未做复用：分页是低频操作（开书/改字号），
   复用池在进程里长期占 2 个空闲线程不值得；若以后分页变成高频再考虑。
6. **窗口上限 4096 字**（e5a814d 原文；已在审查修复中改正）：4096 只能是每页**初始窗口**
   的上限，翻倍路径必须无上限。e5a814d 把翻倍也封在 4096，导致「一页容量 ≥4096 字符」时
   `window` 不再变化、`fitsWholeWindow` 永为真 → 内层 `while(true)` 原地死循环。修复后
   翻倍恢复旧实现的无上限语义，终止性单测见《审查后修复》。

## 6. 复现 / 复测

```bash
cd /Users/leo/Desktop/.bookself-wt/android-eink
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

设备侧复测（同一本书、E-Ink 开）：

```bash
adb shell setprop log.tag.BookselfPager DEBUG
adb shell am force-stop com.leo.bookself
adb shell run-as com.leo.bookself rm -rf /data/data/com.leo.bookself/files/pagination
adb shell am start -n com.leo.bookself/.MainActivity   # 开书后读日志：
adb shell logcat -d -s BookselfPager:D | grep -E 'paginate|cache-hit|paginate-phases'
```

- `paginate elapsedMs=` 是首次分页总耗时（写盘不计）；
- `paginate-phases layoutMs/assembleMs` 是内部两段；
- 删掉 `pagination/` 目录才是冷分页；不删就是二次打开（应命中 `cache-hit`，约 40 ms）。

> 本机环境备注：这台 Mac 上所有 arm64 JDK 在启动 JIT 时 SIGBUS（`CodeHeap::allocate`，与本仓库无关），
> 本次验证用 x86_64 Temurin 17（Rosetta）跑 Gradle：
> `JAVA_HOME=<jdk17-x64>/Contents/Home ./gradlew …`。仓库配置未做任何改动。

## 7. 审查后修复

> 对应 `docs/REVIEW-ANDROID-EINK.md` 的 P0/P1/P2。提交信息：`fix(pagination): 修复窗口 4096 上限死循环`。
> 源码只改 `services/BookPaginator.kt` 与 `ChapterParallelPaginationTest.kt`，另修正本报告。

### 7.1 P0：窗口 4096 上限死循环

**根因**（e5a814d）：`pageRanges` 内层 `while (true)` 用 `fitsWholeWindow` 判断窗口是否够一页，
翻倍写成了 `minOf(text.length - consumed, window * 2, MAX_PAGE_WINDOW)`。当一页容量 ≥4096 字符时：
4096 的窗口整窗装得下 → `fitsWholeWindow` 恒真 → `window` 被 4096 钉死不变 → 同一窗口重排 →
`continue` 原地死循环。旧实现 `window * 2` 无上限，必然增长到剩余文本，所以这是本次回归。

**修法（选 a）**：翻倍路径恢复旧实现的无上限语义，4096 只保留为每页**初始窗口**的上限。

- 新增 `nextPageWindow(current, remaining) = min(remaining, current * 2)`，对 `current` 做
  `1..remaining` 兜底，保证每次严格增长；新增纯逻辑 `paginateRanges` 承载完整的
  窗口/翻倍/切页循环（`legacyFixedWindow=true` 可复刻旧固定 1200 窗口），`pageRanges` 只负责
  注入真实 `StaticLayout` 测量。
- 不选 b（到上限 `break`）：那会把一页硬切成 4096 字，页数/每页文本必然与旧实现不同，
  必须 bump `PAGINATION_ALGORITHM_VERSION`，还会出现「一页只装 4096 字、下一页从半句开始」
  的视觉断页。方案 a 与旧实现的终止行为完全一致，`algorithmVersion` 保持 3，旧缓存继续有效。
- 页间窗口 `pageWindow` 仍封顶 4096 只是性能取舍：即使封顶，内层翻倍无上限，最多多排 1–2 次，
  不参与终止性。

**终止性单测**（`ChapterParallelPaginationTest`，新增 3 条，共 11 条）：

- `paginationTerminatesWhenPageCapacityReachesOrExceedsMaxWindow`：假 layout 1 字符 = 1 行，
  容量 4096 / 4097 / 5000 / 12000 行、正文 6 万字；断言有限时间返回、页数 = ceil、
  范围首尾相接、逐页拼接 == 原文、测量次数 ≤ 4×页数。旧代码在这里会死循环
  （`@Test(timeout=10s)` 兜底，失败而不是把 CI 挂死）。
- `newAdaptiveWindowMatchesLegacyWindowOnIdealizedLayout`：同一理想 layout 下，新自适应窗口与
  旧固定 1200 窗口切出的页范围逐项相同。
- `windowDoublingMakesStrictProgressBeyondMaxWindow`：4096 → 8192（不被上限钉死），从 MIN 增长到
  10 万字只需对数级步数。

### 7.2 P1：页划分一致性（纯逻辑 + 设备实测）

**纯逻辑能做到什么**：窗口循环已抽成 `paginateRanges`，可用假 layout 对比
`legacyFixedWindow=true` 与自适应窗口的页范围；只要「断行不受 chunk 边界影响」，两者逐项相同
（`newAdaptiveWindowMatchesLegacyWindowOnIdealizedLayout`）。但真实 `StaticLayout` 的
`breakStrategy=HIGH_QUALITY` 是段级断行优化，JVM 单测（仓库无 Robolectric）无法建模，
所以在真实设备上新增独立调试开关 `BookselfPagerDiff`：同一进程、同一 `PageTextStyle`/Typeface/
版心下，把每章分别按新窗口与旧固定 1200 窗口各排一遍，逐章比较页数与每页范围。

开关：`adb shell setprop log.tag.BookselfPagerDiff DEBUG`（与耗时日志 `BookselfPager` 分开，
避免为了拿耗时被迫多排一遍）。日志
`pagination-diff ... samePages=... diffPages=... lossless=...`；`lossless` 检查页范围首尾相接、
覆盖整章（无丢字）。

**设备**：AVD `bookself35`（Android 15，1080×2400，density 2.625），E-Ink 开、22sp、行距 1.8、
版心 784×1876、2 测量线程；每本书前清 `files/pagination` 冷分页。采集时 `pgrep -fl qemu-system`
只有 `bookself35`，无其它任务共用。

| 书 | 排版特征 | 章数 | 新页数 | 旧页数 | 逐页一致章 | 有差异章 | 有差异页数 | 丢字 |
|---|---|---|---:|---:|---:|---:|---:|---|
| 你一生的故事 | 纯中文文字（少量内嵌图） | 12 | 947 | 947 | 12 | 0 | 0 | 无 |
| 猫的多元宇宙 | 75 张插图 + 中英混排（拉丁字符约 25%） | 24 | 1294 | 1294 | 22 | 2（致谢 5 页、来源注释 140 页） | 145 | 无 |
| K-Pop | 纯西文（0 汉字，英文专著） | 13 | 1898 | 1898 | 5 | 8（Prelude/Interlude/正文两章/Postlude/Coda/Index/Notes） | 447 | 无 |

结果：

- **页数完全不变**：三本书总页数、每一章的页数都相同（947/1294/1898 与旧窗口逐章相等）；
- **纯中文书逐页文本一致**：`你一生的故事` 12/12 章 `samePages=true`；
- **西文 / 参考文献章页边界漂移**：`猫` 的致谢/来源注释、`K-Pop` 的 8 章出现页边界差，
  首个差异页多在章内第 2 页，单页边界差 3–几十字符（例：`Prelude` 新 [347,722) vs 旧 [347,718)，
  新页多 4 字符）；页尾在章末重新收敛，所以页数不受影响；
- **无字符丢失**：所有章 `lossless=true`，页范围首尾相接覆盖整章。

**原因与结论**：`HIGH_QUALITY` 对整个段落做断行优化，chunk 在段落中间截断时，被截断段落
最后几行的断行输入不同 → 该页 `end` 差几个字符；字宽 / 行高相同，所以「少装/多装几个字符」
不会改变整章页数。旧实现同样只喂 1200/2400 字窗口，也有同样的 chunk 依赖，只是窗口更大时
被截断的段落更少。**判断：可接受，不回退窗口策略。** 页数稳定 ⇒ 章起始页、页码、按页进度
不变；字符范围连续 ⇒ 标注 / 跨端 locator 仍按字符偏移精确还原；漂移只表现为个别页最后一行
多/少几个词，属视觉页边界漂移。回退到固定窗口会丢掉本次 ~2× 的主收益，且并不能消除
（只是降低概率）这一既有风险。`PAGINATION_ALGORITHM_VERSION` 保持 3：旧缓存仍可用，
不因页边界微移而让全量用户白丢缓存。

### 7.3 P2 修复

| 项 | 修复 |
|---|---|
| 非取消异常静默降级（`BookPaginator.kt:735-741`、`869-871`） | 两处 `catch (Exception)` 都调用 `logPaginationDegraded`：`Log.w` + 章标题 + 异常类型/消息；整条日志 `runCatching` 包住（JVM 单测安全），`BookselfPager` DEBUG 打开时附堆栈。 |
| 降级分支丢插图（`BookPaginator.kt:740`） | 降级时重新计算 `inlinePlaceholderImages(...)` 并保留在 `ChapterWork.inline`；`buildPageSpecs` 与正常路径一样排除行内图偏移，该章的 U+FFFC 插图不再消失。 |
| 报告 §5.6「走一次翻倍，仍正确」 | 已改正：4096 只是初始窗口上限，翻倍封顶就是本死循环。 |
| 测试注释「线程数 ≤4」 | 已改为 ≤3，与 `PAGINATION_MAX_THREADS=3` 一致。 |
| 报告 §2.3 / §3.3「每章重排行高探针」 | 已纠正：旧实现正常路径只在 `paginateFresh` 量一次，`pageRanges` 不接收行高；透传是口径统一，不是提速项。 |
| 报告 §3.1 / §3.5 / §4.2「页划分逐项一致」 | 已补上多书实测口径：页数一致、无丢字；西文/参考文献章可能有页边界漂移。 |

### 7.4 验证

- `./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain --rerun-tasks` →
  **BUILD SUCCESSFUL**；90 个测试套件 / **692 个用例** / 0 failures / 0 errors / 1 skipped
  （`NasInteropTest.readIosRecordAndWriteBackOverSmb`，仓库原有环境依赖）。
  `ChapterParallelPaginationTest` **11/11**。
- APK：`app/build/outputs/apk/debug/app-debug.apk`（约 36.0 MB）。
- 独占冷缓存分页复测（同一 AVD，清 `files/pagination`，只开 `BookselfPager` 耗时日志、
  `BookselfPagerDiff` 关闭）：`伦敦蒙难记` 637 页 / 19 章，`paginate elapsedMs=352`
  （layout 330 ms + assemble 21 ms，2 线程）。这是**单次样本**，与改造前在共享 AVD 上采集的
  371 ms 中位不构成严格对比；修复未改变该书的窗口序列（一页 ~325 字 < 4096），耗时预期与
  e5a814d 相同。

### 7.5 仍未覆盖

- 「并行 vs 串行逐页 diff」没有自动化用例（仓库无 Robolectric / androidTest）；本次的设备
  `pagination-diff` 锁的是「新旧窗口」，并行正确性仍靠按章独立测量 + 下标回填的代码审读。
- 真机（4 核墨水屏 / 2GB）未复测；本轮数据仍来自 AVD。
