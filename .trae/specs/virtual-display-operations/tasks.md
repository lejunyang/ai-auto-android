# 虚拟屏滚动、手势、判据与视觉动作任务

功能用途：记录 virtual-display-operations 的实施步骤与验收勾选。

## T1 实现

- [x] adb：按显示取尺寸、`motionevent` 与深链带显示编号、窗口列表判据、空屏语义。范围 `internal/adb/`。
- [x] service、CLI、MCP：显示目标路由、返回前归属复核、schema 与错误码。范围 `internal/service/`、`internal/cli/`、`internal/mcpserver/`。
- [x] 视觉候选与原子视觉动作按显示取证、执行、复核。范围 `internal/visual/`、`internal/service/visual_display.go`。
- [x] 单测覆盖目标丢失、尺寸读不到、空屏、关屏、遮挡、旋转、`null` 编号与窗口重编号。
- [x] 文档：`docs/virtual-display.md`、`docs/protocol.md`、`docs/architecture.md`、路线图、两份 Skill 命令参考。

## T2 设备验收

- [x] spec.md「设备验收」第 1-4 步（API 35 模拟器），见 `progress.md`。
- [x] API 33 与 34 模拟器、横屏虚拟屏（1280×720），见 `progress.md`。
- [ ] 真机。
