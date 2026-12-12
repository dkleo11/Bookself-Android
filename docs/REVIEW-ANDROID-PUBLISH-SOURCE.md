# Android「发布源写死」修复只读审查

- 审查日期：2026-12-12（CST）
- 审查对象：`/Users/leo/Desktop/.bookself-wt/android-publish-source`
- 分支 / 提交：`fix/android-publish-source`，修复提交 `9a5041a`，基线 `78b9bda`
- 约束：只读审查；未修改任何源码 / 测试 / 既有文档，未 `git commit` / `push`，未启停模拟器 / 未使用 adb；仅新建本文件。审查结束时 `git status --short` 只有 `?? docs/REVIEW-ANDROID-PUBLISH-SOURCE.md`。
- 验证环境：`JAVA_HOME=/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`，`ANDROID_HOME=$HOME/Library/Android/sdk`。

---

## 结论

**需修后合并。**

代码主路径没有 P0：发布源 / 发布页确实已写死为官方常量，UI 输入入口、旧 prefs 读取、setter 与深链 / WebView 注入路径均已关闭，构建和 873 条测试（0 failed / 1 skipped）真实跑过。

但有两项 P1 建议在合并前处理：

1. **升级迁移把「空源 = 不请求」的用户意图直接抹掉**：旧版本里把 `updateFeedUrl` 清空的用户（且没有另行关掉自动检查，默认是开），升级后旧键被无条件删除，`autoCheckEnabled` 仍为 `true`，首次 `onResume` 会重新向官方源发请求。这是用户可见的行为回归，且修复成本很低（迁移时把「旧源为空」翻译成关闭自动检查）。
2. **`docs/PARITY.md` 仍是旧契约**（可编辑源 / 发布页、空源不请求），与本次新行为正面矛盾；历史审计文档也仍写着相反修法，下一轮同步容易把入口加回来。

若产品明确接受「升级后旧空源用户恢复官方检查」并在同批更新 PARITY，P1-1 可降为 P2，结论可改为「可合并」。

---

## P0

**无。**

未发现崩溃、数据损坏、更新检查主路径失效或可被用户 / Intent 注入任意更新 URL 的问题。逐项证据见下文「逐条验收表」。

---

## P1

### P1-1 升级迁移丢失「显式清空软件源 = 不请求」的 opt-out 语义

- **文件:行**
  - `app/src/main/java/com/leo/bookself/services/UpdateChecker.kt:216-219`（构造时调用清理）
  - `app/src/main/java/com/leo/bookself/services/UpdateChecker.kt:369-373`（无条件 `remove` 两个旧键）
  - `app/src/main/java/com/leo/bookself/BookselfApp.kt:26`（每个进程构造一次 `UpdateChecker`）
  - `app/src/main/java/com/leo/bookself/MainActivity.kt:52-56`（每次 `onResume` 调 `checkIfDue()`）
- **现象**：旧版本（`78b9bda`）中，设置页「软件源」可以被用户清空成空串；旧代码把空串视为「未配置更新源」，自动检查和手动检查都不发网络请求。新代码在 `init` 里无条件删除 `updateFeedUrl` / `updateReleasePageUrl`，没有把「旧源为空」这一状态翻译成「关闭自动检查」。若旧用户没有另行关掉自动检查（默认 `true`），升级后 `autoCheckEnabled` 仍为 `true`，会在首次前台恢复时（或 2 小时节流窗口后）重新请求官方源，且设置页没有任何提示。
- **证据**
  - 旧 UI 确实提供清空入口：`git show 78b9bda:app/src/main/java/com/leo/bookself/ui/screens/SettingsScreen.kt` 的 `:958-978` 有两个 `SettingsFieldRow`（「软件源」「发布页」），`onValueChange` 分别调用 `updateChecker.setFeedUrl(it)` / `setReleasePageUrl(it)`；清空输入框即写入空串。
  - 旧 getter 的空串语义：`git show 78b9bda:app/src/main/java/com/leo/bookself/services/UpdateChecker.kt`
    - `:234-235` `getString(KEY_FEED_URL, null)?.trim() ?: OFFICIAL_FEED_URL`：键存在但值为 `""` 时返回空串，不会回退官方地址。
    - `:237-239` `setFeedUrl` 写入 `value.trim()`：清空输入框即持久化 `""`。
    - `:271-277` `checkIfDue` 在 `feedUrl.isBlank()` 时只写「未配置更新源，未发起更新检查。」并 `return`。
    - `:286-298` `runCheck` 同样在 `url.isBlank()` 时直接返回 `ManualResult.Failed`，不 `fetch`、不写节流时间。
  - 旧契约也明确写了这一语义：`docs/PARITY.md:101`（「显式清空即『未配置』」）与 `:105`（「未配置软件源（显式清空）时不发任何请求」）。
  - 新清理函数只看键名、不看值：`UpdateChecker.kt:369-373` 只有 `.remove(LEGACY_KEY_FEED_URL)` / `.remove(LEGACY_KEY_RELEASE_PAGE_URL)`，没有读取旧值。
  - 构造时机：`BookselfApp.kt:26` 在 `Application.onCreate()` 里 `updateChecker = UpdateChecker(this)`；`MainActivity.kt:55-56` 在 `onResume` 里 `checker.checkIfDue()`。
  - `autoCheckEnabled` 默认值：`UpdateChecker.kt:233-234`，键缺失时返回 `true`。
  - 现有新增测试只验证「旧键被删、`KEY_AUTO` 不被误删」，没有覆盖「旧源为空」这个分支：`UpdateCheckerTest.kt:128-141`。
- **建议改法**：在删除旧键前先读取旧值；若 `LEGACY_KEY_FEED_URL` 存在且 `trim()` 后为空，则把 `KEY_AUTO` 写成 `false`（保留用户「不请求」的意图），再删除两个旧键。示意：

  ```kotlin
  internal fun clearLegacyUpdateSourcePrefs(prefs: SharedPreferences) {
      val legacyFeed = prefs.getString(UpdateChecker.LEGACY_KEY_FEED_URL, null)
      val optedOut = prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL) &&
          legacyFeed?.trim().isNullOrEmpty()
      prefs.edit()
          .apply { if (optedOut) putBoolean(UpdateChecker.KEY_AUTO, false) }
          .remove(UpdateChecker.LEGACY_KEY_FEED_URL)
          .remove(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL)
          .apply()
  }
  ```

  同时补一条测试：旧 `updateFeedUrl = ""` → `KEY_AUTO == false`；旧值为自定义 URL → `KEY_AUTO` 保持原值（不要误关）。如果产品决定不保留这个 opt-out，请在本分支提交说明 / PR 中显式写明「升级后旧空源用户会恢复官方检查」，并把 `docs/PARITY.md:105` 改成新语义，而不是只删掉旧行为。

### P1-2 `docs/PARITY.md` 与历史审计文档仍是旧契约，和新行为正面矛盾

- **文件:行**
  - `docs/PARITY.md:101`：「可编辑的『软件源 / 发布页』地址与状态行（`updateFeedUrl` / `updateReleasePageUrl`；键缺失回退官方地址，显式清空即『未配置』）」。
  - `docs/PARITY.md:105`：「未配置软件源（显式清空）时不发任何请求，自动检查与手动检查都只更新状态行『未配置更新源』；发布页为空时弹窗不显示『前往下载』」。
  - `docs/BUGFIX_ROUND2_UI.md:10`：把「软件源 / 发布页可编辑、清空不请求」列为已修好的 P0-2，并称「与 PARITY 契约一致」。
  - `docs/BUG-AUDIT-ANDROID-UI.md:20-25`：P0-2 的修法是「增加两行可编辑地址」；`:25` 还写明「若产品最终决定坚持硬编码，则必须同步修正 `docs/PARITY.md` 和任务契约，并在设置页至少展示当前源地址」。
- **现象**：代码已改成固定官方地址（`UpdateChecker.kt:240-249`）、设置页只剩开关 / 立即检查 / 状态行（`SettingsScreen.kt:927-1009`），但上述文档仍描述「可编辑 + 空源不请求 + 发布页为空隐藏按钮」。`git diff --name-status 78b9bda..9a5041a` 只改了 3 个代码 / 测试文件，`docs/` 完全未动。下一轮按 PARITY 做双端同步的代理很可能把两行输入框重新加回来，直接抵消本次修复。
- **证据**
  - `git diff --stat 78b9bda..9a5041a`：只有 `UpdateChecker.kt`、`SettingsScreen.kt`、`UpdateCheckerTest.kt` 三个文件；无 `docs/PARITY.md`。
  - `SettingsScreen.kt:927-1009`：关于卡片里只有「自动检查更新」`Switch`、「立即检查更新」行、`updateStatusText`、说明文字；没有 `SettingsFieldRow` 形式的源 / 发布页输入。
  - `SettingsScreen.kt:1011` 只写「软件源与发布页为官方地址，不可修改」，没有给出实际 URL。
  - `grep -rn "软件源\\|发布页" app/src/main --include='*.kt' --include='*.xml'`：除上述注释 / 页脚 / `UpdateChecker` 注释外，没有输入控件命中。
- **建议改法**：
  1. 合并前把 `docs/PARITY.md:101` 改成「设置 › 关于：版本、自动检查更新、立即检查更新、状态行；软件源 / 发布页固定为官方地址，不提供编辑入口（可选只读展示）」。
  2. 删除或改写 `docs/PARITY.md:105` 的「空源 / 空发布页」段落，改成「地址恒为官方常量，不存在空源分支；失败只提示网络 / 解析错误」。
  3. 在 `docs/BUGFIX_ROUND2_UI.md`、`docs/BUG-AUDIT-ANDROID-UI.md` 的 P0-2 处加「已被 `9a5041a` 的『发布源写死』决定取代」的标注，避免历史报告继续被当作现行契约。
  4. 如果按 `BUG-AUDIT-ANDROID-UI.md:25` 的 escape hatch 执行，还应补一个只读的「软件源 / 发布页」展示行（见 P2-1）。

---

## P2

### P2-1 设置页只写「官方地址」，没有只读展示实际 URL

- **文件:行**：`app/src/main/java/com/leo/bookself/ui/screens/SettingsScreen.kt:1011`；`SettingsScreen.kt:927-1009` 整个关于卡片无 `OFFICIAL_FEED_URL` / `OFFICIAL_RELEASE_PAGE_URL` 引用（`grep -n "OFFICIAL" SettingsScreen.kt` 无命中）。
- **现象**：用户看不到 App 实际访问的第三方地址，只能看到「软件源与发布页为官方地址，不可修改」这句概括。旧审计文档 `docs/BUG-AUDIT-ANDROID-UI.md:25` 明确把「至少展示当前源地址」列为坚持硬编码时的必要条件。
- **建议改法**：在关于卡片里加一行只读文本（不是 `OutlinedTextField`），例如「软件源 `https://dkleo11.github.io/Bookself-Android/source.json`」「发布页 `https://github.com/dkleo11/Bookself-Android/releases/latest`」；或在页脚直接拼出这两个常量。这样既没有输入入口，也满足「不可见地访问第三方地址」的透明性要求。

### P2-2 `clearLegacyUpdateSourcePrefs` 每个冷启动都创建 Editor / `apply()`，无键可删时也走一次提交流程

- **文件:行**：`UpdateChecker.kt:216-219`、`:369-373`；`BookselfApp.kt:26`。
- **现象**：`UpdateChecker` 每个进程构造一次（`BookselfApp.onCreate`），`init` 无条件调用 `clearLegacyUpdateSourcePrefs`。首次升级后键已被删除，后续每次冷启动仍会 `prefs.edit().remove(...).remove(...).apply()`。没有误删其它键（测试 `UpdateCheckerTest.kt:140` 验证 `KEY_AUTO=false` 保留），但每次都多一次 Editor 分配 / `QueuedWork` 提交流程；空改动是否真正落盘取决于 AOSP 对空 map 的短路，至少是无意义开销。
- **建议改法**：在函数开头判断两个旧键都不存在就直接 `return`：

  ```kotlin
  if (!prefs.contains(UpdateChecker.LEGACY_KEY_FEED_URL) &&
      !prefs.contains(UpdateChecker.LEGACY_KEY_RELEASE_PAGE_URL)) return
  ```

  如果采纳 P1-1 的「空源转 `KEY_AUTO=false`」，这个 guard 要放在读取旧值之前，避免把「已迁移过」和「旧键不存在」混淆。

### P2-3 `UpdateChecker.releasePageUrl` 公共 getter 已无调用方，形成第二个「发布页」事实来源

- **文件:行**：`UpdateChecker.kt:247-249`（定义）；实际 UI 使用的是 `Prompt.releasePageUrl`：`UpdateChecker.kt:202-203`、`App.kt:267`。
- **证据**：`grep -rn "releasePageUrl" app/src/main app/src/test --include='*.kt'` 只得到：
  - `App.kt:267` `item.releasePageUrl`（`Prompt` 的属性）
  - `UpdateChecker.kt:203` `Prompt.releasePageUrl`（派生常量）
  - `UpdateChecker.kt:248` `UpdateChecker.releasePageUrl`（无调用方）
  - `UpdateCheckerTest.kt:125` 测试 `prompt.releasePageUrl`
- **现象**：`UpdateChecker.releasePageUrl` 现在恒等于 `OFFICIAL_RELEASE_PAGE_URL`，但保留公共 getter 会让后续代码误以为它是「检查器当前发布页」而再次接回配置 / 注入路径；也容易和 `Prompt.releasePageUrl` 形成两处需要同步的常量。
- **建议改法**：删除 `UpdateChecker.releasePageUrl` getter（或降为 `private` 并仅供内部构造使用，但当前无内部使用），让 `Prompt.releasePageUrl` 成为唯一入口；`feedUrl` 同理可只保留内部使用，若没有外部调用可改为 `private`。

### P2-4 新增测试只覆盖 helper / `Prompt` 属性，没有锁住「构造器真的执行清理」和「getter 真的忽略旧 prefs」

- **文件:行**：`UpdateCheckerTest.kt:122-126`（`promptDownloadLinkIsAlwaysOfficial`）、`:128-141`（`legacyCustomSourceValuesAreClearedOnUpgrade`）、`:114-120`（`officialFeedAndReleasePageAreHardcoded`）。
- **现象**：
  - `legacyCustomSourceValuesAreClearedOnUpgrade` 直接调用顶层 `clearLegacyUpdateSourcePrefs(prefs)`，**没有构造 `UpdateChecker`**。如果以后有人删除 `UpdateChecker.kt:216-219` 的 `init { clearLegacy... }`，这条测试仍然全绿；它测的是 helper，不是「升级时构造器会清理」的接线。
  - `promptDownloadLinkIsAlwaysOfficial` 只断言 `Prompt.releasePageUrl` 的派生值，没有验证 `UpdateChecker.feedUrl` / `releasePageUrl` 在旧 prefs 存在时仍返回官方常量；如果有人把 getter 改回 `prefs.getString(...)`，现有测试也不会失败（`officialFeedAndReleasePageAreHardcoded` 只测常量本身）。
  - `legacy...` 只断言 `KEY_AUTO` 不被误删，没有断言 `KEY_LAST_CHECK` / `KEY_PROMPTED` 保留，也没有覆盖 P1-1 的「旧源为空」分支。
- **证据**：`UpdateCheckerTest.kt` 基线 19 条 → 当前 21 条；`git diff 78b9bda..9a5041a -- app/src/test` 只有新增行（`25 0` numstat），没有删除 / 放宽任何旧断言。两条新测试确实出现在真实测试报告中（见下文），但覆盖面如上有限。
- **建议改法**（按成本从低到高）：
  1. 把 `UpdateChecker` 的 prefs 依赖抽成可注入参数（默认仍用 `appContext.getSharedPreferences("bookself", ...)`），测试即可构造一个带旧键的实例，断言：构造后旧键消失、`feedUrl == OFFICIAL_FEED_URL`、`releasePageUrl == OFFICIAL_RELEASE_PAGE_URL`、`KEY_AUTO` 语义符合 P1-1 的决定。
  2. 若不改构造器，至少把 `clearLegacyUpdateSourcePrefs` 拆成「读取旧值 → 决定迁移 → 写回」的纯函数，单测覆盖旧值为空 / 非空 / 键缺失三种情况，并补 `KEY_LAST_CHECK` / `KEY_PROMPTED` 保留断言。
  3. 增加一条源码层 / 架构测试（例如检查 `UpdateChecker.kt` 不再出现 `getString(LEGACY_KEY_FEED_URL`），防止 getter 回归；这类测试只能兜底，不能替代行为测试。

---

## 逐条验收表（需求 1-4）

| 需求 | 结论 | 证据 |
|---|---|---|
| 1. 用户侧无处可改源：UI 层无「软件源 / 发布页」输入入口，无 Intent / 深链 / WebView 改写更新 URL | **达成**（缺只读展示，见 P2-1） | `SettingsScreen.kt:927-1009` 关于卡片只有版本、自动检查 `Switch`、立即检查、状态文本、说明；没有源 / 发布页 `SettingsFieldRow`。`SettingsScreen.kt:1416-1461` 仍有的 `SettingsFieldRow` 是服务器「名称 / 地址 / 端口 / 共享名 / 用户名 / 密码」，不是更新源。`grep -rn "软件源\|发布页" app/src/main --include='*.kt' --include='*.xml'` 只命中注释、页脚和 `UpdateChecker` KDoc；`res/values/strings.xml` 只有 `app_name`。`grep -rn "WebView\|loadUrl" app/src/main` 无命中。`AndroidManifest.xml` 只有 7 个 `activity-alias` 的 `MAIN/LAUNCHER`，没有 `android:scheme` / deep link；`MainActivity.kt:18-38` 不读 `intent.data` / extras。`grep -rn "setFeedUrl\|setReleasePageUrl" .` 无命中。 |
| 2. `UpdateChecker` 彻底不再读 `updateFeedUrl` / `updateReleasePageUrl`，所有 `feedUrl` / `releasePageUrl` 调用点走常量 | **达成** | `UpdateChecker.kt:244-245` `feedUrl get() = OFFICIAL_FEED_URL`；`:248-249` `releasePageUrl get() = OFFICIAL_RELEASE_PAGE_URL`；`Prompt.releasePageUrl` `:203` 也直接返回 `OFFICIAL_RELEASE_PAGE_URL`。`runCheck` `:289` 唯一读取 `feedUrl` 的地方，之后 `:294` `fetch(url)`。`App.kt:267` 唯一发布页跳转读 `item.releasePageUrl`（`Prompt` 派生常量）。全仓 `grep -rn "updateFeedUrl\|updateReleasePageUrl\|KEY_FEED_URL\|KEY_RELEASE_PAGE_URL"` 只剩 `UpdateChecker.kt:191-192/371-372` 的 LEGACY 常量和清理、`UpdateCheckerTest.kt:110/132-139` 的测试注释 / 键名、`docs/PARITY.md:101` 的旧文档；没有生产读取路径。 |
| 3. `clearLegacyUpdateSourcePrefs` 时机与副作用：启动即执行、不误删其它键、是否每次构造写盘 | **部分达成** | 启动即执行：`BookselfApp.kt:26` 在 `Application.onCreate()` 构造 `UpdateChecker`；`UpdateChecker.kt:216-219` 的 `init` 调 `clearLegacyUpdateSourcePrefs(prefs)`。不误删其它键：`:369-373` 只 `remove` 两个旧键；`UpdateCheckerTest.kt:140` 断言 `KEY_AUTO=false` 未被误删（`KEY_LAST_CHECK` / `KEY_PROMPTED` 未断言，见 P2-4）。每次构造写盘：每个进程只构造一次（`BookselfApp.kt:26`），但每次冷启动都会创建 Editor / `apply()`，即使旧键已不存在（P2-2）。**迁移语义**：旧源为空时没有转成关闭自动检查，见 P1-1，因此本条不能说完全达成。 |
| 4. 删除「显式清空→不请求」语义后，不存在空 URL / 异常 URL 请求路径 | **达成**（防御性略降，见说明） | `feedUrl` 恒为 `OFFICIAL_FEED_URL`（`:244-245`），常量非空；`checkIfDue` `:274-279` 不再有 blank 分支，但 `feedUrl` 不可能是空串；`checkNow` `:282` → `runCheck` `:289-294` 只把常量传给 `fetch`。`fetch` `:344-358` 对非 2xx 抛 `HttpFailure`，其它异常由 `runCheck` 的 `UpdateFeedError` / `HttpFailure` / `Exception` 分支兜住，不会崩溃。弹窗：`Prompt.releasePageUrl` 恒为 `OFFICIAL_RELEASE_PAGE_URL`（`:203`），`App.kt:267-276` `Uri.parse(url)` + `runCatching { startActivity(...) }`，不存在旧代码「发布页为空仍显示按钮」的空 URI 路径。说明：`runCheck` 在 `URL(url)` 之前先写 `KEY_LAST_CHECK`（`:291-292`），若未来有人把常量误改成空串 / 非法 URL，会先消耗 2 小时节流再报通用网络错误；当前常量非空，不构成现实缺陷，但可考虑在 `fetch` 前加 `require(url.isNotBlank())` / 只允许 `https`。 |

---

## 需求 5-7 的核对

### 5. 旧测试是否被放宽；新增 2 条测试的质量

- **旧测试未被放宽**：`git diff --numstat 78b9bda..9a5041a` 显示测试文件为 `25 0`（25 行新增、0 行删除）；`git diff 78b9bda..9a5041a -- app/src/test` 中没有任何 `-` 开头的断言 / 测试删除。`UpdateCheckerTest.kt` 基线 19 条 → 当前 21 条；原有 `officialFeedAndReleasePageAreHardcoded`（`:114-120`）等断言保持原样。
- **新增 2 条测试确实存在且真实运行**：`UpdateCheckerTest` XML 为 `tests=21 skipped=0 failures=0 errors=0`，用例名包含 `promptDownloadLinkIsAlwaysOfficial` 与 `legacyCustomSourceValuesAreClearedOnUpgrade`。
- **但覆盖面偏实现细节**：`promptDownloadLinkIsAlwaysOfficial` 只测 `Prompt` 派生属性；`legacyCustomSourceValuesAreClearedOnUpgrade` 只直接调用顶层 helper，未证明 `UpdateChecker` 构造器会调用它，也未覆盖「旧源为空」和「getter 忽略旧 prefs」。详见 P2-4。

### 6. `docs/PARITY.md` 与新行为的矛盾

- **未达成**：`docs/PARITY.md:101` 仍写「可编辑的『软件源 / 发布页』地址」，`:105` 仍写「显式清空不请求 / 发布页为空隐藏按钮」；新代码 `UpdateChecker.kt:240-249` 与 `SettingsScreen.kt:927-1009` 已是固定官方地址、无输入入口。`git diff --name-status 78b9bda..9a5041a` 确认 `docs/` 未改。历史文档 `docs/BUGFIX_ROUND2_UI.md:10`、`docs/BUG-AUDIT-ANDROID-UI.md:20-25` 也仍描述相反修法。列为 P1-2 待办。

### 7. 真实重跑构建与单测（JDK 21）

命令：

```bash
export JAVA_HOME="/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew :app:compileDebugKotlin :app:testDebugUnitTest --rerun-tasks --console=plain
```

真实输出：

- `java -version`：`openjdk version "21.0.13.1" 2026-11-17 LTS`（Temurin 21.0.13.1+2）。
- Gradle：`BUILD SUCCESSFUL in 56s`，`22 actionable tasks: 22 executed`（首次不带 `--rerun-tasks` 时任务全部 `UP-TO-DATE`，随后强制 `--rerun-tasks` 真实执行）。
- 编译告警仅既有无关告警：`Theme.kt:66-67` 系统栏颜色 deprecated、`FolderBrowserScreen.kt:201` `Icons.Filled.KeyboardArrowRight` deprecated、`ImeSupport.kt:54` `SOFT_INPUT_ADJUST_RESIZE` deprecated；无本次改动相关错误。
- 测试结果（解析 `app/build/test-results/testDebugUnitTest/TEST-*.xml`）：`files=104 tests=873 failures=0 errors=0 skipped=1`。
- `UpdateCheckerTest`：`tests=21 skipped=0 failures=0 errors=0`。
- 唯一 skipped：`com.leo.bookself.services.NasInteropTest.readIosRecordAndWriteBackOverSmb`（需要真实 NAS / SMB 环境，与本修复无关）。
- 与自述核对：**873 总数 / 0 failures 完全一致**；自述未提 `1 skipped`，实际为 873 total、0 failed、1 skipped，不是「873 条全部执行且无跳过」的差异，特此注明。
- 外部地址抽查（只读网络验证）：`curl -L` 两个官方常量均返回 `200`：
  - `https://dkleo11.github.io/Bookself-Android/source.json` → `200`
  - `https://github.com/dkleo11/Bookself-Android/releases/latest` → `200`，重定向到 `.../releases/tag/v1.1.1`
- 抓到的 `source.json` 当前最新 Android 条目为 `1.1.0 / buildVersion 4`，本机 `versionName=1.1.1 / versionCode=5`，所以当前检查结果会是「已是最新版本」；这是发布源内容维护问题，不是本次代码缺陷，但提醒发布 1.1.2 时需同步更新 `docs/source.json` / GitHub Pages，否则硬编码源会让所有用户都看不到更新提示。

---

## 已核实通过、未发现问题的点

- **feed 解析 / 判定逻辑未改动**：`UpdateLogic`、`UpdateFeed`、`ManualResult` 的版本比较、渠道匹配、一次性提示键、节流逻辑与基线一致；本次只改 URL 来源与 UI。
- **`Prompt` 构造器不再接受 URL**：`UpdateChecker.kt:195-204` 只有 `version/build/notes`，`releasePageUrl` 为派生只读属性；调用方无法注入自定义地址。
- **`SettingsScreen` 的两行输入框确实删除**：`git diff 78b9bda..9a5041a -- SettingsScreen.kt` 删除了「软件源」「发布页」两个 `SettingsFieldRow` 及其后的 `HorizontalDivider`；删除后「自动检查更新」与「立即检查更新」之间的分隔线仍在（`SettingsScreen.kt:952-955`），无布局断裂。
- **`SettingsScreen` 页脚已同步改写**：`:1011` 从「软件源与发布页可修改，清空软件源后不再发起任何更新请求」改为「软件源与发布页为官方地址，不可修改」，与代码一致。
- **无 WebView / 无深链入口**：`grep -rn "WebView\|loadUrl" app/src/main` 无命中；`AndroidManifest.xml` 无 `android:scheme`，只有 `MAIN/LAUNCHER`；`MainActivity.kt` 不读 intent extras。
- **无其它 setter / 写入路径**：全仓无 `setFeedUrl` / `setReleasePageUrl`；所有 `prefs.edit()` 写入点中没有 `updateFeedUrl` / `updateReleasePageUrl` 的 `putString`（`grep -rn "putString.*updateFeedUrl\|putString.*updateReleasePageUrl"` 无命中）。
- **旧键清理不误伤自动检查开关**：`clearLegacyUpdateSourcePrefs` 只 `remove` 两个键；测试 `UpdateCheckerTest.kt:140` 用 `KEY_AUTO=false` 验证未被删除。
- **测试文件未被放宽**：测试 diff 为纯新增，无删除行；基线 19 条 → 当前 21 条。

---

## 合并建议（给父代理）

1. **先处理 P1-1**：这是升级用户的行为回归，不是纯文档问题；建议在 `clearLegacyUpdateSourcePrefs` 里把旧空源翻译成 `KEY_AUTO=false`，并补测试。若产品明确接受「升级后恢复官方检查」，请在 PR 说明中写明接受理由，并把结论改为「可合并」。
2. **同批更新 P1-2**：至少改 `docs/PARITY.md:101/105`；历史审计文档加 superseded 标注，避免下一轮把可编辑入口加回来。
3. **P2 可选**：P2-1（只读展示实际 URL）、P2-2（清理 guard）、P2-3（删除死 getter）、P2-4（补构造器 / getter 行为测试）建议顺手做，成本低、能防止回归。
