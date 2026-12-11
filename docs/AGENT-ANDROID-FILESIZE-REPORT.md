# Android 详情页「文件大小」「位置」报告

- 分支：`fix/android-filesize`（基线 `eb4ef4a`，不 push）
- 范围：仅 Android 详情页元信息卡 + 两个纯函数 + JVM 单测
- 验证：JVM 编译与单测通过，未启动模拟器（按要求）

## 1. 需求与结果

详情页元信息卡新增两行，顺序为：

1. 格式
2. **文件大小**
3. **位置**
4. 进度
5. 加入日期

两行都复用原有的 `MetaRow` / `HorizontalDivider`，字号、内边距、分隔线与其他行完全一致。

## 2. 文件大小

### 取值

| 书来源 | 取值 |
| --- | --- |
| 本机书（`originResolved == local`） | 磁盘真实文件长度 `File.length()`（`BookFileParser.localFile` 定位 `filesDir/Books/<fileName>`） |
| 服务器书（`originResolved == server`） | 同步元数据的 `Book.remoteSize` |
| 本机文件缺失 | 退回 `remoteSize`（与 iOS 详情页一致，不显示假数字） |
| 两处都没有 / 0 | 「—」 |

服务器书即使本机缓存里有下载副本，也**不**用缓存文件长度：展示的是服务器上的原始大小（`remoteSize`），本机缓存只是可随时淘汰的副本。

磁盘 IO 不在 Compose 组合里直接做：`MetaCard` 用 `produceState` 在 `Dispatchers.IO` 上按 `id/fileName/remotePath/remoteSize/origin` 重算一次，算好前显示「—」。与详情页已有的 `needsDownload` 探测遵循同一约定，避免每次重组一次主线程磁盘 IO，也不会误 touch 缓存 LRU。

### 格式（`FileSizeFormatter.format(bytes: Long?)`）

纯函数，位于 `app/src/main/java/com/leo/bookself/model/FileSizeFormatter.kt`：

- 1024 进制；单位 B / KB / MB / GB。
- `< 1024` → 整数 B（`999 → "999 B"`、`1000 → "1000 B"`）。
- KB 及以上保留一位小数：`1024 → "1.0 KB"`、`742 * 1024 → "742.0 KB"`、`1_048_576 → "1.0 MB"`、`9_487_168 → "9.0 MB"`、`1_234_567_890 → "1.1 GB"`。
- `null` / `0` / 负数 → 「—」（空文件不显示 `0 B`，避免看起来像正常读数）。
- 小数点固定 `Locale.US`，不受系统区域设置影响。

该实现与 `ios-filesize` worktree 中的 `BookFileSizeFormatter.swift` 逐条对齐（同样 1024 进制、KB+ 一位小数、POSIX locale、负数按未知处理），期望值可直接互相对照。任务描述中的 `1.2 GB` 是示意值；按 iOS 实际规则 `1_234_567_890` 为 `1.1 GB`，单测按实际规则断言。

## 3. 位置

纯函数 `bookLocationName(book, profiles)` 位于 `model/ServerSettings.kt`（与作者栏的 `bookSourceName` 相邻，共用同一套 `remoteShelfIdentity` → profile 匹配）：

- `origin == local` → 「本机」。
- `origin == server` → 用 `remoteShelfIdentity` 匹配服务器配置的 `displayName`（如「家庭服务器」「书房 NAS」）；身份缺失、为空、匹配不到（服务器已删除 / 旧数据）→ 「服务器」。
- `origin == null`（来源完全未知）→ 「—」，不猜「本机」或「服务器」。

## 4. 改动文件

| 文件 | 改动 |
| --- | --- |
| `app/src/main/java/com/leo/bookself/model/FileSizeFormatter.kt` | 新增：`format(Long?)`、`bookBytes(book, localFileLength)` 纯函数 |
| `app/src/main/java/com/leo/bookself/model/ServerSettings.kt` | 新增 `bookLocationName` 纯函数 |
| `app/src/main/java/com/leo/bookself/ui/screens/DetailScreen.kt` | 元信息卡新增「文件大小」「位置」两行；`MetaCard` 接收 parser 与位置名；IO 线程取文件长度 |
| `app/src/test/java/com/leo/bookself/model/FileSizeFormatterTest.kt` | 新增 8 项单测 |
| `app/src/test/java/com/leo/bookself/model/BookLocationNameTest.kt` | 新增 6 项单测 |

## 5. 验证

命令：

```bash
export JAVA_HOME=/Users/leo/.hermes/cache/scratch/jdk17x64/Contents/Home
export ANDROID_HOME=/Users/leo/Library/Android/sdk
cd /Users/leo/Desktop/.bookself-wt/android-filesize
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```

结果：

- `:app:compileDebugKotlin` BUILD SUCCESSFUL（仅存量 deprecation warning）。
- `:app:testDebugUnitTest` BUILD SUCCESSFUL；98 个测试套件、818 项、0 失败、0 错误、1 跳过（存量跳过项）。
- 新增用例：`FileSizeFormatterTest` 8/8、`BookLocationNameTest` 6/6 全部通过。
- 覆盖边界：`null` / `0` / 负数 / `999` / `1000` / `1024` / `742 KB` / `1_048_576` / `9_487_168` / `1_234_567_890`；位置覆盖本机、身份命中、身份未命中、无身份旧书、空白身份、无 origin。

## 6. 备注与限制

- 按要求未使用模拟器，UI 实机观感（行高、文案截断）未做设备验证。
- 未 push。
- 本机文件缺失时回退 `remoteSize`（与 iOS 同一取舍）；若本机文件为 0 字节则显示「—」。
- 旧数据没有 `origin` 的本机书，「位置」显示「—」（来源未知，不猜）；作者栏仍按既有 `originResolved` 规则显示「本机」，两处口径的差异仅存在于缺 `origin` 的历史数据。
