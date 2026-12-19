# 发布签名与压缩策略（Android）

> 对应审计条目：`AND-P2-09`（release 使用 `debug.keystore` 签名 + 关闭混淆）。
> 维护线：WS-F（构建配置与仓库卫生）。改动本文档或 `app/build.gradle.kts` 的签名/压缩段时必须同步另一处。
>
> **状态：2026-12-18 已切换到正式 release keystore。** 升级链已断，迁移流程见 §3，
> 在迁移走完之前不要对外发正式版。

## 1. 当前发布签名事实

`app/build.gradle.kts` 的 `release` buildType 从 `~/.bookself-release/keystore.properties`
读取正式 release keystore（路径 / 口令 / alias 全部由该文件提供，文件本身不入库）。

| 项 | 值 |
| --- | --- |
| keystore 路径 | `~/.bookself-release/release.jks`（用户家目录，权限 600，不入库） |
| 参数文件 | `~/.bookself-release/keystore.properties`（权限 600，不入库，`.gitignore` 覆盖） |
| alias | `bookself` |
| storePassword / keyPassword | 随机生成（24 字符），仅存于上述 properties 文件；**不写入仓库、不写进本文档、不进聊天记录** |
| 证书所有者 | `CN=Bookself, OU=Android, O=dkleo11, C=CN` |
| 证书类型 | X.509，`PrivateKeyEntry`，chain length 1 |
| 密钥算法 | RSA 4096 / `SHA256withRSA` |
| 序列号 | `6d844ece2916eec1` |
| 有效期 | 2026-12-18 → 2054-05-05（10000 天） |
| **证书 SHA-256 指纹** | `C3:32:9A:05:FA:30:37:04:83:AA:B4:AB:00:0B:17:92:B7:A7:8A:F0:37:66:AE:B1:A8:55:FC:4E:ED:58:B3:F3` |
| 证书 SHA-1 指纹 | `9B:D4:ED:7E:A8:DD:A2:AD:56:24:B6:81:69:70:10:BA:17:D0:FB:A9` |
| keystore 文件 SHA-256 | `8a94326f90f3bfca4d8fc35cfadad2d0cdbe9a6ecbb8145d97b01f127b60cf58` |

### 已废弃的历史签名（不得再用于发布）

已发布的 1.1.x（1.1.1 / 1.1.2 / 1.1.3）由 `~/.android/debug.keystore`（alias
`androiddebugkey`，公开口令 `android`，证书 `CN=Android Debug`）签名：

- SHA-256 `E6:7F:80:57:C4:05:6B:1C:1A:24:49:B3:A0:DE:CF:B9:73:6D:D3:EC:C8:2F:23:95:10:4E:4E:C3:76:5D:9D:B2`
- 有效期 2026-12-07 → 2056-11-29

这张 debug 证书**不要再用来签新版本**。它只用于两件事：签 §3 的过渡期旧签名兼容包，
以及验证历史包确实是它签的。debug keystore 一旦丢失，旧签名用户就永远没有可覆盖升级的路径。

### 复现 / 校验命令

```bash
JDK=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home

# 1) 读取新证书指纹（口令从 properties 读，不手打）
KPW="$(grep '^storePassword=' ~/.bookself-release/keystore.properties | cut -d= -f2-)"
"$JDK/bin/keytool" -list -v -keystore ~/.bookself-release/release.jks \
  -storepass:env KPW -alias bookself | grep -E 'SHA1:|SHA256:|Owner|Valid'

# 2) keystore 文件本体没被替换
shasum -a 256 ~/.bookself-release/release.jks   # 必须等于 §1 表中的值

# 3) Gradle 实际解析到的证书（不构建也能看）
./gradlew :app:signingReport --console=plain | grep -A 8 'Variant: release'

# 4) 发布包真签了哪张证书（最终事实，构建后必须做）
"$ANDROID_HOME"/build-tools/*/apksigner verify --print-certs app/build/outputs/apk/release/*.apk
```

`signingReport` 与 `apksigner` 输出的 `certificate SHA-256 digest` 必须同时等于
`C3:32:9A:05…B3:F3`。只跑 `signingReport` 不算验证完 —— 它只证明配置解析对了，
`apksigner` 才证明这个包真的签上了。

> 本机 JDK 17 起动即 SIGBUS，`keytool` / `apksigner` 必须走上面的 JDK 21 路径。

## 2. keystore 存放与归档约定

- keystore 与口令文件**绝不入库**：`.gitignore` 覆盖 `*.jks`、`*.keystore`、`keystore.properties`。
  仓库里不得出现 keystore 文件、口令、或 base64 编码的 keystore。
- `~/.bookself-release/` 权限 700，其中两个文件权限 600。
- **正式 keystore 丢失 = 永久无法再发更新**（证书无法重建，指纹不可能一致），
  比原来的 debug 更致命。必须离线归档：
  - 至少两处异地副本（加密磁盘镜像 + 密码管理器附件），备份 `release.jks`
    **与** `keystore.properties` 两个文件（缺任一个都恢复不出来）；
  - 归档时记录 §1 的两条指纹与文件 SHA-256，恢复后跑一遍 §1 的命令 1/2 校验，
    指纹或文件哈希不一致的备份视为无效；
  - 口令不是保护措施本身，keystore 的保密性依赖存放位置与磁盘加密。
- 本仓库通过 `~/.bookself-release/keystore.properties` 或环境变量读取签名参数，
  **不**把口令写进 `app/build.gradle.kts`。

## 3. ⚠ 换签名已断掉升级链 —— 迁移未完成前不要发正式版

Android 的覆盖安装要求新旧包签名证书完全一致。新证书与 1.1.x 的 debug 证书不同，
所以**已安装 1.1.x 的用户点安装新包会得到 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`**，
只能卸载重装（本地书库、未同步的阅读进度、书架集合可能丢）。

在放开给用户之前必须走完其中一条路径：

1. **应用内升级器迁移**（推荐，本项目已有「一键下载安装」通路）：先用旧签名发一个过渡版本，
   内置「下一步需要卸载重装」的强提示 + 备份/同步引导（先同步到 NAS，再卸载），
   用户在过渡版里被引导到新签名包的下载地址。
2. **过渡版本双轨发布**：一段时间内同时发布旧签名包（修复版，`signingConfig` 临时指回
   debug keystore）与新签名包，前者内嵌「迁移到新客户端」的强提示，直到旧签名用户占比可忽略。
   旧签名包只用于过渡，不得引入新特性。
3. **分发渠道变更**：新签名只走新渠道（应用商店 / 灰度），旧渠道冻结在旧签名。

无论哪条路径，**发版前必须确认**：

- [ ] 新 keystore 指纹已写入本文档 §1（已完成）
- [ ] keystore + properties 已离线归档到两处异地（**未完成**）
- [ ] 更新检查接口 / `source.json` 不会把新签名包直接推给无法覆盖安装的旧用户
- [ ] 过渡引导文案已落进过渡版本，且明确告知「先同步到 NAS 再卸载」

**当前状态：迁移尚未执行。** 也就是说：现在从 `assembleRelease` 出来的包只能自测，
不能发给还装着 1.1.x 的用户。

## 4. CI Secret 注入

`app/build.gradle.kts` 已支持环境变量覆盖，优先级：环境变量 > properties 文件。

| 环境变量 | 对应 properties 键 |
| --- | --- |
| `BOOKSELF_KEYSTORE_FILE` | `storeFile` |
| `BOOKSELF_KEYSTORE_PASSWORD` | `storePassword` |
| `BOOKSELF_KEY_ALIAS` | `keyAlias` |
| `BOOKSELF_KEY_PASSWORD` | `keyPassword` |

- Secret 内容：keystore 的 base64（`base64 -i release.jks | pbcopy`）、三个口令/alias 值。
  CI 侧解码到临时目录，构建后立即删除，**不要**把 keystore 写进工作区持久目录或构建缓存。
- 缺 Secret 时**不**回退 debug 签名，直接产出 unsigned 包（`signingConfig` 不挂载），
  避免 fork / PR 构建意外用错证书签出「能装但老用户装不上」的包。
- Secret 只在受保护分支 / 打 tag 的 workflow 中可见；PR 来自 fork 时不得暴露。
- 轮换密钥等同于换签名，回到 §3 的迁移规划，不能当作普通运维操作。

## 5. 密钥备份与恢复（2026-12-18）

签名资料**不进 git、不进聊天**。当前只有一份正式 keystore，丢失即永久无法更新已发布应用。

| 项 | 位置 |
| --- | --- |
| 加密归档（本地） | `~/.bookself-release-backup/bookself-release-keystore-20261218-1139.tar.gz.enc`（目录 700 / 文件 600） |
| 加密归档（异地） | iCloud Drive `Bookself/bookself-release-keystore-20261218-1139.tar.gz.enc`（同名同 sha256） |
| 归档 sha256 | `7a1cb785…98e6f96`（两份一致，10,272 B） |
| 加密方式 | `AES-256-CBC` + `PBKDF2`，300,000 迭代，带 salt |
| 恢复口令 | 只存本机登录钥匙串：`service=bookself-keystore-backup` / `account=leo`（未开启 iCloud 钥匙串同步） |

恢复步骤：

```bash
export BPW=$(security find-generic-password -s bookself-keystore-backup -w)
openssl enc -d -aes-256-cbc -pbkdf2 -iter 300000 -pass env:BPW \
  -in ~/.bookself-release-backup/bookself-release-keystore-20261218-1139.tar.gz.enc \
  | tar -C "$DRILL" -xzf -
```

2026-12-18 已做完整恢复演练：解出的 `release.jks` 与原文件逐字节一致
（sha256 `8a94326f…b60cf58`），用属性文件口令 `keytool -list` 打开成功（别名 `bookself`），
临时解密目录已清除。**每半年抽查一次**归档与钥匙串口令是否仍可用。

## 6. R8（minify + 资源压缩）：已开启（2026-12-19 起）

`app/build.gradle.kts` 的 `release` buildType：

```kotlin
isMinifyEnabled = true
isShrinkResources = true
proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
```

keep 规则的**事实源是 `app/proguard-rules.pro`**（每条规则旁都写了对应的反射点）。
产物：

| 文件 | 用途 |
| --- | --- |
| `app/build/outputs/apk/release/app-release.apk` | 发布产物 |
| `app/build/outputs/mapping/release/mapping.txt` | 混淆映射，配 `retrace` 还原崩溃栈（已保留 `SourceFile,LineNumberTable`） |
| `app/build/outputs/mapping/release/seeds.txt` | R8 实际 keep 的类/成员清单 |
| `app/build/outputs/mapping/release/usage.txt` | R8 移除的类/成员清单（审计「是否误删」看它） |
| `app/build/outputs/mapping/release/resources.txt` | 资源压缩器的保留/移除记录 |
| `app/build/outputs/mapping/release/configuration.txt` | 最终生效的全部规则（含各 AAR 下发的 consumer rules） |

### 6.1 规则清单（与 `proguard-rules.pro` 一一对应）

| 库 / 目标 | 反射点（读字节码确认，非猜测） | 规则 |
| --- | --- | --- |
| 排障 | 崩溃栈要落到文件:行 | `-keepattributes SourceFile,LineNumberTable` + `-renamesourcefileattribute SourceFile`；另保留 `Signature,InnerClasses,EnclosingMethod,*Annotation*,AnnotationDefault` |
| `com.hierynomus:smbj:0.13.0` | `SmbConfig` 用 `Class.forName("com.hierynomus.smbj.auth.SpnegoAuthenticator$Factory")` 注册 authenticator；`getDefaultSecurityProvider()` 直接 `new BCSecurityProvider()`；`Packet`/`SecurityDescriptor` 解码靠包内静态表，异常消息参与断线判定 | `-keep class com.hierynomus.** { *; }`、`-dontwarn com.hierynomus.**` |
| `net.engio:mbassador:1.3.0`（smbj 事件总线） | 扫描类上 `@Handler` 注解并反射 invoke 监听方法 | `-keep class net.engio.mbassy.** { *; }` + `-keepclassmembers class ** { @net.engio.mbassy.listener.Handler <methods>; }`；`-dontwarn javax.el.**`（EL 过滤器带 null 守卫，smbj 从不设 `condition`，分支不可达） |
| `org.bouncycastle:bcprov-jdk18on` | PDFBox 的 `SecurityProvider` 用 `Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider").getDeclaredConstructor().newInstance()` 注册 JCA provider，`java.security.Provider` 再按类名字符串反射实例化算法实现 | `-keep class org.bouncycastle.jce.provider.** { *; }`、`-keep class org.bouncycastle.jcajce.provider.** { *; }`、`-dontwarn org.bouncycastle.**`（另 `-dontwarn javax.naming.**` / `java.awt.**`） |
| `com.tom-roush:pdfbox-android:2.0.27.0`（含 shade 的 fontbox/harmony） | 字体、CMap、glyphlist 由 `PDFBoxResourceLoader` 从 assets 按路径+类名加载；AAR 自带 rules 只覆盖 `SecurityHandler` 与 `documentinterchange` | `-keep class com.tom_roush.pdfbox.**` / `fontbox.**` / `harmony.**` `{ *; }`，`-dontwarn`，另加 `-keepclasseswithmembernames class * { native <methods>; }` |
| `kotlinx-serialization-json:1.8.0` | `@Serializable` 的 `Companion.serializer()` / `$serializer` 被剪掉后抛 `SerializationException` | 官方模板（`-if @kotlinx.serialization.Serializable class **` 两段）+ `-keep @kotlinx.serialization.Serializable class com.leo.bookself.** { *; }`（Book / BookRecord / ServerSettings / PdfMark / SidecarStore.* / ShelfCollectionStore.*） |
| `org.slf4j:slf4j-nop:2.0.16` | `ServiceLoader` 按 `META-INF/services` 里的类名实例化 provider，名字丢了就静默降级 NOP | `-keep class org.slf4j.nop.** { *; }`、`org.slf4j.impl.**` |
| `androidx.security:security-crypto` + Tink 1.8.0 | Tink 自带 `META-INF/proguard/protobuf.pro`（R8 自动读取）；`KmsClients` 走 `ServiceLoader` | `-keep class com.google.crypto.tink.integration.android.** { *; }`、`-dontwarn com.google.crypto.tink.**` |
| Compose / coroutines / androidx / Coil | 各自 AAR 下发 consumer rules，无应用侧反射入口 | **不手写**，需要时从 `configuration.txt` 核对 |

依赖变动（升级 smbj / pdfbox / serialization）后，先看 `missing_rules.txt` 与 `usage.txt`，再补规则，不要沿用旧结论。

### 6.2 本轮验证事实（2026-12-19，模拟器 `bookself35` / Android 15）

| 项 | 结果 |
| --- | --- |
| `:app:assembleRelease` | BUILD SUCCESSFUL；`minifyReleaseWithR8` 与资源压缩（`convertShrunkResourcesToBinaryRelease`）为 executed 而非 UP-TO-DATE |
| R8 输出 | **0 missing class**（未生成 `missing_rules.txt`），无 R8 warning |
| APK 字节数 | 34,421,591 B（`isMinifyEnabled = false` 基线）→ **22,363,222 B**，−12,058,369 B（**−35.03%**） |
| 签名 | `apksigner verify --print-certs` = 正式证书 `c3329a05…58b3f3`（未变） |
| 版本 | `aapt2 dump badging` = `versionCode=8` / `versionName=1.2.0`（未变） |
| mapping 保留 | `com.hierynomus.*` 545、`net.engio.mbassy.*` 96、`org.bouncycastle.*` 1645、`com.tom_roush.pdfbox.*` 731、`com.tom_roush.fontbox.*` 158、`kotlinx.serialization.*` 149、`com.google.crypto.tink.*` 298、`com.leo.bookself.model.*` 59；`$serializer` 38 条 |
| 模拟器烟雾 | 安装（旧 1.1.x debug 签名包先卸载）→ 冷启动 首页 → 书库 → 设置 → 管理服务器 → 服务器详情（写入并读回 `EncryptedSharedPreferences` 密码）→ 返回首页；`FATAL EXCEPTION / ClassNotFoundException / NoClassDefFoundError / NoSuchMethodError / VerifyError` **0 条**，pid 全程不变 |
| 模拟器附带实测 | 导入本机 PDF（14 KB）→ 封面（PDFBox 渲染）→ 详情页 → PDF 阅读器正常显示「1 / 1」页；`library.json` 序列化读写正常 |
| 全量单测 | `:app:testDebugUnitTest --rerun-tasks`：123 个 XML / **1037 tests / 0 failures / 0 errors / 1 skipped**（与基线一致） |

### 6.3 回滚（真机发现某功能被剪坏时）

- **整体回滚（1 分钟）**：把 `app/build.gradle.kts` 里 `isMinifyEnabled` 与 `isShrinkResources`
  改回 `false`（`proguardFiles` 那行可留着），重新 `:app:assembleRelease`。签名与版本号不受影响，
  包体积回到约 34.4 MB。**回滚后记得同步 §6 与 §7，别让文档写着「已开启」而代码已关。**
- **单库回滚（首选）**：不要整体关 R8。崩溃日志用 `retrace` 还原栈后再定位（本机路径
  `$ANDROID_HOME/cmdline-tools/latest/bin/retrace`）：
  `$ANDROID_HOME/cmdline-tools/latest/bin/retrace app/build/outputs/mapping/release/mapping.txt crash.txt`
  还原出是哪个库后，在 `app/proguard-rules.pro` 给该库补 `-keep`，单条改动即可，并在本节
  6.1 的表格里补一行说明。
- **禁止**用 `-keep class ** { *; }` 或 `-dontobfuscate` 之类「等于关掉 R8」的规则冒充修复。

### 6.4 真机必测清单（本轮**未测**，发布前必须逐条过）

模拟器没有 NAS，且能否长跑未知，以下场景只在真机 + 真实 SMB 服务器上才有意义：

- SMB 服务器连接 / 列目录 / 上传下载 / 删除重命名（smbj + mbassador + BouncyCastle 默认 provider 路径）
- SMB 路径下打开 EPUB 与 PDF（含封面、缓存、进度回写）
- **PDF 文本抽取**（`PDFTextStripper`，经阅读计划/分页正文通路；模拟器没有触发到该 UI 入口）
- 加密 PDF 打开（PDFBox 的 `SecurityProvider` 真正走 BouncyCastle JCA provider 的算法类名反射）
- 书架 JSON、收藏夹、阅读计划的读写与跨设备同步（kotlinx-serialization 全量模型）
- 加密偏好设置读写（`EncryptedSharedPreferences`，换机恢复 / 主密钥失效路径）
- 冷启动、进程被杀后恢复、升级覆盖安装

上述回归未过之前不要把 R8 包发给用户。

## 7. 变更记录

- 2026-12-18：WS-F 修复波建立本文档，记录当时兼容签名（debug keystore）指纹与归档要求；
  未改动任何 `signingConfigs` / `isMinifyEnabled` 取值（仅补注释）。
- 2026-12-18（同日后续）：按用户决定切换到正式 release keystore。
  `signingConfigs.release` 改为从 `~/.bookself-release/keystore.properties`（或
  `BOOKSELF_*` 环境变量）读取，移除写死的 `android` 口令；`.gitignore` 增补
  `keystore.properties`；新证书指纹、归档要求与迁移清单写入 §1/§2/§3。
  `isMinifyEnabled` 仍为 `false`，未开 R8。
- 2026-12-18（发布前）：补 §5 密钥备份/恢复步骤与演练结果；版本升 1.2.0（versionCode 8），
  硬切新签名包，发布说明首行要求先卸载旧版。
- 2026-12-19：开启 R8。`release` 的 `isMinifyEnabled` / `isShrinkResources` 置 `true`；
  新增 `app/proguard-rules.pro`（smbj + mbassador + BouncyCastle provider + PDFBox-Android +
  kotlinx-serialization + slf4j + Tink，另保留 `SourceFile,LineNumberTable`）。APK
  34,421,591 B → 22,363,222 B（−35.03%）；正式证书与 versionCode 8 / 1.2.0 不变；
  模拟器烟雾 0 崩溃、全量单测 1037/0 失败。§6 改写为「已开启」状态，含规则清单、
  验证结果、回滚方式与真机必测清单（真机回归尚未做）。