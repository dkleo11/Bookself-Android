# UI 层修复 · 第二轮（Android）

> **Superseded by `9a5041a`（发布源写死为官方地址）**：本文件 P0-2 记录的「软件源 / 发布页可编辑、清空不请求」已被后续决定取代，现行契约见 `docs/PARITY.md` 的「软件更新检查」一节。以下内容仅作历史记录保留，不再作为实现依据。

范围：`app/src/main/java/com/leo/bookself/ui/**`。基线为工作区已有的未提交改动（未做任何 checkout / reset / stash / commit）。

## 1. 核对结果：审计报告里的 P0 / P1 全部已在当前源码中修好

| 条目 | 现状（文件:行） | 依据 |
| --- | --- | --- |
| P0-1 导入绑定页面协程 → 孤儿书 | `LibraryScreen.kt:337-339` 调 `library.startImport(uris)`；`:342-362` 结果走仓库 StateFlow（`library.importResult` / `importRunning`），页面销毁后回来补弹 | 长任务与落库都在仓库 scope，页面只观察状态 |
| P0-2 更新源硬编码、无条件请求 | `SettingsScreen.kt:872-895` 软件源 / 发布页可编辑；`UpdateChecker.kt:231-242` 读配置，`:274-275`、`:291-296` `feedUrl.isBlank()` → 只更新状态行「未配置更新源，未发起更新检查。」不发请求 | 与 PARITY 契约一致 |
| P1-1 下载绑页面协程 + 主线程写缓存 | `DetailScreen.kt:104-150` `produceState` 在 IO 算 `needsDownload`，`startDownload()` → `library.startDownload(current)`（仓库任务） | 页面离开不再取消下载 |
| P1-2 亮度滑杆无状态 | `ReaderScreen.kt:735-737` `brightnessState`（`mutableFloatStateOf`，-1 映射 0.5），`:1560-1565` 传入并回写；`DisposableEffect` 恢复原亮度 | 拖动拇指跟手 |
| P1-3 文件夹浏览根目录按返回弹设置页 | `FolderBrowserScreen.kt:77` `BackHandler { if (canGoBack) parent() else onBack() }`（始终注册） | 与左上角箭头同一条路 |
| P1-4 收藏夹写操作绑页面协程 | `LibraryScreen.kt:318-332` 状态来自 `library.collectionState`（仓库串行队列），页面只观察 `busy/error/created` | 写操作不随组合取消 |

结论：P0/P1 无「未修」条目，因此本轮按下述用户影响排序修了 6 条 P2（状态丢失 / 记录误判 / 空态误判 / 无障碍）。

## 2. 本轮已修 6 条

1. **P2-3 筛选与收藏夹选中态在切 Tab / 旋转后静默重置**
   `LibraryScreen.kt:149`、`:169`：`filter` 与 `selectedCollectionId` 改 `rememberSaveable`（原来 `remember`）。收藏夹 id 在加载时已有 `takeIf { collections.any { it.id == id } }` 校验，旧 id 不会污染列表。
2. **P2-20 正文解析失败时错误页仍写「尚未下载到本机」**
   `ReaderScreen.kt:192` 新增 `UnavailableText(title, message)`；`:667`（未下载）、`:684`（解析失败→标题「无法解析正文」+ 重新下载/换文件提示）；`:832-834` 按类别渲染标题与正文。
3. **P2-23 清空既有笔记再保存只关对话框，旧笔记仍在**
   `ReaderScreen.kt:2030-2065`：编辑既有笔记且文本为空 → 从 `record.notes` 移除 + `persistRecordNow()` + Toast「已删除笔记」；新建空内容时「保存」按钮 disabled。
4. **P2-24 从「更多 → 搜索书籍」进入会继承上次选区搜索的词**
   `ReaderScreen.kt:1467-1470`：菜单入口先 `searchDraft = ""`；选区入口（`:1195-1198`）仍带入非空初始词。
5. **P2-25 重点标示色块无可读名称、命中区 36dp**
   `ReaderScreen.kt:1975-2010`：外层 48dp 命中区 + `semantics { contentDescription = "标示颜色：$name"; role = Role.Button }` + `onClickLabel`，视觉仍是 36dp 圆点（不变）。
6. **P2-30 更多操作按钮没有节点名称**
   `CommonComponents.kt:238-245`：`BookOverflowMenu` 点击容器加 `semantics { contentDescription = "${book.title} 更多操作"; role = Role.Button }`（原来只有 `onClickLabel`，TalkBack 读不出控件名）。仅语义，无尺寸/视觉改动。

## 3. 验证

- `./gradlew :app:compileDebugKotlin` → BUILD SUCCESSFUL
- `./gradlew :app:testDebugUnitTest` → 554 tests / 0 failures / 1 skipped（与基线一致）

## 4. 未做 / 需要父代理决定

- P2-21（页码行不随工具栏显隐）、P2-22（横屏双页书签只标左页）：涉及版式与触摸几何，验收依赖 `scripts/verify_reader_footer.py`（adb/模拟器），本轮禁止用 adb，未改。
- P2-17 / P2-18（阅读器分页防抖、会话提升到 ViewModel）：改动面与回归风险大，超出本轮 6 条预算。
- P2-1 / P2-2 / P2-13 / P2-14 / P2-28 / P2-29 / P2-4 等经核对当前源码已修或属数据层（`services/`、`data/`，另一代理负责），未再改。
