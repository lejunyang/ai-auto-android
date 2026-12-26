# 浏览器查看与人工操作 Android 设备

`aactl assist` 从明确指定的设备读取实时画面，在浏览器里按当前屏幕像素传回人的点击、滑动、按键和文字。画面和输入走 ADB，无需安装 Android App 或开启无障碍。即使设备读不出 UI 层级，仍可用画面和坐标操作。

```bash
aactl assist --device SERIAL
aactl assist --device SERIAL --view-only --codecs jpeg --until-stdin-closes
aactl assist --device SERIAL --display 2   # 查看并操作 helper 拥有的虚拟屏 2
```

`--display N`（N>0）查看 [displayd](virtual-display.md) 拥有的虚拟屏：先 `aactl display start` 和 `display create`。
画面来源取决于 helper：声明 `h264Stream` 时 H.264 来自 displayd 的 `display.stream`（同一连接一直推流，没有
180 秒分段，关键帧请求直接让编码器出 IDR，`--bit-rate` 须在 500k 到 20M 之间），JPEG 来自 `display.capture`；
旧 helper 没有该能力时只提供 JPEG，显式 `--codecs h264` 报 INVALID_ARGUMENT，未指定时自动只用 JPEG。输入以 `input -d N`
发往该屏。会话每 2 秒经 `display.list` 核对该屏仍归 helper 所有，屏被关闭时暂停画面和输入，不回退主屏。
公告和 `ready` 的 `device.displayId` 标明来源，主屏为 0。

helper 声明 `motionInjection` 时，虚拟屏的触摸改为跟手：按下、移动、抬起经 displayd 的 `input.motion` 实时转发，
设备上能看到拖动过程；排队中尚未执行的移动只保留最新位置。持有者切换、`release`、观看者断开或换屏时补发取消，
不留悬空手指；按下或移动失败时放弃这次手势的剩余事件并补发取消。抬起后的回执仍按 tap/longpress/swipe 分类，多带
`live:true`。旧 helper 没有该能力时打印一行提示，退回“松手后用 `input -d N` 合成”。滚轮、按键和文字不变。
`device.liveTouch` 标明当前是哪种方式；主屏和 `--view-only` 始终为 false。helper 另声明 `multiTouch` 时
`device.multiTouch` 为 true，触屏浏览器上主手指按着时的第二根手指也实时转发，可以捏合缩放。

虚拟屏上输入中文等非 ASCII 文字需要先 `aactl bridge open` 建立 App Bridge 会话，且 App 无障碍服务已开启、
目标应用在白名单内。启动时 Bridge 声明 `text.insert` 则 `device.unicodeText` 为 true：非 ASCII 文字经
Bridge 插入该屏焦点输入框的光标处（有选中则替换选中），ASCII 仍走 `input -d N`。回执多带 `mode`：`insert`
表示光标处插入，`replace` 表示读不到原文（密码框、显示提示文字）而整框替换。不读写剪贴板。没有会话或能力时
打印一行提示，非 ASCII 照旧回 `error`。

本机使用时打开首行公告里的 `url`。宿主转发给浏览器时，从同一行取顶层 `websocket` 和 `token`，转发查看页及 WebSocket，并通过宿主自己的授权控制访问。查看页使用相对 WebSocket 地址，可部署到带路径前缀的 HTTPS 代理后。

`--codecs` 限定查看者通过 `hello` 能协商到的编码。即使指定 `--codecs h264`，尚未发送 `hello` 的查看者也使用 JPEG。H.264 失效时，会话启用 JPEG，并通知当前 H.264 查看者切换。

## 虚拟屏声音（--audio）

```bash
aactl assist --device SERIAL --display N --audio
```

`--audio` 把虚拟屏 N 上应用的声音转发到浏览器，只能和 `--display N`（N>0）同用；主屏声音从不采集。helper 没有声音能力时
assist 直接报错退出，不会静默忽略这个参数。MCP 没有任何声音入口，AI 打不开它。

- 查看页右上角有“声音关/声音开”开关，默认关，只有点开的查看者才收到声音（只读查看者也可以听）。没人打开声音时不采集；
  最后一个打开声音的查看者关掉或离开 30 秒后停止采集。
- 采集期间手机通知栏显示“电脑正在接收虚拟屏 N 的声音”（英文），停止后改为已停止。声音只实时转发，不写文件，
  不进录制回放与失败产物。
- 屏用 `display create --virtual-audio` 建在虚拟设备上时走虚拟设备音频：只采该屏应用，手机不出声；需要 Android 14 或以上，helper 以
  `--virtual-camera` 启动。其它屏按该屏应用的 uid 采集，手机照常出声，该屏换了应用时自动重连。
  应用声明不允许被采集时由系统排除。
- 浏览器用 WebCodecs 的 `AudioDecoder` 解 Opus，需要 HTTPS 或 localhost；不支持时开关置灰。声音与画面不做精确同步。
- 两条采集路线已在模拟器上验证，真机还没有；换设备时先用 `aactl display audio-probe --device SERIAL --display N` 看哪条可用，
  见[验收清单](dd-remote-acceptance.md)第 8 步。

## 安全与使用限制

- 只监听回环地址，查看页和 WebSocket 都要求随机 token。把带 token 的 URL 当成会话凭据，避免写入日志或公开链接。
- 输入由浏览器里的人发起，属于人工操作。此通道没有 MCP 入口，也不计作 Agent 动作。`--view-only` 禁止所有查看者发送可执行输入。
- Android 的 `FLAG_SECURE` 窗口在画面里会是黑色。受保护内容仍由系统屏蔽。
- 文字只支持直连 ADB 的 ASCII 白名单；虚拟屏上的中文等非 ASCII 文字见上文 `unicodeText`。触摸在抬起时合成一次动作，拖动不会实时跟手。云真机每条输入通常耗时约 0.3–1 秒，长按和滑动还要等待手势执行完成。
- 设备的 `screenrecord` 不可用时通过 PNG 截屏转 JPEG。网络 ADB 上 JPEG 常见约 2 帧/秒，帧率受 PNG 大小和链路影响，静止画面不重复发送。默认 `--fps 5`、`--quality 70`、`--max-size 1280`、`--bit-rate 4M`、`--max-viewers 8`。
- 键盘中断、结束信号或 `--until-stdin-closes` 会触发清理。主机被强制终止或 ADB 断开时，可达性会限制设备端清理，录像本身设有 180 秒上限。

## 线协议 v1

### 1. 启动约定

```
aactl assist --device SERIAL [--display N] [--listen 127.0.0.1:0] [--view-only] [--max-viewers N]
             [--codecs h264,jpeg] [--max-size PX] [--bit-rate BPS] [--quality 1..100]
             [--fps N] [--until-stdin-closes]
```

- 进程起来、设备核对通过、端口监听好之后，往**标准输出打印恰好一行 JSON**（之后标准输出
  不再打印任何东西，诊断走标准错误）：

  ```json
  {"url":"http://127.0.0.1:41873/?token=TOKEN","websocket":"ws://127.0.0.1:41873/ws?token=TOKEN","token":"TOKEN","source":"android","view_only":false,"codecs":["h264","jpeg"],"device":{"serial":"SERIAL","model":"…","displayId":0,"liveTouch":false,"unicodeText":false,"multiTouch":false,"width":1812,"height":2176,"rotation":0}}
  ```

  `websocket` 和 `token` 必须在最外层（宿主只读这两个）。这一行**不是** aactl 平时的
  `{schemaVersion, requestId, ok, data}` 信封。启动失败时不打印这一行：按 aactl 现有的
  错误信封写标准输出并以非零码退出。
- `TOKEN`：至少 128 位随机数的十六进制。
- 只监听回环地址；`--listen` 给了非回环地址直接报 INVALID_ARGUMENT。
- 进程一直运行到：收到 SIGINT / SIGTERM（Windows 上是 Ctrl-C / 被结束）、设备掉线或
  身份变化、`--until-stdin-closes` 且标准输入关闭。退出前结束它起的所有 adb 子进程，
  不留孤儿，不执行 `adb kill-server`。设备掉线时退出码非零，标准错误说明原因。

### 2. HTTP

| 请求 | 结果 |
| --- | --- |
| `GET /?token=TOKEN[&lang=zh\|en]` | 查看页（单个自包含 HTML，内嵌进二进制） |
| `GET /ws?token=TOKEN` | 升级为 WebSocket |
| 其它路径、其它方法、token 不对或缺失 | 401 / 404 / 405，无正文细节 |

token 用常数时间比较。响应带 `Cache-Control: no-store`、`Referrer-Policy: no-referrer`、
`X-Content-Type-Options: nosniff`。查看页会被宿主放在路径前缀下（`/remote/<id>/`）并经
https 转发，所以页面里**一律用相对地址**连 WebSocket：

```js
new WebSocket(new URL(`ws?token=${encodeURIComponent(token)}`, location.href.replace(/^http/, 'ws')))
```

### 3. WebSocket：服务端 → 查看页

文本帧是 JSON 控制消息，二进制帧是画面。

#### 3.1 文本

- 连接后第一条：
  ```json
  {"type":"ready","source":"android","os":"android","view_only":false,
   "frames":{"header":"aad-frame/1","codec":"jpeg","codecs":["h264","jpeg"]},
   "mode":{"codec":"jpeg"},
   "device":{"serial":"…","model":"…","displayId":0,"liveTouch":false,"unicodeText":false,"multiTouch":false,"width":1812,"height":2176,"rotation":0}}
  ```
  `frames.codecs` 是这次启动提供的编码；`mode.codec` 是没收到 hello 时用的（jpeg）。
  `device.width/height` 是设备当前方向下的**屏幕像素**（点击坐标用它换算）。
- `{"type":"mode","mode":{"codec":"h264"}}`：对每个 hello 的回答。
- `{"type":"stream","codec":"h264","webcodecs":"avc1.640028","width":906,"height":1088}`：
  每一段视频流第一帧之前发；一段新的流总是从关键帧开始。`webcodecs` 由 SPS 的
  profile_idc、constraint 标志、level_idc 三个字节拼出。
- `{"type":"screen","width":2176,"height":1812,"rotation":1}`：设备屏幕尺寸或方向变了
  （旋转、折叠屏开合）。之后的坐标换算用新尺寸。
- `{"type":"control","you":true,"holder":true,"viewers":2}`：每个查看者连上、收到 `ready`
  之后立刻收到一条；之后谁在操作变了、查看者人数变了时发给每个人。
  `you`：这个查看者的输入会被执行；`holder`：现在有人持有操作权。
- `{"type":"error","message":"…"}`：给人看的一句话（不能执行的输入、设备问题）。
- `{"type":"input","ok":true,"action":"tap","x":640,"y":1210}`：一次输入执行完的回执，
  坐标是实际发给设备的屏幕像素（`action`：tap / longpress / swipe / key / text；swipe 带
  `x2,y2,durationMs`，longpress 带 `durationMs`，key 带 `key`）。失败时 `ok:false` 加 `message`。

#### 3.2 二进制：`aad-frame/1`

每条消息一帧：24 字节大端头 + 负载。

| 偏移 | 类型 | 含义 |
| --- | --- | --- |
| 0 | u8 | 版本，1 |
| 1 | u8 | 编码：1 = jpeg（一整张图），3 = h264（Annex B，一个访问单元） |
| 2 | u8 | 标志：bit0 = 关键帧（可独立解码；jpeg 恒为 1） |
| 3 | u8 | 保留 0 |
| 4 | u32 | 画面宽（像素，编码后的尺寸，可能小于设备屏幕） |
| 8 | u32 | 画面高 |
| 12 | u16 | 头长度（24）；读的一方按它跳过头，以后可以加字段 |
| 14 | u16 | 保留 0 |
| 16 | u64 | 时间戳，从这段流开始算的毫秒 |

h264 关键帧的负载是 SPS + PPS + IDR（都带起始码），其它帧是一个非 IDR 访问单元。
画面不变时不发任何帧。读的一方遇到不认识的编码就跳过。

编码号 4 是 Opus 声音（只在 `device.audio` 为 true 且查看者发过 `{"type":"audio","on":true}` 后出现）：宽高为 0，
第 2 字节为 1 表示这是编码器配置（OpusHead，用作 `AudioDecoder` 的 `description`），时间戳是 helper 给的毫秒。
声音状态用文本消息 `{"type":"audio","state":"connecting"|"on"|"stopped"|"unavailable", ...}` 通知：`on` 带 `route`、
`codec:"opus"`、`sampleRate`、`channels`；`stopped` 带 `reason`（`idle`、`appsChanged`、`locked`、`displayGone`、`captureFailed`）；
`unavailable` 带 `message`，服务端 10 秒后重试。

### 4. WebSocket：查看页 → 服务端（都是文本 JSON）

不涉及操作的两条（宿主对只读查看者只放行这两条，字段不能多）：

- `{"type":"hello","accept":["h264","jpeg"]}`：按偏好列出能画的编码；服务端取第一个它也
  提供的，回 `mode`。之后再发一次 hello 可以切换。都不提供时回 `error` 并保持原模式。
- `{"type":"keyframe"}`：解码出错后要一个能独立解码的帧。
- `{"type":"audio","on":true|false}`：打开或关掉声音，只读查看者也可以发；会话没开 `--audio` 时回 `error`。

操作权：

- `{"type":"take"}`：拿走操作权。`{"type":"release"}`：放下还按着的东西（见下）。
- 第一个连上的查看者自动持有操作权；持有者断开后，操作权空着，下一条 `take` 或下一个
  发输入的人拿到。`--view-only` 时所有输入都不执行，`control.you` 恒为 false。

输入（只有持有操作权的查看者的会执行；其他人的回 `error`）。坐标 `x`、`y` 是
**0..1 的比例**，相对当前画面（= 设备当前方向的屏幕），服务端乘以设备屏幕宽高并四舍五入
成屏幕像素，夹在 `[0, 宽-1]`、`[0, 高-1]` 里：

- `{"type":"mouse","action":"down","x":0.35,"y":0.56}`、`"move"`、`"up"`：一次触摸。
  服务端在 `up` 时把整次触摸变成一个动作：
  - 位移不超过屏幕短边的 1.5%，按住不到 500 毫秒 → 在按下的位置点一下（tap）；
  - 位移同上，按住 500 毫秒以上 → 长按，时长取实际按住的时间（上限 5000 毫秒）；
  - 其它 → 从按下点滑到抬起点，时长取实际时间，夹在 80..3000 毫秒。
  没有 `down` 的 `move` / `up` 忽略；`button` 等其它字段忽略。
- `{"type":"touch","action":"down","x":0.6,"y":0.5}`、`"move"`、`"up"`：跟手模式下的第二根手指，只在
  `device.multiTouch` 为 true 且主手指（`mouse`）按着时有效，用于捏合等双指手势。主手指先抬起时服务端先抬起第二根；
  释放、换持有者或断开时整个手势一起取消。没有多指能力时回 `error`。
- `{"type":"mouse","action":"wheel","x":0.5,"y":0.5,"dx":0,"dy":120}`：滚轮，换成一次
  以该点为起点的短滑动（`dy > 0` 是内容向下滚，手指向上滑）。连续滚轮合并，不要每个事件
  起一条 adb 命令。
- `{"type":"tap","x":640,"y":1210}`：按**屏幕像素**点一下（查看页的坐标输入框用）。
- `{"type":"key","action":"down","key":"Back"}`：`key` 取值：`Back` `Home` `AppSwitch`
  `Power` `VolumeUp` `VolumeDown` `Enter` `Backspace` `Delete` `Tab` `Escape`（当 Back）
  `ArrowUp` `ArrowDown` `ArrowLeft` `ArrowRight`。只在 `down` 时执行，`up` 忽略。不在
  表里的回 `error`。
- `{"type":"text","text":"abc 123"}`：输入一段文字。只接受 aactl 现有 `action text` 接受
  的那些 ASCII 字符（字母、数字、空格和 `@._+-,:/`）；别的字符回 `error`，说明直连 ADB
  输不了。

输入串行执行：上一条没执行完时新来的排队，队列最多 16 条，满了丢弃最新的并回 `error`。
`release` 清空该查看者还没执行的排队输入和未完成的触摸；它**不放弃操作权**。

### 5. 画面从哪来（后端实现约束，查看页不用管）

- h264：`adb -s SERIAL exec-out screenrecord --output-format=h264 …`，只在有 h264 查看者
  时运行。
- jpeg：循环 `adb exec-out screencap -p`，解 PNG、缩小、编成 JPEG，只在有 jpeg 查看者时
  运行，画面没变就不发。
- 没有任何查看者时不抓屏。

## 后续协议项

为 `screen` 增加屏幕代号，坐标输入回传所依据画面的代号。服务端可据此拒绝折叠或旋转前画面产生的迟到点击，留待后续协议版本。
