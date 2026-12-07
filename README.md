# Bookself（Android）

iOS 版 Bookself 的 Android 移植：本地书库 + SMB 家庭服务器 + EPUB/PDF 阅读。界面按 iOS 版 1:1 对齐；液态玻璃不实现，组件层改用 Material 3。

- 目录：`/Users/leo/Desktop/Bookself-Android`
- 包名：`com.leo.bookself`
- minSdk 26 / compileSdk 35（Kotlin 2.1 + Compose + Material 3）
- iOS 事实源：`/Users/leo/Desktop/Bookself`

## 构建

这台 Mac 关闭了 SIP 且 `boot-args` 带 `amfi_get_out_of_my_way=1`，arm64 JDK 会 SIGBUS，**必须用 x86_64 JDK 21**：

```bash
cd /Users/leo/Desktop/Bookself-Android
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

## 模拟器

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
export PATH=$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH
emulator -avd bookself35 -no-audio -gpu host &
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.leo.bookself/.MainActivity
```

## 结构

```
app/src/main/java/com/leo/bookself/
  App.kt / MainActivity.kt / BookselfApp.kt   导航（首页/书库/搜索/设置）+ 导入回调
  design/       BooksTheme token、M3 配色
  model/        Book、BookRecord、ServerSettings、ReadingPlan
  data/         LibraryRepository（书架/排序/刷新/封面）
  services/     SmbClient、SidecarStore、LocalRecordStore、BookCache、
                BookFileParser、EpubParser、PdfParser、BookPaginator、
                ImportService、CoverStore、SearchText
  ui/components/ 标题行、圆钮、BookCover、空态、菜单
  ui/screens/    Home / Library / Search / Detail / Settings /
                 FolderBrowser / Reader
```

## 双端同步

**每次修改 iOS 版后，必须同步修改 Android 的同一问题。** 文件映射、跨端数据契约、Material 适配差异和验收清单见 `docs/PARITY.md`；历史坑与修复口径见 `docs/IOS-NOTES.md`。

## 当前状态

已完成并有模拟器截图验收：首页、书库（分组筛选/排序/藏书 sheet/导入入口/服务器刷新）、搜索、详情（含下载到本机）、设置（含测试连接）、阅读页（分页、翻页、书签、重点标示/笔记、主题面板、亮度还原、阅读时长、平板横屏双页）。

待补：EPUB 内部链接跳转、下载进度百分比、逐行导读。
