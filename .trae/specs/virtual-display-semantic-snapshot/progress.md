# 虚拟屏语义快照进展

功能用途：按时间追加记录 virtual-display-semantic-snapshot 的设备证据，不改写历史条目。

## 2026-12-26 API 35 模拟器验收

设备：Android Emulator，API 35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，
主屏 320×640/160dpi，en-US，只读启动；虚拟屏 720×1280/240dpi。App、helper 与 `aactl` 均从本分支构建。

验收中发现并修复一个问题：点按后 9 秒内语义快照一直返回旧文字，主屏与虚拟屏都有，动作前的旧 `s1-` 代号因此被放行。
原因是无障碍服务读到本进程的节点缓存，而服务只订阅了部分事件，缓存不会及时失效。修复是每次取窗口前清空缓存
（API 33 起用 `clearCache`，之前重新设置 `serviceInfo`），见提交 `af1e168`。

修复后，用本分支的 App：

- 点按 400ms 后第一次读取就是新内容：isolated 与 steal、亮屏与主屏息屏四种组合各 5 次，20/20。
- 点按前的旧代号返回 `OBSERVATION_STALE`，设备上没有点按；界面不变时同一代号可以执行。
- 30 个文字节点的文字与 bounds 和层级快照一致。
- **isolated 屏在主屏息屏时可以读到语义快照**，而同一时刻层级快照返回 `WINDOWS_UNAVAILABLE`。
- 设 PIN 锁定后返回 `PERMISSION_DENIED`，解锁后恢复；关闭无障碍服务后返回 `CAPABILITY_UNAVAILABLE`，没有返回主屏内容；
  不在允许列表里的应用返回 `PERMISSION_DENIED`。
- MCP 按屏读取结果相同，与 `targetPackage` 同用被拒绝。

已知现象：新建屏后立即读取，偶尔短暂返回“没有可见窗口”，重试即可。另有程序同时执行 `uiautomator dump` 时，
系统会暂停无障碍服务，快照会提示服务不可用，等 dump 结束后恢复。

## 2026-12-26 API 33 与 34 模拟器补充

设备：API 33 `google/sdk_gphone64_x86_64/emu64x:13/TE1A.240213.009/12342917:userdebug/dev-keys`；
API 34 `google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`；
主屏均为 320×640/160dpi，一次性临时 AVD。

- 两个版本的四种组合各 5 次，首次读取都是新内容，共 40/40；点按前的旧代号都返回 `OBSERVATION_STALE`。
- API 30 `google/sdk_gphone_x86_64/generic_x86_64_arm64:11/RSR1.240422.006/12134477:userdebug/dev-keys` 没有虚拟屏能力，只测主屏 Bridge 快照：
  连续点按 10 次，首次读取 10/10 为新内容，说明重新设置 `serviceInfo` 的旧系统路径有效；每次读取约 0.1 秒，App 无崩溃。
