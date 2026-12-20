# 虚拟屏声音转发任务

功能用途：P11 的实施步骤与验收勾选；负责人批准 spec.md 的决定前不开始 T0。

## T0 批准与探针

- [ ] 负责人选定采集路线（推荐 C 为主、B 为备）并确认录音授权设计。
- [ ] displayd 探针方法与 `aactl display audio-probe`（只报电平，不留存）；device-fixture test-only 提示音页与禁止采集变体。
  提交 `feat(displayd): probe audio capture routes`。
- [ ] 负责人在模拟器与手机上跑探针，结果写入本目录 `progress.md`；按结果最终定路线，必要时修改 spec.md 后再进 T1。

## T1 实现（建议拆 3 个提交）

- [ ] displayd：`display.audio`、能力位、Opus 编码、通知、自动停止；JVM 单测。范围 `android/displayd/`。
- [ ] Go：`vdisplay` 音频流客户端、assist `--audio`、`aad-audio/1`、查看页开关与解码；MCP 不暴露的测试。
  范围 `internal/vdisplay/`、`internal/assist/`、`internal/cli/`。
- [ ] 文档：`docs/assist.md`、`android/displayd/README.md`、改进方案 P11 状态、验收清单加一步。
- [ ] `make test`、`make comments` 本地通过；Android 编译、单测与 lint 看 CI。

## T2 设备验收

- [ ] spec.md「设备验收」第 1-5 步，结果与设备指纹写入 `progress.md`。
