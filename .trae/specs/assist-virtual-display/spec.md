# assist 查看与操作 helper 虚拟屏规格

## 目标

`aactl assist --device SERIAL --display N` 在浏览器里实时查看并人工操作 displayd 拥有的虚拟屏 N。改进方案见 [P1](../../../docs/dd-remote-improvement-plan.md)。

## 契约与边界

- `--display` 默认 0，即现有主屏行为，参数与输出不变。N>0 时启动先经 `display.list` 确认 N 属于 helper，否则按 `DISPLAY_NOT_FOUND` 失败，不回退主屏。
- 虚拟屏画面来自 `display.capture` PNG，转 JPEG 后复用现有管线；`screenrecord` 无法录 helper 屏，`--codecs` 未显式给出时只提供 `jpeg`，显式包含 `h264` 时报 INVALID_ARGUMENT。
- 输入通过 `input -d N`，合成规则与主屏一致。监控每 2 秒重新列出 helper 屏：屏消失时暂停画面和输入并提示，尺寸变化时广播 `screen`。
- 公告与 `ready` 的 `device` 增加 `displayId`（主屏为 0）。线协议其余部分保持 v1。

## 验收

假 ADB 与假 helper 覆盖参数校验、编码限制、所有权校验、取帧来源和带 `-d N` 的输入。授权设备或模拟器上验证真实虚拟屏的查看、点按和退出清理；没有设备证据前不得勾选设备验收项。
