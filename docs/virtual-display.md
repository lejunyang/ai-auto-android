# 虚拟显示、焦点策略与主屏息屏

电脑侧 CLI 和 MCP 可通过 shell 身份的 displayd 在后台虚拟屏启动、观察与操作应用。
helper 的部署、启动与停止只由操作员完成：用 CLI，或在 App 的“虚拟屏服务”页经 Shizuku；MCP、App Bridge 和 App AI 都不能触发。
虚拟屏不绕过凭据锁，不捕获安全窗口；目标失效不会回退主屏。

可选 `--camera back` 的 VirtualDevice 屏需要操作员先 `display start --virtual-camera`。
仅CLI可用`display stop --device SERIAL --keep-camera-association`保留关联供重启复用；
默认stop仍移除，普通运行helper忽略开关；用途、常驻授权代价和真机待验见下方摄像头文档。
本文既有焦点/IME/息屏验收结论仅适用于普通 DisplayManager 屏；摄像头屏的参数、
实际设备证据、人工授权和待验组合见[虚拟摄像头](virtual-camera.md)。

## 构建、启动与升级

helper APK 只作为 app_process 的 CLASSPATH，**不安装 APK**。完整包和精简包都提供
与 CLI 同次构建的 `aactl-displayd.apk`；整体解压后自动解析同目录产物：

~~~bash
aactl display start --device SERIAL --json
~~~

从源码开发时仍可用固定工具链构建并显式指定 debug 变体：

~~~bash
make build
make android-verify
aactl display start --device SERIAL --helper android/displayd/build/outputs/apk/debug/displayd-debug.apk --json
~~~

产物定位顺序为 --helper PATH、AACTL_DISPLAYD_APK、CLI 同目录的 aactl-displayd.apk。
显式路径不存在即失败，不换用其它 APK；部署比对本地与设备 SHA-256。helper 脱离启动 shell，
每次调用独立建立并清理 forward，连接前后核对 shell 属主、进程名与 socket inode/fd 归属。

### 在手机上启动（可选，需要 Shizuku）

不方便用电脑执行 `display start` 时，可在手机上启动 helper：自行安装并启动 Shizuku（shell 身份，
无线调试或 ADB 均可），打开 App 的“我的 → 虚拟屏服务”，请求授权后点“启动虚拟屏服务”。
建屏、查看和操作仍在电脑上用 `aactl` 完成，所以电脑仍要能用 ADB 连接手机。

- 手机重启后 Shizuku 与 helper 都要重新启动，App 不做开机自启。
- 同一发布版本的 App 与 `aactl` 内置同一份 helper，电脑端可直接使用。版本不同时 `display start` 报
  `DISPLAYD_IDENTITY_MISMATCH`，先在任一端停止再启动即可。
- 摄像头模式只能由电脑启动和停止；页面会提示。
- root 身份的 Shizuku 不受支持。

**helper 协议已升为 v2**，公共 CLI 信封与 App Bridge 仍为 1.0。新客户端必须获得策略和
实际隔离字段，不会把 v1 缺字段当作已隔离，因此拒绝 v1 握手。升级顺序：

1. 保留旧 CLI，先用它执行 aactl display stop --device SERIAL --json，停止运行中的 v1 helper。
2. 整体解压新完整包或精简包，替换 CLI 和匹配的 helper APK，用新版 CLI 执行无
   `--helper` 的 `aactl display start --device SERIAL --json`。源码构建才需要指定路径。
3. 检查 start 返回 protocolVersion:2，并通过 list/status 核对 focus、focusIsolated。

新版 CLI 不会向不匹配的 v1 helper 发 shutdown。固定 socket 名 aactl-displayd-v1 仍是
传输端点，不表示线协议版本；编码、预算及 uid 边界见 [displayd 契约](../android/displayd/README.md)。

发布包使用 `:displayd:assembleDebug` 产物；签名不影响 app_process 类路径用途。
App debug APK 是单独的 Release 资产，启动 helper 不需要安装 App。Windows 完整包已在
API35 模拟器完成 devices、主屏截图、无 `--helper` 的 start、create、close、stop，
同目录定位与协议 v2 已实测；macOS/Linux 包仅做结构/摘要检查，不能据此外推运行兼容性。

## 选择焦点策略

| focus | 适用场景 | API34+ 行为与代价 |
| --- | --- | --- |
| isolated（默认） | 用户同时在主屏输入 | 不抢主屏顶层焦点与输入法；虚拟屏没有输入法；主屏息屏时读不到层级 |
| steal | 无人值守、主屏息屏挂机 | 可息屏读取虚拟屏层级、输入和取帧；启动/点按会抢顶层焦点、打断主屏输入法 |

有人使用主屏时选择 isolated，并保持主屏唤醒才能读层级；需要息屏层级自动化时显式选择
steal，并接受主屏输入被打断。两种策略息屏时均可取帧和注入按键文本，凭据锁定保护相同。

API33 没有禁止抢焦点标志：两种策略标志都为 15819，focusIsolated:false；
hello.capabilities.focusIsolation:false，不能依赖 isolated 保护主屏输入。API34+ 分别为
130507 / 64971，均不含 SECURE。focusIsolated 表示当前 API 启用了标志，不是 OEM 实测保证。
API33/34 已在模拟器上验收：API34 的 isolated 不影响主屏，API33 点虚拟屏输入框会让输入法出现在主屏。
真机/OEM、硬件键盘仍未验收。

isolated 虚拟屏没有输入法。直连 `action text` 只支持受限 ASCII。已配对的 Bridge
可用 `bridge set-text --display N` 向可编辑节点写入中文，整框替换，不要求输入法。
BACK 直接作用于应用，在根页面会退出，**不会先收键盘**。steal 下输入法会服务虚拟屏，
本机实测第一次 BACK 收键盘且保留根页面。不要将一种策略的 BACK 行为用于另一种策略。

## CLI 命令与显示编号 0

所有设备命令显式指定 --device SERIAL，--json 使用既有紧凑信封。

| 命令 | 参数与结果 |
| --- | --- |
| display start / stop | 仅操作员 CLI；可选 start --helper PATH，stop 销毁全部屏上内容并清临时 APK/日志 |
| display create | --width W --height H --dpi D；可选 --focus isolated\|steal，默认 isolated |
| display list / status | 每屏返回 displayId、尺寸、focus、focusIsolated；status 另含凭据锁、显示组与保活诊断 |
| display close | --display N；只能关闭 helper 拥有的正整数显示，销毁其上内容 |
| observe screenshot / hierarchy | 可选 --display N；截图须 --output PATH |
| bridge action / bridge set-text | 可选 --display N 与 --expect-generation GENERATION，需要已配对的 App Bridge |
| action tap / swipe / long-press / scroll / drag / multi-tap / path-gesture / text / key / launch / deeplink | 在原参数外接受 --display N |
| check wait / assert / scroll-until | 可选 --display N；判据与滚动只作用于该屏 |
| assist | `--display N` 在浏览器实时查看并人工操作该屏（helper 支持时为 H.264，否则 JPEG），见[浏览器人工操作](assist.md) |
| action sleep / wake | 只作用于主屏，不接受 --display；MCP 不开放这两个动作 |

宽、高各 128..2048 像素，dpi 72..640，最多同时两块屏。create 不接受原始 flags 或 socket；helper 的部署路径只由 CLI start 接受。使用 create 实际返回的编号，重建后编号可能变化：

~~~bash
aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --focus steal --json
aactl display list --device SERIAL --json
aactl action launch --device SERIAL --display N --package dev.aiauto.fixture --activity .MainActivity --json
aactl observe hierarchy --device SERIAL --display N --json
aactl observe screenshot --device SERIAL --display N --output virtual.png --json
aactl observe hierarchy --device SERIAL --display 0 --json
aactl observe semantic --device SERIAL --display N --json
aactl display close --device SERIAL --display N --json
aactl display stop --device SERIAL --json
~~~

**编号 0 明确指向主屏，不要求 helper 运行**。层级发 dump --windows 后只取 display id="0"，
输入与启动明确带 -d 0 / --display 0。正整数必须归 helper 所有。

`observe semantic --display N` 经 App Bridge 按显示读取该屏的白名单窗口，返回 `format:"accessibility-windows"`、
按层级从上到下的 `displaySnapshot.windows` 和以 `s1-` 开头的界面代号；需要先 `bridge open`，App 声明
`ui.snapshot.displayId`。不接受 `--package`，白名单由 App 设置决定；没有窗口回可重试的 `CAPABILITY_UNAVAILABLE`
（消息 `No accessibility window is visible on the requested display`），都不在白名单回 `PERMISSION_DENIED`，凭据锁定时一律拒绝（包括 `--allow-when-locked` 的屏）。动作带 `s1-` 代号时
重读同一屏的语义快照核对，`h1-` 仍重读层级，两种代号不互相比较。主屏息屏时 isolated 屏能否读到尚未在设备上验证，
见[验收清单](dd-remote-acceptance.md)第 7 步。

不带目标显示的旧 argv 逐字保持，普通 hierarchy 读的是**活动窗口**，可能是虚拟屏，
不能据此认定主屏内容。无显示编号的缺文件错误仍是历史问题，未在本次修复。
坐标必须来自目标屏最新层级或截图，每步后重新观察；失败时不能去掉显示参数重试。

## 按显示操作控件

在 App 启用无障碍、允许目标包并通过 `bridge open` 配对。检查 `bridge info` 中
`action.execute.displayId` 可用，旧版缺失时电脑报 `CAPABILITY_UNAVAILABLE`，不提交动作。
将下例的 N 替换为实际编号，GENERATION 替换为刚从同一显示读取的代号。

~~~bash
aactl observe semantic --device SERIAL --display N --json
aactl bridge action --device SERIAL --display N --expect-generation GENERATION --action '{"type":"ui.click","params":{"target":{"packageName":"dev.aiauto.fixture","selectorCandidates":[{"strategy":"resourceId","value":"dev.aiauto.fixture:id/click_target","weight":1,"required":true}]}}}' --json
aactl observe semantic --device SERIAL --display N --json
aactl bridge set-text --device SERIAL --display N --expect-generation GENERATION --resource-id dev.aiauto.fixture:id/text_input --text '中文' --json
aactl observe semantic --device SERIAL --display N --json
~~~

- 省略显示沿用旧的窗口与活动根规则。显式 0 只查主屏。正数提交前与返回前均核对 helper 归属，未知或已关闭报 `DISPLAY_NOT_FOUND`。提交后关屏不代表动作被撤销。
- `s1-` 代号要求显式显示，重读该屏默认深度的语义快照。使用 `h1-` 则重读层级。漂移报 `OBSERVATION_STALE`，零提交。核对与执行间界面仍可能变化，执行后须重新观察。
- 虚拟屏支持 `ui.click`、`ui.longClick`、`ui.setText`、`ui.scroll`、`ui.scrollIntoView`、`ui.nodeAction`、`ui.selectText`、`ui.setProgress`、`ui.scrollToPosition` 和 Bridge 既有定向手势。多列表时用 `container` 指明滚动容器。节点手势后备和多指续接逐批指定同一屏。
- 仅在 `bridge action` 显式指定显示时，`ui.tap` 和 `ui.swipe` 按 v1 整像素坐标解析。省略显示时旧解析器要求 `visualTarget`。这两个手势未加入 MCP 的 Bridge 白名单。
- 提交前拒绝凭据锁定和非白名单。正数不允许全局动作、按键、`ime.show` 或剪贴板。LAN 没有可核验的 helper 归属，正数动作会被拒绝。
- 点击成功后，关窗、跳页或切换应用不会改变 App 的提交回执。回执不含新界面的内容。请重新观察同一显示验证效果，窗口过渡时只重读状态，避免重复点击。
- [API 35 实测](../.trae/specs/virtual-display-semantic-actions/progress.md)使用普通虚拟屏和夹具。steal 仍可能打断主屏焦点。定向 Bridge 动作在真机、API 33/34、虚拟摄像头屏未验。

## 在手机上让 AI 操作副屏

1. 先在电脑上创建显示，运行 `aactl display list --device SERIAL --json` 核对编号。
   在电脑上用 `aactl action launch --device SERIAL --display N --package dev.aiauto.fixture --activity .MainActivity --json`
   打开示例应用。把 N 换成实际编号，操作其他应用时换用相应包名和入口。应用可能复用已有任务。
2. 在手机上配置模型和无障碍，允许目标应用。回到“助理”，在任务输入区选“显示 N”再发起任务。
   默认主屏。只有系统列出有效的公共演示副屏时才出现选项。这里使用
   `DisplayManager.DISPLAY_CATEGORY_PRESENTATION`，排除私有、无效和主屏显示。
   外接显示器也可能入列，**App 无法核对归属**。请与电脑核对，失效后必须主动重选。
3. 核对会话页的屏幕、目标应用与本次截图授权，再开始。手机上的 AI 不建屏、不关屏、
   不在副屏启动应用，也不能在副屏用返回、主页、最近任务等全局操作。会话与历史都显示执行屏幕。
4. 副屏只观察该屏的白名单窗口。截图默认关闭。授权后仍检查目标和敏感内容，平台无法提供该屏图像时，
   只有在同屏语义快照与授权仍有效时才按语义规划，绝不取主屏图像。风险确认要求保持不变。
5. 在主屏使用同一应用不打断副屏任务。在副屏手动操作目标应用可暂停任务。来源无法判断的事件按主屏处理。
   可以通过会话页、悬浮窗或通知停止。手机锁屏或熄屏、关闭副屏、目标应用持续离开都会停止会话。
   关窗与跳页允许短暂过渡，最多等待 2 秒，只重读，不重发已提交动作。

见[手机端会话验收记录](../.trae/specs/virtual-display-app-session/progress.md)。App 内 AI 不调用电脑的显示管理能力。

## 按显示录制和回放

在 App 的技能页选择录制新技能。只有主屏时页面保持原样。系统还列出其它显示时，
可在“录制屏幕”中选择一个编号，默认主屏。这里列出系统向 App 开放的显示，无法确认
哪些由 helper 创建，请先用 `aactl display list --device SERIAL --json` 核对。开始后不能换屏。
API 33+ 取事件显示编号。API 30–32 只有默认显示时，事件直接归主屏，窗口刚关闭也能录入。
有其它显示时按窗口编号反查，窗口已关则核对录制期间是否在该屏读到过它，仍查不到的事件会被丢弃，
请保存前核对步骤。点击后窗口已关的处理见[点完就换窗口的步骤](recording.md#点完就换窗口的步骤)。
录制屏关闭会停止接收事件，已录步骤仍可结束并保存。

回放前在 App 中人工审核脚本，确保已配对、设备已解锁、目标包在允许列表内。以下以
夹具为例，`N` 取当前 helper 返回的正整数，UUID 换成此次审核的脚本。

~~~bash
aactl recording list --device SERIAL --json
aactl action launch --device SERIAL --display N --package dev.aiauto.fixture --activity .MainActivity --json
aactl observe semantic --device SERIAL --display N --json
aactl recording replay --device SERIAL --display N --script 123e4567-e89b-42d3-a456-426614174000 --json
aactl observe semantic --device SERIAL --display N --json
~~~

- 编号只在本次调用生效，重建后重新获取。显式 `--display 0` 指定主屏，省略保留旧的活动窗口规则。
  缺少 `recording.replay.displayId` 返回 `CAPABILITY_UNAVAILABLE`。不要删除选项重试。
- 虚拟屏支持语义点击、长按、设值、滚动、等待及断言。应用启停、全局动作、视觉及纯坐标步骤
  会在任何动作发生前被拒绝。用电脑预先启动目标应用，返回请录页面内按钮。
- 等待与重试规则与默认回放相同，见[回放等待与重试](recording.md#回放等待与重试)，每步至多提交一次。
  锁屏、显示移除或条件失败时中止。失败检查
  `error.details.stepId` 与 `error.details.report.steps`。后置条件失败可能已有动作生效，
  关屏或归属复核失败也无法撤销动作。先重新观察，避免重复提交。
- LAN 拒绝正数回放。MCP 的 `android_recording_replay` 仍要求人工确认且不执行。
  [API 35 验收记录](../.trae/specs/virtual-display-recording-replay/progress.md)仅覆盖普通模拟器显示。

## MCP 工具与参数

MCP 总工具数为 20。本规格增加的四个管理工具走独立风险门，既有三道风险门不变：

| 工具 | 参数 |
| --- | --- |
| android_display_list | device |
| android_display_status | device |
| android_display_create | device、width、height、dpi；可选 focus，枚举 isolated/steal，默认 isolated |
| android_display_close | device、displayId（正整数）；销毁目标屏及其上应用内容 |

管理输入 schema 均为 additionalProperties:false。MCP 无 helper 启停、部署、任意 shell、
原始标志或 socket/path 参数；未运行时返回 DISPLAYD_NOT_RUNNING，提示操作员先 display start。

android_observe 的 screenshot、hierarchy、semantic 接受可选 displayId，0 明确主屏，正整数先验归属。
层级结果带 displayId、format、xml、sizeBytes、sha256；截图返回 PNG image content 与元数据。
android_action_execute 的以下七类既有动作接受同名 displayId，依据是 service 的目标路由与
既有模型白名单的交集；没有扩大动作面：

| action | 既有参数与路由依据 |
| --- | --- |
| ui.tap | x、y；固定 input -d N tap |
| ui.swipe | startX/startY/endX/endY、可选 durationMs；固定 input -d N swipe |
| ui.longClick | x、y、可选 durationMs；同点长时 swipe，不增加长按语义能力 |
| ui.scroll | direction、可选 amount；先读目标屏当前尺寸，再以 input -d N swipe 合成；读不到尺寸就拒绝 |
| ui.setText | text；固定 input -d N text，仅受限 ASCII |
| ui.pressKey | key；固定 input -d N keyevent，沿用 21 键白名单 |
| app.launch | package、可选 activity；固定 am start --display N，沿用既有准入 |

android_wait、android_assert、android_scroll_until 也接受 displayId，只看该屏的窗口：没有焦点的状态栏等系统窗口不参与；
屏上没有窗口时按空界面求值（notExists 成立，exists 与 uiStable 不成立），所以可以先等待再启动应用；
返回前会再核对一次归属，等待期间屏被关闭报 DISPLAY_NOT_FOUND，不会当成元素消失。滚动直到要求屏上有内容。

android_visual_target_propose 与 android_visual_action_execute 接受正整数 displayId（不接受 0，主屏请省略）。
虚拟屏的取证用该屏层级与 helper 截图，执行前重新取证比对，再用 input -d N 执行并检查该屏确有变化，
route 为 adb-display-input；落点被输入法或弹层盖住时返回 CANDIDATE_INVALID，显示旋转时返回 SCREEN_INVALID。

`android_bridge_action` 与 `android_bridge_set_text` 接受可选 `displayId` 和 `expectGeneration`。
显式 null 拒绝。前者仍只允许 ui.click、ui.longClick、ui.scrollIntoView、ui.nodeAction，
后者按选择器写入 Unicode。其它观察与 Bridge 工具仍拒绝 displayId，失败不得去掉参数改向主屏。
拖拽、连击、折线与深链的 --display 只在 CLI。app.stop、device.sleep/wake 不因目标显示而获准。

示例 tools/call 的 name 与 arguments：

~~~json
{"name":"android_display_create","arguments":{"device":"SERIAL","width":720,"height":1280,"dpi":240,"focus":"isolated"}}
{"name":"android_observe","arguments":{"device":"SERIAL","kind":"hierarchy","displayId":2}}
{"name":"android_action_execute","arguments":{"device":"SERIAL","action":"ui.tap","displayId":2,"x":200,"y":300}}
{"name":"android_display_close","arguments":{"device":"SERIAL","displayId":2}}
~~~

示例编号 2 须替换为实际返回值，坐标须从当前目标层级计算。

## 层级、空屏与无输出

按显示读取的 format 为 uiautomator-windows-xml，根为 displays，只含精确编号对应的
一个 display 及其 window/hierarchy/node；完整校验全部 XML 后才筛选。窗口可能包含系统窗口，
仍需按包定位。重复编号、畸形、截断或超过 8MiB 都失败，绝不返回其它显示。

| 错误码 | 含义与处理 |
| --- | --- |
| DISPLAYD_HELPER_MISSING | 构建并明确指定本地 helper |
| DISPLAYD_NOT_RUNNING | 操作员经 CLI start 后再调用 |
| DISPLAYD_IDENTITY_MISMATCH | 核查进程、socket 或产物冲突，停止操作 |
| UNSUPPORTED_API | 创建/管理要求 API33+，不降级 |
| CAPABILITY_UNAVAILABLE | dump --windows 所需 API 不能可靠确认或低于 API30 |
| DISPLAY_NOT_FOUND | 目标确实不归 helper 所有；重新 list，不能回退主屏 |
| DISPLAY_EMPTY | 归属有效（或主屏 0），有效 XML 中没有该显示的窗口；先在该屏启动应用 |
| WINDOWS_UNAVAILABLE | UIAutomator 没有输出文件或输出为空，拿不到任何窗口；常见于主屏息屏且 isolated，唤醒主屏或用 steal 重建 |
| DEVICE_LOCKED | 等用户正常解除凭据锁，不自动输入凭据或绕过 |
| DISPLAY_ASLEEP | 关闭并重建显示，再启动应用；原屏内容会销毁 |
| FRAME_NOT_READY | 重新观察后可另发取帧请求，不重发输入动作 |

WINDOWS_UNAVAILABLE 只识别无输出及本次 UUID 路径的完整 ENOENT 诊断：兼容 exec-out
退出 0／stdout 合并诊断，以及退出 1／stderr 分离形态；相似文本、其它 cat 错误、截断、
超限、畸形 XML 保持拒绝。不带显示编号的旧路径不改。CLI 新显示错误走通用退出码 10，
MCP 保留相同 code；自动化按 code 分支，不靠英文消息猜测。

## 息屏、凭据锁与任务迁移

helper 每 2 秒向虚拟屏电源组上报活动，只能保住已唤醒的组；凭据锁定期间跳过，
不调用 wakeUp。锁定时拒帧 DEVICE_LOCKED，解锁后该组仍可能休眠并返回 DISPLAY_ASLEEP，
需要 close/create 重建；不会把旧屏应用内容搬回主屏。API33 groupAwake:null，
只能额外检查 Display.getState()，不能保证发现所有组休眠黑帧。SECURE 窗口仍由系统遮黑。

已在主屏运行的应用再向虚拟屏启动时，整个任务可能移过去，不自动另开实例。
观察和输入失败不提供主屏回退。手机熄屏时 App AI 的主屏会话暂停，副屏会话停止。

### 锁屏后继续运行（操作员显式开启）

```bash
aactl display start --device SERIAL --virtual-camera --json
aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --allow-when-locked --json
```

`--allow-when-locked` 让这块屏在手机锁屏时仍可被电脑查看和操作，用于锁屏挂机。打开后，任何能连上这台电脑 ADB 的人
都能在锁屏状态下操作该屏上的应用并看到画面，所以有以下限制：

- 默认关闭，只有 CLI 的 `display create` 能打开；MCP 的建屏工具没有这个参数，AI 打不开。
- 需要 API 34+，且 helper 由 `--virtual-camera` 启动以建立伴生设备关联；helper 用它创建锁状态为始终解锁的虚拟设备。
  系统不放行时返回 `UNSUPPORTED_API` 并说明原因，不会退回普通屏。
- 创建后手机通知栏出现提示；手机锁定后再次解锁时，helper 在 2 秒内自动关闭该屏，并把通知改为已关闭。
  `cmd notification` 发的通知可被划掉，划掉不影响自动关闭。
- 不能与 `--camera back` 同用。`display list` 每屏返回 `whenLocked`：`allow` 或 `pause`。

这一能力已在 API 34 与 35 模拟器上验证，真机还没有，见[设备验收清单](dd-remote-acceptance.md)第 6 步。

### 声音屏与声音探针（操作员显式开启）

```bash
aactl display start --device SERIAL --virtual-camera --json
aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --virtual-audio --json
aactl display audio-probe --device SERIAL --display N --seconds 3 --json
aactl assist --device SERIAL --display N --audio
```

`--virtual-audio` 把屏建在虚拟设备上，`assist --audio` 时用虚拟设备音频只采该屏应用、手机不出声；需要 API 34+ 与
`--virtual-camera` 启动的 helper，可与 `--allow-when-locked` 同用，不能与 `--camera back` 同用；`display list` 对这种屏
返回 `audio:"virtualDevice"`。普通屏也能转发声音，走按应用 uid 的播放采集，手机照常出声。
`audio-probe` 对两条路线各采集 1..3 秒（默认 3），只返回是否可用、字节数和峰值，不保存声音；只接受正整数屏。
这两个命令和 `assist --audio` 只在 CLI，MCP 没有对应入口。两条路线已在模拟器上验证，真机还没有，见验收清单第 8 步。

## 焦点实测与验收证据

设备为 osdk-test-35，API35/google_apis/x86_64，主屏320×640/160dpi、en-US、导航模式2，
虚拟屏720×1280/240dpi；只连接 emulator-5554，read-only 冷启动。
指纹为 google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys。

主屏新基线为 Settings 的 Add network 对话框，SSID 自动聚焦，空值提示语精确为
Enter the SSID，随后预置 Primary；不点击 Save，结束时按最新节点点 Cancel，
逐字比较前后网络列表。设置搜索进程 STATE CHANGE 的失败和旧夹具遮挡均保留为历史，
未把它们计为通过，亦未修改 fixture。

新基线两策略的逐步数据如下。完整原始记录、旧两组测量及失败证据索引见
[本规格进度](../.trae/specs/vdisplay-mcp-and-focus/progress.md) Round4/5、Round22之后。
主屏字符探针会恢复主屏焦点，表中的每步状态取自探针之前，不能把探针后的恢复误当隔离成功。


S=com.android.settings，F=dev.aiauto.fixture，C=com.google.android.deskclock；三项可见依次是mInputShown、显示0 IME Insets、显示0输入法窗口。主屏输入节点始终focused=true，焦点应用始终WifiDialogActivity。steal数据来自wifi-steal-focus-1，isolated来自B3；每步主屏探针均成功。

| 步骤 | steal 顶层/主屏焦点窗口/active/focused | steal IME客户端/显示；三项可见 | isolated 对应状态 | 主屏文本（探针前→后，两策略相同） | 虚拟输入 |
| --- | --- | --- | --- | --- | --- |
| 基线 | 0/Add network/true/true | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primary → Primarya | — |
| 启动helper/建屏 | 0/Add network/true/true | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primarya → Primaryab | — |
| 虚拟屏启动fixture | 2/null/false/false | F/2；否/否/否 | 0/Add network/true/true；S/0；是/是/是 | Primaryab → Primaryabc | 空 |
| 点按非输入区 | 2/null/false/false | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primaryabc → Primaryabcd | 空 |
| 点按输入框 | 2/null/false/false | F/2；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primaryabcd → Primaryabcde | 空 |
| ASCII Virtual | 2/null/false/false | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primaryabcde → Primaryabcdef | Virtual |
| 定向DELETE | 2/null/false/false | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primaryabcdef → Primaryabcdefg | Virtua |
| 不带显示DELETE后 | 0/Add network/true/true | S/0；是/是/是 | 0/Add network/true/true；S/0；是/是/是 | Primaryabcdef → Primaryabcdefh | Virtua |
| 虚拟屏启动时钟 | 2/null/false/false | C/2；否/否/否 | 0/Add network/true/true；S/0；是/是/是 | Primaryabcdefh → Primaryabcdefhi | — |

steal在启动/点按虚拟屏后主屏失焦；启动fixture和时钟时输入法收起，点按虚拟输入框后键盘在主屏可见但服务F/2。中间主屏探针会把IME客户端恢复S/0，所以部分行客户端仍是S；这不改变其顶层显示2/主屏失焦事实，与旧测量一致。不带显示DELETE前顶层已被探针恢复为0，故本时序落在主屏，不能外推任意键盘焦点状态。

isolated 新基线 B1/B2/B3 连续完整通过：每轮9步全部主屏判据、BACK→DISPLAY_EMPTY→重启、
息屏帧/输入/WINDOWS_UNAVAILABLE、唤醒层级恢复和 Cancel/网络不变。
steal 回归保留本规格 Round13 的三次冷启动：65秒保活、PIN往返、重建均通过，
其主屏判据是 Launcher/dumpsys，不使用设置搜索，因此此次不需重跑。
上一规格 seriesB 三次是更早的历史证据，不代替当前两策略验收。
三次样本不代表长期无 flaky，也不代表 API33/34、真机/OEM 或硬件键盘兼容。


### 真实MCP stdio三冷启动结果

| 轮次 | UTC起止 | transport | tools/call次数 | 结果 |
| --- | --- | --- | --- | --- |
| mcp-A1 | 2026-11-14T14:18:38.948Z → 2026-11-14T14:20:43.532Z | 16 | 64 | isolated/steal、全部观察/动作/管理、stdio退出/清理通过 |
| mcp-A2 | 2026-11-14T14:21:37.858Z → 2026-11-14T14:23:34.604Z | 18 | 64 | isolated/steal、全部观察/动作/管理、stdio退出/清理通过 |
| mcp-A3 | 2026-11-14T14:24:29.414Z → 2026-11-14T14:26:31.984Z | 19 | 64 | isolated/steal、全部观察/动作/管理、stdio退出/清理通过 |

三次都通过initialize/initialized、tools/list（20工具，无helper启停）及真实tools/call，非内存会话或CLI替代。每轮先在helper未启动时读显示0层级与PNG，再验证管理入口DISPLAYD_NOT_RUNNING；CLI启动helper后，通过MCP对两种focus分别创建、列表/状态核对、启动fixture、复位、点按/长按/滑动/ASCII/DELETE、层级/帧/主屏归属、关闭及DISPLAY_NOT_FOUND。每轮stdio退出0、清理为0，未设置PIN或修改系统设置。

## 复现入口

先单独启动一次模拟器并等 boot_completed=1；每个 run 结束均清理并关闭模拟器，
连续三次必须分别冷启动，失败从头计数：

~~~text
emulator -avd osdk-test-35 -read-only -no-snapshot -no-boot-anim -no-audio
node scripts/emulator/verify-virtual-display.mjs --device emulator-5554 --adb PATH_TO_ADB --aactl PATH_TO_AACTL --helper PATH_TO_HELPER_APK --fixture PATH_TO_LOCAL_DEBUG_FIXTURE_APK --run RUN_NAME
node scripts/emulator/measure-virtual-display-focus.mjs --device emulator-5554 --adb PATH_TO_ADB --aactl PATH_TO_AACTL --helper PATH_TO_HELPER_APK --fixture PATH_TO_LOCAL_DEBUG_FIXTURE_APK --mode mitigated --scenario acceptance --run RUN_NAME
node scripts/emulator/verify-virtual-display-mcp.mjs --device emulator-5554 --adb PATH_TO_ADB --aactl PATH_TO_AACTL --helper PATH_TO_HELPER_APK --fixture PATH_TO_LOCAL_DEBUG_FIXTURE_APK --run RUN_NAME
~~~

三个脚本分别用于 steal 息屏回归、isolated 与真实 MCP stdio。Windows 传真实 .exe 路径，
CLI 的 AACTL_ADB_PATH 指向实际 adb.exe；Git Bash 先 export MSYS_NO_PATHCONV=1。
只允许一次性模拟器：steal 回归会设置测试 PIN/超时并在 finally 恢复；输入基线脚本绝不保存网络。
失败先保存限额脱敏层级、截图、系统分段、实际响应与时间线，再清理。
制品在忽略的 scripts/emulator/build/ 下，不提交截图、APK 或缓存。

## 状态摘要

以下内容从根 README 移来，已同步 Bridge 动作范围。

`N` 使用 create 返回的编号。按显示的层级是窗口列表，`format=uiautomator-windows-xml`；
普通层级读取的是活动窗口，虚拟屏有焦点时可能返回虚拟屏内容。凭据锁定拒绝取帧；
组休眠后必须关闭重建，其上应用内容会销毁。已在主屏运行的应用向虚拟屏启动会整体
移过去。API33 无法查询显示组唤醒状态，真机/OEM 兼容性尚未验收。
MCP 已提供四个虚拟屏管理工具，以及带 displayId 的截图/层级/语义观察、七类既有动作、判据与视觉工具；
Bridge 选择器动作和文本写入也可指定显示。App 录制、CLI 脚本回放和 App 内 AI 会话支持选屏。focus 默认 isolated，保护主屏输入，
但虚拟屏没有输入法且主屏息屏时读不到层级；steal 可息屏挂机，会打断主屏输入法。
API33 两策略均无法隔离；0 明确主屏且不要求 helper。isolated 的 BACK 直接作用于应用，
空屏返回 DISPLAY_EMPTY；无窗口输出返回 WINDOWS_UNAVAILABLE。helper 协议已升 v2，
升级前先用旧 CLI 停止 v1 helper，再更新 CLI/helper 并启动。完整参数、选择建议与证据见本页上文。

API35+ 支持的设备可由操作员使用 `display start --virtual-camera`，再用
`display create ... --camera back` 和 CLI `camera set-image --display N --image PATH`
指定静态 PNG/JPEG，或用 `camera set-video --display N --video PATH` 指定循环播放的 MP4。MCP 创建屏支持可选 `camera:"back"`，启停、图片路径与相机权限
仍由操作员/用户处理。NX888J/API36 的isolated/fixture/640×480读回、切图和33分钟单流已由集成方与负责人验收；需用户默认设备+虚拟设备两处CAMERA授权。其它档位、steal读回、IME/息屏及自动重连真机效果仍待验，见[虚拟摄像头](virtual-camera.md)。
操作员可用`display stop --device SERIAL --keep-camera-association`保留关联供重启复用；
设备将常驻shell伴生关联及既有虚拟CAMERA授权，归还前以不带开关stop移除（无helper也可）。
b6956单机已验证关联10及虚拟CAMERA授权跨手机/helper重启保留，无新权限框且实际读回；不保证其它ROM或新关联继承，MCP不开放此开关。
摄像头屏关闭先移除显示、最多等6秒流关闭再注销；VIRTUAL_CAMERA_BUSY时保留helper/关联，
请操作员让应用释放相机再重试。出流时禁止kill helper；A16系统卡死可能只能由负责人重启恢复。
2026-11-19集成方以70f8ae3构建在b6956单机验证：close、带开关stop、默认stop三种出流拆除路径各1次未卡死；BUSY实际触发/人工恢复、两屏shutdown及创建残留仍待验，不能外推所有时序安全。
