# Android 三分支合并预演报告

> 预演日期：2026-12-11
> 主工作区：`/Users/leo/Desktop/Bookself-Android`（`main` @ `c7eec5e`，全程只读，未 checkout/merge/reset）
> 预演克隆：`/Users/leo/.hermes/cache/scratch/android-merge-preview`（一次性，未推送）
> Git：2.50.1 (Apple Git-155)

## 1. 结论

**三分支可干净合并，零冲突。** 两两 `git merge-tree --write-tree` 与实际顺序 merge 均为 clean；唯一同文件交叉 `ReaderScreen.kt` 的两组 hunk 相距约 250 行，Git ort 自动合并成功且两组改动均保留。合并后 `:app:testDebugUnitTest :app:assembleDebug` 全绿。

推荐顺序：

1. `fix/android-eink-pagination`（e5a814d）
2. `fix/android-fonts`（c8b457b）
3. `fix/android-server-progress`（77778f9）

理由：eink 只动 `BookPaginator.kt` + 新测试，最独立，先落地便于定位；fonts 与 progress 都动 `ReaderScreen.kt` 但区域不重叠，fonts 主要动字体目录/资源与上下部 UI，progress 动开书记录加载段与 data 层；把逻辑面最大的 progress 放最后，若回归最容易归因。三者互不依赖，顺序可互换，结果一致。

## 2. 预演步骤与结果

### 2.1 两两 merge-tree（不落工作区）

```bash
cd /Users/leo/.hermes/cache/scratch/android-merge-preview
git merge-tree --write-tree main origin/fix/android-eink-pagination
git merge-tree --write-tree main origin/fix/android-fonts
git merge-tree --write-tree main origin/fix/android-server-progress
git merge-tree --write-tree origin/fix/android-fonts origin/fix/android-server-progress
```

| 合并对 | 结果树 OID | 退出码 | 冲突 |
|---|---|---|---|
| main + eink | `de93245` | 0 | 无 |
| main + fonts | `88dff14` | 0 | 无 |
| main + progress | `ac48a22` | 0 | 无 |
| fonts + progress（交叉验证） | `cd06aa4` | 0 | 无 |

### 2.2 实际顺序 merge（预演克隆内）

```bash
git checkout main
git merge --no-ff fix/android-eink-pagination
git merge --no-ff fix/android-fonts
git merge --no-ff fix/android-server-progress
```

| 步骤 | 合并 commit（预演克隆） | 策略/输出 | 冲突 |
|---|---|---|---|
| 1. eink | `b052979` | `ort`，3 files changed, 642 insertions(+), 46 deletions(-) | 无 |
| 2. fonts | `24d8f6c` | `ort`，7 files changed, 361 insertions(+), 89 deletions(-) | 无 |
| 3. progress | `d94fd4c` | `ort`；`Auto-merging .../ReaderScreen.kt`，8 files changed, 766 insertions(+), 31 deletions(-) | 无 |

最终 `git status --short` 为空；三个分支 commit 均为 `HEAD` 祖先（`git merge-base --is-ancestor` 均返回 0）。

### 2.3 冲突清单

**无。** 没有冲突文件、没有冲突段、没有需要手工解决的 hunk。`ReaderScreen.kt` 为 ort 自动合并（`Auto-merging`），非冲突。

## 3. 改动文件与 hunk 范围

行号为各分支相对 `main`（c7eec5e）的**新文件行号**；`(del)` 表示纯删除 hunk。

### 3.1 eink（e5a814d）

| 文件 | 状态 | hunk 范围 |
|---|---|---|
| `app/src/main/java/com/leo/bookself/services/BookPaginator.kt` | M | 537; 542-546; 552-556; 559-560; 563-567; 643-656; 660; 662; 665-678; 680; 682-779; 808; 816; 825; 836; 852; 864; 894(del); 1198-1199; 1210-1211; 1410; 1416-1420; 1424; 1443-1444; 1457-1461; 2033-2169 |
| `app/src/test/java/com/leo/bookself/services/ChapterParallelPaginationTest.kt` | A | 1-130 |
| `docs/AGENT-ANDROID-EINK-REPORT.md` | A | 全文 |

### 3.2 fonts（c8b457b）

| 文件 | 状态 | hunk 范围 |
|---|---|---|
| `app/src/main/assets/fonts/ChillRoundGothic-Regular.ttf` | A | 12,700,044 bytes |
| `app/src/main/assets/fonts/ChillRoundGothic-OFL.txt` | A | 全文 |
| `app/src/main/java/com/leo/bookself/services/ReaderFonts.kt` | M | 8; 13-16; 66-70; 85-90; 136-143; 146-153; 154(del); 181-182 |
| `app/src/main/java/com/leo/bookself/services/ReaderTypefaces.kt` | M | 20-27; 61; 66-73; 83-84; 150-151 |
| `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt` | M | 1024; 1751; 1785; 1797-1805; 1826; 3377; 3383; 3392-3398; 3438 |
| `app/src/test/java/com/leo/bookself/services/ReaderFontCatalogTest.kt` | M | 4; 12; 14; 16; 18-20; 32-44; 46-78; 93-97; 98(del); 100-101; 104; 110-113; 116; 119; 123; 126-128; 133-155; 157-158; 169; 172-175; 188-198 |
| `docs/AGENT-ANDROID-FONTS-REPORT.md` | A | 全文 |

### 3.3 server-progress（77778f9）

| 文件 | 状态 | hunk 范围 |
|---|---|---|
| `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt` | M | 1503-1508 |
| `app/src/main/java/com/leo/bookself/data/RecordSyncCoordinator.kt` | M | 13; 94-95; 616-627; 638-664; 675-751; 1197-1201; 1374-1419; 1484-1489 |
| `app/src/main/java/com/leo/bookself/services/SidecarStore.kt` | M | 407-431; 687-702; 1035-1037 |
| `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt` | M | 137; 741-747; 759-761; 763-769; 772 |
| `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorChainTest.kt` | M | 9; 11; 41-43; 131-153; 321-323; 326; 338-343; 366-367; 370; 381-385; 389-393; 396; 404; 406; 413-424; 459-603 |
| `app/src/test/java/com/leo/bookself/data/RecordSyncCoordinatorTest.kt` | M | 108; 120-231 |
| `app/src/test/java/com/leo/bookself/model/BookRecordMergeTest.kt` | M | 192-224 |
| `docs/AGENT-ANDROID-SERVER-PROGRESS-REPORT.md` | A | 全文 |

### 3.4 同文件重叠判定

| 文件 | 涉及分支 | 判定 |
|---|---|---|
| `ui/screens/ReaderScreen.kt` | fonts（1024-3438，8 处） + progress（137-772，5 处） | **无 hunk 重叠**。fonts 最早一处在 1024，progress 最晚在 772，间隔约 250 行。唯一交叉文件，ort 自动合并成功。 |
| `services/SidecarStore.kt` | 仅 progress（407-431 / 687-702 / 1035-1037） | **单写者**，eink/fonts 未触碰。 |
| `services/BookPaginator.kt` | 仅 eink | 单写者。 |
| 其余文件 | 均仅一个分支 | 无重叠。 |

合并后抽查（merged `ReaderScreen.kt`）：progress 的 `import com.leo.bookself.data.chooseRecordOnOpen`（137 行）、`chooseRecordOnOpen(...)`（745/766 行）与 fonts 的 `ImportedId` 分支（1813/3391 行）同时存在，说明两组改动均完整保留。

## 4. 语义交叉风险（非文本冲突）

1. **fonts 字体入口 × progress 开书记录段**：两者虽同处 `ReaderScreen`，但状态与调用链独立。fonts 只用 `importingFont` / `pendingImportFont` / `fontImportLauncher` / `fontNotice`；progress 只用 `syncOutcome` / `loadAttempt` / `fallbackNotified` / `loadedRecord`。无共享变量，编译与单测已覆盖。
2. **fonts × eink 分页**：eink 的并行章节测算只共享只读 `Typeface`/`Paint` 快照（其注释明确要求不得写共享可变状态）；fonts 只是新增内置 TTF 并改字体目录解析。交叉点是“分页看到的 typeface 实例”，方向为只读，风险低。建议真机冒烟：eInk 模式下分别选宋体/圆体，连续翻章确认无花版、无闪烁。
3. **progress × 字体导入**：开书默认服务器进度与字体导入 UI 无调用关系；但字体导入对话框在阅读页内，若在离线开书 toast 同时出现，仅 UI 叠层提示，不影响记录选择。
4. **SidecarStore**：仅 progress 修改，其新增字段被 `ReaderScreen` 的 `loadAttempt.usedLocalFallback` 使用；fonts/eink 未引用，无交叉。

运行时冒烟建议（合并后）：① 服务器可达时开书取服务器进度；② 断网开书出现“本机进度”提示且不降级；③ 字体面板“点此导入”能拉起系统文件选择器；④ 宋体/圆体在 eInk 下分页正确。

## 5. 合并后验收（实际执行结果）

预演克隆内执行：

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/jdk-17.0.21.1+2/Contents/Home
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

结果：**BUILD SUCCESSFUL in 57s（41 actionable tasks）**。

- 单测：90 个 suite，**703 tests，0 failures，0 errors，1 skipped**。
  - `ChapterParallelPaginationTest` 8/8 通过
  - `ReaderFontCatalogTest` 15/15 通过
  - `RecordSyncCoordinatorChainTest` 27/27 通过
  - `RecordSyncCoordinatorTest` 10/10 通过
  - `BookRecordMergeTest` 13/13 通过
  - 唯一 skip 为 `NasInteropTest`（环境依赖，非本次改动）
- `assembleDebug`：成功。

### APK 体积

| 项 | 字节 | 说明 |
|---|---|---|
| 基线（main c7eec5e，debug） | 35,714,610 | 预演克隆 `android-base` 重建 |
| 合并后（debug） | 42,928,656 | 三分支合并后重建 |
| 增量 | **+7,214,046（约 +6.88 MiB，+20.2%）** | 主要来自 `ChillRoundGothic-Regular.ttf`（12.7 MB 未压缩，APK 内 DEFLATE 后 7,195,322 bytes） |

APK 内字体条目：`ChillRoundGothic-Regular.ttf` 12,700,044 → 压缩 7,195,322（43%）；`LXGWWenKaiLite-Regular.ttf` 13,949,472 → 8,938,788（36%）。

## 6. 白名单与意外提交审计

- eink：仅 `BookPaginator.kt`、新增测试、`docs/AGENT-ANDROID-EINK-REPORT.md`。
- fonts：仅 `ReaderFonts.kt`、`ReaderTypefaces.kt`、`ReaderScreen.kt`、字体 assets（ttf + OFL）、字体测试、报告。
- progress：仅 `LibraryRepository.kt`、`RecordSyncCoordinator.kt`、`SidecarStore.kt`、`ReaderScreen.kt`、3 个测试、报告。
- **未发现** `local.properties`、`build/`、`.gradle/`、APK/AAB、截图等构建产物被提交；全部改动均落在白名单内。
- 注意：fonts worktree 未跟踪的 `docs/REVIEW-ANDROID-FONTS.md`、`docs/screenshots-font-verify/` 与 progress worktree 未跟踪的 `docs/REVIEW-ANDROID-SERVER-PROGRESS.md` **未被提交**，不会随分支合并进入 main。若需要保留评审材料，需另行决定是否提交。

## 7. 正式合并与最终验收命令（供主工作区执行）

```bash
cd /Users/leo/Desktop/Bookself-Android
git status --short                     # 应为空；本报告为未跟踪文件
git merge --no-ff fix/android-eink-pagination
git merge --no-ff fix/android-fonts
git merge --no-ff fix/android-server-progress

# 本机 arm64 JDK 17.0.21.1 在当前 macOS 15.7.5 上启动即 SIGBUS；验收需用可用的 x86_64 JDK：
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/jdk-17.0.21.1+2/Contents/Home
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain

ls -l app/build/outputs/apk/debug/app-debug.apk   # 预期约 42.9 MB
```

合并后 APK 预期 42,928,656 bytes（±构建差异），相对基线 35,714,610 增加约 7.2 MB，属于字体资源预期增量。

## 8. 环境备注

- 本机 `/Users/leo/Library/Java/JavaVirtualMachines/jdk-17.0.21.1+2`（arm64 Temurin）以及临时下载的 arm64 JDK 21 均在 `java -version` 阶段崩溃：`SIGBUS ... CodeHeap::allocate`（macOS 15.7.5 / Darwin 24.6.0）。改用 x86_64 Temurin 17（Rosetta）后 Gradle 构建与单测正常。正式验收若直接使用默认 JDK 会失败，需指定上述 `JAVA_HOME` 或安装可用 JDK。
- 预演克隆与基线 worktree 位于 `/Users/leo/.hermes/cache/scratch/`，可随时删除；主工作区与三个 worktree 分支未被修改。
- 本报告写在主工作区 `docs/` 下但**未 commit**，主工作区 `git status` 仅显示该未跟踪文件。
