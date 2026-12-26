# 参考 DD-Remote 的改进方案

基线：main `1416827`（2026-12-12）。参照对象：[DD-Remote](https://github.com/ybblab/DD-Remote) v0.3.2（Apache-2.0）。
本文是方案与排期，不是验收结论；每一项实施时按 AGENTS.md 另建 change spec，验收证据写进对应 spec。

## 两边差在哪

aaa 的虚拟屏由电脑端 `aactl display start` 经 ADB 以 shell 身份拉起 displayd，画面只有按需 PNG（`display.capture`），
输入每次走一条 `adb shell input -d N`，`aactl assist` 只看主屏。DD-Remote 是手机自己拿到 shell 身份
（无线调试自配对、Shizuku、Root、网络 ADB），在进程内硬件编码推流、用 `InputManager` 注入多点触控，并带远程输入法。

aaa 的强项（MCP 与 Skills、语义选择器、录制回放、视觉候选、虚拟摄像头、模拟器验收）DD-Remote 没有。
方向是把 DD-Remote 的引擎能力并进 aaa 的风险门和类型化工具，而不是把 aaa 改成远程桌面。

## 优先级

| 顺序 | 事项 | 价值 | 难度 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- |
| P1 | `aactl assist --display N`：浏览器实时查看并操作 helper 虚拟屏 | 高 | 低 | 现有 displayd | 已完成，API 33 至 35 模拟器验收通过，缺真机，见 [spec](../.trae/specs/assist-virtual-display/spec.md) |
| P2 | 按下/移动/抬起分开注入（跟手拖动、多指） | 高 | 中 | P1；displayd 增加注入方法 | 单指与双指跟手已完成，模拟器验收通过；缺触屏浏览器双指缩放与真机 |
| P3 | displayd 输出 H.264 流（MediaCodec 接 VirtualDisplay Surface） | 高 | 中 | P1 | 已完成，API 35 模拟器 240 秒推流验收通过，缺真机 |
| P4 | 虚拟屏中文输入（远程 IME 或 UiAutomation 写焦点输入框），收口 N60.10 | 高 | 中 | displayd | 按批准方案（Bridge 光标处拼接插入）已完成，模拟器验收通过，缺真机，见[规格](../.trae/specs/virtual-display-text-input/spec.md) |
| P5 | 截图与层级快照加 generation id，动作绑定观察 | 高 | 低 | 无 | 层级代号与动作核对已完成（CLI/MCP），截图不带代号，模拟器验收通过，缺真机 |
| P6 | 手机端自启 displayd（先试 Shizuku，再评估无线调试自配对） | 很高 | 高 | N35 | Shizuku 路线已完成并在 API 33 至 35 模拟器上用测试服务端验收，缺真机上的真实 Shizuku；无线调试自配对未开始，见[规格](../.trae/specs/shizuku-helper-host/spec.md) |
| P7 | 虚拟屏语义快照 | 高 | 中 | App Bridge | 按批准方案（Bridge 按显示快照、锁定时拒绝）已完成，模拟器验收通过，主屏息屏时可读 isolated 屏，缺真机，见[规格](../.trae/specs/virtual-display-semantic-snapshot/spec.md) |
| P8 | App 白名单、主屏泄漏检查、AppOps 敏感权限提醒 | 中 | 中 | P6 | 未开始 |
| P9 | LICENSE、NOTICE，拆分 README | 中 | 低 | 需要项目所有者选择许可证 | 已完成：所有者选 Apache-2.0；未借用 DD-Remote 代码，暂不需要 NOTICE；README 拆出开发与虚拟屏状态 |
| P10 | 锁屏挂机（VDM `ALWAYS_UNLOCKED`） | 中 | 中 | N59 安全决策，默认关闭 | 按批准方案（每屏显式开启、仅 CLI、默认关闭）已完成，API 34 与 35 模拟器验收通过，缺真机，见[规格](../.trae/specs/locked-screen-virtual-display/spec.md) |
| P11 | 虚拟屏声音转发 | 低 | 中 | 录音授权设计；虚拟设备音频需伴生设备关联 | 按批准方案（虚拟设备音频与按应用采集两条路线、仅 CLI 开启、手机通知）已完成，模拟器上两条路线都可用（虚拟设备音频需 API 34+），缺真机，见[规格](../.trae/specs/virtual-display-audio/spec.md) |

## 各项要点

### P1 assist 支持虚拟屏

- `--display N`（N>0）只接受 helper 拥有的屏；启动和每 2 秒探测都经 `display.list` 核对，屏被关闭就暂停输入并提示，不回退主屏。
- 画面用 `display.capture` 的 PNG 转 JPEG，复用现有去重、限帧和背压；`screenrecord` 不能录 helper 屏，所以虚拟屏只协商 `jpeg`。
- 输入复用 `input -d N`，规则与主屏相同（抬起时合成 tap/longpress/swipe）。
- 公告和 `ready` 的 `device` 增加 `displayId`，宿主据此区分主屏和虚拟屏会话。

### P2 实时注入

- displayd 增加 `input.motion`（down/move/up/cancel，带 displayId、pointerId、坐标、时间），在进程内用 `InputManager.injectInputEvent` 并设置 displayId。
- assist 在 holder 的 `mouse down/move/up` 直接转发，move 按 16ms 合并；断开或 `release` 时补发 cancel，防止按键卡住。
- 主屏仍走 `input`，保持现状。
- 实现说明：协议保持 v2，用 `hello.capabilities.motionInjection` 声明；每屏只跟一根手指，没有 pointerId 与时间字段，
  时间由 helper 用自己的单调时钟取。移动在服务端按“队尾未执行的移动直接改坐标”合并，浏览器端仍约 33ms 节流。
  旧 helper 没有能力位时 assist 自动退回松手合成。

### P3 H.264 流

- displayd 给虚拟屏挂一个 MediaCodec 输入 Surface（参考 DD-Remote `SurfaceTee` 同时喂 ImageReader 与编码器），输出 Annex B 访问单元。
- 复用 assist 现有 `aad-frame/1`、SPS 解析和关键帧请求；没有 180 秒上限。
- 新增 helper 协议方法需要升级 displayd 协议版本，并在 `hello.capabilities` 中声明。
- 实现说明：协议仍为 v2，改用 `hello.capabilities.h264Stream` 声明，旧客户端不受影响。`display.stream` 回一行流头后
  在同一连接上持续写 Annex B，客户端写 `k` 请求关键帧、关闭连接结束推流。推流期间 `VideoTee` 用 GL 把画面同时绘制到
  ImageReader 与编码器，`display.capture` 照常可用；结束后虚拟屏 Surface 换回 ImageReader。每屏同时只允许一路推流，
  camera 屏不支持。凭据锁或安全窗口出现时推流在 1 秒内停止。

### P4 中文输入

- 首选 UiAutomation 在 shell 进程内对指定显示的焦点节点 `ACTION_SET_TEXT`；备选是自带 IME 并设置显示的 IME 策略。
- isolated 屏没有输入法，UiAutomation 路线不依赖 IME，优先验证。

### P5 界面代号

- 实现说明：只给层级快照加代号。截图像素随时钟、动画变化，按像素算代号几乎每次都不同，绑定没有意义；需要绑定截图时，
  同时取一次层级并用它的代号。代号只看节点的类、id、文字、描述、位置与选中状态，忽略焦点与 `com.android.systemui`。
- 动作带 `expectGeneration` 时在服务层多做一次同屏 dump 比对，不同返回 `OBSERVATION_STALE` 且不执行；CLI 与 MCP 共用这一处。

### P6 手机端自启

- Shizuku 能直接以 shell 身份 `app_process` 启动现有 displayd，改动集中在 App 侧，先做。
- 无线调试自配对要引入 ADB 配对协议（TLS + SPAKE2）和 libadb/BoringSSL，体量大，P6 第二阶段再评估。

## 借鉴代码的许可证要求

DD-Remote 是 Apache-2.0。复制其代码时保留原文件 `SPDX-FileCopyrightText` 版权行，在改动文件注明修改，
随分发物附 Apache-2.0 全文，并新建 aaa 自己的 `NOTICE` 带上对应声明（DD-Remote 的 NOTICE 还列出 Jiumi、Droidance、Shizuku 的来源）。
拷入的英文注释文件要补中文用途注释才能通过 `make comments`。aaa 自身的 LICENSE 由项目所有者决定，本方案不替其选择。
以上是对许可条款的一般理解，不是法律意见。
