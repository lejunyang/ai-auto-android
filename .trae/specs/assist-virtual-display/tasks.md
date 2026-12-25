# assist 查看与操作 helper 虚拟屏任务

## T1 后端

- [x] 解析 `--display`，限制虚拟屏编码，启动时核对 helper 所有权。
- [x] 抽象画面来源：主屏沿用 `screencap`/`screenrecord`，虚拟屏用 `display.capture`；输入客户端带显示目标。
- [x] 监控循环按显示探测尺寸和存在性。
- [x] 单测覆盖参数、所有权失败、取帧来源与 `input -d N`。

允许修改 `internal/assist/`、`internal/cli/assist.go` 与本规格。失败时整体回滚本分支提交，主屏路径不受影响。建议提交 `feat(assist): view and control helper virtual displays`。

## T2 文档

- [x] `docs/assist.md`、`docs/virtual-display.md` 写明 `--display` 用法与限制。

## T2b 跟手注入

- [x] displayd 增加 `input.motion` 与 `motionInjection` 能力位，纯逻辑单测覆盖动作、坐标与手势顺序。
- [x] Go `vdisplay.Motion` 会话保留 forward，按下前复核 helper 身份；单测覆盖握手次数、能力缺失与所有权。
- [x] assist 虚拟屏模式跟手转发、移动合并、取消补发与失败收尾；单测用假会话覆盖。

本地无 Android SDK：displayd 源码对 Robolectric 提供的 Android 15 框架 jar 用 javac 编译通过，纯逻辑单测用 JUnit 直接跑通；
Gradle 构建与 Android lint 只能靠 CI。

## T2d 多指

- [x] displayd `input.motion` 可选 `pointerId`，按 DOWN/POINTER_DOWN/MOVE/POINTER_UP/UP 注入全部手指坐标，`multiTouch` 能力位；纯逻辑单测。
- [x] assist `touch` 消息转发第二根手指，主手指先抬起时先抬起第二根，取消随整个手势；查看页触屏双指；单测用假会话覆盖。

## T2c helper 推流

- [x] displayd 增加 `display.stream` 与 `h264Stream` 能力位，`VideoTee` 同时喂取帧与编码器；码率校验单测。
- [x] Go `vdisplay.Stream` 读流头、请求关键帧、关闭时移除 forward；assist 虚拟屏按能力启用 H.264，旧 helper 退回 JPEG。

## T3 设备验收

- [x] 模拟器或授权设备：`display start`、`display create`、`assist --display N` 查看、点按、退出清理。
- [x] 同上，`--codecs h264` 时浏览器画面流畅且超过 3 分钟不中断，期间截图仍可用，退出后 helper 不残留编码器。
- [ ] 同上，触屏浏览器双指捏合时设备上的地图或图片跟着缩放，松开后没有悬空手指。
- [x] 同上，拖动时设备上实时跟手；中途切换持有者或断开后，虚拟屏上没有悬空按压。

证据见 `progress.md`。双指缩放只用协议消息验证了注入，没有在触屏浏览器和可缩放页面上试过，所以保留未勾选。

单测只覆盖参数、所有权与取帧来源；`input -d N` 复用 `adb.Client.WithDisplay` 的既有动作测试，assist 内未单独模拟 ADB 调用。
