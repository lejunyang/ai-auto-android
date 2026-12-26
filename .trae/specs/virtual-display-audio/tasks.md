# 虚拟屏声音转发任务

功能用途：P11 的实施步骤与验收勾选；负责人批准 spec.md 的决定前不开始 T0。

## T0 批准与探针

- [x] 负责人选定采集路线（推荐 C 为主、B 为备）并确认录音授权设计：2026-12-25 都按推荐，并要求先写完代码后验证。
- [x] displayd 探针方法与 `aactl display audio-probe`（只报电平，不留存）。device-fixture 提示音页与禁止采集变体未做，见 spec.md「实现与草案的差异」。
  与正式转发合在提交 31623b6。
- [x] 在模拟器上跑探针（[验收清单](../../../docs/dd-remote-acceptance.md)第 8 步），两条路线都可用，默认路线不变，见 `progress.md`。
- [ ] 在手机上跑探针，并确认 `--virtual-audio` 时扬声器不出声。

## T1 实现（负责人要求不等探针结果，与 T0 一起完成）

- [x] displayd：`display.audio`、能力位、Opus 编码、通知、自动停止；JVM 单测。范围 `android/displayd/`。
- [x] Go：`vdisplay` 音频流客户端、assist `--audio`、编码号 4 的 Opus 帧与 `audio` 消息、查看页开关与解码；MCP 不暴露的测试。
  范围 `internal/vdisplay/`、`internal/assist/`、`internal/cli/`。
- [x] 文档：`docs/assist.md`、`android/displayd/README.md`、改进方案 P11 状态、验收清单加一步。
- [x] `make test`、`make comments` 本地通过；displayd 对 Android 15 框架 jar（Robolectric android-all）编译通过、AudioRulesTest/ProtocolTest 本地跑通；Gradle 构建与 lint 看 CI。

## T2 设备验收

- [x] 模拟器：spec.md「设备验收」第 1-5 步（对应验收清单第 8 步），结果与设备指纹写入 `progress.md`。
