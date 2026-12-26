# 虚拟摄像头视频输入任务

功能用途：记录 virtual-camera-video 的实施步骤与验收勾选。

## T1 实现

- [x] helper：解码、时间安排、双位图轮换、暂停、替换与清理；JVM 单测。范围 `android/displayd/`。
- [x] Go：预算检查、快照传输、能力位、状态字段、CLI；单测。范围 `internal/vdisplay/`、`internal/adb/`、`internal/service/`、`internal/cli/`。
- [x] 文档与 Skill 命令参考。

## T2 设备验收

- [x] spec.md「设备验收」第 1-3 步的解码与出流部分（API 35 模拟器，直接驱动 helper 的真实类），见 `progress.md`。
- [ ] 第 4 步：真机上由应用经系统虚拟摄像头读回；第 3 步中应用侧的关闭与重开一并在此验证。
