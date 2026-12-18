# Android WS-A 修复报告（AND-P0-01 / P1-01 / P1-06 / P1-13 / P1-15 / P2-05 / P2-06 / P2-08）

- worktree：`/Users/leo/Desktop/.bookself-wt/android-audit-a`（分支 `fix/android-audit-a`）
- 依据：`/Users/leo/Desktop/Bookself_Audit_Report.md`（2026-12-17）
- 构建：`JAVA_HOME=...jdk-21.0.13.1+2`、`ANDROID_HOME=~/Library/Android/sdk`、`JAVA_OPTS=-XX:ReservedCodeCacheSize=64M`
- 纪律：只跑 `:app:compileDebugKotlin :app:compileDebugUnitTestKotlin` 与带 `--tests` 的单类测试，不跑全量 `testDebugUnitTest` / `assembleDebug`（构建权归 WS-C）。

---

## AND-P0-01 加密存储异常兜底 + 备份规则（P0）

**改动**

| 文件 | 内容 |
| --- | --- |
| `app/src/main/AndroidManifest.xml:10-11` | `<application>` 增加 `android:fullBackupContent="@xml/backup_rules"`、`android:dataExtractionRules="@xml/data_extraction_rules"` |
| `app/src/main/res/xml/backup_rules.xml`（新建） | `<full-backup-content>` 排除 `sharedpref/bookself_secure.xml` |
| `app/src/main/res/xml/data_extraction_rules.xml`（新建） | `cloud-backup` 与 `device-transfer` 两段都排除 `sharedpref/bookself_secure.xml` |
| `model/ServerSettings.kt:107-165` | 新增 `internal interface SecureStringStore`（`get` / `put` / `remove` / `reset`）与 `EncryptedSecureStringStore`（`reset()` 丢弃缓存实例 + `context.deleteSharedPreferences("bookself_secure")`） |
| `model/ServerSettings.kt:166-171` | 新增 `data class SecurePassword(value, unavailable)`：区分「没设过密码」与「解不开」 |
| `model/ServerSettings.kt:180-190` | 主构造改为 `internal constructor(prefs, secure)`，公开 `constructor(context)` 保持不变（App 调用点零改动） |
| `model/ServerSettings.kt:299-350` | `readPassword` 用 try/catch 兜住 `AEADBadTagException`；`setPassword` 失败时 `secure.reset()` 后重试一次，仍失败只记 `lastSecureError` 不抛 |
| `model/ServerSettings.kt:361-372` / `284-288` | `ensureLoaded` 的老密码迁移、`deleteProfile` 的清密码也改成 `runCatching`，首次加载不再因加密存储异常崩 |

**为什么这样改**：密文绑在 Keystore 设备主密钥上，主密钥不进备份也不随换机直传，恢复后
`EncryptedSharedPreferences.getString` 必抛 `AEADBadTagException`。之前 `passwordFor`
直接读，异常顺着设置页 / 同步线程冒出去 → 崩溃；同时备份还会把这份永远解不开的密文搬到新机器。

**测试**：`app/src/test/java/com/leo/bookself/model/ServerSettingsStoreTest.kt`（3 用例，fake secure store 模拟 AEAD 失败）、
`app/src/test/java/com/leo/bookself/model/ManifestBackupRulesTest.kt`（2 用例，直接校验 manifest 属性与两份 xml 的 exclude）。

**未测项**：真实 `EncryptedSharedPreferences` + Keystore 失配场景无法在 JVM 单测复现（需 Robolectric/instrumented，
`app/build.gradle.kts` 属 WS-F 不许加依赖）；`EncryptedSecureStringStore.reset()` 的 `deleteSharedPreferences` 实机行为未覆盖，只覆盖了端口契约。

**变异证据（回退即红）**

1. 回退 `AndroidManifest.xml` 的两条备份属性 → `ManifestBackupRulesTest.manifestDeclaresBothBackupRuleFiles` 失败：
   ```
   java.lang.AssertionError: 缺少 android:fullBackupContent="@xml/backup_rules"（API < 31 的备份规则）
       at ManifestBackupRulesTest.kt:30
   ```
2. 回退 `backup_rules.xml` 的 exclude 行 → `bothRuleFilesExcludeSecurePrefs` 失败：
   ```
   java.lang.AssertionError: backup_rules.xml 未排除 bookself_secure.xml，备份会把解不开的密文带到新机器
       at ManifestBackupRulesTest.kt:45
   ```
3. 回退 `readPassword` 的 try/catch → `readFailureIsReportedAsUnavailableInsteadOfCrashing` 直接崩：
   ```
   java.lang.IllegalStateException: java.security.GeneralSecurityException: AEADBadTagException
       at ServerSettingsStore.readPassword(ServerSettings.kt:306)
       at ServerSettingsStoreTest.readFailureIsReportedAsUnavailableInsteadOfCrashing(ServerSettingsStoreTest.kt:71)
   ```
   三次回退均为 `5 tests completed, 2 failed` / `2 tests completed, 1 failed`；改回后 `tests="3" failures="0"` + `tests="2" failures="0"` 全绿。

---

## AND-P1-01 `ServerSettingsStore` 全量加锁（P1）

**改动**（`app/src/main/java/com/leo/bookself/model/ServerSettings.kt`）

| 行 | 内容 |
| --- | --- |
| 201-202 | `profiles` getter → `@Synchronized`，仍返回 `toList()` 快照 |
| 205-209 | `activeProfileID` getter → `@Synchronized` |
| 211-233 | `settings` getter / setter → `@Synchronized`（`ensureLoaded()` 提前到 setter 首行，保持原有「先加载再兜底 legacy id」语义） |
| 235 / 239 / 250 / 264 / 278 | `profile()` / `activate()` / `addProfile()` / `updateProfile()` / `deleteProfile()` → `@Synchronized` |
| 302-303 | `password` getter / setter → `@Synchronized` |
| 311 / 335 / 358 | `readPassword()` / `setPassword()` / `ensureLoaded()`（原本已加）→ 同一把实例锁 |

**为什么这样改**：之前只有 `ensureLoaded` 加锁，`profiles` / `settings` / `addProfile` 都直接迭代或修改同一个 `MutableList`。
设置页读 `profiles` 的同时同步线程写 `settings` → `ConcurrentModificationException` 直接崩；`ArrayList.add` 并发还会丢写。
现在所有读写都落在同一把 `@Synchronized` 实例锁上，`profiles` 仍返回 `toList()` 拷贝，外部迭代不会再被内部写入打断。

**测试**：`ServerSettingsStoreTest.concurrentWritersKeepProfilesConsistent` —— 8 线程 × 100 次混合 `profiles` / `settings` 读、`settings` 写、`addProfile`，断言
①无异常；②配置条数 == `1 + 8×(100/4) = 201`（丢写就少）；③profileID 无重复。

**变异证据（回退即红）**：去掉 `profiles` getter、`settings` getter/setter、`addProfile` 的 `@Synchronized` 后重跑：
```
> Task :app:testDebugUnitTest FAILED
ServerSettingsStoreTest > concurrentWritersKeepProfilesConsistent FAILED
4 tests completed, 1 failed
java.lang.AssertionError: 并发读写抛了异常：ConcurrentModificationException: null
```
改回后：`tests="4" skipped="0" failures="0" errors="0"`（BUILD SUCCESSFUL in 9s）。

**未测项**：跨进程（多进程访问同一份偏好）无锁语义不在本次范围；`onChanged` 回调若在锁内回调 UI 层后再次重入 store，靠同一线程可重入锁保证不死锁，未构造该用例。

---

## AND-P1-06 `storeFile()` / `storeFromFile()` 落盘后补 `evict()`（P1）

**改动**（`app/src/main/java/com/leo/bookself/services/BookCache.kt`）

| 行 | 内容 |
| --- | --- |
| 153-178 | `storeFile()`：`return target` 从 `try` 里搬到 `finally` 之后，落盘成功再跑 `evict(preserving = setOf(target))` + `bumpGeneration()` |
| 191-204 | `storeFromFile()`：`Files.move` 成功后同样跑 `evict(preserving = setOf(target))` + `bumpGeneration()` |

`evict(preserving = setOf(target))` 沿用 `store()` 已有的「新写入文件即使单个超限也保留」保护，避免返回的 `File` 当场失效。

**测试**：`app/src/test/java/com/leo/bookself/services/BookCacheEvictTest.kt`
- `storeFileEvictsDownToLimit`：上限 100B，先存 80B 旧书（`lastModified` 拨到 1 小时前绕过 60s 新鲜保护），再存 80B → 断言第一本被删、总占用回到 80B。
- `storeFromFileEvictsDownToLimit`：同样场景走流式路径（`newTempFile` → `storeFromFile`）。
- `generationAdvancesOnWritesAndRealDeletions`：见 AND-P1-10。

**变异证据（回退即红）**
1. 去掉 `storeFromFile()` 的 `evict(preserving = ...)`：
   ```
   BookCacheEvictTest > storeFromFileEvictsDownToLimit FAILED
   3 tests completed, 1 failed
   java.lang.AssertionError: storeFromFile（流式下载主路径）未回收超限旧文件
   ```
2. 去掉 `storeFile()` 的 `evict(preserving = ...)`：
   ```
   BookCacheEvictTest > storeFileEvictsDownToLimit FAILED
   3 tests completed, 1 failed
   java.lang.AssertionError: storeFile 未回收：超限后最旧那本必须被删除（AND-P1-06）
   ```
改回后：`tests="3" skipped="0" failures="0"`。

**未测项**：真实 SMB 大文件流式下载的端到端占用（需 NAS + 真机），单测只覆盖 `BookCache` 自身的限额语义。

---

## AND-P1-10（跨线契约）`BookCache.generation: StateFlow<Int>`

**新增公开 API（完整签名）**

```kotlin
// app/src/main/java/com/leo/bookself/services/BookCache.kt:59-72
private val _generation = MutableStateFlow(0)
val generation: StateFlow<Int> = _generation.asStateFlow()
private fun bumpGeneration()
```

- 类型：`kotlinx.coroutines.flow.StateFlow<Int>`（只读，订阅方不能改；初值 0，进程内单调递增）。
- 递增点：`store()` 成功（140-141）、`storeFile()` 成功（174-175）、`storeFromFile()` 成功（201-202）、`clear()` 实际删除过文件（225）、`evict()` 实际删除过文件（244）。
- 未递增：`cachedFile()` 命中（只 touch mtime，内容没变）、`evict()` 没删任何文件、`clear()` 目录本来就是空的。

**本 worktree 没有调用任何 `LibraryRepository` 新方法**（WS-C 在另一 worktree 添加，这里不存在）；`SettingsScreen` 的「清除设备缓存」调用点只加了契约注释，未改调用。

**测试**：`BookCacheEvictTest.generationAdvancesOnWritesAndRealDeletions` 断言 0 → 1（storeFile）→ 2（store）→ 无删除不变 → 3（`setLimit(0)` 触发真实删除）→ 4（storeFromFile）→ 5（clear）。

**变异证据（回退即红）**：去掉 `clear()` 里的 `if (deleted > 0) bumpGeneration()`：
```
BookCacheEvictTest > generationAdvancesOnWritesAndRealDeletions FAILED
3 tests completed, 1 failed
java.lang.AssertionError: clear 真实删除后 +1 expected:<5> but was:<4>
```
改回后 `tests="3" skipped="0" failures="0"`。

**未测项**：主代理把 `generation` 接到 UI 后的重组行为不在本 worktree 范围（WS-C/主代理合并后统一验证）。

---

## AND-P1-13 本机导入 id 加内容维度（P1）

**改动**（`app/src/main/java/com/leo/bookself/services/ImportService.kt`）

| 行 | 内容 |
| --- | --- |
| 62-73 | 导入时先对落到临时文件的内容算指纹，再 `resolveImportID(...)` 得到 id；`storedName` 用新 id 前 12 位 |
| 164-191 | 新增 `internal fun contentFingerprint(file: File): String`：首 4KB + 尾 4KB 的 SHA-256，取前 16 字节小写 hex（对齐 iOS `ImportService.contentFingerprint`） |
| 193-214 | 新增 `internal fun localImportID(name, byteCount, fingerprint): String`：`SHA256("local|name|bytes|fingerprint")` 前 16 字节 → UUID，公式与 iOS `Book.localFileID(fileName:byteCount:contentFingerprint:)` 一致 |
| 216-233 | 新增 `internal fun resolveImportID(name, byteCount, fingerprint, legacyStoredFingerprint): String`：指纹缺失→旧公式；书库已有旧公式命名的文件且内容指纹一致→复用旧 id；否则→带内容维度的新 id |

**为什么这样改**：旧代码 `Book.localFileID(name, bytes)` 只哈希「文件名 + 字节数」，两本同名同字节数的书算出同一 id、同一落盘文件名 → 第二本把第一本的文件和元数据一起覆盖，新书直接消失。
`Book.kt` 不在本 workspace 的改动白名单内，所以没有改 `Book.localFileID` 本身；新公式与 UUID 格式化复制在 `ImportService.kt`（16 字节 → UUID 的格式化逻辑与 `Book.uuidFromPrefix` 输出格式完全相同）。

**兼容老 ID**：旧版本落盘路径是 `<旧 id 前 12 位>-<原名>`。升级后重导同一本书时，重算旧公式、检查那个文件是否存在、再比对内容指纹；一致才复用旧 id（文件路径不变 = 原地更新，阅读进度/书签不丢），不一致则给新 id，不覆盖老书。

**测试**：`app/src/test/java/com/leo/bookself/services/ImportIdentityTest.kt`（6 个用例）
- `sameNameSameSizeDifferentContentGetsDifferentID`：同目录外两本 6000B、同名、尾部不同 → id 必须不同，且新 id ≠ 旧公式 id，id 前 12 位也不同。
- `sameContentIsStableAcrossRepeatedImports`：内容相同的两份文件 → id 相同（重导幂等）。
- `legacyStoredFileWithSameContentKeepsOldID` / `legacyStoredFileWithDifferentContentDoesNotReuseOldID`：老书兼容分支正反两面。
- `unreadableFileFallsBackToLegacyID`：文件不存在 → 指纹空 → 退回旧公式。
- `fingerprintSamplesHeadAndTail`：摘要稳定、32 位 hex。

**变异证据（回退即红）**
1. `resolveImportID` 改回旧实现（直接 `return Book.localFileID(name, byteCount)`，忽略指纹）：
   ```
   ImportIdentityTest > legacyStoredFileWithDifferentContentDoesNotReuseOldID FAILED
   ImportIdentityTest > sameNameSameSizeDifferentContentGetsDifferentID FAILED
   6 tests completed, 2 failed
   java.lang.AssertionError: 同名同字节数的不同书必须得到不同 id（AND-P1-13）. Actual: 2d4b8294-f37c-8fc3-7a10-8b6252ee2d2b
   ```
2. 只删掉「老书兼容」分支：
   ```
   ImportIdentityTest > legacyStoredFileWithSameContentKeepsOldID FAILED
   6 tests completed, 1 failed
   org.junit.ComparisonFailure: 内容相同的老文件必须复用旧 id（兼容升级前导入的书）
       expected:<[2d4b8294-f37c-8fc3-7a10-8b6252ee2d2b]> but was:<[6d7ef34f-4230-17ec-13e6-b6c1f020db31]>
   ```
改回后：`tests="6" skipped="0" failures="0"`。

**未测项**
- `ImportService.importUris()` 端到端（要 `Context` + `ContentResolver`）没跑：单测只覆盖纯函数层（指纹 / id / 兼容决策）。真机导入同名同大小两本书需要 instrumented 测试。
- 内容抽查只取首尾 4KB，理论上「首尾相同、只有中段不同」的两本书仍会同 id。这是对齐 iOS 的既有取舍（整本哈希对 100MB PDF 太贵），已在代码注释写明。

---

## AND-P1-15 服务器密码「解不开」不再当成「用户清空」（P1）

**改动**

| 文件:行 | 内容 |
| --- | --- |
| `model/ServerSettings.kt:203-213` | 新增 `private val _revision = MutableStateFlow(0)` / `val revision: StateFlow<Int>` / `bumpRevision()`（见 AND-P2-06） |
| `ui/screens/SettingsScreen.kt:1418-1425` | `ServerView.Edit` 增加 `passwordUnavailable: Boolean = false` |
| `ui/screens/SettingsScreen.kt:318-329` | 编辑入口改用 `settingsStore.readPassword(profile)`，同时取 `value` 与 `unavailable` |
| `ui/screens/SettingsScreen.kt:352-354` | 把 `passwordUnavailable` 传进编辑页 |
| `ui/screens/SettingsScreen.kt:1565-1590` | 编辑页新增 `passwordUnavailable` 参数与 `secretTouched`（用户是否亲手动过密码框） |
| `ui/screens/SettingsScreen.kt:361-370` | 保存逻辑：`val skipWrite = view.passwordUnavailable && !secretTouched`，只有这一种组合跳过写密码 |
| `ui/screens/SettingsScreen.kt:1637` | `onSave(draft(), secret, makeActive, secretTouched)` |
| `ui/screens/SettingsScreen.kt:1692` | 密码框 `onValueChange` 里置 `secretTouched = true` |

**旧逻辑的两个坑**：`if (secret.isNotEmpty() || view.password.isEmpty()) setPassword(...)` ——
读失败时 `passwordFor` 返回空串，于是「本来有密码」的配置会把空串写回去（静默清掉还能用的密码）；
反过来用户想把密码改成空（匿名访客）时又被 `isNotEmpty()` 挡住，永远清不掉。现在用「读状态 + 用户是否动过」两个维度区分。

**测试**（`app/src/test/java/com/leo/bookself/model/ServerSettingsStoreTest.kt`，新增 2 个）
- `explicitClearIsPersistedAndNotReportedAsUnavailable`：`setPassword("")` 必须真的落盘为空，且随后 `readPassword().unavailable == false`。
- `readFailureIsReportedAsUnavailableInsteadOfCrashing`（已有）：读失败 → `value == ""` 且 `unavailable == true`，UI 才不会误判。

**变异证据（回退即红）**：`setPassword` 开头加 `if (value.isEmpty()) return`（回到「空串等于没改」）：
```
ServerSettingsStoreTest > explicitClearIsPersistedAndNotReportedAsUnavailable FAILED
6 tests completed, 1 failed
org.junit.ComparisonFailure: 清空后的读取结果必须是空串 expected:<[]> but was:<[home-pass]>
```
改回后 `tests="6" skipped="0" failures="0"`。

**未测项**：`skipWrite = unavailable && !touched` 这一段是 Compose 事件逻辑，单测跑不到（要 Compose UI test，`app/build.gradle.kts` 属 WS-F 不可改）；`readPassword` 的真实 Keystore 失配场景仍需真机/Robolectric。报告里按「部分覆盖」看待这条。

---

## AND-P2-05 切换 / 删除服务器后缓存上限跟着走（P2）

**改动**（`ui/screens/SettingsScreen.kt:260-267`、`336`、`347`）

```kotlin
val syncCacheLimit = {
    val limit = settingsStore.settings.cacheLimitBytes
    if (cache.limitBytes != limit) scope.launch(Dispatchers.IO) { cache.setLimit(limit) }
}
```

`onActivate` 与 `onDelete` 在原有 `library.activeServerChanged()` / `startRefreshRemoteLibrary()` 之后各调一次 `syncCacheLimit()`。
删除当前配置会切到另一套配置，所以两条路径都要接。

**未测项**：这段是 Composable 内的接线，没有单测（同上，Compose UI test 需要改 gradle）。逻辑极薄：读 `settings.cacheLimitBytes` → `cache.setLimit`，`setLimit` 本身在 `BookCacheEvictTest` 里已被覆盖（`setLimit(0)` 触发真实回收并 bump generation）。

---

## AND-P2-06 去掉 800ms 轮询，改订阅 `ServerSettingsStore.revision`（P2）

**改动**

| 文件:行 | 内容 |
| --- | --- |
| `model/ServerSettings.kt:203-213` | 新增 `val revision: StateFlow<Int>`，初值 0，`bumpRevision()` 私有 |
| `model/ServerSettings.kt:246/263/277/293/313` | `settings` setter、`activate()`、`addProfile()`、`updateProfile()`、`deleteProfile()` 末尾各 `bumpRevision()` |
| `ui/screens/SettingsScreen.kt:243-258` | 删掉 `while (true) { delay(800) ... }`，改成 `settingsStore.revision.collect { ... }` |
| `ui/screens/SettingsScreen.kt:143` | 删除死变量 `portText`（主屏只写不读；编辑页另有自己的 `portText`） |
| `ui/screens/SettingsScreen.kt:103` | 删除随之失效的 `import kotlinx.coroutines.delay` |
| `ui/screens/SettingsScreen.kt:571` | 页脚文案「每约 3 分钟自动检查」→「每约 30 秒被动检查」（与 `RecordSyncCoordinator.PASSIVE_INTERVAL_MS` 一致） |

**测试**：`ServerSettingsStoreTest.revisionAdvancesOnEveryConfigWrite` —— addProfile/updateProfile/activate/settings 赋值/deleteProfile 各 +1，纯读（`profiles` / `settings` / `activeProfileID`）不 bump。

**变异证据（回退即红）**：删掉 `activate()` 末尾的 `bumpRevision()`：
```
ServerSettingsStoreTest > revisionAdvancesOnEveryConfigWrite FAILED
6 tests completed, 1 failed
java.lang.AssertionError: activate 后 +1 expected:<3> but was:<2>
```
改回后 `tests="6" skipped="0" failures="0"`。

**未测项**：`revision.collect` 驱动的 Composition 刷新本身没测（Compose UI test 需要改 gradle）。文案改动无单测（纯字符串）。
`setPassword()` 不 bump —— 密码变更不影响设置页任何展示值，避免无意义重组；如果主代理后续想加，单独加一行即可。

---

## AND-P2-08 主文件损坏时回退 `.bak` 并修复主文件（P2）

**改动**（`app/src/main/java/com/leo/bookself/services/ShelfCollectionStore.kt`）

| 行 | 内容 |
| --- | --- |
| 177 | `ShelfCollectionStorage` 新增 `suspend fun readBackup(): String? = null`（默认 null，既有实现不破） |
| 185-197 | `LocalShelfCollectionStorage.write` 以前把 `backup` 参数直接丢掉、从不存备份；现在写 `$key.bak`，并新增 `readBackup()` |
| 226-235 | `ServerShelfCollectionStorage.readBackup()` 读 `"$path.bak"`；读不到就当没有备份（`CancellationException` 照常抛） |
| 276 | `load()` 改为 `readSnapshot().collections` |
| 279-310 | 新增 `Snapshot(text, collections)` 与 `readSnapshot()`：主文件解析不了 / 为空 → 读 `.bak` → 解析成功就**回写主文件**并返回；两边都坏时保持旧语义（主文件存在则抛解析错误，不悄悄返回空）；主文件本来不存在才返回空列表 |
| 349-352 | `persist()` 也走 `readSnapshot()`，这样主文件损坏时保存不会以「空」为基底把已有收藏夹抹掉 |

**为什么不能「解析失败 → 返回 emptyList」**：`persist` 会以读到的集合为基底写回。如果损坏时返回空，下一次 `create/add/remove` 就会把空列表落盘，等于把服务器上的收藏夹真删掉。所以两边都坏时宁可抛错。

**测试**：`app/src/test/java/com/leo/bookself/services/ShelfCollectionRecoveryTest.kt`（新建，7 个用例）
- `corruptMainFallsBackToBackupAndRepairsIt` / `blankMainFallsBackToBackup` / `missingMainStillRestoresFromBackup`
- `firstRunWithNoFilesReturnsEmptyAndWritesNothing`
- `bothCorruptKeepsThrowingInsteadOfSilentlyEmptying`
- `persistUsesRecoveredBaseSoEditsDoNotWipeExistingCollections`
- `fakeStorageReflectsWrites`（夹具自检）

**变异证据（回退即红）**：`readSnapshot()` 开头插入 `return Snapshot(raw, decode(raw))`（回到「不读 .bak」的旧实现）：
```
ShelfCollectionRecoveryTest > blankMainFallsBackToBackup FAILED
ShelfCollectionRecoveryTest > corruptMainFallsBackToBackupAndRepairsIt FAILED
ShelfCollectionRecoveryTest > missingMainStillRestoresFromBackup FAILED
ShelfCollectionRecoveryTest > persistUsesRecoveredBaseSoEditsDoNotWipeExistingCollections FAILED
7 tests completed, 4 failed
java.lang.AssertionError: 主文件被删掉也要能恢复 expected:<[ShelfCollection(id=a, name=想读, bookKeys=[x.epub, y.epub]), ShelfCollection(id=b, name=在读, bookKeys=[z.pdf])]> but was:<[]>
kotlinx.serialization.json.internal.JsonDecodingException: Unexpected JSON token at offset 0: Expected start of the array '[', but had '{' instead at path: $
```
改回后 `tests="7" skipped="0" failures="0"`。
既有测试未改，回归跑过：`ShelfCollectionStoreTest tests="18" failures="0"`、`ShelfCollectionTest tests="9" failures="0"`。

**未测项**：真实 SMB 上 `collections-v1.json.bak` 的读取（需要 NAS）没跑；`LocalShelfCollectionStorage` 的 `.bak` 落盘要靠 `FakeSharedPreferences` 之外的 Android 运行时，本单测用 FakeStorage 覆盖的是接口语义。

---

## 汇总（WS-A / fix/android-audit-a）

**已修 8 条**：AND-P0-01、AND-P1-01、AND-P1-06、AND-P1-13、AND-P1-15、AND-P2-05、AND-P2-06、AND-P2-08。无未修项。

**跨线契约 AND-P1-10 新增 API（`app/src/main/java/com/leo/bookself/services/BookCache.kt`）**

```kotlin
private val _generation = MutableStateFlow(0)
val generation: StateFlow<Int> = _generation.asStateFlow()
private fun bumpGeneration()
```

- 公开签名只有 `val generation: StateFlow<Int>`（`kotlinx.coroutines.flow.StateFlow<Int>`）。
- +1 时机：`clear()` 真删了文件、`evict()` 真删了文件、`store()` / `storeFile()` / `storeFromFile()` 成功落盘后（均 `deleted > 0` 或写入成功才 bump）。
- 没有调用 `LibraryRepository` 的任何新方法；`SettingsScreen` 的清除缓存调用保持原样，只在调用点上方加了 `// CONTRACT-AND-P1-10: 待主代理接线 LibraryRepository.clearBookCache()`（`SettingsScreen.kt:1248`）。

**编译**：`./gradlew :app:compileDebugKotlin :app:compileDebugUnitTestKotlin` → `BUILD SUCCESSFUL`（JDK21，无 `^e:`）。

**测试（一次定向运行，全部绿）**
```
com.leo.bookself.model.ServerSettingsStoreTest        tests="6" failures="0" errors="0"
com.leo.bookself.model.ManifestBackupRulesTest        tests="2" failures="0" errors="0"
com.leo.bookself.services.BookCacheEvictTest          tests="3" failures="0" errors="0"
com.leo.bookself.services.ImportIdentityTest          tests="6" failures="0" errors="0"
com.leo.bookself.services.ShelfCollectionRecoveryTest tests="7" failures="0" errors="0"
合计 executed = 24，skipped = 0
```
既有测试回归（未改动这些文件）：`ShelfCollectionStoreTest 18/0`、`ShelfCollectionTest 9/0`。

**改动文件（全部在白名单内）**：`AndroidManifest.xml`、`res/xml/backup_rules.xml`（新）、`res/xml/data_extraction_rules.xml`（新）、`model/ServerSettings.kt`、`services/BookCache.kt`、`services/ImportService.kt`、`services/ShelfCollectionStore.kt`、`ui/screens/SettingsScreen.kt`，以及 `app/src/test/.../ServerSettingsStoreTest.kt`、`ManifestBackupRulesTest.kt`、`BookCacheEvictTest.kt`、`ImportIdentityTest.kt`、`ShelfCollectionRecoveryTest.kt`。未触碰任何其它线文件（`git diff --name-only` 已核对为 none）。

**整体未测项**：Compose UI 行为（P1-15 的 skip 判断、P2-05 接线、P2-06 的 collect 刷新）需要 Compose UI test，`app/build.gradle.kts` 属 WS-F 不可改；真实 Keystore 失配与真实 SMB `.bak` 场景需要 Robolectric/instrumented 或 NAS。以上均已在各条小节里标明。
