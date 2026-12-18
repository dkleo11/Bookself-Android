# WS-F 修复报告（构建配置 / 签名文档 / 仓库卫生）

- 分支：`fix/android-audit-f`（Android worktree `/Users/leo/Desktop/.bookself-wt/android-audit-f`）
- iOS 分支：`fix/ios-audit-f`（worktree `/Users/leo/Desktop/.bookself-wt/ios-audit-f`，本轮无改动、无 commit）
- 范围：仅构建配置注释、签名文档、`.gitignore`、被追踪的 `.kotlin` 日志取消追踪。**未改任何业务源码**，
  未改 `signingConfigs` 取值、未改 `isMinifyEnabled`、未改 `versionCode` / `versionName`、
  未改 `project.pbxproj` / `gradle.properties` / `local.properties`，未跑 Gradle / xcodebuild，未 push。

## 结论一览

| 问题 ID | 结论 |
| --- | --- |
| `AND-P2-09` | 已处理（文档化，不换签名不开 R8）：`app/build.gradle.kts` 的 `release` 段仅新增注释说明签名/压缩约束；新建 `docs/SIGNING.md` 记录当前发布签名 SHA-256 指纹、keystore 归档约定、换签名迁移路径与 CI Secret 注意事项。签名配置与 `isMinifyEnabled = false` 一律未动。 |
| `AND-P2-10` | 已处理：`git rm --cached .kotlin/errors/errors-1796623333405.log`（磁盘文件保留）；`.gitignore` 原本已含 `.kotlin/` 与 `*.idsig`（**已覆盖，无需改**）；`Bookself-1.1.1.apk.idsig` 核对结论为「已被忽略、未被追踪」。额外补了 `*.jks` / `*.keystore` 两条防泄漏条目。 |
| `IOS-P2-06` | 核对完成，**无需改动**：`Bookself-1.1.3.ipa`、`Bookself-1.1.2.ipa`、`backup_before_bugfix_20261207-1134/` 均未被 git 追踪，且分别被 `.gitignore` 的 `*.ipa`、`backup_*/` 覆盖。未删除、未移动任何文件。iOS 侧无 commit。 |

---

## 1. AND-P2-09 —— release 用 debug.keystore 签名 + 关闭混淆

### 1.1 现状（改前，`app/build.gradle.kts`）

```kotlin
val releaseKeystore = File(System.getProperty("user.home"), ".android/debug.keystore")
...
signingConfigs { create("release") { if (releaseKeystore.exists()) { storeFile = releaseKeystore
    storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" } } }
buildTypes { release { isMinifyEnabled = false
    proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    if (releaseKeystore.exists()) signingConfig = signingConfigs.getByName("release") } }
```

判断（与审计建议一致，但采取保守处置）：换签名会让已装 1.1.x 的用户无法覆盖升级；
开 R8 需要为 SMBJ / PDFBox / kotlinx-serialization 补 keep 规则并有真机回归，风险高。
本轮**只做文档化**，不动行为。

### 1.2 实际执行的命令与输出

读取发布签名证书指纹：

```
$ /Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home/bin/keytool \
    -list -v -keystore /Users/leo/.android/debug.keystore -storepass android -alias androiddebugkey
别名: androiddebugkey
创建日期: 2026年12月7日
条目类型: PrivateKeyEntry
证书链长度: 1
所有者: C=US, O=Android, CN=Android Debug
发布者: C=US, O=Android, CN=Android Debug
生效时间: Mon Dec 07 13:54:18 CST 2026, 失效时间: Wed Nov 29 13:54:18 CST 2056
证书指纹:
     SHA1:   9E:28:2E:6F:BE:51:CC:6E:51:D0:C4:CE:75:8A:EF:EF:2A:5D:C8:81
     SHA256: E6:7F:80:57:C4:05:6B:1C:1A:24:49:B3:A0:DE:CF:B9:73:6D:D3:EC:C8:2F:23:95:10:4E:4E:C3:76:5D:9D:B2
签名算法名称: SHA256withRSA
```

交叉验证「已发布 1.1.3 APK 确实由这把 key 签名」（不构建，只读校验）：

```
$ apksigner verify --print-certs /Users/leo/Desktop/Bookself-Android/Bookself-1.1.3.apk
Signer #1 certificate DN: C=US, O=Android, CN=Android Debug
Signer #1 certificate SHA-256 digest: e67f8057c4056b1c1a2449b3a0decfb9736dd3ecc82f2395104e4ec3765d9db2
Signer #1 certificate SHA-1 digest:   9e282e6fbe51cc6e51d0c4ce758aefef2a5dc881
Signer #1 certificate MD5 digest:     d9c69c435cfe92172ae036259e8e48b3
```

→ keystore 证书 SHA-256 与 APK 签名者 SHA-256 完全一致（`e67f8057…5d9db2`），
说明「沿用当前 keystore = 可覆盖升级」这一前提成立。

keystore 文件本体校验值（用于归档比对）：

```
$ shasum -a 256 /Users/leo/.android/debug.keystore
db7c7545bcc1bbc76fbf496493080de2896b433d4f2715eaaa30e1fcd7fc3e06  /Users/leo/.android/debug.keystore
```

> 备注：直接用系统默认 `java`（17.0.21.1）跑 apksigner 会 SIGBUS 崩溃（`CodeHeap::allocate`），
> 改用 JDK 21 的 `JAVA_HOME` 后正常输出。崩溃时产生的 `hs_err_pid*.log` 已删除（该模式已被
> `.gitignore` 覆盖，未进入索引）。

### 1.3 改动

- `app/build.gradle.kts`：`buildTypes.release` 内新增 14 行注释（证书 SHA-256、不可换签名的原因、
  开 R8 前必须补的 keep 规则与回归范围），指向 `docs/SIGNING.md`。**无任何非注释的增删**
  （用 `git diff` 过滤掉 `//` 行后输出为空，见 §4）。签名配置、`versionCode`/`versionName` 未动。
- `docs/SIGNING.md`（新建）：签名事实表（路径 / alias / 口令 / 有效期 / SHA-256 / SHA-1 /
  keystore 文件 SHA-256）、复现与校验命令、keystore 不入库与离线归档约定、
  换签名的三种迁移路径、CI Secret 注入注意事项、开 R8 的 keep 规则草案与真机回归清单。

---

## 2. AND-P2-10 —— 追踪了 `.kotlin` 日志 + 残留 `.idsig`

### 2.1 取消追踪（磁盘文件保留）

```
$ git rm --cached .kotlin/errors/errors-1796623333405.log
rm '.kotlin/errors/errors-1796623333405.log'

$ ls -l .kotlin/errors/errors-1796623333405.log
-rw-r--r--  1 leo  staff  11434 Dec 18 10:16 .kotlin/errors/errors-1796623333405.log   # 磁盘文件仍在

$ git check-ignore -v .kotlin/errors/errors-1796623333405.log
.gitignore:3:.kotlin/	.kotlin/errors/errors-1796623333405.log
```

（取消追踪之前 `git check-ignore` 对该路径无输出、`exit 1`，正是因为文件在索引里；取消后规则命中的证据如上。）

### 2.2 `.gitignore` 覆盖情况

- `.kotlin/` —— 第 3 行，**已覆盖，无需改**。
- `*.idsig` —— 第 20 行，**已覆盖，无需改**（比审计建议的 `*.apk.idsig` 更宽，同样覆盖）。

### 2.3 `Bookself-1.1.1.apk.idsig` 核对结论：已被忽略且未被追踪

主仓库（文件实际所在处）：

```
$ cd /Users/leo/Desktop/Bookself-Android
$ git ls-files | grep -E 'idsig|apk'
（空 → 无任何 idsig/apk 被追踪）

$ git check-ignore -v Bookself-1.1.1.apk.idsig
.gitignore:20:*.idsig	Bookself-1.1.1.apk.idsig

$ git status --short
（空 → 工作区干净）

$ ls -la | grep -E 'idsig|apk'
-rw-r--r--  1 leo  staff  34391978 Dec 11 16:52 Bookself-1.1.1.apk
-rw-r--r--  1 leo  staff    275843 Dec 11 16:52 Bookself-1.1.1.apk.idsig
-rw-r--r--  1 leo  staff  34383323 Dec 17 11:24 Bookself-1.1.3.apk
```

在工作树里同样验证（该 worktree 里没有这三个本地产物，因为它们是忽略项、不参与 checkout）：

```
$ git check-ignore -v Bookself-1.1.1.apk.idsig
.gitignore:20:*.idsig	Bookself-1.1.1.apk.idsig
$ git ls-files -- 'Bookself-1.1.1.apk.idsig'
（空）
```

→ 满足审计要求（「已被 .gitignore 覆盖且未被 git 追踪」），**未做任何文件操作**。

### 2.4 额外补的防泄漏条目（`.gitignore`）

原 `.gitignore` 没有 keystore 类规则，若有人把密钥丢在仓库里会被追踪。补两条（追加在 `*.idsig` 之后）：

```gitignore
# 签名密钥绝不入库（AND-P2-09：keystore 只存在家目录与离线归档 / 未来 CI Secret）
*.jks
*.keystore
```

---

## 3. IOS-P2-06 —— IPA 与整库备份目录

### 3.1 是否被追踪：均未追踪

主仓库 `/Users/leo/Desktop/Bookself`：

```
$ git ls-files | grep -iE '\.ipa$|backup_before'
（空）

$ git status --short
（空 → 工作区干净，说明这三个路径确实没在索引里）
```

iOS worktree `fix/ios-audit-f`：

```
$ git status --short
（空）
$ git ls-files | grep -iE '\.ipa$|backup_before'
（空）
$ ls -la | grep -iE 'ipa|backup'
（空 → worktree 不含这些本地产物）
```

### 3.2 是否被忽略：均被覆盖

```
$ git check-ignore -v Bookself-1.1.3.ipa Bookself-1.1.2.ipa backup_before_bugfix_20261207-1134/
.gitignore:9:*.ipa	Bookself-1.1.3.ipa
.gitignore:9:*.ipa	Bookself-1.1.2.ipa
.gitignore:14:backup_*/	backup_before_bugfix_20261207-1134/
```

磁盘现状（未删除、未移动）：

```
$ ls -la | grep -iE 'ipa|backup'
-rw-r--r--  1 leo  staff  44733586 Dec 13 13:21 Bookself-1.1.2.ipa
-rw-r--r--  1 leo  staff  44753322 Dec 17 11:20 Bookself-1.1.3.ipa
drwxr-xr-x  8 leo  staff       256 Dec  7 11:34 backup_before_bugfix_20261207-1134
```

→ 结论：`.gitignore` 已有 `*.ipa` 与 `backup_*/`，两个 IPA 与备份目录**已被忽略且未被追踪**，
本轮 iOS 侧**零改动、无 commit**。

### 3.3 附带说明（不构成改动）

- 这两个 IPA（约 44MB × 2）和 `backup_before_bugfix_20261207-1134/` 虽然不进 git，
  但仍会拖慢 Spotlight / `rg` 全仓检索与 Xcode 归档扫描；建议按 §5 由用户决定是否移出。
- `backup_before_bugfix_*` 若含有旧版源码副本，注意它可能被 `xcodebuild` 的通配或
  Xcode 的「Add Files」误选入 target；已在 `.gitignore` 忽略，但忽略不等于不会被误加。

---

## 4. 工作区最终状态（Android worktree）

```
$ git status --short
 M .gitignore
D  .kotlin/errors/errors-1796623333405.log      # staged: 取消追踪（磁盘保留）
 M app/build.gradle.kts                          # 仅注释
?? docs/SIGNING.md                               # 新建
?? docs/AGENT-WS-F-FIX-REPORT.md                 # 本报告
```

`build.gradle.kts` 的 diff 过滤掉注释行后为空：

```
$ git diff -- app/build.gradle.kts | grep -E '^[-+]' | grep -vE '^\+\s*//|^\+\+\+|^---'
（空）
```

→ 该文件改动 100% 是 `//` 注释，没有任何代码/配置值变化。

iOS worktree：`git status --short` 为空，无 commit。

## 5. 需要用户拍板的事项

1. **iOS 仓库里的 44MB 级产物是否移出仓库目录**（本轮只核对、未动）：
   `Bookself/Bookself-1.1.3.ipa`（44.8MB）、`Bookself/Bookself-1.1.2.ipa`（44.7MB）、
   `Bookself/backup_before_bugfix_20261207-1134/`（整库备份）。
   建议：IPA 移到 `~/Desktop/Bookself-Releases/`（或直接删掉旧版本、只留最新），
   备份目录移到 `~/Desktop/` 之外的归档盘。是否移动 / 是否删除由用户决定。
2. **debug.keystore 的离线归档**：当前唯一发布凭据是 `~/.android/debug.keystore`
   （SHA-256 `db7c7545…7c3e06`）。机器重装即永久失去覆盖升级能力，请尽快做两处异地加密备份。
3. **是否按 `docs/SIGNING.md` §3 规划换正式 release keystore**：属于发版策略，需要用户决定
   迁移窗口与旧用户引导方式，本线不动配置。
4. **是否排期开 R8**：`docs/SIGNING.md` §5 给出 keep 规则方向与回归清单，需另一条线在真机回归
   通过后才可改 `isMinifyEnabled`。
5. **Android 仓库根目录的 `Bookself-1.1.1.apk` / `.idsig` / `Bookself-1.1.3.apk`** 已全部被忽略。
   若想减小本地仓库体积可移走（不影响 git），同理由用户决定。
