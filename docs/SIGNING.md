# 发布签名与压缩策略（Android）

> 对应审计条目：`AND-P2-09`（release 使用 `debug.keystore` 签名 + 关闭混淆）。
> 维护线：WS-F（构建配置与仓库卫生）。改动本文档或 `app/build.gradle.kts` 的签名/压缩段时必须同步另一处。

## 1. 当前发布签名事实（必须与已发布 1.1.x 一致）

`app/build.gradle.kts` 的 `release` buildType 目前使用开发机家目录下的 debug keystore，
目的是与已发布的 1.1.x 版本保持**同一张证书**，从而让老用户可以直接覆盖升级。

| 项 | 值 |
| --- | --- |
| keystore 路径 | `~/.android/debug.keystore`（用户家目录，不入库） |
| alias | `androiddebugkey` |
| storePassword / keyPassword | `android` / `android`（Android SDK 公开默认口令，无保密价值） |
| 证书所有者 | `CN=Android Debug, O=Android, C=US` |
| 证书类型 | X.509，`PrivateKeyEntry`，chain length 1 |
| 有效期 | 2026-12-07 → 2056-11-29 |
| 签名算法 | `SHA256withRSA` |
| **证书 SHA-256 指纹** | `E6:7F:80:57:C4:05:6B:1C:1A:24:49:B3:A0:DE:CF:B9:73:6D:D3:EC:C8:2F:23:95:10:4E:4E:C3:76:5D:9D:B2` |
| 证书 SHA-1 指纹 | `9E:28:2E:6F:BE:51:CC:6E:51:D0:C4:CE:75:8A:EF:EF:2A:5D:C8:81` |
| keystore 文件 SHA-256 | `db7c7545bcc1bbc76fbf496493080de2896b433d4f2715eaaa30e1fcd7fc3e06` |

### 复现 / 校验命令

```bash
# 读取证书指纹（本机 JDK 21）
/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home/bin/keytool \
  -list -v \
  -keystore ~/.android/debug.keystore \
  -storepass android \
  -alias androiddebugkey | grep -E 'SHA1|SHA256'

# 校验已发布 APK 的签名证书是否同一张（不依赖构建）
"$ANDROID_HOME"/build-tools/*/apksigner verify --print-certs Bookself-1.1.3.apk

# 校验 keystore 文件本身没被替换
shasum -a 256 ~/.android/debug.keystore
```

`apksigner verify --print-certs` 输出的 `Signer #1 certificate SHA-256 digest` 必须与上表一致；
不一致就说明发布包不是用这把 key 签的，覆盖升级会失败。

## 2. keystore 存放约定

- keystore **绝不入库**：`.gitignore` 已覆盖 `.android/`、`*.jks`、`*.keystore` 类产物；
  仓库里不得出现 keystore 文件、口令或 base64 编码的 keystore。
- `debug.keystore` 位于用户家目录，**重装系统 / 换机器会丢失**，丢失即意味着以后再也无法
  为老用户发覆盖升级包（证书无法重建，指纹不可能一致）。因此必须离线归档：
  - 至少两处异地副本（例如加密磁盘镜像 + 密码管理器附件），备份的是 `debug.keystore` 文件本体
    与本文档记录的 SHA-256 指纹；
  - 归档时记录上面两条指纹，恢复后跑一次上节 `shasum` 校验，指纹不一致的备份视为无效。
- 口令 `android` 是公开默认值，归档时不要误以为它是保护措施；keystore 的保密性完全依赖
  存放位置，而不是口令。
- 本仓库当前**不**通过 `local.properties` 或环境变量读取签名参数，签名参数写在
  `app/build.gradle.kts` 里（仅路径 + 公开默认口令）。修改这段前先读第 3 节。

## 3. 换签名 = 断掉升级链，必须先规划迁移

Android 的覆盖安装要求新旧包签名证书完全一致。换了证书，已安装 1.1.x 的用户点安装会得到
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能卸载重装（本地书库、阅读进度、书架集合可能丢）。

若将来要迁到独立的 release keystore（正规做法，也是上架应用商店的前提），迁移必须提前规划，
可选路径：

1. **应用内升级器迁移**（本项目已有 `一键下载安装` 通路）：旧版本内置的更新逻辑指向新签名的
   APK，用户在新包安装失败时被引导卸载重装，并提示先导出备份/同步到服务器。
2. **过渡版本双轨发布**：一段时间内同时发布旧签名包（修复版）与新签名包，前者内嵌"迁移到
   新客户端"的强提示，直到旧签名用户占比可忽略。
3. **分发渠道变更**：新签名只走新渠道（应用商店/TestFlight 式灰度），旧渠道冻结在旧签名。

无论哪条路径，**发版前必须确认**：新 keystore 指纹已写入本文档、已归档、且更新检查接口
不会把新签名包推给无法覆盖安装的旧用户。

## 4. CI Secret 注入的注意事项（未来方向）

长期目标是 `release` 签名不再依赖家目录里的 `debug.keystore`，而是从 CI Secret 注入：

- Secret 内容：keystore 的 base64（`base64 -i release.keystore | pbcopy`）、`KEYSTORE_PASSWORD`、
  `KEY_ALIAS`、`KEY_PASSWORD`。CI 侧解码到临时目录，构建后立即删除，**不要**把 keystore 写进
  工作区持久目录或构建缓存。
- `app/build.gradle.kts` 改为从环境变量读取（`System.getenv("KEYSTORE_FILE")` 等），并保留
  "环境变量缺失 → 产出 unsigned 包" 的降级行为，避免 fork / PR 构建因缺 Secret 直接失败。
- Secret 只在受保护分支 / 打 tag 的 workflow 中可见；PR 来自 fork 时不得暴露。
- 轮换密钥等同于换签名，回到第 3 节的迁移规划，不能当作普通运维操作。
- 迁移完成前，本节记录的家目录 keystore 与指纹仍是唯一有效发布凭据。

## 5. 未完成事项：开启 R8（`isMinifyEnabled = true`）前的 keep 规则草案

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

## 6. 变更记录

- 2026-12-18：WS-F 修复波建立本文档，记录当前兼容签名指纹与 keystore 归档要求；未改动任何
  `signingConfigs` / `isMinifyEnabled` 取值（仅补注释）。