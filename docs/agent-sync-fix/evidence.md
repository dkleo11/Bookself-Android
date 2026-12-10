# Android 同步 P0-1 / P1-1 / P1-2 修复实测证据

设备：emulator-5554（AVD `bookself35`，sdk_gphone64_arm64），只复用、未 kill/重启模拟器。
服务器：`smb://192.168.31.153/personal_folder/Books`（本机挂载 `/Volumes/personal_folder/Books`）。
APK：`app/build/outputs/apk/debug/app-debug.apk`（`adb install -r`，保留应用数据）。

## P0-1「pull 后开书不得回写旧进度」

测试书：`你一生的故事`（id `a76bb...` 无关；bookKey `4bf4b8192eb2a58aa4725391`，`/Books/你一生的故事.epub`）。
通过 `run-as` 把本机 baseline 置为远端值、mirror 保留旧进度，模拟「pullRecords 只推进了
baseline、mirror 未更新」，然后从搜索页打开该书（详情页「重新阅读」）。

第一轮（行为修复后的安装包，07:31Z）：

```
BEFORE  NAS  records/4bf4b8192eb2a58aa4725391.json  mtime=Dec 10 15:31:17 2026
        progress=0.90 page=900 updatedAt=2026-12-10T07:31:07Z deviceName=other-device-ios
BEFORE  app mirror  progress=0.01461038961038961 page=9 updatedAt=2026-12-09T03:47:42Z
        app baseline progress=0.90 page=900 updatedAt=2026-12-10T07:31:07Z
AFTER   NAS  records/4bf4b8192eb2a58aa4725391.json  mtime=Dec 10 15:31:17 2026（未变）
        progress=0.90 page=900 updatedAt=2026-12-10T07:31:07Z（未变）
AFTER   app mirror  progress=0.90 page=900 updatedAt=2026-12-10T07:31:07Z（已写成远端值）
```

第二轮（07:36 安装包，含同一修法，同时覆盖 P1-1 的 mirror 扫描）：

```
BEFORE  NAS  progress=0.95 page=950 updatedAt=2026-12-10T07:36:04Z，mtime=15:36:05
        app mirror progress=0.90 page=900 updatedAt=2026-12-10T07:31:07Z
        app baseline progress=0.95 page=950 updatedAt=2026-12-10T07:36:04Z
AFTER   app 启动后被动 pushAllPending（存在 mirror-only 差异、无 pending）：
        NAS mtime=Dec 10 15:36:05 2026，progress=0.95 page=950 updatedAt=07:36:04Z（完全未变）
        mirror=0.95 page=950 updatedAt=07:36:04Z（已收敛为远端值）
AFTER   打开该书（重新阅读）后：
        NAS 依旧 mtime=15:36:05 / progress=0.95 / updatedAt=07:36:04Z（未回写）
        mirror=0.95
```

第三轮（最终 APK，07:48Z）：

```
BEFORE  NAS  progress=0.97 page=970 updatedAt=2026-12-10T07:48:49Z，mtime=15:48:49
        app mirror progress=0.01461038961038961 page=9 updatedAt=2026-12-09T03:47:42Z
        app baseline progress=0.97 page=970 updatedAt=2026-12-10T07:48:49Z
AFTER   启动（被动 pushAllPending）：NAS mtime=15:48:49 / 0.97 / 07:48:49Z（未变），
        mirror=0.97 page=970 updatedAt=07:48:49Z
AFTER   打开该书（重新阅读）后：NAS mtime=15:48:49 / 0.97 / 07:48:49Z（未变），mirror=0.97
```

结论：旧 mirror 既没有被 prepareOnOpen 推回 NAS，也没有被 pushAllPending 推回；
NAS 的 mtime 与 updatedAt 均保持原值，只有本机 mirror 跟上远端。

测试结束后已把 `你一生的故事` 的远端 record、baseline、mirror 全部恢复为原始
（progress=0.01461038961038961 / page=9 / updatedAt=2026-12-09T03:47:42Z）。

## P1-1「退出/后台 flush 绕过防抖 + 远端落盘」

测试书：`加缪作品精装版：局外人`（bookKey `ea1febdd723b9e3b8fbc2ee4`）。
进入阅读器后从 218 页滑到 219 页，**立即**（0.25s 内）按返回键退出；从按键时刻起
每 100ms 轮询 NAS record：

```
before  NAS mtime=Dec 10 14:43:08 2026
        progress=0.5813333333333334 page=218 updatedAt=2026-12-10T06:43:07Z
after   NAS mtime=Dec 10 15:33:39 2026
        progress=0.584 page=219 updatedAt=2026-12-10T07:33:37Z
按键时刻 15:33:37.94（本地），约 1.0s 后观察到 NAS 变化（含一次 SMB 往返）
本机 mirror/base 均为 progress=0.584 page=219 updatedAt=07:33:37Z
pending/ 目录为空（没有退化成 pending）
```

若 flush 未打断 1.2s 防抖，最早也要 1.2s 后才开始 SMB，再加一次往返；实测 1.0s 内
完成，说明 flush 已绕过防抖。退出时的 mirror 先落盘、再由长期 scope 写远端，本次
在进程未被杀的前提下完成了远端确认。

## P1-2「reading-plan.json 原子写 + .bak 读取回退」

1. 退出阅读触发计划同步（15:33:39）：

```
reading-plan.json      mtime=Dec 10 15:33:39 2026  size=784
reading-plan.json.bak  mtime=Dec 10 14:04:24 2026（未重写 → rename 路径成功，未走 .bak 覆盖回退）
目录内无 *.tmp-* 残留
JSON 内容有效：dailyGoalMinutes=45，goalUpdatedAt=2026-12-10T06:27:02Z（未被改动）
2026-12-10 days: 12fc...=539.8119560480118, b3ec...(本机)=47753.0（每设备 max 合并）
```

2. 人为把远端 `reading-plan.json` 截成 90 字节半份 JSON（15:41:28），force-stop 后
重启应用（启动被动同步立即跑计划同步）：

```
BEFORE mtime=Dec 10 15:41:28 2026 size=90  内容='{\n "version": 1,\n "dailyGoalMinutes": 45,...'（截断）
AFTER  mtime=Dec 10 15:41:31 2026 size=784 内容为有效 JSON
       dailyGoalMinutes=45，goalUpdatedAt=2026-12-10T06:27:02Z（保留）
       2026-12-10 days: 539.8119560480118 + 47753.0（未丢 peer/本机数据）
       无 *.tmp-* 残留
```

说明：半份 JSON 被 `decodeReadingPlan` 判为不可用 → `loadReadingPlan` 回退 `.bak` 并与
本机计划合并（LWW 目标 / 每日每设备 max）→ 临时文件 + rename 写回完整文件。
