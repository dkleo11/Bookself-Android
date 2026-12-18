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
