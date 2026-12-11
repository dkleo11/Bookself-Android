# Android 书库导入自动上传服务器 + 初始阅读记录报告

分支：`fix/android-import-shelf`（base `eb4ef4a`）
范围：仅 Android；未使用模拟器，未 push。iOS 对应改动由另一侧负责。

## 1. 结论

- 书库位置选中某台已配置的服务器时，导入本地 EPUB/PDF 后会：
  1. 流式上传到该服务器的图书目录（`settings.folderPath`，文件名去掉本机落盘 id 前缀）；
  2. 写一条与正常阅读记录完全同格式的服务器侧车 `records/<bookKey>.json`；
  3. 把书架上的这本 `Book` 改写为服务器书（`origin=server`、`remotePath`、
     `remoteShelfIdentity`、`remoteSize`、`fileName=nil`），id 换成与刷新/另一台设备
     一致的 `stableRemoteID(身份 + remotePath)`；上传内容立即写入 `BookCache`，
     本机导入副本随后删除；
  4. 刷新服务器书库与 home.json 本机镜像，卡片以服务器书身份出现在书库。
- 本机位置（以及服务器未配置时）保持原来的「只导入本机」行为。
- 上传失败 / 同名冲突 / 未配置都保留对应本机书，并汇总到导入结果弹窗，不静默丢弃。
- `./gradlew :app:compileDebugKotlin :app:testDebugUnitTest` 通过（98 个测试类、822 条，
  1 skipped、0 failures、0 errors；本次新增 18 条）。

## 2. Android「位置筛选」的实际形态

需求里的「位置筛选（全部/本机/某台服务器）」在 Android 上对应：

- 状态：`LibrarySource`（`data/LibraryRepository.kt`），只有 `LOCAL` / `SERVER` 两个值，
  `library.state.source` 持久化在 `bookself.library.source`；
- UI：书库标题旁的下拉菜单（`LibraryScreen.kt`），选项是「本机」与
  「`settings.selectorTitle · folderDisplay`」（如「家庭服务器 · Books」）。

Android 没有「全部」这个位置项；书库页的 `ShelfFilter.ALL`（文案「全部」）是**内容筛选**
（全部 / 已读完 / 未读完 / PDF / EPUB），不是位置。因此本实现的口径是：

| 需求口径 | Android 实现 |
| --- | --- |
| 选中某台服务器 | `source == LibrarySource.SERVER && settings.isConfigured` |
| 选中「本机」 | `source == LibrarySource.LOCAL`，原行为 |
| 选中「全部」 | Android 无此项；不选服务器即走本机原行为 |

## 3. 行为矩阵

| # | 位置 / 配置 | 服务器结果 | 书架记录 | 服务器记录 | 用户提示 |
| --- | --- | --- | --- | --- | --- |
| 1 | 本机 | 不上传 | 保持 `origin=local`，原逻辑（`upsertImported`） | 不写 | 原导入提示 |
| 2 | 服务器，未配置 | 不上传 | 保留本机书 | 不写 | 「服务器未配置，新书已保留在本机书库」 |
| 3 | 服务器，已配置，上传成功 | 写入 `<folderPath>/<原文件名>`，确认字节数 | `origin=server`、`remotePath`、`remoteShelfIdentity`、`remoteSize`、`fileName=nil`，id 用稳定服务器 id；上传内容进 `BookCache`，本机副本删除 | `records/<bookKey>.json`（progress=0/page=0，或沿用本机已有进度） | 「已上传 N 本到「服务器名」」 |
| 4 | 服务器，已配置，同名冲突 | **不覆盖**（`FILE_CREATE` 原子拒绝 → `SmbFileExistsError`） | 保留本机书 | 不写 | 「服务器上已有同名文件，已保留在本机书库：路径」 |
| 5 | 服务器，已配置，上传失败（断网/权限/短写） | 尽力删除刚创建的半份文件 | 保留本机书 | 不写 | 「上传失败，已保留在本机书库：原因」 |
| 6 | 服务器，已配置，上传成功但记录写入失败 | 文件已在服务器 | 仍改写为服务器书，卡片出现 | 本次未写成功 | 「已上传，但阅读记录创建失败…（打开书时会自动重试）」 |
| 7 | 一批里部分成功 | 成功项上传 | 成功项服务器书，失败项本机书 | 成功项各写一条 | 标题「已导入 N 本，部分未完成」+ 失败清单 |
| 8 | 上传途中有书在传时切换服务器/目录 | 只传到开始时选中的那台，剩余不上传 | 剩余保留本机书 | 不写 | 「服务器配置已变更，剩余新书已保留在本机书库」 |

## 4. 实现细节

### 4.1 上传（`services/SmbClient.kt`）

新增 `SmbClient.uploadNewFile(settings, password, path, source: File): Long`：

- 用 `SMB2CreateDisposition.FILE_CREATE` 打开目标：**同名文件由服务器原子拒绝**，
  不做「先 exists 再写」的两步竞态，绝不覆盖已有书；
- 本机文件经 `OutputStream` 流式复制（256 KB buffer），整本书不读进内存；
- 写完用 `getFileInformation(...).standardInformation.endOfFile` 校验字节数与本地一致，
  短写按失败处理；
- `openFile` 失败时只在异常链为 `STATUS_OBJECT_NAME_COLLISION` 时翻译成业务错误
  `SmbFileExistsError`；其它失败原样上抛（沿用 `SmbClient` 的断线重连/包装逻辑）；
- 写入中途失败会尽力 `rm` 掉自己刚 `CREATE` 出的半份文件，避免污染下一次导入；
  已在 open 之前失败（如同名冲突）则不会误删别人的文件。
- 新增纯判据 `Throwable.isNameCollision()`（识别 `SMBApiException` 状态码，
  兼容少数只在消息里带标准状态名的实现），有 JVM 单测。

### 4.2 Book 改写（`services/ImportServerShelf.kt` + `LibraryRepository`）

`bookAfterServerUpload(book, remotePath, remoteSize, shelfIdentity)` 生成标准服务器书：

- `id = Book.stableRemoteID(shelfIdentity + "\0" + normalizedRemotePath)`，与
  `refreshRemoteLibrary` 及另一台设备刷新同一路径时的公式逐字一致；否则刷新后会
  变成两张卡片、进度/标注的 UI 状态也会断；
- `origin=server`、`remotePath`（`SmbClient.normalizePath`）、`remoteSize`、
  `remoteShelfIdentity`、`fileName=nil`；
- 标题/作者/格式/封面/进度/添加时间等元数据原样保留。

上传成功后把内容流式写入 `BookCache`（`BookCache.storeFile`，与 `store` 相同的
临时文件原子替换与 LRU 淘汰），然后删除 `filesDir/Books` 的导入副本；
缓存写入失败只记日志（打开时会从服务器重新下载），不影响服务器书登记。

`upsertImported` 的上传分支会：

- 移除对应的本机导入条目（其 id 与稳定服务器 id 不同）；
- 若并发刷新已为同一 `(服务器身份, remotePath)` 建过服务器书，则并到那一条；
- 用 `mergeImportedServerBook` 继承阅读状态：已有服务器书读过则以它为准，
  否则沿用本机导入前的进度/页码/收藏/封面；`fileName` 始终不复活。

服务器落点文件名：

- 本机导入落盘名是 `<id 前 12 位>-<原文件名>`（`ImportService`）；
- 上传时去掉这段前缀，恢复用户可读的原文件名，经 `storableName` 清洗并保留扩展名；
- `DISPLAY_NAME` 缺失时用「书名 + 格式扩展名」兜底。

### 4.3 服务器阅读记录

使用既有写入方式 `SidecarStore.saveRecord`，不另造格式：

- 路径：`<folderPath>/.bookself/records/<bookKey>.json`；
- `bookKey = SHA256(SmbClient.normalizePath(remotePath)) 前 24 hex`，与 iOS
  `SidecarStore.bookKey(forRelativePath:)` 逐字一致；
- 初始字段：`relativePath = remotePath`、`title`、`progress = 0.0`、`page = 0`、
  `locator = null`、`deviceName = SidecarStore.deviceName()`、`updatedAt = now`；
  集合/墓碑为空；
- 重新导入一本本机已读过的书时，传入书架已有 `progress` / `currentPage`，
  避免服务器记录把用户读到一半的位置重置为 0（开书以服务器记录为权威）；
- 写入前会合并服务器上已有记录，行为与日常记录同步一致。

### 4.4 刷新与卡片出现

导入完成后先 `upsertImported` 把本机条目落库，再开始上传：上传途中进程被杀 /
页面销毁也不会留下「文件在磁盘、书架里却没有」的孤儿记录。

上传成功后调用 `refreshRemoteLibrary()`：

- 重新列服务器图书目录，把新文件合并为服务器书，并保留同一 id；
- 内部调用 `syncHomeIndex(settings)`，更新本机 home 镜像与服务器 home.json；
- 即使这次列表失败（网络抖动），前一步的本地状态已经完成 Book 改写，
  卡片仍会出现在当前服务器书库；刷新失败只影响远程状态徽标。

### 4.5 纯逻辑与单测

新增 `services/ImportServerShelf.kt`（无 Android 依赖）：

- `shouldUploadImportToServer(source, settings)`：是否上传；
- `serverFileNameForImportedBook(book)` / `serverPathForImportedBook(settings, book)`：
  服务器落点文件名 / 路径；
- `bookAfterServerUpload(...)`：本机书 → 稳定 id 的标准服务器书；
- `mergeImportedServerBook(...)`：上传后与本机/已有服务器书的阅读状态合并；
- `initialServerRecord(...)`：初始侧车记录（含进度清洗 / 页码下限）。

新增/扩展测试：

- `ImportServerShelfTest`（13 条）：上传条件、文件名去前缀/清洗/兜底、目录归一化、
  服务器书改写（稳定 id、fileName=nil、元数据保留）、跨设备 id 稳定性、
  合并时本机/已有服务器书的状态优先级、初始记录 bookKey/字段、重新导入进度沿用、坏进度收敛；
- `SmbUploadCollisionTest`（3 条）：`STATUS_OBJECT_NAME_COLLISION` 通过异常链识别，
  其它 SMB 状态不误判，消息形态也能识别；
- `BookCacheTest`（+2 条）：`storeFile` 流式写缓存的内容/命中/布局，空源文件拒绝。

### 4.6 与 iOS 参考实现的口径对照

iOS 侧同批实现见 `ios-import-shelf` 分支 `ServerImportService.swift` / `LibraryStore.serverBook`：

| 项 | iOS | Android |
| --- | --- | --- |
| 触发位置 | 仅 `.server`；`.local` / `.all` 本机 | 仅 `LibrarySource.SERVER`；`LOCAL` 本机 |
| 落点 | `folderPath + 原文件名`，字节数回读校验 | 同左；用 `FILE_CREATE` 原子防覆盖 |
| 正文传输 | 整本 `Data` 读入内存 | 流式复制，不整本进内存 |
| 服务器书 | `stableRemoteID(身份 + NUL + path)`、`fileName=nil`、进 `BookCache`、删本机副本 | 同左 |
| 初始记录 | `SidecarStore.saveRecord`，progress 0/page 0/deviceName/now | 同左；重导已读过的本机书时沿用其进度 |
| 刷新 | `refreshRemoteLibrary` + home 同步 | 同左 |
| 同名冲突 | 先 `exists` 再写 | `FILE_CREATE` 由服务器原子拒绝 |

## 5. 失败处理与「不静默丢弃」

- 每一本书独立 try/catch，一本失败不中断同批其它书；
- 上传失败 / 同名冲突 / 本机文件缺失 / 未配置：该书**保留为本地书**，
  失败原因进入 `ImportBatchResult.failures`，结果弹窗逐条展示；
- 导入 / 上传过程中任何未预期异常都会在 `finally` 清掉 `importRunning`，
  不会让「正在导入…」永久卡住；
- 记录写入失败不删除已上传文件：文件已在服务器上、另一台设备能看到，
  打开书时正常同步会补写记录；UI 仍明确提示该风险；
- 当前实现没有「上传重试队列」：失败的本地书可再次导入（或后续手动补传），
  不假装成功。

## 6. 验证

执行（按任务指定环境，不使用模拟器）：

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-import-shelf
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：`BUILD SUCCESSFUL`；`app/build/test-results/testDebugUnitTest` 共 98 个 suite、
822 条测试，1 skipped、0 failures、0 errors。新增/扩展 `ImportServerShelfTest` 13/13、
`SmbUploadCollisionTest` 3/3、`BookCacheTest` 11/11（新增 2 条）通过。

未做真机 / 真 NAS 验收（任务要求不用模拟器，本环境也没有可写 SMB 服务器）：
`uploadNewFile` 的 `FILE_CREATE`、流式写与记录写入只经过编译和纯逻辑单测，
需要在有服务器的设备上做一次端到端确认。

## 7. 风险与限制

1. **无真机 SMB 验收**：`FILE_CREATE` 冲突、短写校验、记录落盘依赖真实服务器行为；
   不同 SMB 实现的状态码/消息可能不同，已做 `SMBApiException` + 消息双重识别，
   但极端实现仍可能落到「上传失败，保留本机」而不是「同名冲突」提示。
2. **导入期间串行上传**：每本书顺序上传，`importRunning` 会持续到上传 + 刷新结束；
   大文件导入没有逐本进度条，只显示「正在导入…」。
3. **本地导入副本删除**：上传成功且内容已写入 `BookCache` 后删除 `filesDir/Books`
   的副本（服务器书 `fileName=nil`）。缓存写入失败只记日志，之后打开书会从 SMB
   重新下载；不会丢书，只多一次下载。
4. **记录写入失败**：服务器书已存在但没有对应侧车，直到用户打开该书或下一次同步
   才补写；UI 已提示，不属于静默失败。
5. **同名判定只看文件名**：同名即冲突（哪怕内容相同），这是为避免覆盖服务器书的
   保守选择；用户需要改名或先手动处理服务器文件。
6. **并发切换**：上传开始时选中的服务器是唯一目标；中途切换配置会让剩余新书留在
   本机，不会串写到新服务器。
7. **Android 没有「全部」位置项**：若后续加入三态位置（全部/本机/服务器），
   `shouldUploadImportToServer` 的判据只需继续限定 `SERVER`，本机与全部仍走原逻辑。
8. **上传成功但转换前进程被杀**：服务器上文件/记录已存在，本机可能仍留着一条
   `.local` 条目（先落库保证不丢书）；下次刷新会多出一条服务器书，用户可在对应
   位置下整理。彻底解决需要导入事务台账，超出本次范围。

## 8. 变更文件

- `app/src/main/java/com/leo/bookself/services/ImportServerShelf.kt`（新增，纯逻辑）
- `app/src/main/java/com/leo/bookself/services/SmbClient.kt`（新增流式上传 / 同名冲突识别，
  `SmbError` 改为 `open` 以支持 `SmbFileExistsError`）
- `app/src/main/java/com/leo/bookself/services/BookCache.kt`（新增 `storeFile` 流式写缓存）
- `app/src/main/java/com/leo/bookself/data/LibraryRepository.kt`（导入后上传编排、
  Book 改写合并、缓存/本机副本清理、刷新、结果元数据）
- `app/src/main/java/com/leo/bookself/ui/screens/LibraryScreen.kt`（导入结果提示增加
  「已上传 N 本」与服务器失败项文案；未改 DetailScreen）
- `app/src/test/java/com/leo/bookself/services/ImportServerShelfTest.kt`（新增 13 条）
- `app/src/test/java/com/leo/bookself/services/SmbUploadCollisionTest.kt`（新增 3 条）
- `app/src/test/java/com/leo/bookself/services/BookCacheTest.kt`（新增 2 条 `storeFile` 测试）
