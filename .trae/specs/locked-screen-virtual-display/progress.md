# 锁屏后虚拟屏继续运行进展

功能用途：按时间追加记录 locked-screen-virtual-display 的设备证据，不改写历史条目。

## 2026-12-26 API 35 模拟器验收

设备：Android Emulator，API 35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，
主屏 320×640/160dpi，en-US，只读启动；虚拟屏 720×1280/240dpi。App、helper 与 `aactl` 均从本分支构建。

使用一次性模拟器和测试 PIN。

- `display start --virtual-camera` 后 `display create --allow-when-locked` 成功，`whenLocked` 为 `allow`，通知可见。
- 锁定后该屏的截图、点按与推流都正常，画面是应用内容；普通屏返回 `DEVICE_LOCKED`。
- 解锁约 1.7 秒后该屏自动关闭，通知改为已关闭。
- MCP 建屏带 `whenLocked` 被参数校验拒绝。

未验证：真机。这条路线依赖系统允许 shell 创建始终解锁的虚拟设备，各厂商可能不同。

## 2026-12-26 API 34 模拟器补充

设备：`google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`，一次性临时 AVD。

创建、锁定后截图、点按与推流、普通屏返回 `DEVICE_LOCKED`、解锁约 0.8 秒后自动关闭、通知更新都通过。API 33 建不了
所需的伴生设备关联，不适用。
