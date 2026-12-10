# Android 行内图限高策略：正文同页 58% / 纯插图页 85%

日期：2026-12-10（CST）
任务来源：`docs/REVIEW-ANDROID-IMAGE-PERCENT.md` P2-1
范围：只改行内图（正文里的 U+FFFC 条目图）的高度预算。sync 相关文件、iOS、`git commit` 均未触碰。

---

## 结论

- 与正文同页的行内图仍然 ≤ 58% 页高（图 + 图注 ≤ 70%），第五章「章首肖像 + 正文同页」没有回退。
- **真正独占一页**的行内图（该页正文里只剩 U+FFFC / 空白，图注不算正文）放宽到 85% 页高（图 + 图注 ≤ 85%），不再被 58% 压小。
- 判定不是按图猜尺寸，而是**先按 58% 排一遍、用真实页范围反推**「这一页是不是只有图」，再重排并复核；因此「正文同页 ≤ 58%」是最终状态的硬不变量。
- 分页与渲染仍共用同一份尺寸：`InlineImage`/`PageImage` 在分页阶段算一次，渲染层 `buildSpannable`/`BitmapBoxSpan` 直接读，没有第二套 58%/85% 计算。

---

## 改动

### `services/BookPaginator.kt`

| 位置 | 改动 |
|---|---|
| `inlineImageHeightBudget(contentHeightPx, captionHeightPx, allowFullPage = false)` | 新增 `allowFullPage`：true 时位图上限 `FULL_PAGE_INLINE_IMAGE_MAX_HEIGHT_FRACTION = 0.85`，附件（图 + 图注）上限同为 0.85；false 时保持 0.58 / 0.70 |
| `fitInlineImageBox(..., allowFullPage = false)` | 透传上面这个开关，宽度仍按原图等比、绝不放大，附件仍然是一个 glyph（图注不可能被拆页） |
| `pageShowsOnlyImages(pageText)` | 新增纯函数：页文本里除空白 / `INLINE_IMAGE_PLACEHOLDER`(U+FFFC) / 零宽字符外没有可见正文 → 纯图页 |
| `fullPageImageOffsets(text, ranges, imageOffsets)` | 新增纯函数：某页正文只包含**恰好一张**占位符时返回该偏移；一页多图不放大（一页只能有一个 85% 的主角） |
| `layoutChapterText(...)` | 新增：每章先按 58% 排 → `fullPageImageOffsets` 反推 → 只把纯图页的图按 85% 重排 → 复核（放大后有正文挤进来就回落 58%）。最多 `FULL_PAGE_IMAGE_LAYOUT_PASSES = 3` 轮，复核阶段只收不放 |
| `measureChapterRanges` / `estimateFallbackRanges` | 从原 `paginateFresh` 内联代码抽出，行为不变（异常仍降级为保守估算切页，取消信号仍穿透） |
| `lastFittingLine` + `lineHasVisibleText` | 2 行余量只统计**有可见正文**的行；整页只有图 / 空白时余量取 0。否则 85% 的整页图会被自己预留的 2 行空白顶出页外（分页会退化成「一个字符一页」）。纯文字页的判定与旧行为一致（最高行仍是正文行） |
| `PAGINATION_ALGORITHM_VERSION` 2 → 3 | 页划分口径变了，旧落盘分页缓存全部失效（否则升级后读到上一版 58% 的旧页） |

### `ui/screens/ReaderScreen.kt`

**未修改**。渲染路径 `buildSpannable` → `BitmapBoxSpan` 用的就是分页给的 `PageImage.widthPx / heightPx(attachment) / imageWidthPx / imageHeightPx`，`lineSpacingMultiplier` 与分页测量同源（`imageLineAscentPx`）。「分页与渲染共用同一尺寸函数」这条约束因此不需要第二处改动；在渲染层再做一次 85% 判定反而会制造两套口径。

### 测试 `app/src/test/.../services/InlineImageLayoutTest.kt`

从 6 个用例扩到 11 个（原有 6 个断言全部保留未改数值）：

1. `smallChapterStartImageKeepsNaturalSizeAndLeavesRoomForText`（原）第五章 570×761 小图同页
2. `smallDeclaredImageIsNeverUpscaledToColumnWidth`（原）
3. `oversizedImageIsCappedAtPageHeightShareAndKeepsAspectRatio`（原）大图同页 → 1089（58%）
4. **`wholePageImageMayUse85PercentButTextPageImageStays58`（新）** 同一张 1000×4000：同页 272×1089 vs 整页 399×1597
5. **`wholePageImageWithCaptionKeepsImageAndCaptionOnOnePageUnder85Percent`（新）** 图 + 图注合计 ≤ 85%，图注与图同 glyph
6. **`pageWithOnlyImageAndCaptionCountsAsWholePageImage`（新）** 「标题页 / 只有图的一页 / 正文页」三段范围 → 只有图那页被选中；同一张图落进带正文页时不被选中
7. **`pageWithTwoImagesIsNotTreatedAsWholePageImage`（新）** 一页两张图不放大
8. **`pageShowsOnlyImagesIgnoresWhitespaceAndPlaceholders`（新）** U+FFFC / NBSP / 全角空格算空白，任何正文都不算
9. `captionAndImageShareOneAttachmentAndNeverSplit`（原）
10. `imageLineAscentCancelsLineSpacingMultiplier`（原，追加 85% 盒子在 2.0 行距下的折算断言）
11. `invalidIntrinsicSizeFallsBackToInvisiblePlaceholder`（原）

---

## 验证

构建与单测（当前工作区，含其它代理在途改动）：

```
export JAVA_HOME=$(cat ~/.android-java-home-x64); export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

- `BUILD SUCCESSFUL in 56s`，41 tasks executed，`app-debug.apk` 生成。
- `app/build/test-results/testDebugUnitTest/*.xml`：**681 tests、0 failures、0 errors、1 skipped**；`InlineImageLayoutTest` **11/11**。
- 期间遇到一次与另一代理并发跑 Gradle 的 `compileDebugKotlin FAILED`（`destinationDirectory` 不可读 / 多 Kotlin daemon），属共享 build 目录竞争，非代码错误；等对方退出后重跑即通过（本报告数字均来自后一次干净运行）。

设备（模拟器 bookself35，1080×2400 / 420dpi，正文版心 1879px，行距 2.0，字号 20sp）：

| 场景 | 截图 | 像素复核 |
|---|---|---|
| 第五章第 1 页（肖像 + 正文同页） | `docs/agent-img-policy/after-ch5-p1-image-with-text.png` | 图 567×732（36% 页高，原图 761px 未被压缩），图下方仍有 **3 行正文**；页眉 `第五章 朋友们的营救 · 1/34`、页码 230/598 |
| 同一本测试书：正文同页的大图 | `docs/agent-img-policy/text-page-image-58pct.png` | 图 **363×1089**（= 1879×58%），宽按 1000:3000 等比缩窄；图下方 3 行正文 |
| 同一本测试书：只有图的一页 | `docs/agent-img-policy/whole-page-image-85pct.png` | 图 **532×1597**（= 1879×85%），宽同样等比（1597/3≈532）；该页正文只有 U+FFFC，图外无任何正文，页眉 `图版一 整页插图 · 1/1` |

三张截图都是同一份 `app-debug.apk`（本次改动）在同一台模拟器上用 `adb screencap` 直接抓的，没有裁剪或重绘；比例用 Pillow 逐行/逐列 ink bbox 量出来。

**85% 用例的构造方式（需要说明）**：现有库里的书（伦敦蒙难记 / 猫的多元宇宙）没有任何一页是「只有图」的——它们的图都与正文或说明文字同页，所以按本策略它们**保持 58%**（这是需求要求的）。为了拿到「纯插图页」的真实运行证据，我构造了一本最小 EPUB（`图版一` = 只有一个 `<img>` 的章；`图版二` = 同一张 1000×3000 图夹在正文段落之间），装机后：
- 该测试书的库记录是**临时注入** `files/library.json` + `files/Books/`（模拟器上的 `从「文件」导入` 在另一个同步代理持续刷库时反复被抢焦点，点不进文件选择器）；
- 截图完成后已**删除**该书条目、书文件、Records 记录，并把库列表恢复到原来的「家庭服务器」筛选；注入前的 `library.json` 备份只用于比对条目数。
- 图片本身是脚本生成的分段色带图（为了能逐像素量 bbox），不是真实插图。

设备操作按用户新给的锁协议执行：`mkdir /tmp/bookself-android-emu.lock` 原子加锁 → 装机/截图 → `rm -rf` 释放；没有 kill/shutdown 模拟器，没有 `adb uninstall`。

---

## 已知边界（不隐瞒）

1. **纯插图页的触发条件偏保守**：只有「按 58% 排完之后那一页就已经只剩这张图」时才会放大。夹在正文段落之间的大图（例如猫的多元宇宙里 1490×2668 的图版）在 58% 下和文字同页，按需求「正文同页 ≤ 58%」保持 58%，不会为了让它独占一页而重排正文。如果产品希望这类「整页图版」也走 85% + 独占页，需要另立一条「段落里只有图 → 允许换页」的规则（会改变这些书的页数）。
2. **一页多图不放大**：`fullPageImageOffsets` 要求该页恰好只有一张占位符；两张图同页仍按 58%，避免两张 85% 互相顶出页外。
3. **图注预算没有跟着放大**：`captionBlockHeight` 仍是 45% 页高封顶（P2-2 提到的口径），85% 附件上限把「图 + 长图注」压在 85% 内，代价是长图注时位图会变小；没有为纯图页单独放宽图注占比。
4. **StaticLayout 接线仍无自动化**：新用例同样只测纯函数（`fitInlineImageBox` / `pageShowsOnlyImages` / `fullPageImageOffsets` / `imageLineAscentPx`）。`lastFittingLine` 的「纯图页不预留 2 行」是在设备上靠截图与页数验证的（测试书 18 页、没有出现一页一字符），没有 JVM 断言。
5. **页面文本判定的边角**：`pageShowsOnlyImages` 把 U+FFFC、空白、零宽/软连字符/BOM 视为非正文；如果某本书把说明文字以 `figcaption` 形式挂在图上，它不走正文（仍算纯图页，符合需求「图注」）。
6. 模拟器是共享的：截图期间另一 Android 代理也在用 bookself35，我按锁协议串行，最后已释放锁并把库筛选恢复原状；第五章那本书的阅读进度被我在跳页/返回中动过（回到 2%），不是数据损坏。
