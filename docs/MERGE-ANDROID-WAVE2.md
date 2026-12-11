# Android Wave 2 集成报告（integration/android-wave2）

- 仓库 / 工作树：`/Users/leo/Desktop/.bookself-wt/android-wave2`
- 集成分支：`integration/android-wave2`（base `40dc17f`「merge: android sync+features」）
- 集成时间：2026-12-11 12:5x CST
- 结果：**compileDebugKotlin / testDebugUnitTest / assembleDebug 全部 BUILD SUCCESSFUL（1m 44s，41 tasks executed）**
- 单测：**96 个测试套件 / 796 条用例，0 失败、0 错误、1 跳过（环境门控，非回归）**
- 产物：`app/build/outputs/apk/debug/app-debug.apk`，42,994,192 字节（约 41.0 MiB），`com.leo.bookself`，versionCode 4 / 1.1.0
- `integration/android-latest` 未改动（仍为 `40dc17f`）。

## 一、合并顺序与提交

| 步骤 | 操作 | 结果 | 提交 |
|---|---|---|---|
| 0 | 起点 `integration/android-wave2` | 工作树干净 | `40dc17f` |
| 1 | `git merge feat/android-collections` | **Fast-forward** `40dc17f..bd08abc`，8 文件 +1323/−62 | `bd08abc` |
| 2 | `git merge fix/android-syncstate` | 普通合并（ort 策略），3 文件 +428/−1 | 合并提交 `b68c957` |
| 3 | 写本报告并提交 | — | 见 `git log -- docs/MERGE-ANDROID-WAVE2.md` |

两个分支的收口提交：

- `feat/android-collections` @ `bd08abc`「docs: Android 收藏夹删除/重命名收口报告」，功能提交 `9f71922`
- `fix/android-syncstate` @ `f82e854`「docs: 校准报告中的最终行号」，修复提交 `008253f/bf2feea/43e94b2`

相对 base 合计：11 个文件、+1751/−63。

## 二、冲突情况：预期冲突未发生

任务预判冲突在 `data/RecordSyncCoordinator.kt` 与 `ui/screens/LibraryScreen.kt`（收藏夹菜单 vs 同步状态）。实际两分支**改动文件集合不重叠**：

- collections：`LibraryRepository.kt`、`ShelfCollectionStore.kt`、`LibraryScreen.kt` + 3 个测试类 + 2 份文档；
- syncstate：`RecordSyncCoordinator.kt` + `RecordSyncCoordinatorChainTest.kt` + 文档。

因此步骤 2 由 Git 自动合并，**零文本冲突、无冲突标记、无需手工解冲突**（已全仓 grep `<<<<<<<` / `>>>>>>>`，源码中不存在）。合并结果对两方语义做了逐处核对：

| 语义 | 合并后证据 |
|---|---|
| 收藏夹删除 / 重命名 / 行尾菜单 / 对话框 | `LibraryScreen.kt:175-178` 状态、`:302` `renameCollection`、`:327` `deleteCollection`、`CollectionRowMenu` 与两个 `AlertDialog` 均在 |
| 收藏夹选中项由仓库持有（删除选中项回「全部」） | `activeCollectionState` / `library.selectCollection(...)` 调用保留 |
| 同步状态角标仍由 `RecordSyncCoordinator.ui` 驱动 | `LibraryScreen.kt:163` `library.recordSync.collectAsState()`、`SyncStatusBadge` 引用保留 |
| pull 后按磁盘证据对账 | `RecordSyncCoordinator.kt:1212` 调用 `reconcilePullStates`，`:1246` 实现完整 |
| seed 不再覆盖更新状态 | `:163-164` `stateSeq/stateRevs`、`:1310` `seed`、`:1678` `publish` 序号分配均在 |

两分支对 `RecordSyncCoordinator` 的公开 API 与 `LibraryScreen` 的同步状态用法均无交叉改动，因此不存在需要二选一保留的语义。

## 三、验证

命令（与任务要求一致，未用模拟器）：

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-wave2
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug
```

结果：

- `:app:compileDebugKotlin` 成功；仅 4 条既有 deprecation 警告（`statusBarColor` / `navigationBarColor` / `KeyboardArrowRight` / `SOFT_INPUT_ADJUST_RESIZE`），无错误、无 Unresolved reference。
- `:app:testDebugUnitTest` 成功，从 `app/build/test-results/testDebugUnitTest/*.xml` 汇总：
  - **套件 96，用例 796，failures 0，errors 0，skipped 1**
  - 跳过项：`com.leo.bookself.services.NasInteropTest#readIosRecordAndWriteBackOverSmb` —— 由 `assumeTrue` 以 `BOOKSELF_NAS_FOLDER` 等环境变量门控的真实 SMB 互操作测试，两分支均未改动该文件，属**既有环境跳过，非本次回归**。
  - 失败列表：**无**。
  - 新增分支测试均实际执行：`ShelfCollectionStoreTest` 18、`ShelfCollectionTest` 9、`CollectionStateTest` 6、`RecordSyncCoordinatorChainTest` 45，全部 0 失败。
- `:app:assembleDebug` 成功，产出 `app/build/outputs/apk/debug/app-debug.apk`（42,994,192 字节，约 41.0 MiB）。

## 四、残留风险

1. **对账范围有限**：`reconcilePullStates` 只在 `pullRecords` 结束时、对本次扫描到的 `books` 生效；被过滤或不可同步的书不会重算状态，可能停留在上一轮内存值。属 DESIGN 一致行为，非合并引入。
2. **有意不覆盖的状态**：`CONFLICT`、`IN_PROGRESS`、正在跑 worker 的书、以及 Unconfirmed 已在循环内发布具体原因的书，对账时跳过。若进程在 `IN_PROGRESS` 中途被杀，状态只在内存，进程重启后由 `seed` 重建，无跨进程残留。
3. **状态不持久化**：同步状态是内存 StateFlow，冷启动靠 `seed` 按 mirror / baseline / pending 磁盘证据推导；baseline 缺失时「有镜像无基线」会判为待推（未同步），与两分支报告所述口径一致。
4. **收藏夹原子写依赖 SMB 侧 `writeFileAtomically` 语义**：单测使用 `ShelfCollectionStorage` 假端口覆盖读改写与 `.bak`，真实 NAS 行为仅由 1 条环境门控 interop 测试覆盖（本次跳过）。
5. **未做 release 构建、未真机/模拟器验证 UI**：按要求未使用 `emulator-5554`（被 PDF 代理占用）；JVM 单测不覆盖 Compose 实际渲染与真实服务器网络。
6. **文档行号偏移**：两份分支报告中的行号是各自分支视角，合并后 `RecordSyncCoordinator.kt` / `LibraryScreen.kt` 行号有偏移；本报告行号以合并后主线为准。
7. **未 push**：全部提交仅存在于本地 `integration/android-wave2`，未推送远端。

## 五、结论

`feat/android-collections`（`bd08abc`）与 `fix/android-syncstate`（`f82e854`）已按序合入 `integration/android-wave2`，无文本冲突；收藏夹删除/重命名与 pull 后同步状态对账两套语义并存。全量 JVM 单测 796 条 0 失败（1 条既有环境跳过），Debug APK 构建成功，具备推送与后续真机验收条件。
