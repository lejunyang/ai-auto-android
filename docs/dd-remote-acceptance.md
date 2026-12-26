# DD-Remote 改进项设备验收清单

本清单用于在真机或模拟器上验收参考 DD-Remote 的各项改动。2026-12-26 已在 API 33 至 35 模拟器上跑过，
结果在各规格的 `progress.md`；**真机还没有跑过**，另缺第 2 步的触屏浏览器双指缩放和第 8 步的扬声器旁听。
每一步通过后，在对应规格的设备验收项上打勾，并附上设备型号、Android 版本和命令输出。

## 0. 准备

- 一台 Android 13（API 33）及以上的测试机或模拟器，不含敏感数据。Android 14 与 15 各测一台更好。
- 在分支上执行 `make build`，得到 `bin/aactl` 和匹配的 helper。
- 第 4 步需要 App：按[真机 USB 验收](device-usb-acceptance.md)第 3、5、6 节安装 App、把 `dev.aiauto.fixture`
  加入允许操作的应用、开启无障碍，并安装夹具：`./android/gradlew -p android --no-daemon :device-fixture:installDebug`。
- 下文 `SERIAL` 换成 `aactl devices list --json` 里的设备，`N` 换成 `display create` 返回的编号。

```bash
./bin/aactl display start --device SERIAL --json
./bin/aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --json
./bin/aactl action launch --device SERIAL --display N --package dev.aiauto.fixture --activity .MainActivity --json
```

## 1. 浏览器查看与点按（P1）

1. 运行 `./bin/aactl assist --device SERIAL --display N`，在浏览器打开首行公告里的 `url`。
2. 通过：画面是虚拟屏上的夹具，不是主屏；公告的 `device.displayId` 等于 N。
3. 点夹具里的按钮。通过：虚拟屏上有反应，主屏没有任何变化。
4. 另开终端执行 `./bin/aactl display close --device SERIAL --display N --json`。通过：浏览器提示屏已关闭，画面和输入暂停，
   没有切到主屏。重新 `display create` 后继续下面的步骤。

## 2. 跟手触摸（P2）

1. 公告里 `device.liveTouch` 应为 true；为 false 时检查 stderr 的 `live touch unavailable` 原因。
2. 在夹具的列表上按住慢慢拖动。通过：设备上列表跟着手指实时滚动，而不是松手后才动。
3. 拖到一半直接关掉浏览器标签页，再回到 assist 页面点一个按钮。通过：按钮正常响应，没有一直按住的手指。
4. 拖到一半在另一个查看页接管操作权。通过：原来的拖动被取消，新持有者的点按正常。
5. 用手机或平板的浏览器打开查看页（公告 `device.multiTouch` 为 true），在能缩放的页面上双指捏合。
   通过：设备上的内容跟着缩放；先抬起任意一根手指再抬起另一根，之后单指点按正常。

## 3. H.264 推流（P3）

1. 运行 `./bin/aactl assist --device SERIAL --display N --codecs h264`。通过：不报错，公告 `codecs` 含 `h264`，
   浏览器模式为 h264，画面比 JPEG 流畅。
2. 保持查看 4 分钟。通过：180 秒左右画面不中断、不黑屏。
3. 推流期间另开终端执行 `./bin/aactl observe screenshot --device SERIAL --display N --output during.png --json`。
   通过：截图成功，内容与浏览器一致，推流不中断。
4. 退出 assist 后再次执行第 1 步。通过：能再次推流，没有“屏已在推流”的错误。

## 4. 虚拟屏中文输入（P4）

1. 在 App 里开启桌面桥后执行 `./bin/aactl bridge open --device SERIAL --json`，再启动 assist（同第 1 步）。
2. 公告的 `device.unicodeText` 应为 true；为 false 时检查 stderr 的 `non-ASCII text unavailable` 原因。
3. 点夹具输入框，先输入 `abcd`，再把光标放到 `b` 和 `c` 之间，输入 `中文😀`。
4. 执行 `./bin/aactl observe hierarchy --device SERIAL --display N --json`。通过：输入框文字为 `ab中文😀cd`，
   再输入一个字时它紧跟在 `😀` 后面；回执 `mode` 为 `insert`。
5. 夹具没有密码框；有带密码框且已加入允许列表的测试应用时，在密码框输入中文。通过：回执 `mode` 为 `replace`，框里只有新输入的文字。
6. 让虚拟屏上没有获得焦点的输入框时输入中文。通过：页面提示错误，主屏上的输入框内容不变。

## 5. 动作绑定界面代号（P5）

1. 执行 `./bin/aactl observe hierarchy --device SERIAL --display N --json`，记下 `generation`。
2. 界面不动，执行 `./bin/aactl action tap --device SERIAL --display N --x X --y Y --expect-generation G --json`。通过：点按执行。
3. 在夹具里切到另一页，再用第 1 步的代号执行同一命令。通过：返回 `OBSERVATION_STALE`，设备上没有点按。
4. 主屏不带 `--display` 重复第 1 到 3 步，结果相同。

## 6. 锁屏后继续运行（P10，先做可行性）

需要 Android 14 或以上的设备，最好是 Android 15，并设置了锁屏密码。

1. 停掉现有 helper，用 `./bin/aactl display start --device SERIAL --virtual-camera --json` 重新启动。
2. 执行 `./bin/aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --allow-when-locked --json`。
   - 成功：返回的 `whenLocked` 为 `allow`，手机通知栏出现 aactl 的提示。继续下面的步骤。
   - 返回 `UNSUPPORTED_API`：记下完整报错，这一项到此为止。这说明系统不允许 shell 建始终解锁的虚拟设备，需要另想办法。
3. 在这块屏上启动夹具，再另建一块普通屏。按电源键锁屏。
4. 对锁屏挂机屏执行截图和点按。通过：都成功，画面是应用内容而不是黑屏。对普通屏执行截图。通过：返回 `DEVICE_LOCKED`。
5. 用 `assist --display N` 看锁屏挂机屏。通过：锁屏期间画面和操作都正常。
6. 解锁手机，等 3 秒后执行 `./bin/aactl display list --device SERIAL --json`。通过：锁屏挂机屏已不在列表里，通知变成“已关闭”。
7. 检查 MCP：在 MCP 客户端调用建屏工具时带上 `whenLocked`。通过：请求被拒绝。

## 7. 虚拟屏语义快照（P7）

需要第 4 步的 Bridge 会话（`bridge open`）和装好的夹具，夹具 `dev.aiauto.fixture` 已在 App 的允许列表里。
其中一问是主屏息屏时 App 的无障碍服务能不能读到 isolated 虚拟屏：模拟器上可以，真机仍要确认。

1. 新建一块默认（isolated）屏并启动夹具，执行 `./bin/aactl observe semantic --device SERIAL --display N --json`。
   通过：`format` 为 `accessibility-windows`，`displaySnapshot.windows` 里有包名 `dev.aiauto.fixture` 的窗口，
   节点文字与夹具界面一致；`generation` 以 `s1-` 开头。
2. 同一屏执行 `./bin/aactl observe hierarchy --device SERIAL --display N --json`。通过：两者里可见按钮的文字和 bounds 一致。
3. 息屏可行性：执行 `adb -s SERIAL shell input keyevent KEYCODE_SLEEP`（手机不要设锁屏密码，或先关掉），等 3 秒后重复第 1 步。
   - 成功：记为「isolated 息屏可读」。
   - 返回 `CAPABILITY_UNAVAILABLE`，消息为 `No accessibility window is visible on the requested display`：
     记为「isolated 息屏不可读」，这不是故障，记下完整输出即可。
   然后用 `--focus steal` 新建一块屏做同样的息屏测试作对照，并 `adb -s SERIAL shell input keyevent KEYCODE_WAKEUP` 唤醒。
4. 代号绑定：拿第 1 步的 `generation` 执行
   `./bin/aactl action tap --device SERIAL --display N --x X --y Y --expect-generation S1代号 --json`，X、Y 取一个按钮的中心。
   通过：界面不变时执行；在夹具里切页后再用同一代号执行，返回 `OBSERVATION_STALE` 且设备上没有点按。
5. 设锁屏密码并锁定后重复第 1 步。通过：返回 `PERMISSION_DENIED`，消息说设备已锁定；解锁后恢复。
6. 在 App 里关掉无障碍服务后重复第 1 步。通过：返回 `CAPABILITY_UNAVAILABLE`，不会返回主屏的内容。
7. MCP：调用 `android_observe`，参数 `{"device":"SERIAL","kind":"semantic","displayId":N}`。通过：结果与第 1 步相同；
   同时带 `targetPackage` 时被拒绝。

失败时发回：失败那一步的完整命令输出、`./bin/aactl bridge info --device SERIAL --json` 的输出（看 `ui.snapshot.displayId`
能力是否为 true）、设备型号与 Android 版本，以及第 3 步记下的是可读还是不可读。

## 8. 虚拟屏声音转发（P11，先跑探针）

需要 Android 13（API 33）及以上；虚拟设备声音（第 1 小步）要 Android 14 或以上，Android 13 只能测普通屏。手机上准备一个会出声的应用
（例如浏览器里播一段视频，或音乐应用），下文的“出声应用”指它。整步不要在主屏上播放私人内容，探针会如实报告读到的电平。

1. 停掉现有 helper，用 `./bin/aactl display start --device SERIAL --virtual-camera --json` 重新启动，
   再执行 `./bin/aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --virtual-audio --json`。
   - 成功：返回的 `audio` 为 `virtualDevice`。记下编号 A。
   - 返回 `UNSUPPORTED_API`：记下完整输出，这台设备不支持虚拟设备音频，后面只测普通屏。
2. 另建一块普通屏，记下编号 B。在 A 和 B 上各启动出声应用并开始播放：
   `./bin/aactl action launch --device SERIAL --display A --package 包名 --json`（B 同理）。
3. 探针：分别执行 `./bin/aactl display audio-probe --device SERIAL --display A --json` 和 `--display B`。
   每条路线记下 `available`、`peak`、`code`、`message`。
   - 通过：A 的 `virtualDevice` 可用且 `peak` 大于 0；B 的 `playbackCapture` 可用且 `peak` 大于 0。
   - 探针期间手机通知栏出现 “aactl virtual display audio” 的通知，结束后变成 stopped。
   - 人在手机旁听：A 播放时手机扬声器应该没声音，B 播放时手机照常出声。
4. 主屏不串音：让出声应用只在主屏播放（虚拟屏上不播），对 B 再跑一次探针。通过：`peak` 为 0 或接近 0。
5. 浏览器收听：`./bin/aactl assist --device SERIAL --display A --audio`，打开公告里的 `url`，点右上角“声音关”。
   通过：按钮变“声音开”，几秒内听到 A 上应用的声音；手机有通知。关掉按钮 30 秒后，手机通知变成 stopped。B 同样测一次。
6. 停止条件：声音开着时，在另一个终端关掉该屏（`display close`），通过：浏览器提示声音已停止。设锁屏密码后对普通屏测一次锁屏，
   通过：锁定后声音停止，解锁后声音开着时会自动恢复。
7. 入口检查：`./bin/aactl assist --device SERIAL --audio`（不带 `--display`）应报 `INVALID_ARGUMENT`；
   MCP 客户端的工具列表里没有任何声音相关工具或参数。

失败时发回：两次探针的完整 JSON、`./bin/aactl display list --device SERIAL --json` 的输出、
`adb -s SERIAL shell cat /data/local/tmp/aactl-displayd.log` 里含 `audio` 的几行、设备型号与 Android 版本，
以及第 3 步里手机扬声器有没有声音。探针结果决定以后默认走哪条路线。

## 9. 收尾与回报

```bash
./bin/aactl bridge close --device SERIAL --json
./bin/aactl display stop --device SERIAL --json
```

通过：`display stop` 成功，设备上没有 `aactl-displayd` 进程。回报时每步写通过或失败；失败的步骤附上命令输出、
stderr 和 `/data/local/tmp/aactl-displayd.log` 的相关几行（先确认里面没有个人信息）。
