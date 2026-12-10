# Android 端 Bug 审计（只读快照）

- 仓库：`/Users/leo/Desktop/Bookself-Android`，基线提交 `a2fefe0`，工作区有未提交改动（本次审计只读，未改任何源码）。
- 审计范围：`app/src/main/java/com/leo/bookself/services/`、`data/`、`model/`、`ui/screens/ReaderSession.kt`、`ui/screens/ReaderGestures.kt`；为核对历史坑，少量引用 `ui/screens/ReaderScreen.kt` 与 `ui/screens/LibraryScreen.kt`（引用处已标注「越界」）。
- 事实源：iOS `/Users/leo/Desktop/Bookself`（`ReaderSyncCoordinator.identity`、`BookCache.serverIdentity`、`SidecarStore.bookKey`、`ReaderPageLogic`、`LibraryStore.stableRemoteID`）。
- **快照说明**：审计过程中 `data/LibraryRepository.kt` 与 `data/RecordSyncCoordinator.kt` 正被并发修改（本会话内两次变大：1046 → 1116 行；`RecordSyncCoordinator` 607 行）。本文行号以写作时刻的文件为准，同时给出原文片段，行号漂移时以片段检索：
  - `LibraryRepository.kt` sha256 `728dc955…4ebe`（1116 行）
  - `RecordSyncCoordinator.kt` sha256 `94ad467c…9675`（607 行）
  - 其余文件在本次审计期间未变。
- 分级：P0 = 数据丢失 / 串库 / 崩溃 / 跨端契约不一致；P1 = 功能静默失效或难以察觉的错误行为；P2 = 健壮性 / 性能 / 代码质量。

---

## P0

### P0-1 服务器记录 bookKey 不做 SMB 路径归一化，与 iOS 契约不一致
**文件:行** `services/SidecarStore.kt:132-133`

```kotlin
fun bookKeyForRelativePath(path: String): String =
    Hashing.sha256Hex(path.trim()).take(24)
```

iOS（事实源）`Bookself/Services/SidecarStore.swift:267-272`：

```swift
static func bookKey(forRelativePath path: String) -> String {
    let trimmed = path.trimmingCharacters(in: .whitespacesAndNewlines)
    let normalized = trimmed.isEmpty ? "" : SMBClient.normalizedPath(trimmed)
    let digest = SHA256.hash(data: Data(normalized.utf8))
    return digest.prefix(12).map { String(format: "%02x", $0) }.joined()
}
```

**用户可见后果**
同一本书在服务器上会存在两份 `<bookKey>.json`：Android 写 A 文件，iOS 读写 B 文件。表现为「在 iPad 上读了几章、回到 Android 打开却是旧页码 / 新加的书签在另一端看不到」，而且服务器 `.bookself/records/` 里堆积永不合并的孤儿记录。`home.json` 的 `bookKey` 由同一函数派生（`LibraryRepository.kt:638-660` 的 `homeIndexFromBooks`），因此首页「最近阅读」也会出现同一本书两条互不合并的条目。

**根因**
iOS 先 `SMBClient.normalizedPath()`（补前导 `/`、折叠 `//`、去 `./`、`..`、`\`→`/`）再哈希；Android 只 `trim()`。路径一旦不是规范形态（无前导 `/` 的旧数据、`/dir//x.epub`、`/dir/./x.epub`、末尾带 `/`、反斜杠），两端哈希不同。`load()` 的迁移（`LibraryRepository.kt:292-302`）只补「没有前导 `/`」这一种，其它非规范形态原样保留。

**修法**
```kotlin
fun bookKeyForRelativePath(path: String): String =
    Hashing.sha256Hex(SmbClient.normalizePath(path)).take(24)
```
并做一次性双读：`loadRecord` 先按新 key 读，miss 时按旧 key（`sha256Hex(path.trim()).take(24)`）读，命中即用新 key 回写一份、旧文件写空墓碑（`deleteRecord` 已是「空文件 = 无记录」语义，`SidecarStore.kt:205-209`）。`recv` 侧同理：`RecordRouter`、`RecordSyncCoordinator.mirrorKey`、`homeIndexFromBooks` 都走这一个函数即可，无需逐处改。

**修复风险**
- 只改函数会让非规范路径的旧记录「读不到」，必须先上双读回退，否则升级瞬间老用户进度丢失（比现状更糟）。
- 正常路径（refresh 出来的 `entry.path` 已规范）哈希不变，绝大多数用户无感；测试 `SidecarKeyTest.kt` 需补「非规范路径 == 规范路径」的用例。

---

### P0-2 id 迁移不幂等去重：两条同路径记录会被算成同一个 id → 书架崩溃 / 更新写错书
**文件:行** `data/LibraryRepository.kt:265-302`（`load()` 迁移）与 `data/LibraryRepository.kt:233-261`（`adoptLegacyServerIdentity()`）；崩溃点在 `ui/screens/LibraryScreen.kt:553-556`（越界引用）

```kotlin
// load()
if (book.originResolved == BookOrigin.server && path != null && !path.startsWith("/")) {
    val normalized = SmbClient.normalizePath(path)
    val identity = book.remoteShelfIdentity ?: fallbackIdentity
    val newID = identity?.let { Book.stableRemoteID("$it\u0000$normalized") } ?: book.id
    book.copy(remotePath = normalized, id = newID)
}
// adoptLegacyServerIdentity()
val newID = if (legacyID) Book.stableRemoteID("$ownIdentity\u0000$path") else book.id
```

`LibraryScreen`：

```kotlin
itemsIndexed(items = visibleBooks, key = { _, book -> book.id })
```

**用户可见后果**
历史坑 1 的症状正是「`书.epub` 与 `/书.epub` 两套记录」。这类用户 `library.json` 里可能同时存在两条指向同一文件的记录（旧版本按未归一化路径写的 `x.epub`，以及后来 refresh 写的 `/x.epub`）。本次迁移把前者的 `remotePath` 归一化并重算 id，两条就得到**完全相同的 id**：`LazyColumn` 的 key 重复 → Compose 抛 `IllegalArgumentException: Key ... was already used`，**进入书库即崩溃**；即使不崩，`update(book)` 用 `indexOfFirst { it.id == book.id }`（`LibraryRepository.kt:391-407`）只会改第一条，两条记录的进度互相打架。

**根因**
迁移只做「路径归一化 + id 重算」，没有做「归并同 (identity, path) 的重复书」。`refreshRemoteLibrary` 会按 `indexServerBooksByPath` 去重（`LibraryRepository.kt:534-536`，重复路径保留先出现的一条），但那只在 refresh 之后生效；`load()` 到首次 refresh 之间窗口内书架已经重复。

**修法**
`load()` 迁移后、`_state` 赋值前，按 `(remoteShelfIdentity ?: fallbackIdentity, remotePath)` 归并：

```kotlin
val merged = LinkedHashMap<String, Book>()
for (book in shelf) {
    if (book.originResolved != BookOrigin.server) { merged["local:${book.id}"] = book; continue }
    val key = "${book.remoteShelfIdentity.orEmpty()}\u0000${book.remotePath.orEmpty()}"
    val prev = merged[key]
    merged[key] = if (prev == null) book else richerOf(prev, book) // 取 lastOpened 较新者，合并 progress/currentPage/bookmarks 来源
}
shelf = merged.values.toList()
```
并把「是否有归并」也算进 `changed`，`save(immediate = true)` 落盘（同时修 P2-3 的永假条件）。归并保留哪一条要按 `lastOpened ?: dateAdded` 取较新，另一条的进度只在较新者进度明显更旧时才采用。

**修复风险**
- 归并会「删掉」一条书架记录，必须先把两条的标量合并（progress/currentPage/pageCount/isFinished/finishedUpdatedAt 取较新，collection/coverName 取非空），否则等于丢掉一条记录的状态。
- 与服务端 `bookKey` 无关（按路径算），所以不会影响侧车记录；只影响本机 `library.json`。

---

### P0-3 失败暂存把 `updatedAt` 改成 `now()`，且把 `CancellationException` 当网络失败：断网设备的旧进度能覆盖另一台设备的新进度
**文件:行** `services/SidecarStore.kt:506-511`（`runSync` 读远端）与 `services/SidecarStore.kt:570-577`（`stagePending`）

```kotlin
val remoteNow = try {
    remote.loadRecord(bookKey)
} catch (e: Exception) {          // ← 这里把 CancellationException 也吞了
    return stagePending(bookKey, local, e)
}
...
private fun stagePending(bookKey: String, record: BookRecord, error: Throwable): SyncOutcome {
    val staged = cleanRecordForWrite(record).copy(
        updatedAt = now(),        // ← 写失败却把时间改成「现在」
        deviceName = record.deviceName.ifBlank { deviceName() },
    )
    meta.writePending(bookKey, PendingEdit(staged, reason, now()))
```

**用户可见后果**
1. 手机断网读了几页 → 写远端失败 → pending 记录被打上「现在」的时间戳。两天后联网，iPad 那天读到的最新进度（`updatedAt` 比 pending 旧）在这台手机上被判为「旧的一方」：`mergePendingIntoLocal`（`SidecarStore.kt:600-607`）取 pending 为底，`BookRecordSyncPlanner.plan` 在 `base == null`（该设备从未成功同步过这本书）时不做冲突判定（`SidecarStore.kt:374-378`），直接 `Push`，**把 iPad 的新进度覆盖成手机两天前的位置**。这是跨设备进度的静默回退。
2. 用户退出阅读页导致协程取消时，`catch (e: Exception)` 会把取消当成网络失败：多写一份 pending、UI 闪一次「待重试」，取消语义被破坏（任务要求「CancellationException 不能吞」）。

**根因**
pending 的语义应是「这份内容最后一次被用户读到的时间」，用 `now()` 会让「失败时刻」冒充「内容时刻」；并且 `catch (Exception)` 在 Kotlin 里包含 `CancellationException`（它是 `IllegalStateException` 的子类）。

**修法**
```kotlin
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    return stagePending(bookKey, local, e)
}
...
private fun stagePending(bookKey: String, record: BookRecord, error: Throwable): SyncOutcome {
    val staged = cleanRecordForWrite(record)   // 保留 record.updatedAt
    meta.writePending(bookKey, PendingEdit(staged, reason, now()))  // stagedAt 才是「暂存时刻」
```
另外建议 `BookRecordSyncPlanner.plan` 在 `base == null` 且 `remote != null` 时，只要 `remote.updatedAt > local.updatedAt` 就不要 `Push`（改为 `Pull` 或 `Conflict`），把「无基线」也纳入冲突判定，堵住这条覆盖路径。

**修复风险**
- 改 `stagePending` 的时间戳会改变「pending vs 本机最新镜像」的比较结果，`RecordSyncCoreTest` / `MergeRecordWriteTest` 里依赖 `updatedAt` 的期望要同步改。
- `base == null` 改判冲突会让「首次同步」更容易弹冲突窗；需要与 iOS `BookRecordSyncPlanner` 的行为对齐后再动，否则两端对同一份记录给出不同结论。

---

## P1

### P1-1（历史坑 7 未修）程序化落页 / 恢复落页 / 直接退出都会把「当前页」写成用户读到的位置
**文件:行** `ui/screens/ReaderScreen.kt:499-517`、`:655-686`（越界引用，但属于历史坑复核）

```kotlin
fun goToReadingPage(target: Int, origin: PageChangeOrigin = PageChangeOrigin.Programmatic) {
    val next = readingPageChange(pageIndex, target, pages.size) ?: return
    ...
    pageIndex = next
    persistProgress(next)          // ← 与 origin 无关，一律写记录
}
...
onDispose {
    settleReadingTime()
    if (pages.isNotEmpty()) persistProgress(pageIndex)   // ← 退出即写，哪怕只是打开看了一眼
    persistRecordNow()
}
```

**后果**：换字号 / 旋转重排 / 从别端 locator 恢复落页后再退出，会把「本端这套排版的页首」当成用户位置写进记录（`updatedAt` 刷新为现在）并推到服务器，覆盖另一台设备更精确的 locator；进度按 `(index+1)/pages.size` 重算，换排版后可能整体偏移。iOS 用 `ReaderPageLogic.canWriteProgress(contentLoaded:contentAvailable:userMovedPage:)`（`ReaderPageLogic.swift:58-60`）把这三类落页全部排除，Android 没有对应闸门。

**根因**：`persistProgress` 没有「是否用户主动移动」的入参；`goToReadingPage` 的 `origin` 只用于快速翻页窗口判定，没有用于写记录。

**修法**：给 `persistProgress` 加闸门，`onDispose` 只在 `userMovedPage` 为真时写：
```kotlin
var userMovedPage by remember { mutableStateOf(false) }
fun persistProgress(index: Int, userMoved: Boolean = userMovedPage) {
    if (!userMoved || pages.isEmpty() || !contentLoaded) return
    ...
}
```
`goToReadingPage` 里 `if (origin == PageChangeOrigin.UserTurn || origin == PageChangeOrigin.UserJump) persistProgress(next)`；内链 / 目录 / 搜索 / 书签跳转按 iOS 口径算「用户主动」（新增 `UserJump`）；恢复落页与重排只更新 `pageIndex` 不写。

**修复风险**：要逐个核对 10 个 `goToReadingPage` 调用点（`ReaderScreen.kt:552/564/905/922/1025/1262/1609/1662/1829/1843`）的 origin 归类，漏一个就会「用户翻了页但不落盘」。

### P1-2 `Application.onCreate` 主线程读整份 `library.json`（外加 EncryptedSharedPreferences 首次解密）
**文件:行** `data/LibraryRepository.kt:158-179`（`init { load() ... }`）、`:265-273`（`readText()` + `decodeFromString`）、`:753-772`（`applyOfflineHomeIndex` → `localHomeIndex` 读文件）；构造点在 `BookselfApp.kt:22`

**后果**：书多的用户（几百本）冷启动会在主线程做一次整文件读 + JSON 反序列化，叠加 `BookCache(context)` / `ServerSettingsStore` 的首次 `EncryptedSharedPreferences` 解密，启动白屏 / ANR 风险随书库线性上升；`ensureCovers` 又是启动即全库遍历（见 P2-5）。

**根因**：`load()` 同步执行，没有先给 UI 一个「加载中」状态再在 IO 补齐。

**修法**：`init` 里先 `_state.value = LibraryUiState(remote = RemoteState.Loading)`，`scope.launch { loadAndPublish() }`；`load()` 内部把解码结果 `withContext(Dispatchers.IO)` 拿到后回主线程赋值。`applyOfflineHomeIndex` / `migrateLegacySyncNamespaces` 一并挪进同一 IO 块，顺序保持 `load → migrate → adopt → homeIndex → seed`。

**修复风险**：首帧书架会短暂为空，`HomeScreen`/`LibraryScreen` 需要容忍空列表（否则闪「书库是空的」）；所有依赖 `loaded == true` 的调用点要确认没有在 init 之后同步读取 `state.value.books` 的逻辑。

### P1-3 服务器书「退出即 flush」并不保证本机镜像落盘，最后一页/书签仍可能丢
**文件:行** `data/RecordSyncCoordinator.kt:193-236`（`enqueueSave` 里 `scope.launch { saveMirror(...) }`）、`:496-508`（`saveMirror`）

**后果**：`flush = true` 只是把 `flushNow` 标记给远端写队列，镜像本身是**另一个协程**异步写的。ON_STOP 里 `persistRecordNow()` 之后进程被系统杀掉（后台清理），镜像可能还没落盘 → 刚翻的那页 / 刚加的书签丢失，与「app 被杀不丢 pending」的承诺不符。

**根因**：镜像写入是 fire-and-forget，没有可等待的完成信号。

**修法**：`enqueueSave` 返回一个 `Job`（或提供 `suspend fun flushMirror()`），`persistRecordNow()` 在 ON_STOP 里 `withContext(NonCancellable)` 直接同步写镜像一次（`writeMirror` 已经是串行 Mutex + 原子写），再排远端队列。

**修复风险**：ON_STOP 里同步写会把 1 次磁盘写放到 UI 回调线程，必须切 IO；`NonCancellable` 用错会让退出流程卡住。

### P1-4 `downloadBook` 用调用方的旧 `Book` 快照整条写回，回退进度
**文件:行** `data/LibraryRepository.kt:787-809` 配合 `:391-407`（`update` 整条替换）

```kotlin
val cover = withContext(Dispatchers.IO) { CoverStore.makeCover(context, book, parser) }
update(book.copy(coverName = cover ?: book.coverName), immediate = true)
```

**后果**：下载 / 抽封面期间若 `applyRecordToShelf`（同步拉到较新进度）或 `applyHomeIndex` 已更新了这本书，`update` 会用旧快照覆盖 `progress/currentPage/lastOpened/isFinished`，表现为「刚同步到的进度又跳回去」。

**根因**：`update()` 是整条替换，没有 merge。

**修法**：改成「只改封面字段」的定向更新：
```kotlin
val current = _state.value.books.firstOrNull { it.id == book.id } ?: return Result.success(file)
update(current.copy(coverName = cover ?: current.coverName), immediate = true)
```

**修复风险**：极小；注意 `update` 对不在书架里的 id 会 Log.w 并丢弃（`LibraryRepository.kt:391-398`），要保留「书已被 refresh 移除时不复活」的语义。

### P1-5 本机记录 / 同步元数据的写入失败全部静默，坏文件被当成「没有记录」
**文件:行** `services/LocalRecordStore.kt:33-43`（读失败 → null）、`:45-77`（写失败只 `Log.e`）、`:202-222`（`FileSyncMetaStore` 同一模式）

**后果**：`Records/<id>.json` 半截 / 编码失败时，`loadRecord` 返回 null，阅读器当作「没读过」从第 1 页开始；用户下一次翻页把这个「空起点」写回，原记录被覆盖 → 进度静默清零，且没有任何提示（Log 只在 logcat）。

**根因**：读路径把「文件损坏」与「没有记录」合并成同一个 `null`；写路径不向调用方回报失败。

**修法**：`readRecordFile` 区分 `Missing` / `Corrupt`：Corrupt 时把文件改名为 `.corrupt-<ts>` 并返回 null（保留现场），同时置一个 `bookself.record.corrupt.<id>` 一次性提示位，阅读器打开时提示「本机记录损坏，已从服务器恢复」。写失败让 `saveRecord` 返回 Boolean，由 `saveRecordAsync` 在 false 时置 `syncFailed` 标志。

**修复风险**：改名会改变 `LocalRecordStore` 的文件布局语义，`FileSyncMetaStoreTest` / `MergeRecordWriteTest` 需要覆盖；提示位要 `consume` 式读取，避免每次开书都弹。

### P1-6 `BookFileParser.pageCache` 全量正文常驻、无上限
**文件:行** `services/BookFileParser.kt:19`（`ConcurrentHashMap<String, List<String>>`）、`:34-52`（`pages()` 写入缓存，只有 `invalidate` 在下载时清）

**后果**：每打开一本书就把**整本章节纯文本**留在 Application 生命周期的内存里（一本 1MB 的 EPUB 解成 String 约 2–4MB UTF-16）。连开 20 本长篇小说即可到几十 MB，低端机 OOM / 被系统杀进程（杀进程又会丢未 flush 的记录）。

**根因**：缓存没有容量上限，也没有在 `ReaderScreen` 关闭时清理。

**修法**：换成 `LruCache<String, List<String>>`（按字符数计量，上限 ~8MB），并在 `LibraryRepository` 暴露 `parser.release(book)` 供阅读器 `onDispose` 调用（或直接把 `pageCache` 只保留最近 2 本）。

**修复风险**：重复打开同一本书会多一次 zip 解析（秒级）；`invalidate(book)` 的现有调用点要保留。

### P1-7 `BookCache` 的身份来自「旧单配置」prefs 键，与 `serverIdentityFor` 不同口径
**文件:行** `services/BookCache.kt:38-42`（`identityProvider = { serverCacheIdentityFromRaw(settingsRaw(context)) }`）、`:189-191`（读 `bookself.serverSettings`）、`:216-223`（`serverCacheIdentity` 不 lowercase、始终带端口）

**后果**：① 首次安装且 profiles 已有、legacy 键还没写时身份为空串，缓存文件名不带身份；之后写入 legacy 键，旧文件全部变「没下载过」（自愈但白下载一次）。② 同一台服务器大小写不同（`NAS.local` vs `nas.local`）会得到两个缓存目录，而书架身份（`serverIdentityFor` 已 lowercase）是同一个 → 两份缓存、LRU 各算一半。③ 与 `serverIdentityFor` 的字符串不同，注释里「与 server identity 同口径」已不成立，后续维护者容易把两套公式混用。

**根因**：`BookCache` 为了对齐 iOS `BookCache.serverIdentity`（不 lowercase、始终带端口）而独立实现，但 Android 的 shelf identity 已经改成 lowercase 版本。

**修法**：把 `serverCacheIdentity` 改为委托 `serverIdentityFor`（`RecordSyncCoordinator.kt:547-556`），并在 `BookCache` 里做一次「旧 key → 新 key」的缓存文件名迁移（或直接接受一次全量重下，缓存本来就允许丢）。若坚持 iOS 缓存 key 不变，则至少把注释与命名改成 `iOSCacheIdentity`，避免误用。

**修复风险**：改公式 = 全库缓存失效一次（可接受，但要明确告知）；不改则保留大小写双份缓存的浪费。

### P1-8 `EpubParser.readEntry` 每次 miss 全表扫描 zip 条目
**文件:行** `services/EpubParser.kt:857-876`

**后果**：OPF href 带 `%20`、zip 条目名带空格（或反之）时，每一章都走一次 `zip.entries()` 全表遍历 → 300 章的 EPUB 是 O(章数 × 条目数) 的字符串归一化，打开/分页明显变慢（墨水屏上尤其明显）。

**根因**：兜底匹配每次重新枚举。

**修法**：`ZipFile` 打开时构建一次 `normalized name → entry` 的映射（或在 `chapters()` 内缓存），miss 时查表；`readEntry` 增加可选 `index: Map<String, ZipEntry>` 参数。

**修复风险**：低；注意映射只对当前 `ZipFile` 实例有效（`chapters`/`readMeta` 各开一次 zip）。

### P1-9 阅读时长同步：一台设备的坏 JSON 让整次统计失败
**文件:行** `services/ReadingTimeSync.kt:40-42`

```kotlin
}.map { Json.decodeFromString<Map<String, Double>>(smb.readFile(...).decodeToString()) })
```

**后果**：任一设备写了半截 / 非数字的 `reading-time-v1/<device>.json`，`syncReadingTime` 整体抛异常，本机统计停在旧值，用户看到「今日阅读 0 分钟」且不再更新。

**根因**：聚合循环里没有逐文件容错。

**修法**：`mapNotNull { runCatching { decode }.getOrNull() }`，并把坏文件忽略（可选：写一次 tombstone）。

**修复风险**：低。

---

## P2

| # | 文件:行 | 问题 | 修法 | 风险 |
|---|---|---|---|---|
| P2-1 | `services/LocalRecordStore.kt:59-61`、`services/CoverStore.kt:28`、`data/LibraryRepository.kt:753-772` | 固定临时名 `xxx.tmp`，并发写会互相截断后 rename 半份文件（`AtomicJsonFile` 文档已写明这是数据损坏根因，这三处没改） | 用 `File.createTempFile(name, ".tmp", dir)` 或 `System.nanoTime()` 后缀，或统一走 `AtomicJsonFile.write` | 低 |
| P2-2 | `data/LibraryRepository.kt:304` | `if (books.isEmpty() && shelf.isNotEmpty()) save(immediate = true)` 恒假（`shelf` 由 `books` map 而来，长度相等），迁移结果不立即落盘 | 改成「迁移有变化就 save」：`if (shelf != books) save(immediate = true)` | 低 |
| P2-3 | `data/RecordSyncCoordinator.kt:95-98`、`:520-521`、`:530-532` | `bookLocks` / `mirrorLocks` / `_ui` 三个 map 只增不减（按 book.id / 路径无限增长） | 用弱引用或定期裁剪（`bookLocks` 在 `workers` 退出时移除；`_ui` 只在 seed 时重建） | 低 |
| P2-4 | `services/UpdateChecker.kt:310-314`、`data/LibraryRepository.kt:806-808` | `catch (e: Exception)` 吞掉 `CancellationException`（检查更新 / 下载被取消时报「失败」） | 各加 `catch (e: CancellationException) { throw e }` | 低 |
| P2-5 | `data/LibraryRepository.kt:811-828` | `ensureCovers` 每次冷启动遍历**全部**书籍并逐本开 zip 找封面（无封面的服务器书每本一次 `readMeta`） | 只对 `origin == local` 或 `BookCache` 命中者做；服务器书封面交给 `requestRemoteCovers`（已有按需路径） | 低 |
| P2-6 | `services/ImportService.kt:43-81` | `Files.move` 成功后才解析元数据/封面，后者抛异常时文件已落盘、书未入书架 → 孤儿文件 | 失败分支删除 `destination`，或先解析临时文件再 move | 低 |
| P2-7 | `services/RecordRouter.kt:27-30`、`:57-58` | 侧车写入永远用「当前 settings」，不看书所属 profile（`remoteShelfIdentity`），若被误用会把 A 服务器的记录写到 B 服务器；目前 `LibraryRepository.loadRecord/saveRecord` 无调用方（死代码） | 删除或改成 `SidecarStore(smb, profileForIdentity(book.remoteShelfIdentity) ?: settings, ...)` | 低 |
| P2-8 | `services/BookCache.kt:189-191` | 每次 `cacheFileName` 都 `getSharedPreferences().getString()` 并反序列化一次 JSON（`serverCacheIdentityFromRaw` 内部 `decodeFromString`） | 身份在 profile 变更时缓存一次（`ServerSettingsStore.onChanged` 回调失效重算） | 低 |
| P2-9 | `services/RemoteCover.kt:85-94` | EOCD 反扫只匹配签名 `0x06054b50`，不校验 comment length，压缩数据里出现同字节会误判中央目录偏移 → 封面随机失败 | 校验 `commentLength == tail.size - (eocd + 22)`，否则继续向前找 | 低 |
| P2-10 | `services/ReaderTypefaces.kt:73-99` | `importedFile(context, option)!!`（第 81 行）与 `error("missing")`（第 97 行）：`importedIds()` 与 `importedFile()` 之间存在 TOCTOU，字体文件被删（清缓存 / 迁移）时阅读器崩溃 | 用 `?: return fallbackToDefaultFont()`，别用 `!!` | 低 |
| P2-11 | `data/LibraryRepository.kt:638-660`、`:668-706` | `homeIndexFromBooks` / `applyHomeIndex` 按 `remotePath` 精确匹配，路径一旦有非规范差异（`/x` vs `x`）就整条丢，首页最近阅读不更新 | 匹配前 `SmbClient.normalizePath` 两边 | 低 |
| P2-12 | `data/LibraryRepository.kt:930-946` | 本机书记录写入 `runCatching { records.save(...) }` 无日志、无失败标志 | 至少 `Log.e` + 置 `syncFailed` 位 | 低 |

---

## 历史坑复核（12 条 + 父代理两条候选）

| 坑 | 结论 | 证据 |
|---|---|---|
| 1 SMB 路径始终带前导 `/`，book id/bookKey/缓存 key 对路径 SHA-256 | **部分修复** | `SmbClient.normalizePath`（`SmbClient.kt:55-66`）+ `list` 全部走它；`load()` 迁移补前导 `/`（`LibraryRepository.kt:292-302`）。**但 `bookKeyForRelativePath` 仍未归一化**（P0-1），`load()` 只补「缺 `/`」一种形态 |
| 2 缓存 key 带服务端身份 | **是** | `BookCache.scopedKey`（`BookCache.kt:89-92`）；身份公式见 P1-7 的口径问题 |
| 3 服务器书退出保存不能 `rememberCoroutineScope`，要走 Repository 长生命周期 scope + 串行 Mutex；失败写 `syncFailed.<id>` | **是（有残余）** | `ReaderScreen.kt:478/520` 只调 `repo.saveRecordAsync`；`RecordSyncCoordinator.enqueueSave` 用自己的 `scope` + 每书 `Mutex`；`markFailure` 写 `bookself.reader.syncFailed.<id>`（`RecordSyncCoordinator.kt:534-539`）。残余：镜像仍异步（P1-3） |
| 4 分页期间不能因 `pages.isEmpty()` 藏掉内容区 | **是** | 内容 `Box` 常驻（`ReaderScreen.kt:1123-1136`），「正在排版…」是并列叠加层（`:1138-1148`），不是替代 |
| 5 分页与渲染共用同一 `PageTextStyle` | **是** | `PageTextStyle.buildLayout` 与 `applyTo`（`BookPaginator.kt:120-144`）逐项一致（含 `includeFontPadding=false`、breakStrategy、hyphenation、justification、letterSpacing）；`layoutKey` 把 typeface 实例算进 memo key（`:163-171`） |
| 6 恢复页号不能夹进范围 | **是** | `restoreReadingPage`（`ReaderSession.kt:14-24`）与 iOS `ReaderPageLogic.restorePosition`（`ReaderPageLogic.swift:22-41`）逐分支一致（含 1.5 页容差与 `pageNumber/count` 口径） |
| 7 恢复落页 / 排版完成不算用户位置 | **否（未修）** | P1-1：`goToReadingPage` 无视 `origin` 一律 `persistProgress`，`onDispose` 也无条件写 |
| 8 横屏双页选区 locator 用选区所在页页号 | 未越界核对 | 在 `ReaderScreen`/`SelectableReaderText` 渲染层，本次范围外；`ReaderSession.selectionLocator`（`:184-198`）只用传入的页，本身没有页号概念 |
| 9 EPUB 内链 `targetChapter` 是章数组下标；href 与 zip 条目名可能不一致（`%20`） | **是** | `indexByPath` 以 `draft`（章数组）为值，`EpubLink.targetChapter` 即章下标（`EpubParser.kt:414-471`）；`resolve` 先 `percentDecode` 再归一化（`:881-885`），`readEntry` 有归一化兜底（`:863-875`）；`normalizeZipPath` 与 iOS `normalizedEntryPath` 同语义（无前导 `/`、去 `..`） |
| 10 刷新结果归属发起请求的书库 | **是** | 三次 `settings != settingsStore.settings` 早退（`LibraryRepository.kt:513-527`）；`shelfIdentity` 用发起时快照，`retained` 按同一 identity 过滤（`:528-533`） |
| 11 原子写 `library.json` 与记录；被杀不丢 pending | **大体是（有残余）** | `AtomicJsonFile.write`（唯一临时名 + ATOMIC_MOVE，`LibraryRepository.kt:1040-1075`）；`DebouncedFileSaver` 单消费者串行（`:1077-1116`）；pending 落 `FileSyncMetaStore`。残余：P2-1 固定临时名、P1-3 镜像异步、P0-3 时间戳 |
| 12 记录串行 + load→merge→save；删除墓碑防复活 | **是** | 每书 `bookLock`（`RecordSyncCoordinator.kt:520-521`）+ `guardedSave` compare-before-write（`SidecarStore.kt:577-598`）；`SidecarStore.saveRecord` 读-合并-写（`:184-202`）；墓碑 = 空文件（`:205-209`）；`update()` 对已移除书的更新直接丢弃（`LibraryRepository.kt:391-398`） |

### 候选 P1(a)：`load()` 迁移用 `stableRemoteID(normalized)`、刷新新书用 `stableRemoteID(shelfIdentity+"\0"+path)`
**结论：原判断成立，且当前工作区已改成修复版，但修复引入了两个新问题（P0-2 重复 id、跨 profile 的旧 id 不迁移）。**

- 复核证据（写作时刻）：`load()` 已改为 `Book.stableRemoteID("$identity\u0000$normalized")`（`LibraryRepository.kt:292-302`）；`adoptLegacyServerIdentity()` 补了 `isLegacyPathDerivedServerID` + 重算（`:233-261`）；`refreshRemoteLibrary` 新书仍用 `stableRemoteID("$shelfIdentity\u0000${entry.path}")`（`:534-537`）。iOS 同公式：`LibraryStore.swift:355`。
- 原问题（若按旧代码）：同一本书在书架里会有两套 id（迁移产出的 path-only 与刷新产出的 identity-scoped），`update()`/`pageCache`/`Records/<id>.json`/`syncFailed.<id>` 都按 id 索引，表现为「刷新后封面/页码缓存失配」。
- 残留 1（P0-2）：迁移无去重，同路径两条记录被算成同一 id → `LazyColumn` key 重复崩溃。
- 残留 2：`adoptLegacyServerIdentity` 在 `lastEndpoint/lastFolder` 不匹配时直接 return（`:233-239`），非当前 profile 的老书 id 永远停留在 path-only 公式；切 profile 后它们不会被修正，端内仍是两套 id 并存（不崩，但 `Records/<id>.json`、`syncFailed.<id>` 对不上）。
- 修法：见 P0-2（按 `(identity, path)` 归并 + `changed` 时立即落盘）；`adoptLegacyServerIdentity` 的 id 修正应与 `lastEndpoint` 解耦，改为「在 `migrateLegacyServerIdentities` 里对每本书按它自己的 `remoteShelfIdentity` 统一重算」。
- 风险：重算 id 会改变 `Records/<oldId>.json` 的落点；要么先迁移该文件，要么接受「本机回退记录丢失」（这些记录只在服务器未配置时存在，影响小但需明确）。

### 候选 P1(b)：`RecordSyncCoordinator.serverIdentity` 与 iOS `ReaderSyncCoordinator.identity` 不同
**结论：原判断成立（旧公式是 `serverURLText|folder`，port 445 省略、host 不 lowercase），当前工作区已改成与 iOS 逐字一致的版本；改动方向正确，剩下的只有「迁移完整性」与「BookCache 口径分裂」。**

- 复核证据（写作时刻）：`serverIdentityFor`（`RecordSyncCoordinator.kt:547-556`）= `smb://<host.lowercase>:<port>/<share><SmbClient.normalizePath(folder)>`，与 iOS `ReaderSyncCoordinator.swift:94-101`（`host.lowercased()`、`port == 0 ? 445`、`SMBClient.normalizedPath`）逐字一致；`legacyServerIdentity`（`:563-564`）保留旧公式仅用于迁移反查。
- **对 pending 目录的影响（重点）**：identity 变了 → `namespaceKeyForIdentity(identity)`（`:585-586`）变 → `Records/SyncMeta/<hash>/` 整体改名。若不迁移，`mirror/`（本机最新进度）、`base/`（同步基线）、`pending/`（断网暂存）全部失联：`seed` 看不到 pending（图标不显示「待重试」）、`localMirror` 返回 null（阅读器退回服务器旧记录 → **离线读到的最新位置丢失**）、`retryPending` 永远重放不到。当前工作区已加 `migrateLegacySyncNamespaces()`（`LibraryRepository.kt:207-227`，init 顺序 `identities → namespaces → adopt → homeIndex → seed`，`:172-178`），逻辑正确（`oldDir` 存在且 `newDir` 不存在才 rename，失败只记日志）。**残余问题**：rename 失败（跨卷/权限/被占用）后下一次启动若 `newDir` 已被写入就会永久 skip（`newDir.exists()` 直接 continue），旧 pending 静默留在磁盘；且 rename 在主线程执行（`init`）。建议：失败时记一个 prefs 标志并在 IO 协程里重试，或改为「合并复制 + 校验后删旧目录」。
- **对缓存 key 的影响**：`BookCache.serverCacheIdentity`（`BookCache.kt:216-223`）**不受影响**：它用的是 iOS 同款公式（`smb://host:port/share/folder`，不 lowercase、始终带端口），与 `serverIdentityFor` 是两套命名空间，缓存文件继续命中，不会触发全库重下。这正是我建议保留它、只把注释改名（P1-7）的原因；若把 `BookCache` 也切到新公式，则会全量失效一次。
- **对 `book.id` 的影响**：新书 id = `stableRemoteID(<新 identity> + "\0" + path)`，与 iOS 一致（这是修 (b) 的主要收益：两端同一本书同 id）。老书 id 由 `adoptLegacyServerIdentity` / `load()` 重算（见候选 a），只影响本机按 id 索引的数据（封面走 `coverName` 不受影响，`Records/<id>.json` 与 `syncFailed.<id>` 会失效）。**绝不能**为了「统一」而重算已经是新公式的 id——那会让本机回退记录与失败标志全部错位。
- **修法（若尚未采纳）**：`serverIdentityFor` 保持现状；补 `migrateLegacySyncNamespaces` 的失败重试；把 `serverIdentity` 的所有调用点（`booksForCurrentServer`、`isSyncable`、`namespaceFor`、`syncNamespaceKey` 之外的 Home 文件名）统一走它，并删除 `syncNamespaceKey` 的新用途（`LibraryRepository.kt:738-742` 仍用旧公式做 Home 镜像文件名，这是**有意**的向后兼容，应保留并注释清楚）。
- **风险**：identity 一旦再变动一次，就要再写一套迁移；建议把「shelf identity」与「本机元数据 namespace」解耦：前者跟 iOS 走，后者永久固定在 legacy 公式（`legacyServerIdentity`），这样以后改 identity 不再牵动 pending/base/mirror。

---

## 建议修复顺序

1. **P0-2**（去重，防崩溃）+ **P0-3**（时间戳/取消，防跨端覆盖）——都是小而确定的改动。
2. **P0-1**（bookKey 归一化 + 双读回退）——跨端记录一致性的根。
3. P1-1（历史坑 7 闸门）、P1-3（flush 同步镜像）、P1-2（启动 IO 下放）。
4. 其余 P1/P2 按表清理。

所有结论均来自上述 `文件:行` 的真实代码；未运行 gradle、未启动模拟器、未修改源码（除本文件）。
