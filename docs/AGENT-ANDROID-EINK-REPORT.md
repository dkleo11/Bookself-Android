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

### 2.3 每章多排一次行高探针

`paginateFresh` 先算 `lineHeight = style.lineHeightPx(width)`（一次 StaticLayout），随后每章
`estimateFallbackRanges` / `pageRanges` 又各自调 `lineHeightPx(width)` 重排同样两行探针——
正常路径上每章白排一次（637 页的书 19 章 = 19 次，量级不大但没必要）。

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

**为什么不会改变页划分**：窗口只决定「一次 StaticLayout 排多少字」，切页仍然取
`lastFittingLine` 的**真实行底**。窗口小于一页时沿用原来的「装得下就翻倍」逻辑（只是起点从
1200 变成一页容量），所以任何页的 `end` 与改造前逐字符一致（§4 的页数/样页一致性是实测证据）。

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

### 3.3 去掉重复的行高探针

`lineHeightPx` 从 `paginateFresh` 一算到底，沿 `layoutChapterWork → layoutChapterText →
measureChapterRanges → pageRanges` 传递；每章不再重复 `buildLayout("国\n国")`。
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
- 不改缓存键：`algorithmVersion` 保持 3（页划分逐项一致，旧缓存继续有效，升级后不会白丢缓存）。
- 不改 `EInkMode` / `EinkMotion` / 任何 UI 视觉参数。

## 4. 正确性验证

### 4.1 单元测试

`./gradlew :app:testDebugUnitTest :app:assembleDebug` → **BUILD SUCCESSFUL**。

- 全量：**689 个测试，0 失败，1 跳过**（跳过项为仓库原有）。
- 新增 `ChapterParallelPaginationTest`（8 个）覆盖：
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
页数、纯图页数、超短页清单与改造前完全一致。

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
6. **窗口上限 4096 字**：极端小字号 + 大版心（一页超过 4096 字）时会走一次翻倍，仍正确。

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
