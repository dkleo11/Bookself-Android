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

## 6. 未完成事项：开启 R8（`isMinifyEnabled = true`）前的 keep 规则草案

当前 `isMinifyEnabled = false` 是**有意保留**的：release 包约 34MB，但直接在未补 keep 规则的
情况下打开 R8 会导致运行时崩溃或功能静默失效。开启前至少需要：

| 依赖 | 风险 | 需要的规则方向 |
| --- | --- | --- |
| `com.hierynomus:smbj:0.13.0` | 大量反射（`SecurityDescriptor`、`Packet` 解码、`Provider` 服务发现）、依赖 `org.bouncycastle` | keep SMBJ 全部类与成员；keep `bcprov` provider 类与其 `META-INF/services` |
| `com.tom-roush:pdfbox-android:2.0.27.0` | JNI + 资源（字体、CMap）按类名加载 | keep pdfbox 类、`-keepclasseswithmembernames class * { native <methods>; }`、保留相关 assets |
| `kotlinx-serialization-json` | `@Serializable` 生成的 `Companion.serializer()` 被剪掉后抛 `SerializationException` | 官方 consumer rules 已随库下发；额外 keep 应用内 `@Serializable` 数据类及其 `Companion` |
| `slf4j-nop` / Compose | 服务加载与 Compose 运行时一般有 consumer rules，但需确认 | 走库自带规则，不额外手写 |

必须的真机回归（缺一不可）：SMB 连接/列目录/上传下载、SMB 路径下打开 EPUB 与 PDF、
PDF 文本抽取、书架 JSON 与阅读计划读写、加密偏好设置读写（`EncryptedSharedPreferences`）、
冷启动与进程恢复。回归未过之前保持 `isMinifyEnabled = false`。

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