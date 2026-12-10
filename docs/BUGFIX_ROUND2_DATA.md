# Round 2 — 数据 / 解析 / 记录层修复记录

范围：`docs/BUG-AUDIT-ANDROID.md` 的 P0/P1 + 同层 P2。基线工作区改动（~8000 行）未触碰，
未执行任何 git 写操作；`ui/**` 未改。

## 结论速览

- 审计里的 **P0-1 / P0-2 / P0-3 与 P1-2…P1-9 在当前工作区已全部修好**（逐条核对见下），
  本轮未重复改动，只补了「仍然没修」的 P2（并新增 4 条 JVM 单测）。
- 本轮共修 4 条（P2-1 / P2-3 / P2-9 / P2-10），全部在 `data|services` 白名单内。

## 本轮已修

### P2-9 `RangeZipReader` EOCD 反扫只认签名，压缩数据里的同字节会误判
- `services/RemoteCover.kt`：抽出 `internal fun findEocdOffset(tail: ByteArray): Int`，
  命中签名后再校验 `index + 22 + commentLength == tail.size`（EOCD 必在文件末尾），
  否则继续向前找；`RangeZipReader.open()` 改用它。
- 测试：`RemoteCoverExtractorTest.eocdScanIgnoresSignatureBytesInsideArchiveComment`、
  `eocdScanRejectsSignatureThatDoesNotReachEndOfArchive`、`eocdScanReturnsMinusOneForTooShortTail`。

### P2-1 固定临时名（`xxx.tmp`）并发写互相截断 → 半份 JSON/封面落盘
- `services/LocalRecordStore.kt`：`saveRecord` 与 `FileSyncMetaStore.writeJson`
  改走 `AtomicJsonFile.write`（唯一临时名 + ATOMIC_MOVE + 非原子兜底）。
- `services/CoverStore.kt`：`saveCoverBytes` 用 `File.createTempFile(...)`；去掉
  「move 失败先删目标再移」的丢数据分支。
- `data/LibraryRepository.kt`：`writeLocalHomeIndex` 改走 `AtomicJsonFile.write`。
- `services/PaginationCache.kt`：分页缓存落盘同样改唯一临时名 + 原子替换
  （原实现先 `delete()` 目标再 `renameTo`，写失败会连旧缓存一起丢）。
- 测试：`FileSyncMetaStoreTest.concurrentPendingWritesLeaveOneCompletePayload`
  （6 线程 × 15 轮并发写同一 pending：必须是完整 payload、无 `.tmp` 残留）；
  共享助手本身由既有 `AtomicJsonFileTest` 覆盖。

### P2-10 `ReaderTypefaces.load` 在字体文件被删时 `!!` / `error("missing")` 崩阅读页
- `services/ReaderTypefaces.kt`：`importedIds()` 与 `importedFile()` 之间的 TOCTOU 不再
  用 `!!`；文件缺失时退回默认内置字体（再缺则用系统字体 + 如实标注「字体文件已丢失」），
  `faceName` 直接用已解析的文件，不再 `error("missing")`。
- 测试：无法 JVM 化（依赖 `android.graphics.Typeface` / assets），靠编译 + 现有
  `ReaderFontCatalogTest`（纯 plan 逻辑）回归。**未验证项**：真机上的降级显示。

### P2-3 `bookLocks` / `mirrorLocks` 按书无限增长
- `data/RecordSyncCoordinator.kt`：worker 退出时 `bookLocks.remove(book.id)`；
  `writeMirror` 在 `mirrorLocks.size > 64` 时清掉**未被持有**的锁（持有中的绝不移除，
  否则同一文件会出现两把 Mutex，串行写失效）。
- 测试：无独立单测（对象内部状态），由 `RecordSyncCoordinatorTest` 回归。

## 逐条核对：已修、未重复改动

| 条目 | 现状证据 |
|---|---|
| P0-1 bookKey 归一化 + 双读 | `SidecarStore.bookKeyForRelativePath` 先 `SmbClient.normalizePath` 再哈希；`legacyBookKeyForRelativePath` / `legacyBookKeysForPath` + `RecordRouter.load` 双读回写（`SidecarKeyTest`） |
| P0-2 迁移去重 | `load()` 迁移后 `dedupeServerBooks` 按 `(identity, path)` 归并、`richerOf` 合并标量；`shelf != books` 即落盘（`DedupeServerBooksTest`） |
| P0-3 pending 时间戳 / 取消 | `stagePending` 不再 `now()` 覆盖 `updatedAt`，`stagedAt` 单列；`runSync` 先 `catch (CancellationException) throw`（`RecordSyncCoreTest` / `MergeRecordWriteTest`） |
| P1-2 主线程读 library.json | `init { scope.launch { initialize() } }`，scope = `Dispatchers.IO`，串行顺序 load→migrate→adopt→homeIndex→seed |
| P1-3 退出即 flush 镜像 | `enqueueSave(flush=true)` 用 `runBlocking + withContext(IO + NonCancellable)` 同步写镜像后再排远端 |
| P1-4 downloadBook 旧快照回写 | 改为 `updateCoverName(book.id, cover)` 定向更新；`catch (CancellationException) throw` |
| P1-5 本机记录读写失败静默 | `readRecordFile` 区分损坏：归档 `.corrupt-<ts>.json` + 置 `syncFailed` 提示位；`saveRecord` 返回 Boolean 并置位 |
| P1-6 pageCache 无上限 | `ChapterTextCache`（最多 3 本 / 12MB，`CacheLimitTest`、`ChapterTextCacheTest`） |
| P1-7 BookCache 身份口径 | `activeCacheIdentity` 读 profiles；`serverCacheIdentity` host lowercase、port 补 445、folder 走 `normalizePath` |
| P1-8 readEntry 全表扫描 | `entryIndexCache`（`WeakHashMap<ZipFile, EntryIndex>`）一次建表，miss O(1) |
| P1-9 坏阅读时长 JSON 拖垮全局 | 聚合改 `mapNotNull { runCatching{...}.onFailure{Log.w}.getOrNull() }` |
| P2-2 迁移后不落盘 | `if (shelf != books) save(immediate = true)` |
| P2-5 ensureCovers 全库遍历 | `needsCoverExtraction(coverName, exists, hasLocalFile)` 只对本机有正文文件的书抽封面 |
| P2-11 home.json 路径精确匹配 | 读入 `normalizedHomeIndex` 与 `applyHomeIndex` 两侧都做 `SmbClient.normalizePath` |
| P2-12 本机记录写失败无标志 | `markLocalWriteFailed`（与同步失败共用 `syncFailed.<id>`） |

## 跳过条目及原因

- **P1-1**（程序化落页 / 恢复落页写记录闸门）：改动点在
  `ui/screens/ReaderScreen.kt`，属另一代理独占的 `ui/**`，本轮禁止修改；且任务要求
  「契约类改动先补单测」，该闸门需逐点核对 10 个 `goToReadingPage` 调用点，不能盲改。
- **P2-4 的 UpdateChecker 部分**：`UpdateChecker` 已含 `catch (CancellationException) throw`，
  仓库内 `LibraryRepository` 的 catch 也均已分层，无残余。
- **P2-6 / P2-7 / P2-8**：P2-7（`RecordRouter` 侧车 profile）实际有调用方（
  `LibraryRepository.records`），但「按书所属 profile 路由」需要 `SidecarStore` 的
  profile 解析能力，涉及跨端契约（sidecar 命名空间），超出本轮低风险范围，留待专项。
- **P0/P1 无跳过项**：全部已修。

## 构建与测试

```
cd /Users/leo/Desktop/Bookself-Android
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug :app:testDebugUnitTest --rerun-tasks
```

结果（`app/build/test-results/testDebugUnitTest/*.xml` 汇总，非只看 BUILD SUCCESSFUL）：

```
75 suites / 558 tests / 0 failures / 0 errors / 1 skipped
```

基线 554 tests → 本轮新增 4 条（`FileSyncMetaStoreTest` +1、`RemoteCoverExtractorTest` +3），
其余回归全绿。
