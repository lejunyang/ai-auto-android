# 故障排查

先诊断传输，再诊断 App Bridge，最后诊断动作或录制。不要在设备状态未知时重复
执行动作，也不要把超时当成“肯定未执行”。

## 基线检查

```bash
aactl version --json
aactl doctor --json
aactl devices list --json
```

`version` 不需要 ADB。`doctor` 检查：

- 实际 ADB 路径 `adbPath`、来源 `adbSource`（explicit / bundled / path / sdk）及版本；
- `adb server-status` 是否可读取；
- 本机 loopback `127.0.0.1:5037` 是否有 ADB server；
- `adb mdns check` 是否通过。

`doctor` 不会自动执行 `adb kill-server`。读取每个 `checks[]` 的 `name`、
`passed`、`message`，不要只看顶层 `healthy`。

## ADB 未找到

错误：`ADB_NOT_FOUND`

只安装官方
[Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)。
`aactl` 按以下顺序查找：

1. `AACTL_ADB_PATH`；
2. 解析 CLI 可执行文件符号链接后，其同目录的 `platform-tools/adb[.exe]`；
3. `PATH` 中的 `adb` / `adb.exe`；
4. `ANDROID_HOME/platform-tools`；
5. `ANDROID_SDK_ROOT/platform-tools`；
6. 默认 SDK 目录：
   - macOS：`~/Library/Android/sdk/platform-tools/adb`
   - Windows：`%USERPROFILE%\AppData\Local\Android\Sdk\platform-tools\adb.exe`
   - Linux：`~/Android/Sdk/platform-tools/adb`

工作目录不参与随包查找，切换目录不会使 CLI 使用那里放置的 ADB。
精简包没有 `platform-tools/`，未安装 ADB 时可换用完整包，或按下面的方式配置。

macOS 当前终端临时指定：

```bash
export AACTL_ADB_PATH="$HOME/Library/Android/sdk/platform-tools/adb"
aactl doctor --json
```

Windows PowerShell 当前会话临时指定：

```powershell
$env:AACTL_ADB_PATH = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
aactl doctor --json
```

路径必须指向常规文件；macOS/Linux 上还必须有可执行权限。不要从非官方镜像下载单独的
ADB 二进制。

## 随包 ADB 损坏

完整包的候选文件存在但为目录、断开的符号链接或没有执行权限时，CLI 返回含
`bundled ADB` 的 `ADB_NOT_FOUND`，不会继续使用 PATH 中另一版本的 ADB。
重新核对归档的 SHA256SUMS，再整体解压；Windows 同时检查 `AdbWinApi.dll` 与
`AdbWinUsbApi.dll` 是否被移动/删除，缺 DLL 的启动错误也需重新解压恢复。
需要临时覆盖时，显式设置 `AACTL_ADB_PATH` 指向已核实的官方 ADB，再查看 doctor
是否显示 `adbSource=explicit` 与预期路径。macOS 公证/隔离属性尚未验收，遇到系统拦截
应按操作系统提供的正常审查流程处理，不把更改系统安全设置作为自动修复。

## ADB 版本冲突

电脑已有另一版本 ADB 服务时，Android Studio、其它工具和随包 ADB 交替使用，会
互相重启共享的 ADB 服务、打断连接，可能出现 server/client version mismatch 或设备
短暂离线。先查看各工具的 ADB 路径/版本以及 `aactl doctor --json` 的 `adbPath`、
`adbSource`，再选一种固定方式：

- 设置 `AACTL_ADB_PATH`，让 aactl 与其它工具使用同一个官方 ADB。
- 改用精简包，并让 PATH/SDK 指向现有工具共用的官方 ADB。

doctor 不会主动执行 kill-server；不要在未知设备状态下反复切换版本或重试动作。

## USB

ADB 使用 USB 调试接口，不依赖 MTP“传输文件”或 PTP“传输图片”协议。手机的
USB 用途通常可以保持“仅充电”，前提是线缆支持数据且 USB 调试链路正常。若设备
始终不出现，可临时切换到“传输文件”触发部分厂商设备重新枚举或加载 Windows
驱动；无需为了 ADB 选择“传输图片”。

首次接入和完整功能验收见[真机 USB 验收](device-usb-acceptance.md)。

### macOS

Android 官方说明 macOS 不需要额外 USB 驱动。设备未出现时依次检查：

1. 使用确认支持数据传输的线缆，不使用物理上只有供电线芯的充电专用线；
2. 设备保持解锁，开启“开发者选项 > USB 调试”；
3. 更换电脑 USB 端口、线缆，避免未经供电的 Hub；
4. USB 用途保持“仅充电”并重试；若厂商实现仍未枚举调试接口，再临时切换
   “传输文件”，不需要选择“传输图片”；
5. 重新执行 `aactl devices list --json`。

### Windows

Windows 可能需要设备对应的 ADB USB 驱动。Google 设备可使用 Google USB
Driver，其他品牌优先使用厂商官方驱动，参见
[安装 OEM USB 驱动程序](https://developer.android.com/studio/run/oem-usb)。

在“设备管理器”检查设备是否出现在“Android Device”“便携设备”或“其他设备”：

- 黄色感叹号：更新为匹配设备的厂商 ADB 驱动；
- 只有便携设备、没有 ADB Interface：确认 USB 调试和驱动；可临时切换
  “传输文件”触发驱动重新绑定，但 ADB 本身不依赖文件传输模式；
- 驱动正常但列表为空：换数据线/端口，解锁设备后重新插拔；
- 不要修改或关闭 Windows 驱动签名校验来强装未知驱动。

驱动修复后重新运行：

```powershell
aactl doctor --json
aactl devices list --json
```

## 设备状态

### 没有设备

`devices list` 可能成功返回 `count: 0`；对不存在 serial 操作时返回
`DEVICE_NOT_FOUND`。确认 USB、模拟器启动状态或 Wi-Fi endpoint，然后重新发现。
不要复用旧 Wi-Fi serial，因为无线调试重启后端口可能变化。

### `unauthorized`

错误：`ADB_UNAUTHORIZED`

1. 停止自动化并保持设备解锁；
2. 在设备上比较并接受当前工作站的 RSA 指纹；
3. 如果提示未出现，重新插拔 USB；必要时由用户在开发者选项中撤销旧调试授权
   后重新连接；
4. 再次执行 `aactl devices list --json`；
5. 仅在状态为 `device` 且 `adb.direct.available` 为 true 后继续。

不能从电脑端绕过 RSA 对话框，也不能替用户批准。

### `offline`

错误：`DEVICE_OFFLINE`

`offline` 表示 transport 存在但 adbd 无响应。先停止动作：

- USB：解锁设备，换线/端口并重新插拔；
- Wi-Fi：确认同一网络、无线调试仍开启，再用当前连接 endpoint 执行
  `devices connect`；
- 模拟器：等待完整启动，再重新列出设备；
- 运行 `aactl doctor --json`，确认 5037 和 ADB server 状态。

不要在 `offline` 上重试动作。`aactl` 不会重启共享 ADB server；只有操作者确认
不会中断 Android Studio、模拟器或其他 ADB 客户端后，才可在产品外按 Android
官方指南显式重启 server，然后重新运行 doctor 和发现流程。

### 多设备

始终展示并选择精确 serial：

```bash
aactl devices list --json
aactl device info --device SERIAL --json
```

不要按列表第一项、型号或 USB/Wi-Fi 类型推断目标。后续每条 CLI 命令都携带
`--device SERIAL`，每个 MCP 请求都携带 `"device":"SERIAL"`。

## Android 11+ Wi-Fi 调试

设备和工作站必须位于允许本地对等通信的同一网络。设备端打开“无线调试”，选择
“使用配对码配对设备”。配对 endpoint 和连接 endpoint 通常端口不同。

```bash
# 输入设备显示的配对 HOST:PORT；命令随后从 stdin 读取 6 位码。
aactl devices pair 192.0.2.10:37123 --json

# 使用无线调试主页面显示的连接 HOST:PORT，不复用配对端口。
aactl devices connect 192.0.2.10:40117 --json

aactl devices list --json
```

不要把配对码写入命令参数、日志或文档。码过期后在设备上生成新码。

### 已配对但未连接

ADB 依赖 mDNS 自动发现已配对设备。常见原因：

- 企业 Wi-Fi/AP 隔离阻止组播或设备间通信；
- VPN、防火墙或安全软件阻止 mDNS/TLS 端口；
- 工作站和设备不在同一网络；
- 设备关闭无线调试、切换网络或 endpoint 已变化；
- Platform-Tools 过旧。

先运行 `aactl doctor --json` 并检查 `adb.server` 中的 mDNS 信息和
`adb.mdns`。该检查只证明 ADB mDNS 后端可用，不证明当前网络一定能发现设备。
如果 mDNS 不通但设备显示连接 endpoint，可直接执行：

```bash
aactl devices connect HOST:PORT --json
```

仍失败时换用允许本地组播的网络，或回退 USB。项目不提供传统
`adb tcpip 5555` 流程；它不属于当前 `aactl` 安全接口，也没有 Android 11+
无线调试的配对保护。

官方步骤见
[通过 Wi-Fi 使用 ADB](https://developer.android.com/tools/adb#connect-to-a-device-over-wi-fi)。

## ADB server 与 5037

`adb.port.5037` 失败表示本机 loopback 5037 没有可连接的 ADB server，或被
防火墙/其他进程影响。`adb.server` 失败则表示 `server-status` 不可用。

处理顺序：

1. 确认 `AACTL_ADB_PATH`、Android Studio 和其他终端使用同一套
   Platform-Tools；
2. 关闭重复或陈旧的第三方 ADB 工具；
3. 检查本机安全软件是否阻止 loopback 5037；
4. 由操作者评估共享客户端影响后，在 `aactl` 外显式修复 ADB server；
5. 再运行 `aactl doctor --json`。

不要让 Agent 自动执行 `adb kill-server`，因为它会中断所有共享 ADB 客户端。

## Bridge

先在 Android App 中确认：

1. 已接受无障碍披露并配置目标包；
2. 已在 Android 系统设置中手动启用本 App 的无障碍服务；
3. “我的 → 连接电脑”中的桌面桥已开启并显示未过期的一次性码；
4. App 进程仍存活；当前 Bridge 不是独立的持久前台服务。

然后：

```bash
aactl bridge open --device SERIAL --json
aactl bridge info --device SERIAL --json
aactl bridge snapshot --device SERIAL \
  --package com.example.app --max-depth 64 --json
```

### `DEVICE_UNREACHABLE`

- 确认设备状态为 `device`；
- 确认 App Bridge 仍开启，App 进程没有被系统终止；
- 关闭旧会话后在 App 生成新码，再执行 `bridge open`；
- 如果 open 失败，CLI 会清理本次新建的 forward，不要手工复用输出端口。

### `AUTH_REQUIRED`、`AUTH_INVALID`、`AUTH_EXPIRED`

旧 token 不可恢复或刷新。在 App 中生成新的一次性码，重新执行：

```bash
aactl bridge open --device SERIAL --json
```

不要读取、复制或记录本地 token 文件。新 `open` 会尝试关闭同设备旧会话并清理
旧 forward。

### `CAPABILITY_UNAVAILABLE`

查看 `bridge info` 返回的 capabilities：

- `ui.snapshot` / `action.execute` 不可用：用户需手动启用并配置无障碍服务；
- `recording.replay` 不可用：无障碍运行时未就绪；
- `recording.list` 不依赖无障碍运行时；若调用失败，确认 App 桌面桥已开启且 CLI
  保存的短期 token 仍有效。

### `PERMISSION_DENIED`

通常表示未接受 App 内披露、未配置目标包、请求包不在白名单，或当前前台包与
目标不同。回到 App 修正设置并人工导航到目标包；不要扩大白名单绕过检查。

### `REQUEST_REPLAYED`、`RATE_LIMITED`、`MESSAGE_TOO_LARGE`

- 重放错误：每个请求使用新的 UUID `requestId`；
- 限流：降低并发，等待已有请求完成；
- 消息过大：缩小语义树深度或动作参数；单条消息含换行最多 1 MiB。

完成后关闭：

```bash
aactl bridge close --device SERIAL --json
```

## 动作与选择器

### `SELECTOR_NOT_FOUND`

获取同一目标包的新快照，只在能重新识别同一唯一控件时重试一次：

```bash
aactl bridge snapshot --device SERIAL \
  --package com.example.app --max-depth 64 --json
```

应用升级、语言变化、资源 ID 改动或列表滚动都可能使旧选择器失效。不要直接改用
猜测坐标。

### `SELECTOR_AMBIGUOUS`

停止并请求人工接管。不要选择第一个候选，也不要降低唯一性阈值。需要更稳定的
资源 ID、内容描述或祖先上下文后再生成动作。

### `ACTION_FAILED`、`DEADLINE_EXCEEDED`

先重新观察再决定是否重试。超时后动作可能已经发生；发送、提交、删除等外部
副作用必须先核对结果，避免重复操作。

直接文本只接受最多 10,000 字节的非敏感 ASCII 字母、数字、空格和
`@._+-,:/`。中文、换行、密码和验证码不能通过直接文本命令输入。
非敏感 Unicode 文本可用 CLI `bridge set-text` 或 MCP `android_bridge_set_text`，
先建立 Bridge 并指定语义定位字段；不要放宽直连字符白名单。

## 录制

- `SCRIPT_NOT_FOUND`：先确认 Bridge 会话有效，再列出当前 App 私有存储中的脱敏
  脚本摘要并重新选择 UUID：

  ```bash
  aactl recording list --device SERIAL --json
  ```

  列表只返回 `id`、名称、目标包、步骤数、创建时间和 requirements，不返回步骤、
  变量或 secret。
- `SECRET_REQUIRED`：含 secret 的脚本必须从 App 详情页提供临时值并回放；
  CLI/MCP 当前不能传 secret。
- 只录到窗口变化：当前发布配置已订阅点击、长按、文本、滚动、窗口状态和窗口集合
  变化。确认 App 录制状态为“正在录制”、录制页填写的目标包与当前前台包完全一致，
  且目标控件确实发出 Accessibility 事件。WebView、自绘 Canvas、游戏和物理系统
  导航可能没有稳定的语义事件；不要改用原始触摸或猜测坐标伪造步骤，详见
  [录制与回放](recording.md)。
- 选择器低置信度或歧义：停止，不以保存坐标猜测执行。

## 快速错误表

| code | 下一步 |
| --- | --- |
| `ADB_NOT_FOUND` | 安装官方 Platform-Tools 或设置 `AACTL_ADB_PATH` |
| `ADB_UNAUTHORIZED` | 设备端核对并接受 RSA 指纹 |
| `DEVICE_OFFLINE` | 修复 USB/Wi-Fi transport 后重新发现 |
| `DEVICE_NOT_FOUND` | 核对当前 serial/endpoint |
| `MULTIPLE_DEVICES` | 明确选择一个 serial |
| `AUTH_*` | App 生成新码并重新 `bridge open` |
| `CAPABILITY_UNAVAILABLE` | 查看 capability reason；不使用 shell 模拟 |
| `PERMISSION_DENIED` | 修正披露、目标包或人工授权 |
| `SELECTOR_AMBIGUOUS` | 停止并人工接管 |
| `DEADLINE_EXCEEDED` | 先观察和核对结果，再判断是否重试 |
| `VIRTUAL_CAMERA_NOT_ENABLED` | 操作员 stop 后以 --virtual-camera 重启；旧 helper 需更新，普通屏须用 --camera back 新建 |
| `VIRTUAL_CAMERA_UNAVAILABLE` | 保留 API/异常原因；API35+仍可能缺少服务或 GL_EXT_YUV_target，勿回退真实摄像头 |
| `VIRTUAL_CAMERA_BUSY` | retryable=true、CLI退出4；先由操作员让目标应用释放相机，再显式重试close/stop；不要kill helper，不删除关联 |
| `CAMERA_IMAGE_INVALID` | 本机 PNG/JPEG ≤8MiB、宽高各≤4096；检查读取失败，不重复上传未知文件 |
| `CAMERA_VIDEO_INVALID` | 本机 MP4，H.264/H.265，≤64MiB、1920×1080、10 分钟；看 message 确认是哪一项，可先用 ffmpeg 转码 |

摄像头虚拟屏空屏可能返回DISPLAY_EMPTY/FRAME_NOT_READY，注册与imageSet:true不等于读回。
集成方已验NX888J/API36的isolated/fixture/640×480读回与33分钟单流；其它分辨率、steal读回、
IME/息屏仍待验，见[虚拟摄像头](virtual-camera.md)和[验收说明](../.trae/specs/virtual-camera/device-acceptance.md)。

该机稳定使用需要用户在**默认设备和虚拟设备两处**授权CAMERA。仅虚拟授权曾出现
restricted断流且Uid mode CAMERA:ignore；负责人在系统设置补默认授权后foreground，
33分钟/主屏切13次应用未断。后续权限复查按默认设备判定只是推断，未证明内部机制；
产品不代授权。已有权限保持，勿用pm grant、appops或自动点授权框绕过。

默认stop/start新建关联时（本机7→8→9）虚拟CAMERA须负责人重授；同关联close/create无需重授。
操作员可用`aactl display stop --device SERIAL --keep-camera-association`保留关联，下次start复用。
匹配到才返回keptCameraAssociation的userId/id，无关联省略，查询失败分类可见且不阻断文件/图片清理。
普通模式运行helper忽略开关、不查伴生关联；归还/转手前用不带开关的`display stop --device SERIAL`
移除（无helper也可；若普通helper在运行，先停它，再执行默认stop）。只读核对：
`adb -s SERIAL shell cmd companiondevice list USER_ID`，仅com.android.shell+00:00:00:00:00:10。
保留期间常驻shell的COMPANION_DEVICE_APP_STREAMING关联及用户此前授予目标应用的虚拟CAMERA授权；
不disassociate-all、不代授权/点框。2026-11-19集成方已在b6956单机验证：关联10及虚拟CAMERA授权跨手机重启保留，helper复用10及带开关stop后的再次start均无权限框且实际读回；不保证其它ROM/新关联继承。
启动失败只删本次新建关联，既有/崩溃遗留改为保留；错误详情会说明，可用默认stop显式移除。

禁止设备端`dumpsys media.camera | head`或提前关管道，本机曾导致虚拟服务死亡，甚至
真实0–4移除后重加。完整取回主机文件后再过滤。若旧cameraId仍在但stream error/EGL失败，
或cameraInfo.availability为unavailable，先保存完整证据；系统仍响应且安全释放后才重建。
遇BUSY先让应用释放相机；virtual_camera help超时或cameraserver残留失效虚拟相机时停止重建尝试，
由负责人重启手机恢复，产品不自动重试/重建/重启。available只表示监视未观察失败，不保证注册/权限/读回。
集成方在屏67正常关闭/重开两轮均available、reason=null且读回正确；restricted强制断流
是否误报仍未验。新版fixture的横/竖图、文本可见和4:3预览已验，自动重连真机仍未验。

显示定向按包名启动现在先严格解析同包单个launcher再显式启动；解析异常停止，不回退主屏。
close销毁Activity后，系统最近任务可能仍有该Task；本工具不自动清理，由负责人决定是否处理。

模拟器四项已有集成方冷启动记录，其中MCP为2/3通过、1次startHelper超时；两次通过
各64次工具调用，三轮清理均全0。boot_completed后约34秒开跑的失败与等待45秒的通过
只有3个样本，等待时间归因未证实，不放宽判据；稳定等待规则/多轮统计待补。每份脚本
结束会关闭模拟器，连续运行须逐项重启，详见[验收与失败记录](virtual-camera.md#integrator-recheck-20261115)。

## 官方参考

- [Android Debug Bridge](https://developer.android.com/tools/adb)
- [在硬件设备上运行应用](https://developer.android.com/studio/run/device)
- [安装 OEM USB 驱动程序](https://developer.android.com/studio/run/oem-usb)
- [SDK Platform-Tools 版本说明](https://developer.android.com/tools/releases/platform-tools)

## 摄像头屏关闭BUSY与系统卡死

已改拆除顺序：先display.release销毁Activity，保持出帧并等待所有onStreamClosed，
共享6秒等待预算内流空才VirtualCamera.close→VirtualDevice.close；超时保留资源/进程并报BUSY。
list/status的cameraInfo.releasePending=true表示待释放，原编号只供诊断和重试close，仍占容量；
不再向该编号输入/启动/取帧。status中的state=0、组=-1、groupAwake=null表示无当前显示组，
pendingCameraReleases表示创建失败但仍保留引用的残留数，用stop/shutdown重试。Go stop收到BUSY
不清文件/图片/关联，启动回滚也不以删除新建关联来关闭仍活动设备。产品不force-stop应用。

**出流期间禁止kill helper，崩溃也可能在A16触发Binder死亡注销并卡住系统virtual_camera。**
负责人若授权操作员，可人工让应用退出相机或`am force-stop <pkg>`后再重试；Agent不代做，
不可将kill helper当恢复方式。2026-11-18 b6956现场在kill已核验helper后仍help超时124，
cameraserver残留v1_1000、总相机6；只能交负责人重启手机。真实0–4当时closed且无client，
普通屏fixture重试耗尽而首次失败原因未知，不能断言真实相机已坏或正常。

2026-11-19负责人自行重启后，集成方在b6956单机以70f8ae3构建复验：出流close成功756ms（CLI计时864ms），带开关stop成功2183ms，默认stop成功2282ms，三种路径各1次未卡死、无ANR，相机均恢复5且virtual_camera可响应；关联10及虚拟CAMERA授权跨手机/helper重启保留，无新权限框且读回。最终默认stop已移除关联10（列表为空，Max ID:10不是残留关联）。
BUSY实际触发及人工force-stop后同编号恢复、两屏同时shutdown和创建失败残留仍未验证：本次应用均在6秒内释放。单次成功不证明A16所有时序安全；出流不可kill的警告不变。完整证据摘要见[本规格记录](../.trae/specs/virtual-camera/progress.md#b6956-recheck-20261119)。
