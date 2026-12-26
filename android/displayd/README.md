# displayd 设备端契约（协议 v2）

`displayd` 是以 shell uid 经 `app_process` 运行的独立辅助进程。APK 只作
`CLASSPATH`，不安装；无 Activity、权限声明或运行时第三方依赖。仅管理自己创建的
虚拟屏，没有主屏操作、任意命令、调用方指定标志或反射入口。

## 构建、启动与退出

Windows PowerShell，在仓库根目录沿用 Makefile 的工具链入口：

```powershell
osdk exec -t java -t android-platforms -t android-build-tools -t android-platform-tools -- ./android/gradlew.bat -p android --no-daemon :displayd:assembleDebug
adb -s emulator-5554 push android/displayd/build/outputs/apk/debug/displayd-debug.apk /data/local/tmp/aactl-displayd.apk
adb -s emulator-5554 shell 'CLASSPATH=/data/local/tmp/aactl-displayd.apk nohup app_process / --nice-name=aactl-displayd dev.aiauto.displayd.Main </dev/null >/data/local/tmp/aactl-displayd.log 2>&1 &'
adb -s emulator-5554 forward tcp:0 localabstract:aactl-displayd-v1
```

固定套接字名为 `aactl-displayd-v1`。`LocalServerSocket(String)` 仅监听
`localabstract`；不监听 TCP。电脑端 TCP 仅是调用方主动建立的 adb forward。
每个连接的第一步是 `getPeerCredentials()`，只接受 uid `0` 与 `2000`，其他对端
直接断开，不解析请求。进程自身也仅允许 shell/root 启动；默认无参数。
摄像头模式仅接受操作员固定入口的 `--virtual-camera-association ID USER_ID`，不开放其它配置。

`nohup`、重定向标准输入输出和进程入口的 `setsid()` 使辅助进程脱离启动它的
`adb shell`；后续连接共享同一组虚拟屏。同名进程重复启动会绑定失败，不接管旧进程。
普通屏shutdown先释放显示/图像再退出。摄像头屏先display.release销毁Activity，保持出帧，
最多共享6000ms等所有onStreamClosed；流空才停残余线程（不无限join）、VirtualCamera.close、
VirtualDevice.close。BUSY保留原编号/资源/进程，Main只有安全完成shutdown后才允许退出。
**出流时禁止kill helper（含SIGTERM/SIGKILL），崩溃也可能卡死A16系统virtual_camera。**
shutdown hook不能取消外部终止；Binder owner死亡会走系统注销，不保证安全回收。
关闭显示仍固定销毁其上内容，不把任务搬回主屏。

停止后调用方应检查进程和显示屏已消失，移除实际分配的端口并清理推送文件：

```powershell
adb -s emulator-5554 shell pidof aactl-displayd
adb -s emulator-5554 forward --remove tcp:PORT
adb -s emulator-5554 shell rm -f /data/local/tmp/aactl-displayd.apk /data/local/tmp/aactl-displayd.log
```

启动命令通过 `--nice-name=aactl-displayd` 固定进程名，不能依赖 APK 包名检查进程。
只清理本次产生的文件与转发。Git Bash 下设备路径命令前需
`export MSYS_NO_PATHCONV=1`。

## 编码与边界

每个连接处理 **一个** 请求，发送一次响应后关闭；调用方每次重连。UTF-8 JSON
对象以 LF (`0x0a`) 结束，接受 CRLF。请求为扁平对象，仅允许字符串和非负十进制
整数；整数范围 `0..2147483647`，不接受小数、指数、前导零、重复键、嵌套值或未知字段。
`id` 与 `method` 必填，字段必须与下表一致；仅创建的 `focus` 可省略，默认 `isolated`。
JSON 字符串接受标准转义。

成功：`{"id":1,"ok":true,"result":{...}}\n`。
失败：`{"id":1,"ok":false,"error":{"code":"DISPLAY_NOT_FOUND","message":"..."}}\n`。
完整请求解析前发生的错误（含模式/参数校验错误）`id` 为 `null`。客户端以 `code`
作稳定判定，`message` 仅供诊断。未授权 uid、连接预算不足、超时/断连时可以没有响应。

| 预算 | v2 上限（与 v1 相同） |
| --- | --- |
| 请求行、响应头 | 各 16384 字节，不含 LF（CR 计入预算） |
| PNG 二进制体 | 16777216 字节，编码写入前即检查预算 |
| 单屏宽、高 | 各 128..2048 像素（含边界） |
| dpi | 72..640（含边界） |
| 同时拥有的虚拟屏 | 2 块 |
| 并发连接 | 4 个，无排队；超限直接关闭 |
| 连接时间 | 读取空闲超时 5 秒、从接入开始总期限 10 秒 |
| 帧缓存 | 每屏仅保留最新 Image，ImageReader 最多 3 张缓冲 |

### 方法

以下请求都必须再带 `id`（示例取 `1`），除 `focus` 外字段没有默认值。

| 方法及请求字段 | `result` |
| --- | --- |
| `hello` | `protocolVersion:2`、`apiLevel:int`、`supported:bool`、`capabilities`、`limits` |
| `display.create`, `width:int`, `height:int`, `dpi:int`, 可选 `focus:"isolated"|"steal"`、`whenLocked:"allow"` | `displayId:int`, `width:int`, `height:int`, `dpi:int`, `focus:string`, `focusIsolated:bool`, `whenLocked:"allow"|"pause"` |
| `display.list` | `displays:[{displayId,width,height,dpi,focus,focusIsolated}]` |
| `display.close`, `displayId:int` | `displayId:int`, `closed:true` |
| `display.capture`, `displayId:int` | `displayId:int`, `width:int`, `height:int`, `format:"png"`, `bytes:int`，随后是恰好 `bytes` 字节 PNG |
| `input.motion`, `displayId:int`, `action:"down"|"move"|"up"|"cancel"`, `x:int`, `y:int`，可选 `pointerId:0..9` | `displayId:int`, `action:string`, `pointerId:int`, `injected:bool`, `pointers:int` |
| `display.stream`, `displayId:int`, `bitRate:int` | `displayId:int`, `width:int`, `height:int`, `codec:"h264"`, `format:"annexb"`，随后连接持续输出 H.264 Annex B 字节流 |
| `display.audio`, `displayId:int`，可选 `route:"virtualDevice"|"playbackCapture"` | `displayId:int`, `codec:"opus"`, `sampleRate:48000`, `channels:2`, `route:string`, `packet:"aad-audio-packet/1"`，随后连接持续输出声音包 |
| `display.audioProbe`, `displayId:int`, `seconds:1..3` | `displayId:int`, `seconds:int`, `routes:[{route, available, bytes, peak, apps}` 或 `{route, available:false, code, message}]` |
| `status` | `credentialLocked:bool`、`displays:[{displayId,width,height,dpi,focus,focusIsolated,state,displayGroupId,groupAwake}]`、`keepAwakeIntervalMs:2000`、`lastActivityUptimeMs:int`、`keepAwakeError:string|null` |
| `shutdown` | `stopped:true` |

示例请求：

```json
{"id":1,"method":"hello"}
{"id":2,"method":"display.create","width":720,"height":1280,"dpi":240,"focus":"isolated"}
{"id":3,"method":"display.list"}
{"id":4,"method":"display.capture","displayId":2}
{"id":5,"method":"input.motion","displayId":2,"action":"down","x":360,"y":640}
{"id":5,"method":"status"}
{"id":6,"method":"display.close","displayId":2}
{"id":7,"method":"shutdown"}
```

截图成功时先读取到 LF 的 JSON 头，再按 `result.bytes` 精确读二进制体，**没有**
base64，也没有二进制体后的换行。失败头不带二进制体，取帧不会隐式等待新帧。
调用方应先检查协议版本与上限再分配读取缓冲，不根据 EOF 判断帧长度。

`hello.capabilities` 包含 `virtualDisplay`（API 33+）、`binaryPng:true`、
`credentialLockGuard:true`、`groupAwakeQuery`（API 34+）、`focusIsolation`（API 34+）、
`motionInjection:true`、`multiTouch:true`、`h264Stream:true`、`unlockedDisplay`（有伴生设备关联且 API 34+）、
`audioStream:true`、`virtualAudio`（有伴生设备关联；shell 只能在 API 34+ 建立所需关联）、`playbackCapture`（API 33+）；`limits` 包含
`maxMessageBytes`、`maxFrameBytes`、`maxDisplays`、`maxPointers`、`minDimension`、`maxDimension`、
`minDpi`、`maxDpi`，值与预算表一致。API <33 可调用 `hello` 并得到
`supported:false`；`display.create` 返回 `UNSUPPORTED_API`。

`input.motion` 是跟手触摸注入：每个请求仍是一次连接一条消息，按下、移动、抬起分别发送。
它不进入取帧所用的全局锁，避免排在 PNG 编码之后。约束如下：

- 只接受本进程拥有的虚拟屏，主屏 0 与已关闭的屏返回 `DISPLAY_NOT_FOUND`。
- `x`、`y` 必须落在该屏宽高之内，否则 `INVALID_ARGUMENT`。
- 每块屏一个手势，最多 10 根手指，`pointerId` 缺省为 0（旧客户端不带它，行为不变）。第一根按下注入 DOWN，
  之后的按下注入 POINTER_DOWN；抬起非最后一根注入 POINTER_UP，最后一根注入 UP；每个事件都带全部手指的当前坐标。
- 某根手指 `move`/`up` 时它不在手势里返回 `INVALID_ARGUMENT`；已按下的手指再次 `down` 会先给整个旧手势注入取消；
  `cancel` 取消整个手势，没有手势时成功但 `injected:false`。
- `down` 前检查凭据锁，锁定时返回 `DEVICE_LOCKED`；移动和抬起不重复检查，避免每帧多次查询。
- 事件以异步模式注入，`injected:true` 只表示框架接受了事件，不表示应用已经处理。
- 关闭屏或停止 helper 会丢弃该屏的手势状态，不补发抬起。

`display.stream` 是虚拟屏的 H.264 推流，是唯一不遵守“一次连接一条消息、10 秒期限”的方法：

- 成功头之后，同一连接持续输出编码器的原始 Annex B 输出（先是 SPS/PPS，再是各帧），没有分帧头，直到连接结束。
- 客户端在连接上写一个 `k` 字节请求尽快出关键帧，其他字节忽略；关闭连接即停止推流。
- `bitRate` 限 500000..20000000。编码尺寸取虚拟屏宽高向下取偶，帧率上限 30，约 2 秒一个关键帧；
  画面静止时编码器每 100ms 重复上一帧，便于及时发现断开。
- 推流期间画面经 GL 同时画到编码器和原来的 ImageReader，`display.capture` 照常可用；结束后虚拟屏接回 ImageReader。
- 开始前按取帧规则检查凭据锁与显示组唤醒；推流期间每秒复查，锁定或休眠即断流。
- 每块屏同时只能有一路推流；带虚拟摄像头的屏不支持推流。编码器或 GL 管线起不来时返回 `ENCODER_UNAVAILABLE`。
- 关闭屏或停止 helper 会先停推流。一路推流占用一个连接名额（共 4 个）。
- 这条路径已在 API 35 模拟器上连续推流 240 秒，真机未验证。

摄像头扩展保留协议 v2。`capabilities.virtualCamera` 表示本次启动是否显式启用入口，
不表示 GPU 或系统服务已经通过实际出流验收；`virtualCameraUser` 返回启动用户用于精确停止清理。
旧helper缺少能力位时，新客户端给VIRTUAL_CAMERA_NOT_ENABLED，不发送未知摄像头字段。

- `display.create` 可选 `camera:"back"`；普通请求字段和 DisplayManager 路径保持。
- `display.create` 可选 `whenLocked:"allow"`（只接受这一个值，不能与 `camera` 同用）：用伴生设备关联创建
  `LOCK_STATE_ALWAYS_UNLOCKED` 的虚拟设备并在其上建屏。该屏的取帧、推流与按下跳过凭据锁检查；创建时用
  `cmd notification post` 在手机上发提示；保活定时器看到锁定后又解锁时自动关闭该屏并把提示改为已关闭。
  系统不放行时返回 `UNSUPPORTED_API`，不退回普通屏。
- `camera.setVideo` 请求必须有 `id,method,displayId,path,playback`，path 为同一 UUID 模式的 `.mp4`，playback 只能是
  `loop` 或 `once`；首帧解码成功才替换画面并返回 `videoSet,width,height,durationMs,loop`。能力位 `cameraVideo`。
- `camera.setImage` 请求必须有 `id,method,displayId,path`，path仅接受
  `/data/local/tmp/aactl-camera-UUID.img` 的随机v4 UUID模式，响应 `displayId,imageSet:true`。
- 摄像头屏的create/list/status对象增加 `camera:"back"`、`displayFlags` 和
  `cameraInfo:{cameraId,virtualDeviceId,streams:[{streamId,width,height,frames,error}]}`；
  普通屏省略这些字段。摄像头屏的focusIsolated根据实际Display标志计算，不按API直接推断。

摄像头status增加可选`removeMode`，来自同一DisplayInfo的只读字段，1表示系统报告
REMOVE_MODE_DESTROY_CONTENT，null/缺省表示未验证。不得用请求中含销毁位代替实际读数。
请求采用DisplayManager命名空间（DESTROY_CONTENT_ON_REMOVAL=0x100、OWN_DISPLAY_GROUP=0x800）；
结果采用Display命名空间（OWN_DISPLAY_GROUP=0x100、OWN_FOCUS=0x800、禁止抢顶层焦点=0x1000）。
旧实现误删请求销毁位已修复；CameraPolicy纯函数保留销毁位并排除SECURE。
真机保留/去掉请求OWN_DISPLAY_GROUP均能创建且removeMode=1，因此产品保留该位，与普通屏一致。
保留方案实际flags24456/20360、组1；去掉的临时实验24200/20104、组2/3；全部groupAwake=true。
不再宣称摄像头屏必由VirtualDevice分配显示组，完整对照与验收边界见虚拟摄像头文档。

主机stop仅在helper确认退出后独立尝试普通文件、相机关联和图片清理；BUSY直接返回，不清任何仍在用资源；部分失败通过错误details.cleanup分类公开，
不因伴生服务失败而跳过普通文件。`/data/local/tmp/dalvik-cache[/arm64]`是系统uiautomator
包装脚本可创建的共享缓存，本轮启动前已存在且各阶段stat未变，不归helper删除；验收脚本
记录其基线与最终状态，交负责人决定，不能把它漏写为“所有临时目录均已删除”。

图片预算8MiB、解码宽高各4096，PNG/JPEG；读取后立即删除，失败也清理。三档YUV/30fps、
位图EGL渲染、单流约29.4fps上限、流关闭停绘；不使用Paint/字体、不修改任何应用权限。
完整策略及分层验收见[虚拟摄像头](../../docs/virtual-camera.md)。

cameraInfo新增可选availability（available/unavailable/unknown）与availabilityReason。
注册且服务Binder监视建立后只表示尚未观察到失败；未能监视为unknown，服务死亡或
真实渲染失败为unavailable，保留到关闭屏。旧cameraId作为历史标识，不能证明仍注册。
available不保证权限/读回，helper不自动重建或重试。系统仍响应且可安全释放才关闭重建；
help超时/cameraserver残留失效虚拟相机时停止尝试，由负责人重启手机恢复。
相机dump必须完整回传主机文件后过滤，禁止设备端head或提前关闭管道。

集成方/负责人已验证旧验收产物的isolated/640×480读回、切图及33分钟57386帧；
本机稳定需默认设备+虚拟设备两处CAMERA授权，由负责人完成。高分辨率、steal读回、
IME/息屏/第三方/多轮统计仍待验。集成方22:35–23:06 JST已复验新版fixture的横/竖图、
状态文本可见与720×540（4:3）预览；自动重连真机未验，正常关闭/重开相机两轮
availability始终available、reason=null，restricted强制断流是否误报仍待验。模拟器四项
已执行：三项各1/1通过，MCP为2/3通过、1次启动超时，失败与未证归因见规格progress。

默认stop移除关联，start新建（本机7→8→9）会再弹虚拟CAMERA权限框；同一关联
关闭重建屏无需重授。操作员现可用aactl display stop --device SERIAL --keep-camera-association
保留关联供下次start复用，实际匹配才返回keptCameraAssociation的userId/id，无匹配省略，
查询失败公开且不阻断文件/图片清理。普通运行helper忽略开关，不触发companiondevice。
只读检查：adb -s SERIAL shell cmd companiondevice list USER_ID，精确匹配
com.android.shell + 00:00:00:00:00:10；不带开关stop即移除，无helper也可。若普通helper
运行，先停止它再默认stop清关联。保留期间常驻shell的COMPANION_DEVICE_APP_STREAMING
关联及用户此前授予目标应用的虚拟CAMERA授权；归还/转手前须移除。不disassociate-all，
不代授权/代点弹窗。2026-11-19集成方已在b6956单机验证关联10及虚拟CAMERA授权跨手机/helper重启保留，无新权限框且读回；不保证其它ROM或新关联继承。
启动失败只移除本次新建关联，既有/崩溃遗留原样保留并在错误说明。Main/AndroidBackend/
VirtualCameraBackend不解除关联；本轮Java新增空流门，先排空再释放，不能在出流时退出。

`state` 是 Android `Display.getState()` 的整数常量（常见 OFF=1、ON=2、DOZE=3）。
API 34+ 的 `groupAwake` 来自 `IPowerManager.isDisplayInteractive(displayId)`，查询的是
该屏所在电源组；API 33 缺少此按屏查询，返回 `null`，不拿主屏或全局状态代替。
`lastActivityUptimeMs` 是最近一次成功上报活动的设备 uptime，尚未上报为 0。
保活调用错误在 `keepAwakeError` 中报告；锁定是正常跳过，不代表保活错误。

### 错误码

| code | 原因与调用方处理 |
| --- | --- |
| `INVALID_REQUEST` | JSON、字段集合、字段类型或整数字面量非法 |
| `UNKNOWN_METHOD` | 方法不属于固定集合 |
| `INVALID_ARGUMENT` | 宽高/dpi 超范围，focus 不属于 isolated/steal，或触摸动作、坐标、手势顺序非法 |
| `MESSAGE_TOO_LARGE` | 请求行或响应头超预算；拒绝后关闭连接，不继续读超长输入 |
| `FRAME_TOO_LARGE` | PNG 编码超预算；不发送任何帧体 |
| `VIRTUAL_CAMERA_BUSY` | 活动流6秒未排空；Go标记retryable=true/CLI退出4，先由操作员释放应用相机再重试close/stop，禁止kill helper |
| `DISPLAY_LIMIT` | 已拥有 2 块屏，先关闭再创建 |
| `UNSUPPORTED_API` | API <33，不能创建虚拟屏 |
| `DISPLAY_NOT_FOUND` | 不归本进程所有（包括主屏 0）或已被系统移除，绝不回退主屏 |
| `FRAME_NOT_READY` | 尚未收到图像，调用方重新观察后可另发请求 |
| `DEVICE_LOCKED` | 当前前台用户被凭据锁定，拒绝帧，不尝试唤醒/解锁 |
| `DISPLAY_ASLEEP` | 显示组明确未唤醒或显示状态非 ON，拒绝帧；关闭并重建虚拟屏（其上应用被销毁） |
| `LOCK_STATE_UNAVAILABLE` | 无法可靠读取当前用户锁定状态，拒绝帧并跳过保活 |
| `CAPTURE_FAILED` | PNG 编码器返回失败 |
| `ENCODER_UNAVAILABLE` | H.264 编码器或 GL 分流管线无法启动；调用方改用 PNG 取帧 |
| `FRAMEWORK_ERROR` | 固定框架接口或隐藏 API 调用失败，详情仅在设备日志 |
| `SHUTTING_DOWN` | 并发请求遇到已停止的后端 |
| `VIRTUAL_CAMERA_NOT_ENABLED` | 未以摄像头模式启动，或目标普通屏没有摄像头；提示操作员重新启动/创建 |
| `VIRTUAL_CAMERA_UNAVAILABLE` | API<35、系统服务/特性缺失或创建失败；message保留API、异常类型和定位原因 |
| `CAMERA_IMAGE_INVALID` | 图片不是PNG/JPEG、超过8MiB/4096、路径不是固定UUID模式或读取失败 |
| `CAMERA_VIDEO_INVALID` | 视频不是H.264/H.265 MP4、超过64MiB/1920×1080/10分钟、路径不是固定UUID模式或首帧解码失败 |

策略由代码映射为固定标志，仍拒绝原始 `flags`：

以下标志和IME/息屏行为仅适用于普通 DisplayManager 屏；VirtualDevice 屏见
[摄像头扩展](../../docs/virtual-camera.md)，按实际标志及设备验收报告结果。

| focus | API 33 | API 34+ | 代价 |
| --- | --- | --- | --- |
| `isolated`（默认） | `15819`，`focusIsolated:false` | `130507`，`focusIsolated:true` | 不打断主屏输入；主屏息屏时窗口层级不可用 |
| `steal` | `15819`，`focusIsolated:false` | `64971`，`focusIsolated:false` | 可息屏读层级，但会抢占顶层焦点、打断主屏输入法 |

API 34+ 的 `isolated` 追加 `VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED`（`1 << 16`）。
`focus` 是请求策略，`focusIsolated` 表示当前 API 下是否启用了隔离标志，不是OEM行为保证；
API33不支持该隔离能力，不能依赖 `isolated` 保护主屏输入。
输入法不服务 `isolated` 虚拟屏，文本只能使用按键注入支持的受限 ASCII；BACK直接交给
应用，根页面会退出，不先收键盘。`steal` 下输入法可服务虚拟屏，BACK先收键盘的行为不同。
两种策略都不承诺中文/IME文本注入。

协议提升为 v2，因为新客户端必须获得策略和实际隔离字段，不能把 v1 的缺失字段当作
已隔离。行/帧编码及预算不变，固定 socket 名 `aactl-displayd-v1` 保留为传输端点；
版本通过 `hello.protocolVersion` 协商，版本不匹配应重建并重新启动 helper。
升级前先用旧版 CLI 停止 v1 helper，再更新 CLI/helper 并启动；新版客户端按 v2 握手，
不会向版本不匹配的进程发送包括 shutdown 在内的管理命令。
不含 `SECURE`，安全窗口
仍由系统遮黑。每 2 秒在虚拟屏 displayId 所属组上报 `userActivity`，不调用 `wakeUp`。
每次上报前检查当前前台用户的 `isDeviceSecure && isDeviceLocked`，凭据锁定时不调用
电源接口。取帧在编码前后各检查一次凭据锁、显示有效性、显示组唤醒状态与显示状态；
锁定或组查询失败也拒绝，不发送帧体。拒绝连接时的关闭异常仅影响当前连接，不终止进程。

### 显示组休眠后的恢复

API 35 模拟器经历「设 PIN → 息屏 → 清除 PIN 并解锁」后，虚拟屏可能继续 Dozing，
即使 `state=2`、保活时间戳递增也不能证明该组已唤醒。此时返回 `DISPLAY_ASLEEP`。
调用方须 `display.close` 后 `display.create`，在新的 displayId 上重新启动应用；
**关闭会销毁该屏上的应用内容**，不会搬回主屏，也不承诺保留应用状态。

本实现不自动唤醒已休眠的显示组。API 35 的固定 `DEVICE_POWER` binder `wakeUp`
只操作默认显示组；绑定显示的 WakeLock 唤醒路径另依赖 `TURN_SCREEN_ON` 权限/兼容
策略（本次 shell targetSdk=35，未授予该权限），没有可靠恢复证据，不引入该路径。
依据：[AOSP PowerManagerService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android15-release/services/core/java/com/android/server/power/PowerManagerService.java)
中的 `wakeUp` 与 `applyWakeLockFlagsOnAcquireLocked`。

API 33 **无法按屏查询电源组**：`groupAwake=null`、`groupAwakeQuery=false`。取帧只
能检查凭据锁与 `Display.getState()` 是否 ON；若系统在组休眠时仍报告 ON，无法可靠
识别该情况，不能承诺拒绝所有休眠黑帧。没有使用主屏或全局状态代替；API 33 仍待设备验证。

## 验证边界

JVM 测试独立覆盖协议解析、预算、uid 白名单、版本标志与凭据锁定决策。API 35
模拟器冒烟证据见 `.trae/specs/virtual-display-screen-off/progress.md` Round 1。
T1b 的 API 35 PIN 往返验证了 DEVICE_LOCKED → DISPLAY_ASLEEP → 重建后正常帧。
焦点策略 v2 的 `steal` CLI 流程在 API35 连续三个冷启动通过：息屏层级/输入/取帧、
65秒保活和上述PIN往返均保留，见[焦点规格进度](../../.trae/specs/vdisplay-mcp-and-focus/progress.md) Round13。
此前息屏无窗口输出被CLI误报ACTION_FAILED，原因是exec-out把cat诊断合入stdout且退出0。
主机端现只精确识别本次随机路径的完整ENOENT诊断为WINDOWS_UNAVAILABLE，同时保留退出1、
分离stderr形态；截断、超限、其它诊断和畸形XML继续拒绝。不带显示编号的旧行为本次不改。
Round20最小复现及Round24三个完整isolated冷启动均得到真实WINDOWS_UNAVAILABLE；
主屏输入采用Settings主进程的添加网络对话框SSID，全部焦点/IME/文本判据保持，
BACK/空屏/重启、息屏取帧/输入及唤醒后层级恢复均通过。对话框只取消不保存，网络列表不变。
旧搜索基线的失败仍保留在历史记录，未计为成功。MCP stdio在Round26三个冷启动完整通过，两策略均由MCP创建并完成列表/状态/观察/六类动作/关闭；
helper启停仍只有CLI，20个MCP工具与三道既有风险门边界保持。
API33/34 模拟器结果见各规格的 `progress.md`；真机/OEM仍留待后续任务，不把标志能力字段当成这些平台的实测结论。

`input.motion` 已在 API 33 至 35 模拟器上验证，`display.stream` 已在 API 35 模拟器上验证，见
[assist 虚拟屏进展](../../.trae/specs/assist-virtual-display/progress.md)。能力位只说明方法存在，不代表真机或其它平台已实测。

### 摄像头待释放状态（BUSY实际触发仍待验）

cameraInfo.releasePending=true的屏保留原编号与容量，只供诊断/重试close或shutdown，
不再输入/启动/取帧/设置图片。status跳过失效DisplayInfo与电源查询，state=0、
displayGroupId=-1、groupAwake=null；displayFlags为创建时实际值。创建失败若意外仍有流，
保留内部引用，status.pendingCameraReleases显示计数，shutdown重试。
关闭/停止的所有屏共享6秒排空预算，进入全局锁前记录deadline；全局串行框架边界保留，
只读请求可能等待该局部预算，已卡死的外部Binder调用无法靠本地计时强制结束。Go wire为10秒。
BUSY时显示可能已移除，但camera/device与出帧仍在；产品不自行force-stop任何应用。

b6956真机2026-11-18出流关闭后发生ANR/跨进程Binder阻塞；集成方留证kill已核验helper后，
cmd virtual_camera help仍超时退出124，cameraserver残留失效v1_1000、相机总数6。
真实0–4当时closed且无client，后续普通屏fixture首次失败原因未取得，不能判断真实相机好坏。
负责人已自行重启，2026-11-19集成方以70f8ae3构建在b6956单机复验：close（756ms，CLI计时864ms）、
带开关stop（2183ms）、默认stop（2282ms）三种出流拆除路径各1次未卡死，无ANR，
相机回到5且virtual_camera可响应。关联10及虚拟CAMERA授权跨手机/helper重启保留，
无新权限框且读回；最后默认stop已移除关联10。本轮Agent只登记文档，不接触设备。
BUSY实际触发/人工force-stop后同编号恢复、两屏同时shutdown、创建失败残留仍待验，
本次应用均在6秒内释放；不能将单次成功外推为A16所有时序安全。
完整事实见[规格记录](../../.trae/specs/virtual-camera/progress.md#b6956-recheck-20261119)。

升级需同时部署本轮CLI与helper，只有更新CLI不能改变旧helper的拆除顺序。
旧helper仍出流时不要直接stop/kill来升级；先由操作员让应用正常释放相机并确认流为空，
再停止并替换制品。无法确认空流或系统已卡死时停止操作，由负责人处理/重启，不自动终止进程。

## 声音转发（display.audio）

`display.audio` 与 `display.stream` 一样是长连接，把一块虚拟屏上应用的声音编码成 Opus（48kHz 双声道，96kbps）发给电脑。
只有操作员的 `aactl assist --display N --audio` 会打开它，MCP 没有入口；主屏 0 不在 helper 所有屏之列，永不采集。

- 路线 `virtualDevice`：屏须以 `display.create` 的 `audio:"virtualDevice"` 建在虚拟设备上（需要 `--virtual-camera`
  启动建立的伴生设备关联，API 34+）。经 VirtualDeviceManager 的虚拟音频设备采集，系统把该屏应用的声音交给 helper。
- 路线 `playbackCapture`：按该屏各根任务的应用 uid 建播放采集（AudioPolicy + AudioMix，`RULE_MATCH_UID`，
  `ROUTE_FLAG_LOOP_BACK_RENDER`，不开特权采集），手机照常放声；该屏没有应用时返回 `DISPLAY_EMPTY`。
- 缺省时，建在虚拟设备上的屏用 `virtualDevice`，其它屏用 `playbackCapture`。显式指定的路线不可用时返回
  `UNSUPPORTED_API`，不改用另一条，也没有整机混音路线。系统接口失败返回 `AUDIO_UNAVAILABLE`，消息里带 API 级别与异常类名。
- 包格式：`[u8 类型][u32 长度][u64 微秒时间戳][负载]`，大端，负载不超过 16384 字节。类型 1 是编码器配置（OpusHead），
  2 是 Opus 包，3 是结束包，负载为原因：`displayGone`、`locked`、`appsChanged`（该屏应用变了，playbackCapture 需要按新 uid 重建）、
  `captureFailed`。客户端关闭连接即停止，不发结束包。
- 每秒复查一次：屏被关闭、凭据锁定（`whenLocked:"allow"` 的屏除外）、该屏应用变化都会结束。每屏同时只能有一路声音，
  带虚拟摄像头的屏不支持。
- 开始时用 `cmd notification post` 在手机上发常驻通知，结束时替换为已停止；通知可被划掉。

`display.audioProbe` 对两条路线各采集 `seconds` 秒，只返回是否可用、读到的字节数、峰值（0..32767）与 uid 数，
不保存也不转发声音。探针期间同样发通知。两条路线已在模拟器上验证，真机没有；能力位只说明方法存在。
