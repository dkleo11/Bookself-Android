# Bookself 曾经的注意事项（iOS 口述 + 修复记录归纳）

来源：`BUGFIX_REPORT_MAIN.md`、`BUGFIX_REPORT_FEATURES.md`、`BUGFIX_REPORT_READER.md`、`docs/IMPORT_AND_RECORDS.md`、`docs/APPLE_BOOKS_UI.md`，以及两端实机/模拟器验证踩过的坑。

## 数据与书架

- `library.json` 的 `Date` 是 **timeIntervalSinceReferenceDate 数字**（2001 起秒），不是 ISO 字符串。手写/迁移成 ISO 会让整库解码失败 → 旧库被归档、书架被重播种。
- 解析失败必须把坏库改名归档 `library.json.broken-<时间>`，不能静默清空。
- `refreshRemoteLibrary` 必须**合并**：本机书保留，只替换服务器组。早期整表替换会清掉本机书。
- 服务器返回 0 本且文件夹与上次成功路径不同 → 保留旧书架 + 提示；不能写空 `library.json`。
- 运行时不再播种样书（正式版起新装为空书架）；`bookself.samplesSeeded` 键已废弃。旧设备上已播种的书仍在 `library.json` 里，阅读器对无文件的历史样书保留示例文本回退 + 提示。
- 排序比较器必须有 `id` 兜底；同时间戳的书否则会自己重排。
- `progress` 可能 NaN/±inf：显示前先夹到 0…1，`Int(NaN)` 会崩。
- 「标记已读完」要存 `progressBeforeFinish` 快照；取消时恢复，不能写死 0.99。

## 阅读记录（跨设备核心）

- 记录写 `<图书文件夹>/.bookself/records/<bookKey>.json`；`bookKey` 只由相对路径 SHA256 前 24 hex 决定（不能用 Swift Hasher，它每进程加盐）。
- 日期 ISO-8601 **无小数秒**；两端编码格式必须一致，否则对方解不出。
- 写入前先 load→merge→save：另一台设备刚写过（`updatedAt` 更新）时不能整条丢弃；书签/笔记/标注按 id 并集，同 id 取更晚。
- 本机书用 `Documents/Records/<bookID>.json`，纯本地、断网可读；服务器书即使已下载到本机，记录仍写服务器（用户明确要求）。
- 记录写入要**串行队列**（按 bookKey）：书签、进度、标注三个入口并发 load→save 会互相覆盖。
- 服务器写失败不能 `try?` 吞掉：日志 + `bookself.reader.syncFailed.<bookID>`，下次打开该书提示「上次进度未同步」。
- 删除记录=空文件墓碑；读取空文件视为无记录。
- 服务器未配置但打开服务器书：退回本机记录，并提示「服务器未配置，阅读记录暂存在本机」。

## 阅读器

- 分页测量必须和显示用同一套字体/字号/行距/字距，否则分页边界与屏幕对不上，最后一行被页脚裁掉（iOS 用 TextKit 容器；Android 用 StaticLayout + 同 TextPaint）。
- 双页跨页：左页永远偶数；总页数奇数时右栏留白，绝不把同一页画两遍；左翻起点要归一化。
- 正文高度 = 版心高度减去页眉/页脚预留（iOS 单页 top 84 / bottom 112；双页每栏再减 70），TextView 不能画到进度条上。
- 快速连续翻页/关闭：所有延时收尾闭包要带令牌；`onDisappear` 时先按待落定方向结算，再写页号。
- 点击分区保持 1/6：左 1/6 上一页、右 1/6 下一页、中间切工具栏；选区活跃时轻点不翻页。
- 阅读器亮度改的是系统屏幕亮度：进书采样基准，退出还原；只在用户真的拖滑块时采样。
- 分区菜单收起后要回调「交互结束」，否则父视图一直以为选区活跃，滑动翻页永久失效。
- 笔记保存前先收键盘（中文输入法 marked text 未上屏会存进半截词）。
- 页码/记录是「分页口径」的页号，分页重算前先存 pending target，算完再落。
- 高亮/笔记/书签 locator：**跨排版格式 `ep:<章节 key>:<章内 UTF-16 偏移>:<长度>:<片段>`**（章节 key = spine 归一化路径，两端解析器同口径；片段折空白截 32~48 单元用于校验纠偏）。旧 `page:<0 基页号>:<start>:<length>`（高亮/笔记）与 `page:<1 基页号>`（书签）必须继续解析/渲染，恢复失败回退页码/进度。两端纯逻辑实现与测试：iOS `ReaderLocator.swift` + `ReaderLogicVerify/run.sh`，Android `model/ReaderLocator.kt` + `ReaderSession` 的 `pageForRecordLocator/pageStartLocator/selectionLocator`。
- 未下载的服务器书必须整页提示下载，不能用示例正文冒充；历史本机样书可回退示例文本，但要提示。

## 导入

- 本机 id = `SHA256("local|<原文件名>|<字节数>")` 前 16 字节；重复导入同文件=更新原条目，不新增。
- 复制进 `Books/<id 前 12 位>-<清洗后的原名>`，避免重名覆盖；文件名去掉 `/\:`。
- EPUB 封面优先级：`properties=cover-image` → `<meta name=cover>` → 文件名含 cover 的图片；PDF 用首页渲染。
- `BookCache.store` 换扩展名会留孤儿文件；影响仅多占缓存。

## 界面

- 全局：iPhone 32dp / iPad 40dp 边距；大标题 34 Bold；区块标题 22 Bold；右上圆钮 48；封面比例 1.38、圆角 6；网格间距 24。
- 不做液态玻璃（用户明确否决）；Android 用 M3，但不改 iOS 的尺寸与层级。
- 不放死入口：无功能的麦克风、「编辑」「新增藏书…」、多出来的 chevron 都不放；有 chevron 就必须能进下一层。
- 错误就地显示（书库 banner/空态、设置页状态行、详情页按钮下方），不要全局 toast。
- 书库手机 2 列；平板按宽度 2–6 列（目标封面 157/167.5dp）。

## 构建环境（这台 Mac 特有）

- 本机 `csrutil status = disabled` 且 `boot-args` 含 `amfi_get_out_of_my_way=1`：**所有 arm64 JDK 在 `CodeHeap::allocate` 直接 SIGBUS**（OpenJDK JDK-8326663，Won't Fix）。
- 必须用 x86_64 JDK 21：`/Users/leo/Library/Java/JavaVirtualMachines/_j21x64/jdk-21.0.13.1+2/Contents/Home`（已写入 `~/.android-java-home-x64`）。
- smbj 与 PDFBox-Android 各自带 BouncyCastle（1.75 jdk18on / 1.72 jdk15to18）→ 必须排除 PDFBox 的 `org.bouncycastle`，否则 `checkDebugDuplicateClasses` 失败。
- 模拟器用 arm64 镜像 + `-gpu host` 开窗口；AVD 名 `bookself35`（Pixel 6 / Android 15）。
