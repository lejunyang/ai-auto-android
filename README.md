# AI Auto Android

让电脑上的你或 AI 助手看清并操作一台 Android 手机。设备控制都在本地完成，电脑经 USB 或无线调试直连手机。

AI Auto Android 由电脑端命令行工具 `aactl`、一个可选的 Android App 和几组 Agent Skills 组成。
只靠 ADB 就能截图、读界面、点按和输入；装上 App 并由你开启无障碍后，还能按控件语义操作、录制和回放。
它也能在手机后台开虚拟屏，让自动化在另一块屏上跑，不占用你正在用的主屏。

它面向开源侧载、内部测试和企业受控分发，不是可直接上架 Google Play 的版本。

## 能做什么

- **观察与操作：** 截图、读取控件树、点按、滑动、输入文字、按键、启动和停止应用。命令都是类型化的，不提供任意 shell。
- **浏览器里实时操控：** `aactl assist` 在浏览器打开设备的实时画面，可直接用鼠标操作，也能把画面转给宿主程序。
- **后台虚拟屏（Android 13+）：** 以 shell 身份运行的辅助进程 `displayd` 创建虚拟屏，应用可以在上面运行、被截图和操作，
  主屏可以息屏；浏览器里能实时查看、跟手拖动、看 H.264 画面，并输入中文。
- **语义操作与录制回放：** 装上 App 后，按 resource-id、文字或描述定位控件，读取无障碍树，录制并回放操作脚本。
- **给 AI 用：** `aactl mcp serve` 通过 stdio 暴露 20 个类型化工具，可接入支持 MCP 的客户端；
  另有三组可移植的 Agent Skills，教 AI 发现设备、观察界面和执行动作。
- **防止误操作：** 动作可以绑定刚读到的界面代号，界面变了就拒绝执行；支付、安装、授权等高风险操作直接禁止。

## 组成

| 部分 | 作用 |
| --- | --- |
| `aactl` | Go 编写的命令行工具，所有设备操作的入口，输出统一的 JSON |
| MCP 服务 | `aactl mcp serve`，把同一套能力以 MCP 工具提供给 AI 客户端 |
| `displayd` | 由 `aactl` 推送、以 shell 身份运行的辅助进程，负责虚拟屏、取帧、推流和触摸注入，不安装到系统 |
| Android App | 可选。无障碍服务、桌面桥、录制回放和应用内 AI 助理，权限都要你手动授予 |
| Agent Skills | `skills/` 下的三组技能，可装进兼容 Agent Skills 的客户端 |

注意应用内 AI 助理会把脱敏后的界面摘要发给你配置的 OpenAI 兼容服务；各条数据流见[架构与信任边界](docs/architecture.md)。

## 快速开始

1. 从 [Release](https://github.com/lejunyang/ai-auto-android/releases) 下载对应系统的完整包，核对 `SHA256SUMS` 后整体解压。
   完整包自带官方 ADB，无需另装 Android SDK。
2. 手机上开启开发者选项和 USB 调试，用数据线连接电脑，并在手机上确认这台电脑的调试指纹。
3. 在解压目录运行（Windows 用 `.\aactl.exe`）：

```bash
./aactl doctor --json
./aactl devices list --json
./aactl observe screenshot --device SERIAL --output screen.png --json
./aactl action tap --device SERIAL --x 200 --y 400 --json
./aactl assist --device SERIAL
```

`SERIAL` 换成 `devices list` 返回的设备。每条设备命令都要显式指定设备，避免误操作另一台。
无线调试、精简包、从源码构建和 App 安装见[安装](docs/installation.md)。

## 常用场景

**在后台虚拟屏上跑应用**

```bash
aactl display start --device SERIAL --json
aactl display create --device SERIAL --width 720 --height 1280 --dpi 240 --json
aactl action launch --device SERIAL --display N --package com.example.app --activity .MainActivity --json
aactl assist --device SERIAL --display N
aactl display stop --device SERIAL --json
```

`N` 是 `display create` 返回的编号。焦点策略、主屏息屏和虚拟摄像头见[虚拟显示操作](docs/virtual-display.md)，
浏览器操控细节见[浏览器人工操作](docs/assist.md)。

**接入 AI 客户端**

```json
{
  "mcpServers": {
    "android": { "command": "aactl", "args": ["mcp", "serve"] }
  }
}
```

MCP 不做配对、授权或任意 shell，这些信任要先由你用 CLI 和 App 建立。远程主机上的设备与能力边界见
[MCP 配置](docs/mcp.md)。

**按控件语义操作与录制回放**

在 App 里接受披露、选择允许操作的应用、开启无障碍并打开桌面桥后：

```bash
aactl bridge open --device SERIAL --json
aactl bridge snapshot --device SERIAL --package com.example.app --json
aactl recording list --device SERIAL --json
```

完整流程见[真机 USB 验收](docs/device-usb-acceptance.md)和[录制与回放](docs/recording.md)。

## 安全边界

- App 的无障碍服务、桌面桥、通知、悬浮窗等权限都由你手动授予，App 不能替你开启。
- 只能操作你在 App 里允许的应用；前台应用不在名单内、页面敏感或能力不可用时直接失败。
- 桌面桥默认关闭，只监听手机本机，每次用一次性短码建立有时限的会话。
- 支付、购买、安装、授权和系统安全设置被禁止；发送、提交、删除等动作需要当次确认。
- 截图和控件树可能含敏感内容，请用测试机或不含个人数据的账号。

权限清单、当前限制和分发要求见[安全与分发](docs/security-distribution.md)。

## 文档

| 文档 | 内容 |
| --- | --- |
| [文档导航](docs/README.md) | 全部文档的索引 |
| [安装](docs/installation.md) | 完整包与精简包、ADB 选择、无线调试、源码构建、App 安装 |
| [浏览器人工操作](docs/assist.md) | `aactl assist` 的用法、线协议与限制 |
| [虚拟显示操作](docs/virtual-display.md) | displayd、焦点策略、主屏息屏与验收状态 |
| [MCP 配置](docs/mcp.md) | 客户端配置、远程主机、能力边界 |
| [架构与信任边界](docs/architecture.md) | 组件、数据流和信任边界 |
| [协议 v1](docs/protocol.md) | CLI 信封、Bridge JSON-RPC 与错误码 |
| [安全与分发](docs/security-distribution.md) | 安全模型、App 权限、MVP 限制与分发 |
| [开发与验证](docs/development.md) | 工具链、测试入口与发布打包 |
| [故障排查](docs/troubleshooting.md) | 常见问题 |

## 开发

固定工具链为 Go `1.26.5`、JDK `21`、Android SDK `36`、AGP `9.1.1` 和 Gradle `9.3.1`。
常用入口是 `make test`、`make verify`、`make build` 和 `make android-verify`，详见[开发与验证](docs/development.md)。
Agent Skills 只编辑 `skills/`，再运行 `make skills-sync` 同步 Trae 镜像，规范见 [skills/README.md](skills/README.md)。

## 许可证

本项目以 [Apache License 2.0](LICENSE) 发布。
