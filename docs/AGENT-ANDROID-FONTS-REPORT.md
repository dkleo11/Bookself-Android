# Android 字体列表改造报告

日期：2026-12-11
分支：`fix/android-fonts`（worktree `/Users/leo/Desktop/.bookself-wt/android-fonts`，基线 `c7eec5e`）

## 结论

- 已从阅读字体目录移除「仓耳今楷04」固定项；用户可见文案不再出现该字体名（`app/src/main/java` 中中文名 grep 为 0）。
- 保留并改造为通用「导入字体」入口：不绑定任何商业字体名，接受用户自备的 TTF / OTF / TTC。
- 宋体保留为系统 `serif`（Noto Serif CJK）；圆体改为真正内置的寒蝉圆黑体（SIL OFL 1.1）。
- 旧偏好 `cangerJinkai04` / `tsangerjinkai04` 迁移到通用导入项；文件存在继续使用，不存在则明确回退系统字体并给出原因，不崩溃。
- `:app:testDebugUnitTest` 与 `:app:assembleDebug` 全绿（BUILD SUCCESSFUL），未执行真机 UI 验收。

## 改动文件

1. `app/src/main/java/com/leo/bookself/services/ReaderFonts.kt`
   - 删除 `CangerJinkai04Id` 对应的目录项（常量仅保留给旧偏好解析）。
   - 新增 `ImportedId = "imported"` 通用导入项，显示名「导入字体」，`familyTokens` 为空（接受任意合法字体）。
   - `legacyAliases` 把 `cangerjinkai04(-w02)`、`tsangerjinkai04(-w02)` 全部映射到 `imported`。
   - 圆体 `YuantiId`：`assetPath = fonts/ChillRoundGothic-Regular.ttf`、`bundledInBuild = true`、`licenseName = SIL OFL 1.1`。
2. `app/src/main/java/com/leo/bookself/services/ReaderTypefaces.kt`
   - 通用导入落盘文件 `filesDir/fonts/imported.ttf`。
   - 旧版导入文件名 `tsanger-jinkai04.ttf` 作为 legacy 候选：`imported.ttf` 不存在时继续读取它，老用户已导入字体不失效。
3. `app/src/main/java/com/leo/bookself/ui/screens/ReaderScreen.kt`（仅字体面板与文案，未动分页/渲染参数）
   - 字体 chip 中导入项显示「点此导入」；首次导入点击直接打开系统文件选择器（不再弹旧字体许可对话框）。
   - 导入成功后显示通用「导入字体（已导入）」，真实 family 只写日志；已导入项提供「更换字体文件…」次级入口，可重新走 SAF picker 换文件。
   - 清理旧字体名的注释文案。
4. `app/src/test/java/com/leo/bookself/services/ReaderFontCatalogTest.kt`
   - 覆盖：目录不含旧固定项、通用导入入口存在、宋体/圆体为真实选项、圆体资源与许可文件存在、圆体 name 表核对、旧偏好 normalize 与 plan 回退、缺资源诚实回退。
5. `app/src/main/assets/fonts/ChillRoundGothic-Regular.ttf`（新增，12,700,044 bytes）
6. `app/src/main/assets/fonts/ChillRoundGothic-OFL.txt`（新增，OFL 1.1 许可原文）

## 圆体来源与许可证证据

- 上游仓库：<https://github.com/Warren2060/ChillRoundGothic>
- 发布版本：`v3.750`（最新 release，tag 对应提交 `728e7b3`）
- 下载文件：`ttf/ChillRoundGothic_Regular.ttf`
  `https://raw.githubusercontent.com/Warren2060/ChillRoundGothic/main/ttf/ChillRoundGothic_Regular.ttf`
- 许可文件：`License.txt`（仓库根目录，OFL 1.1），已复制为 `ChillRoundGothic-OFL.txt`。
- SHA-256（TTF）：
  `b73776f591bae1b64a949ff9b527614919bfff7c6987367e68e57ad0af6468cc`
- 字体自身 name / OS-2 表核对（fontTools 读取）：
  - name ID 1（Family）：`Chill Round Gothic`（Windows en-US）
  - name ID 16（Typographic Family）：`寒蝉圆黑体` / `寒蟬圓黑體` / `Chill Round Gothic`
  - name ID 13（License Description）：`This Font Software is licensed under the SIL Open Font License, Version 1.1...`
  - name ID 14（License URL）：`http://scripts.sil.org/OFL`
  - `OS/2.fsType = 0`（可嵌入），字形数 27,319
- 许可文件首行：`Copyright 2023 The ChillRoundGothic Project Authors`，正文为 SIL Open Font License Version 1.1。
- 结论：许可清晰（SIL OFL 1.1），允许随应用内置分发；许可原文随 APK 一并放入 assets。

## APK 体积变化（debug，clean 构建口径）

- 改造前（base `c7eec5e`，`git archive` 隔离副本 clean `assembleDebug`）：35,714,610 bytes
- 改造后（HEAD `c8b457b`，同一 clean 口径）：42,912,272 bytes
- clean 增量：**+7,197,662 bytes（约 +6.86 MiB，+20.15%）**
- 其中圆体 TTF 原始 12,700,044 bytes，在 APK 内压缩后 7,195,322 bytes；另加许可文本 4,355 bytes。
- 口径说明：worktree 里增量构建的 `app-debug.apk` 为 44,174,181 bytes，含 3 处打包死区（ttf 前 631,968、
  classes4.dex 前 325,702、classes7.dex 前 303,190，合计 1,260,860 bytes）。早期报告引用的
  `+8,459,571 bytes（+8.07 MiB，+23.7%）` 是「增量产物对增量产物」的差值，已作废；
  发布/体积评估一律以 clean 增量 **+7,197,662 bytes** 为准。

## 测试与构建

命令：

```bash
cd /Users/leo/Desktop/.bookself-wt/android-fonts
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain
```

结果：`BUILD SUCCESSFUL`。
解析 `app/build/test-results/testDebugUnitTest/*.xml`：689 tests，0 failures，0 errors，1 skipped（既有跳过用例）；`ReaderFontCatalogTest` 19 tests，0 failures（新增导入项通用命名、加载兜底、缓存键、旧文件映射用例）。

## 兼容性与遗留风险

- 旧偏好：`normalizeId("cangerJinkai04") -> "imported"`；无导入文件时 `planReaderFont` 返回 `system` + `unavailableReason`，界面显示回退原因，不崩溃。
- 旧导入文件：`imported.ttf` 不存在时回退读取 `filesDir/fonts/tsanger-jinkai04.ttf`。
- 圆体为完整 27,319 字形 TTF，clean APK 增加 +7,197,662 bytes（约 6.9 MiB，+20.15%）；首次选用圆体时 `Typeface.createFromAsset` 解析 12 MB 文件，低端机可能有短暂卡顿（未在真机量化）。
- 未做模拟器/真机 UI 验收（任务验收范围仅单测 + assembleDebug）；字体面板布局沿用原有两行 6 项，新增导入项未在设备上截图确认。
- 苹方仍为系统无衬线降级（本次需求未要求改动）。

## 2026-12-11 审查修复（P1/P2）

- **P1-2 通用命名**：`ReaderFonts.importedDisplayLabel` 统一导入项的主界面标签；旧 `tsanger-jinkai04.ttf`
  也固定显示「导入字体（已导入）」，真实 family 只进 `Log.i("BookselfFonts", …)`。
- **P1-1 更换入口**：已导入的导入项新增「更换字体文件…」次级入口，重新走 SAF picker；单击仍是选中，首次导入流程不变，picker 启动失败有 toast。
- **P2-3 加载兜底**：`createFromAsset` / `createFromFile` 包 `runCatching`，失败回退系统字体并写 `unavailableReason`，不再崩阅读页。
- **P2-4 缓存键**：`readerFontLoadCacheKey` 纳入 requestedId / effectiveId / source / fallback 原因，回退说明不会被显式 system 缓存吞掉。
- **P2-7**：`CangerJinkai04Id` 标注 `@Deprecated`，旧别名解析保留。
- 体积口径见上节 clean 增量 +7,197,662 bytes（+20.15%）。
