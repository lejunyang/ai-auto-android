# 虚拟屏声音转发规格

功能用途：记录改进方案 P11 的采集路线、录音授权设计、推荐与待负责人决定的问题；批准前不写实现代码。

## 现状

- `aactl assist --display N` 已能在浏览器里看（JPEG 或 displayd `display.stream` 的 H.264）和操作虚拟屏，但没有声音。
  虚拟屏上的应用出声时，声音从手机扬声器放出来。
- assist 是人工操作通道，没有 MCP 入口；displayd 以 shell 身份运行，不申请权限，连接只接受 uid 0 与 2000。
- 仓库里唯一的录音权限是 App 语音输入用的 `RECORD_AUDIO`，与本项无关。
- [替代方案评估](../../../docs/alternatives.md) 与 [下一阶段任务](../../../docs/next-phase-tasks.md) 都要求音频默认关闭、开启时有提示。

## 目标

1. 操作员在电脑前用 assist 操作虚拟屏时，能在浏览器里听到该屏上应用的声音。
2. 只采集该虚拟屏上应用的声音，不采集主屏应用、通话或麦克风。
3. 没有系统授权弹窗的路线下，由 aaa 自己补足「谁能开、手机上看得到、不留存」三件事。

## 采集路线

| 路线 | 做法 | 范围 | 手机还出声吗 | 依赖与风险 |
| --- | --- | --- | --- | --- |
| A 整机混音（REMOTE_SUBMIX） | displayd 以 shell 身份录系统输出（scrcpy 默认 `output` 的做法） | 整台手机的声音，含主屏 | 不出声，整机静音 | API 30+；会录到主屏用户在用的应用，静掉通知音；不建议 |
| B 按应用采集 | displayd 以 shell 身份建播放采集，只匹配该屏上应用的 uid（scrcpy `playback` 的做法） | 该屏应用，但同一应用若也在主屏出声也会被录到 | 照常出声（可选静音需另行验证） | API 33+；具体系统接口与对「禁止被采集」应用的处理要在 T0 核实 |
| C 虚拟设备音频 | 用 VirtualDeviceManager 的虚拟音频设备绑定这块虚拟屏，该屏应用的声音改送给 displayd | 该屏应用 | 不出声 | 系统 API，需要伴生设备关联（与 P10、虚拟摄像头相同，helper 须以 `--virtual-camera` 启动）；各 API 与 OEM 是否放行未测 |
| D App 屏幕录制授权 | App 申请 MediaProjection，用户每次在系统弹窗同意后按 uid 采集 | 同 B | 照常出声 | 要装 App；每次开都要人在手机上点同意；与 displayd 无关，画面和声音来自两个进程 |

## 推荐

C 为主、B 为备，A 不做，D 留作更严格的备选。

- C 最贴合「虚拟屏的声音」：范围就是这块屏，手机不出声，正适合主屏有人用、虚拟屏在后台挂机的场景；
  伴生设备关联已为 P10 和虚拟摄像头建好，可复用。
- C 不放行时退回 B：仍然只录该屏应用，但手机照常出声。
- A 会录到主屏用户的声音并让整机静音，越过了「不打扰主屏」的前提。
- D 有系统级同意弹窗，但每次都要人在手机上操作，和 assist 远程操作的用途冲突；如果负责人认为没有系统弹窗就不能录，选 D。

哪条路在哪些设备上可行只能实测，所以先做 T0 探针，再定实现。

## 录音授权设计（适用于 B、C）

shell 路线没有系统弹窗，aaa 自己承担以下约束：

1. **只有操作员能开**：唯一入口是 `aactl assist --display N --audio`。MCP 没有任何音频工具或参数，AI 打不开；
   `display.audio` 只在 displayd 本地 socket 上，沿用 uid 0/2000 校验。
2. **默认关闭，只给虚拟屏**：不带 `--audio` 不采集；`--display 0` 或不带 `--display` 时 `--audio` 报 `INVALID_ARGUMENT`，
   主屏声音永不采集。
3. **手机上看得到**：开始采集时 displayd 用 `cmd notification post` 发常驻通知「电脑正在接收虚拟屏 N 的声音」，
   停止时替换为已停止（与 P10 相同手法，通知可被划掉，划掉不影响采集结束后的替换）。
4. **浏览器默认静音**：查看页显示声音开关，默认关，只有人点开才解码播放；`--view-only` 查看者同样默认关。
5. **不留存**：只经 WebSocket 实时转发，不写文件，不进录制回放与失败产物，日志只记开始、停止和字节数。
6. **尊重应用的禁止采集设置**：应用声明不允许被采集时不录它；某条路线做不到这一点就不用那条路线（T0 用测试应用验证）。
7. **自动停止**：屏被关闭、assist 退出、最后一个打开声音的查看者断开 30 秒后、凭据锁定时停止。
   P10 `whenLocked:"allow"` 的屏与取帧规则一致：锁屏时取帧允许，声音也允许。

## 待负责人决定

1. 采集路线：推荐 C 为主、B 为备；或改选 D（每次手机上点同意）。
2. 上面的授权设计是否足够，特别是「没有系统弹窗、靠 CLI 开关加手机通知」这一点。推荐接受。

## 负责人决定（2026-12-25）

负责人批准按推荐做：路线 C 为主、B 为备，A 不做；接受「没有系统弹窗、靠 CLI 开关加手机通知」的授权设计。
负责人要求先把探针和正式转发都写完，设备验证由负责人之后自己做，所以 T0 探针结果出来前没有停下。

## 实现与草案的差异

- 虚拟设备音频必须建在同一个虚拟设备上的屏，普通 DisplayManager 屏用不了。所以新增 `display create --virtual-audio`
  （displayd `audio:"virtualDevice"`），把屏建在不改锁状态的虚拟设备上；可与 `--allow-when-locked` 同用。
  其它屏走 B。缺省路线由屏决定，不再是“C 优先、失败退 B”：显式指定或缺省选中的路线不可用都直接报错，不会换路。
- 能力位改成三个布尔：`audioStream`、`virtualAudio`、`playbackCapture`，可用与否以探针为准。
- 浏览器侧没有单独的 `aad-audio/1` 消息名：Opus 帧沿用 assist 的 24 字节二进制帧头，编码号 4；状态用 `{"type":"audio","state":...}` 文本消息。
- 声音包加了类型字节：`[u8 类型][u32 长度][u64 微秒][负载]`，类型 1 配置、2 音频、3 结束（负载为原因），
  这样 helper 能告诉电脑为什么停（例如该屏应用变了需要重建 uid 规则）。assist 在 `appsChanged` 时 0.5 秒后重连，
  其它原因 5 秒后重试，打开失败 10 秒后重试。
- B 的系统接口按 AudioPolicy + AudioMix（`RULE_MATCH_UID`、`ROUTE_FLAG_LOOP_BACK_RENDER`、不开特权采集）实现；
  uid 来自 `ActivityTaskManager.getAllRootTaskInfosOnDisplay` 的组件包名。C 按 `VirtualDevice.createVirtualAudioDevice`
  + `startAudioCapture` 实现。两者都只编译过、没有在设备上运行过。
- 探针 `seconds` 限 1..3（两条路线串行，要在 displayd 单连接 10 秒期限内完成），没有单独的 `route` 参数，两条都试。
- device-fixture 的提示音页和“禁止被采集”变体没有做：验收改用设备上任意会出声的应用；“尊重禁止采集”这一条
  目前只靠不开特权采集保证，需要有声明禁止采集的应用时再补验收。

## 契约草案（按推荐）

- displayd `hello.capabilities.audioStream`：值为可用路线 `"virtualDevice"`（C）或 `"playbackCapture"`（B），都不可用时缺省。
- 新方法 `display.audio`，参数 `displayId:int`，可选 `route:"virtualDevice"|"playbackCapture"`；与 `display.stream` 一样是长连接，
  回一行流头 `{displayId, codec:"opus", sampleRate:48000, channels:2, route}` 后持续写 `[u32 长度][u64 微秒时间戳][Opus 包]`，
  客户端关闭连接即停止。每屏同时只允许一路，计入 4 个并发连接预算。camera 屏不支持。
- 编码用 MediaCodec Opus（48kHz 双声道，96kbps）；没有 Opus 编码器时回 `UNSUPPORTED_API`，不改用别的编码。
- assist：`--audio` 只在 `--display N`（N>0）且 helper 声明 `audioStream` 时生效，否则启动即报错退出，不静默忽略。
  公告和 `ready` 的 `device.audio` 为 true；WebSocket 新增二进制消息 `aad-audio/1`，查看者发 `{"type":"audio","on":true}` 后才收到。
  浏览器用 WebCodecs `AudioDecoder` 解码；不支持时开关置灰并提示。
- 声音与画面不做精确同步，目标延迟 300ms 以内。

## 与现有代码的关系

- 复用 `display.stream` 的长连接与流头写法、P10 的伴生设备关联与通知写法、assist 的 WebSocket 与查看者管理。
- 不改 H.264 与 JPEG 路径，不改协议版本号，只加能力位。
- 不动 App，不碰 App 的 `RECORD_AUDIO`。

## 不用设备能测的

- displayd JVM 单测：路线选择（C 优先、B 次之、显式 `route` 不可用时报错）、主屏与 camera 屏拒绝、每屏一路、
  帧打包格式、自动停止条件（关屏、锁定、空闲超时）的状态机。
- Go 单测：`--audio` 参数组合校验、MCP schema 不含音频字段（有测试锁住）、assist 只给打开声音的查看者发 `aad-audio/1`、
  最后一个查看者断开后 30 秒停止、流头解析与畸形帧拒绝。
- 查看页：音频帧解析的 Node 单测（若现有查看页测试框架支持），默认静音。

## 设备验收

T0 探针（批准后先做，不留存声音）：`aactl display audio-probe --device SERIAL --display N --seconds 3`
依次尝试 C、B，只输出每条路线是否可用、峰值电平、错误码。需要 device-fixture 增加一个 test-only 播放提示音的页面，
以及一个声明禁止被采集的变体。

1. 模拟器 API 34、35 与负责人的手机各跑一次 T0：记录每条路线结果和设备指纹；人在手机旁确认 C 时扬声器是否静音、B 时是否照常出声。
2. 禁止被采集的 fixture 在虚拟屏播放：探针电平为零，或该路线判为不合格。
3. 主屏同时播放声音：C、B 都录不到主屏声音（仅虚拟屏有提示音时电平非零）。
4. `assist --display N --audio`：浏览器点开声音后能听到；手机通知出现；关屏、退出 assist、锁定后声音停止且通知改为已停止。
5. 不带 `--audio`、`--display 0 --audio`、MCP 调用：分别确认不采集、报错、没有入口。

## 回滚

能力位缺省即整体关闭；assist 不带 `--audio` 时行为与现在完全相同。实现集中在 displayd 新类、assist 一个参数与一种消息。
