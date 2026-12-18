# assist 查看与操作 helper 虚拟屏任务

## T1 后端

- [x] 解析 `--display`，限制虚拟屏编码，启动时核对 helper 所有权。
- [x] 抽象画面来源：主屏沿用 `screencap`/`screenrecord`，虚拟屏用 `display.capture`；输入客户端带显示目标。
- [x] 监控循环按显示探测尺寸和存在性。
- [x] 单测覆盖参数、所有权失败、取帧来源与 `input -d N`。

允许修改 `internal/assist/`、`internal/cli/assist.go` 与本规格。失败时整体回滚本分支提交，主屏路径不受影响。建议提交 `feat(assist): view and control helper virtual displays`。

## T2 文档

- [x] `docs/assist.md`、`docs/virtual-display.md` 写明 `--display` 用法与限制。

## T3 设备验收

- [ ] 模拟器或授权设备：`display start`、`display create`、`assist --display N` 查看、点按、退出清理。

单测只覆盖参数、所有权与取帧来源；`input -d N` 复用 `adb.Client.WithDisplay` 的既有动作测试，assist 内未单独模拟 ADB 调用。
