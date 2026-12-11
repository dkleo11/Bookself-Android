# Android 收藏夹删除 / 重命名 收口报告

- 仓库 / 工作树：`/Users/leo/Desktop/.bookself-wt/android-collections`
- 分支：`feat/android-collections`（未 push）
- 起点：`2e09fb5`「feat(library): 收藏夹支持删除与重命名」（基于旧基分支 `0b8c78b`，实现未验证）
- 合并：`b657b76` merge `integration/android-latest`（`40dc17f`）——**无冲突**
- 本轮收口提交：`9f71922`「feat(library): 收藏夹写前合并 + 原子写，删除/重命名补齐校验与单测」
- iOS 对照：Bookself 仓库 `7caa24c`（分支 `feat/ios-collections`）

## 一、验盘结论（2e09fb5 已具备，予以保留）

| 需求 | 实现位置 | 状态 |
|---|---|---|
| Store 删除 / 重命名 + 名称校验（trim、1–80 码点、重名拒绝） | `ShelfCollectionStore.kt` 的 `ShelfCollectionRules` + `delete/rename` | 已有，保留 |
| Repository 串行队列与 UI 状态迁移（`selectedCollectionId / renamedId / deletedId`） | `LibraryRepository.CollectionUiState` + `collectionStateAfterDelete/Rename` | 已有，保留 |
| 收藏夹管理入口（行尾「…」菜单：重命名 / 删除） | `LibraryScreen.CollectionsSheet` / `CollectionRowMenu` | 已有，保留 |
| 删除确认框、重命名对话框（预填旧名、失败就地提示不关框） | `LibraryScreen` 两个 `AlertDialog` | 已有，保留 |
| 删除当前选中收藏夹 → 回到「全部」 | 仓库把选中项置空，UI 读仓库状态 | 已有，保留 |

合并 `integration/android-latest` 只带来字体（宋体/圆体随包）、E-Ink 分页提速与阅读器改动，
与收藏夹相关 4 个文件零重叠，`git merge` 一次通过。

## 二、本轮补齐

1. **写入改为「读 → 改 → 原子写」，跨设备不再互相覆盖**
   - 新增 `applyCollectionEdit(local, remote, edit)`：与 iOS `ShelfCollectionMerge.apply` 逐项对应，
     意图含 `Create / Add / Remove / Delete / Rename` 五种；`persist` 先重读远端最新快照再按意图重放，
     只改这次操作碰到的收藏夹。
   - 旧实现 `save()` 直接覆盖本机快照：两台设备同时改不同收藏夹时后写的一方会抹掉前一次的成员。
2. **服务器侧改走原子写**：`SmbClient.writeFileAtomically`，并把上一份可解码内容写成 `.bak`
   （旧实现是 `writeFile` 裸覆盖，写一半断线会留下一份无法解码的 `collections-v1.json`）。
3. **重名语义（与 iOS 同口径，两层）**
   - 用户手动重命名撞名 → 拒绝并提示「当前书库已有同名收藏夹，请换一个名称。」（iOS `duplicateName` 同款）；
   - 写前合并阶段撞名（另一台设备同时改名/新建了同名收藏夹）→ 成员取并集并进同名那份、移除原 id，
     文件里不会留下两份同名。
4. **可测性重构**：抽出 `ShelfCollectionStorage` 端口（本机 = `SharedPreferences`，服务器 = SMB sidecar），
   Store 可在 JVM 单测里跑完整读改写（新增 `internal` 构造，生产构造签名不变）。
   缺失文件识别扩展到 `FileNotFoundException / NoSuchFileException`，其余读失败照旧抛出（不当空列表写回）。
5. **UI 文案对齐 iOS**：重命名对话框补「名称需为 1 至 80 个字符，且不能与其它收藏夹重名。」，
   确认按钮由「保存」改为「重命名」。
6. **选中项回退覆盖两种来路**：删除的正是选中项、以及「另一台设备删掉了当前选中项」，
   都由 `collectionStateAfterDelete/Rename` 在剩余列表里找不到 id 时置空。

## 三、测试

新增 / 补充：

- `app/src/test/java/com/leo/bookself/services/ShelfCollectionStoreTest.kt`（18 条）
  - 删除：只删目标并落盘、原子写与 `.bak`、删不存在的 id 报友好错误、另一台设备同时加的成员不被覆盖；
  - 重命名：trim 落盘、成员不变、空名 / 81 码点拒绝、与其它收藏夹重名拒绝、改回本名允许、用远端最新快照改名；
  - 写前合并：重名合并（成员并集 + 移除原 id）、不复活被别处删掉的收藏夹、同 id / 同名的 create 合并、
    add 保留本机独有收藏夹、remove 只动目标 key、delete 不误删本机新建；
  - 边界：缺失文件按空列表并可首写、toggle 增删、规则层 delete/rename。
- `app/src/test/java/com/leo/bookself/data/CollectionStateTest.kt`（6 条，新增 2 条）
  - 删除选中项回「全部」、删除别的收藏夹保持选中、重命名保持 id/选中/成员；
  - 新增：重命名被合并掉原 id 时选中项回退、远端变化导致选中项消失时回退。
- `app/src/test/java/com/leo/bookself/services/ShelfCollectionTest.kt`（9 条，2e09fb5 原有）

验证命令与结果（`--rerun-tasks` 强制全量重编重跑）：

```
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
cd /Users/leo/Desktop/.bookself-wt/android-collections
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --rerun-tasks
```

- `BUILD SUCCESSFUL`，22 个任务全部 executed；
- `app/build/test-results/testDebugUnitTest/*.xml` 汇总：**96 个 suite、790 条测试、0 failures / 0 errors、1 skipped**（skip 为既有用例，与本轮无关）。

## 四、残留风险

1. **交互式重命名撞名是「拒绝」不是「自动合并」**：与 iOS Store 一致，真正的合并发生在写前合并层
   （跨设备并发场景）。若产品口径要求「用户手动改成同名就直接合并成一册」，需要两端一起放开
   `ShelfCollectionRules.validateName` 的重名分支，并同步改 iOS 的 `duplicateName`——本轮按 iOS 行为实现。
2. **整份文件仍是 last-writer-wins**：写前重读把并发窗口从一个操作时长缩到一次 SMB 读，
   但不是 CAS；两台设备几乎同时写同一份收藏夹仍可能丢一次成员（iOS 同一限制）。
3. **未做装机验收**：按任务要求不占用模拟器（`emulator-5554` 归 PDF 代理），UI 只到编译级 + 单测级验证，
   删除/重命名对话框、行尾菜单的实际观感与点击链路未在设备上跑过。
4. **收藏夹文件损坏没有 `.bak` 回退**：原子写能防止写坏，但历史遗留的半份 JSON 仍会让 `load` 抛错
   （页面显示「收藏夹读取失败：…」，不会静默清空）。iOS 同样只写 `.bak` 不读 `.bak`，如需恢复需两端一起加。
5. **删除选中收藏夹后只清收藏夹筛选**：Android 的「已读完 / PDF」筛选是独立维度，不会像 iOS 那样一并复位到 `all`；
   这是既有信息架构差异，非本轮引入。
6. 本轮未 push，未打 tag。
