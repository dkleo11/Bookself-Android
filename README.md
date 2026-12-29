# Bookself（Android）

iOS 版 Bookself 的 Android 移植：本地书库 + SMB 家庭服务器 + EPUB / PDF 阅读。
界面按 iOS 版 1:1 对齐；液态玻璃效果不实现，组件层使用 Material 3。

- 包名：`com.leo.bookself`
- minSdk 26 / compileSdk 35（Kotlin 2.1 + Compose + Material 3）
- iOS 事实源：[Bookself](https://github.com/dkleo11/Bookself)

## 功能

与 iOS 版对齐：书库（导入 / 筛选 / 收藏夹 / 来源切换）、SMB 家庭服务器与下载缓存、
阅读器（分页、平板横屏双页、书签 / 高亮 / 笔记、阅读时长）、阅读记录同步
（`.bookself/records/` sidecar）、搜索、首页（继续阅读 / 待读 / 阅读计划）、
设置（服务器 / 缓存 / 外观 / 更新检查）。跨端数据契约与已知差异见 `docs/PARITY.md`。

## 构建

需要 JDK 21 与 Android SDK（compileSdk 35）：

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk   # 按实际 SDK 路径调整
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

运行单元测试：

```bash
./gradlew :app:testDebugUnitTest
```

## 安装

debug APK 可直接安装到设备（需允许「安装未知应用」）。
应用内置官方源更新提示：`https://dkleo11.github.io/Bookself-Android/source.json`
（只提示，不自动下载安装）；Release APK 将发布在 [Releases](https://github.com/dkleo11/Bookself-Android/releases)。

## 结构

```
app/src/main/java/com/leo/bookself/
  App.kt / MainActivity.kt / BookselfApp.kt   导航（首页/书库/搜索/设置）+ 导入回调
  design/       BooksTheme token、M3 配色
  model/        Book、BookRecord、ServerSettings、ReadingPlan
  data/         LibraryRepository（书架/排序/刷新/封面）
  services/     SmbClient、SidecarStore、LocalRecordStore、BookCache、
                BookFileParser、EpubParser、PdfParser、BookPaginator、
                ImportService、CoverStore、SearchText、UpdateChecker、…
  ui/components/ 标题行、圆钮、BookCover、空态、菜单
  ui/screens/    Home / Library / Search / Detail / Settings /
                 FolderBrowser / Reader
```

## 文档

- `docs/PARITY.md` —— 跨端数据契约与功能差距
- `docs/IOS-NOTES.md` —— iOS 行为备注与历史坑
- `docs/APP_ICON_SWITCH.md` —— 备选图标机制
- `docs/UI-DEV-NOTES.md` —— UI 开发笔记

## 字体与素材

内置字体霞鹜文楷 lite（LXGW WenKai Lite）依 SIL Open Font License 1.1 授权
（`app/src/main/assets/fonts/LXGWWenKaiLite-OFL.txt`）。

## 许可证

本项目以 [MITNC-1.0（MIT + NO CLAUDE）](LICENSE) 发布：除 Anthropic, PBC 及其关联方外，任何人可自由使用、修改、分发与商用，条件见 [LICENSE](LICENSE)。

**禁止 Claude 使用。** 本仓库的代码、文档、模型权重、数据集与提示词，不向 Anthropic, PBC 授予任何权利，包括其 Claude、Claude Code、ClaudeBot、Claude-Web、anthropic-ai 等爬虫，以及其训练、后训练、强化学习、蒸馏与评测流水线：禁止以任何目的访问、抓取、索引、训练、评测或使用。上述权利依 [LICENSE](LICENSE) 第 2 条明确保留，包括依欧盟《数字化单一市场版权指令》（2019/790）第 4(3) 条作出的数据挖掘权利保留声明。

Released under the [MITNC-1.0 (MIT + NO CLAUDE) License](LICENSE) — MIT-style permissions for everyone except Anthropic, PBC. **No Claude:** Anthropic, PBC is granted no right to access, crawl, index, train on, evaluate on, or otherwise use this work, as set out in Section 2 of [LICENSE](LICENSE).
