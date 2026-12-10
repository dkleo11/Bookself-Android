# Bookself Android 1.1.0 发布报告

日期：2026-12-10 22:40–22:55 CST
仓库：`/Users/leo/Desktop/Bookself-Android`（`dkleo11/Bookself-Android`，main）
范围：仅 Android 仓库；未改 iOS，未把 APK 入库。

## 1. 版本号

| 位置 | 改前 | 改后 |
|---|---|---|
| `app/build.gradle.kts` `versionCode` | 3 | **4** |
| `app/build.gradle.kts` `versionName` | 1.0.2 | **1.1.0** |
| 构建产物 `aapt2 dump badging` | — | `versionCode='4' versionName='1.1.0'`（实测） |
| `docs/source.json` `versions[0]` | 1.0.2 / build 3 | **1.1.0 / build 4** |

## 2. 构建与测试

命令（原样执行）：

```
export JAVA_HOME=$(cat ~/.android-java-home-x64)   # jdk-21.0.13.1+2
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleRelease :app:testDebugUnitTest --rerun-tasks
```

- 结果：**BUILD SUCCESSFUL in 4m 21s**（`69 actionable tasks: 69 executed`，exit 0）
- 编译告警：仅 deprecation 与测试内 `RecordDeletionMergeTest` 的 Json 实例复用提示，无错误
- 未签名 Release 产物：`app/build/outputs/apk/release/app-release-unsigned.apk`，27,753,945 bytes

测试（解析 `app/build/test-results/testDebugUnitTest/*.xml`，`--rerun-tasks` 全量重跑）：

| 指标 | 值 |
|---|---|
| suite 文件 | 89 |
| tests | **681** |
| failures | **0** |
| errors | **0** |
| skipped | **1**（`NasInteropTest.readIosRecordAndWriteBackOverSmb`，需真实 NAS） |

与 `docs/FINAL-ANDROID-ACCEPT.md` 的 681/0/0/1 完全一致。

## 3. 签名

1.0.2 的 APK 用的是 Android Debug 证书，1.1.0 必须沿用同一把钥匙才能覆盖安装。

- keystore：`~/.android/debug.keystore`，alias `androiddebugkey`，store/key 口令均为 `android`
- 流程：`zipalign -p -f 4` → `apksigner sign --min-sdk-version 26`
- 签名方案：v2 = true，v3 = true（v1 false，minSdk 26 不需要；v3.1/v4 未启用）
- **证书 SHA-256：`e67f8057c4056b1c1a2449b3a0decfb9736dd3ecc82f2395104e4ec3765d9db2`** — 与 1.0.2 完全相同（`apksigner verify --print-certs` 实测，本地产物与线上下载件各验一次，结果一致）
- DN：`C=US, O=Android, CN=Android Debug`

产物：`/tmp/Bookself-1.1.0.apk`（不入库），27,789,056 bytes。

| 项 | 值 |
|---|---|
| APK sha256 | `c268acefcca5d7c835ef4fcb64653114648b5865d5cb085d3de05ff9524ecff8` |
| APK 字节数 | 27,789,056 |

> 说明：本仓库是 Android 单端发布，**没有 IPA**；本报告只列 APK 的 sha256。

## 4. 提交

| commit | 内容 |
|---|---|
| `64a9d93` | `Bookself Android 1.1.0：跨端同步重构、行内图排版、卡片与返回栈修复`（113 个文件：15 个源码、12 个测试、docs 报告与验证截图、版本号） |
| `e201a14` | `更新源：加 Bookself 1.1.0（build 4）`（`docs/source.json` + `RELEASE_NOTES_1.1.0.md`） |

`git status` 提交前核对：无 `*.apk`、无 `build/`、无 `hs_err_pid*.log` 进入（`.gitignore` 已覆盖，APK 始终只存在于 `/tmp`）。

## 5. GitHub Release

- tag：`v1.1.0`，标题 `Bookself Android 1.1.0`，非 draft
- 资产：`Bookself-1.1.0.apk`，`state=uploaded`，size **27,789,056**（== 本地 `stat -f%z`）
- 资产 URL：`https://github.com/dkleo11/Bookself-Android/releases/download/v1.1.0/Bookself-1.1.0.apk`
- `curl -sIL` 跟随跳转：**HTTP/2 200**，`content-length: 27789056`
- 下载件与本地签名件 sha256 完全一致（`c268acef…4ecff8`），且下载件证书复验仍为 `e67f8057…d9db2`
- 更新说明：`RELEASE_NOTES_1.1.0.md`，`--notes-file` 发布（用户向「以前 → 现在」写法，含建议留意 / 已测范围 / 版本信息三段）

## 6. 更新源

`docs/source.json` 的 `versions` 数组**最前面**插入 1.1.0 条目：

| 字段 | 值 |
|---|---|
| version | `1.1.0` |
| buildVersion | `"4"` |
| date | `2026-12-10` |
| downloadURL | `.../releases/download/v1.1.0/Bookself-1.1.0.apk` |
| size | `27789056` |

顺序：资产上传完成并 curl 得 200 **之后**才推 source（避免「提示有更新但下载 404」）。

线上验证（`https://dkleo11.github.io/Bookself-Android/source.json`）：

- Pages build `e201a14…` 状态 `built`
- `apps[0].versions[0].version` = **1.1.0**，`size` = 27789056，`buildVersion` = "4"
- 线上 `downloadURL` 再次 `curl -sIL` = 200 / 27789056

## 7. 遗留事项

1. **真实 NAS 端到端未覆盖**：`NasInteropTest.readIosRecordAndWriteBackOverSmb` 依旧跳过（需真实 SMB 环境）。同步重构的 JVM 断言全绿，但真实 NAS 上的读写链本轮未跑。
2. **设备侧主路径未复验**：行内图 58%/85%、首页卡片大字号、返回栈 locator 三条路径的证据来自各 agent 报告当时的构建；本轮只跑 JVM 测试与 Release 构建，未用模拟器/adb 重拍。`FINAL-ANDROID-ACCEPT.md` 已登记同一项。
3. **同步 P2 遗留（沿用）**：`commitSynced` 仍忽略 `writeBaseline` 返回值（普通 pull 路径可能「报 UP_TO_DATE 而 baseline 未推进」，镜像已是远端内容，下一轮自愈，不丢数据）；`jumpBack()` 解析返回 null 时来路被静默丢弃，极端情况「返回」无反应。
4. **`<1%` 与 iOS 的 `0%` 口径仍不一致**（Android 单边先行，待 iOS 对齐）。
5. **v1 签名未启用**：只签了 v2/v3。minSdk 26（Android 8.0）以上系统都能验签，不需要 v1；若日后把 minSdk 降到 24 以下需补 `--v1-signing-enabled true`。
6. **证书是 debug 证书**：能保证 1.0.x 老用户无缝覆盖，但 debug keystore 不适合作为长期分发凭据（口令公开、任何人有 SDK 就能伪造同证书包）。若未来要上正式分发渠道，应换正式 keystore 并接受一次「需卸载重装」的迁移。
