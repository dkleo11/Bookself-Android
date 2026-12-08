# 应用图标切换（Android）

与 iOS `docs/APP_ICON_SWITCH.md` 对齐：设置页提供六款图标，**棕色是系统默认**，
其余五款可选——原蓝色、黑底棕色、黑底蓝色、棕底棕色、蓝底蓝色。选中会真的换桌面图标
（`activity-alias`），重启保留。

Android 不能运行时改 `android:icon`，所以 `MainActivity` 不带 LAUNCHER intent-filter，
桌面入口由 activity-alias 提供，任意时刻只启用一个：

| 选项 | alias | 图标 | 说明 |
|---|---|---|---|
| 棕色（默认） | `.IconDefault`（清单 enabled=true） | `@mipmap/ic_launcher_brown` | **沿用旧「默认」组件身份**，已安装桌面入口不失效，图标从旧主图换成棕色 |
| 蓝色 | `.IconBlue`（false） | `@mipmap/ic_launcher_blue` | 沿用旧蓝色组件，升级保留已选蓝 |
| 黑底棕色 | `.Icon01BlackBgBrown`（false） | `@mipmap/ic_launcher_01_black_bg_brown` | renders `01_black_bg_brown.png` |
| 黑底蓝色 | `.Icon02BlackBgBlue`（false） | `@mipmap/ic_launcher_02_black_bg_blue` | renders `02_black_bg_blue.png` |
| 棕底棕色 | `.Icon03BrownBgBrown`（false） | `@mipmap/ic_launcher_03_brown_bg_brown` | renders `03_brown_bg_brown.png` |
| 蓝底蓝色 | `.Icon04BlueBgBlue`（false） | `@mipmap/ic_launcher_04_blue_bg_blue` | renders `04_blue_bg_blue.png` |
| —（不显示） | `.IconBrown`（false） | `@mipmap/ic_launcher_brown` | 仅旧版棕色选择的迁移垫片；`reconcile()` 启用 `.IconDefault` 后立刻禁用它 |

`application android:icon` 也指向 `@mipmap/ic_launcher_brown`。旧的 `@mipmap/ic_launcher`
（深蓝底 + 橙色书）与 `ic_launcher_preview_default` 已删除，仓库里只剩六款的资源。
`am start -n com.leo.bookself/.MainActivity` 仍可显式启动（MainActivity 仍 exported）。

## 文件

| 路径 | 作用 |
|---|---|
| `app/src/main/AndroidManifest.xml` | `application` 图标 = 棕色；6 个选项 alias + `.IconBrown` 迁移垫片；MainActivity 去掉 LAUNCHER filter |
| `services/AppIconController.kt` | 六项选项目录 + 纯逻辑 `AppIconPlanner` + `reconcile()` / `select()`；旧偏好值 `brown` → 棕色 |
| `ui/components/AppIconPicker.kt` | 设置页分区（预览、选中环、进度、失败提示），渲染六项 |
| `BookselfApp.kt` | 启动时 `reconcile()`：0 个入口补回棕色、旧 `.IconBrown` 迁移、多个收敛成一个 |
| `SettingsScreen.kt` | 插入一行 `AppIconSection(cardColor = cardColor)` |
| `res/mipmap-anydpi-v26/ic_launcher_{blue,brown}.xml` | 白底原图的自适应图标（纯白背景 + 前景 alpha） |
| `res/mipmap-anydpi-v26/ic_launcher_{01..04}.xml` | 四张 renders 的自适应图标（原图前景 + 边缘扩展背景） |
| `res/mipmap-*/ic_launcher_{blue,brown}_foreground.png` | 白底原图 108dp 前景，5 个密度 |
| `res/mipmap-*/ic_launcher_{01..04}_{foreground,background}.png` | renders 的 108dp 前景 / 背景，5 个密度 |
| `res/mipmap-xxxhdpi/ic_launcher_*.png` | 六款非自适应回退（432px） |
| `res/drawable-nodpi/ic_launcher_preview_{blue,brown,01..04}.png` | 设置页预览（72dp 可见区），6 张 |
| `tools/generate_launcher_icons.py` | 生成白底两款 + renders 四款；四款 id 用源文件名 |
| `app/src/test/.../AppIconPlannerTest.kt` | 9 项纯逻辑测试：目录、迁移、步骤顺序、单入口收敛 |

## 升级 / 新装行为

- **新装**：清单只启用 `.IconDefault`，图标 = 棕色；设置页六项，棕色选中。
- **旧版默认用户**：`.IconDefault` 组件身份不变，覆盖安装后图标直接变棕色，桌面入口不重建。
- **旧版棕色用户**（`.IconBrown` 启用、`.IconDefault` 被禁）：首次启动 `reconcile()` 先启用
  `.IconDefault`（棕色，同一图标），再禁用 `.IconBrown`；偏好值 `brown` 归一为 `""`。
- **旧版蓝色用户**：`.IconBlue` 仍启用，`currentId()` 判定蓝色优先，升级后保持蓝色。
- 切换顺序始终「先启用目标、再禁用其余」，避免启动器把 App 判成已卸载；用 `DONT_KILL_APP`。

## 图像处理（实测数字）

白底两款沿用原流程：前景层把白底转 alpha，背景纯白；合成回原图最大误差 1/255、
平均 0.07（蓝）/ 0.06（棕）。

四张 renders 是满幅不透明底色，改为：
- 前景层 = 原图按安全区缩放后贴在透明 108dp 画布中央；
- 背景层 = 源图边框主色的纯色满幅（只作蒙版外/视差兜底，不重复书本）；
- 系统只显示中间 72dp，原图方块始终大于可见圆，所以可见区完全落在原图上，
  底色/构图不改色；背景层不会在可见区重复出现书本。

实测：整图缩放 81.1dp（01）/ 80.0dp（02）/ 75.4dp（03）/ 73.0dp（04），
原图方块半宽 162.5 / 160.0 / 151.0 / 146.0px（可见半径 144px）；
内容包围盒最远角 32.1 / 32.5 / 31.9 / 31.5dp，均在 66dp 安全圆（半径 33dp）内；
前景 alpha 0..255，背景全部不透明。

## 验证

```bash
export JAVA_HOME=$(cat ~/.android-java-home-x64)
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew :app:testDebugUnitTest --tests 'com.leo.bookself.AppIconPlannerTest' --rerun-tasks
./gradlew :app:assembleDebug
python3 tools/generate_launcher_icons.py
```

已验（本轮）：
- `AppIconPlannerTest` **9 tests / 0 failures / 0 errors**（XML 计数）：六款顺序与中文名、
  `.IconDefault` 仍是棕色组件、四款 renders 的 alias 唯一、`.IconBrown` 不在选项里、
  旧偏好 `brown` 归一为棕色、旧棕色用户迁移后只剩 `.IconDefault`、六款切换过程中入口数始终 ≥ 1。
- `:app:compileDebugKotlin` / `:app:assembleDebug` 成功；APK 清单 7 个 alias，默认只启用
  `.IconDefault`（棕色），其余 6 个 disabled；`application` 图标 = `ic_launcher_brown`。
- APK 资源表只有六款的 `mipmap/ic_launcher_*`（蓝/棕 + 四张 renders，各带 foreground /
  background / 432px 回退），无 `ic_launcher_preview_default`、`ic_launcher_foreground.xml`、
  `ic_launcher_background`。
- APK 内 6 张预览齐全；四张 renders 的预览与原底色/构图一致（01/02 黑底、03 棕底、04 蓝底，
  原蓝/棕仍是白底），无裁切或接缝。

待验（模拟器/真机，需协调后执行）：六款逐一选择后桌面图标真的变、alias 解析到新入口、
杀进程从桌面重开、重启后保留、切回棕色；覆盖安装旧版（默认 / 棕色 / 蓝色三种状态）后
图标与选中态正确；清数据后 `reconcile()` 回到棕色；以及从「最近任务」冷启动（见下）。

## 已知风险

切换时会禁用「旧图标」那个 alias。如果当前任务正是从该 alias 启动、且进程之后被杀，
理论上从「最近任务」冷启动可能解析不到已禁用的组件。旧棕色用户第一次启动迁移时也可能
命中这条路径，装机验收要专门点一次；若复现，改为「下一个进程启动时再禁用旧 alias」或
切换后重建任务。
