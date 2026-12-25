# 安装

本页从根 README 拆出，内容未改。

默认推荐 [Release](https://github.com/lejunyang/ai-auto-android/releases) 中的完整包，
已包含 CLI、同版 `aactl-displayd.apk` 和官方 Platform-Tools `37.0.3` 的 ADB 运行文件：

1. 下载匹配系统/架构的 `aactl_<version>_<os>_<arch>.zip`（Windows）或
   `.tar.gz`（macOS/Linux），核对同一 Release 的 `SHA256SUMS`，整体解压。
   保留顶级目录内的 `platform-tools/` 和 helper，不要只移走 CLI。
2. 连接设备并开启 USB 调试；由用户在设备端核对并接受当前电脑的 ADB RSA 指纹。
3. 在解压目录打开终端，运行以下命令；macOS/Linux 使用 `./aactl` 替换 `.\aactl.exe`：

```powershell
.\aactl.exe doctor --json
.\aactl.exe devices list --json
```

`doctor` 的 `adbPath` 和 `adbSource` 显示实际路径及来源。完整包优先使用同目录
`platform-tools/adb[.exe]`，无需安装 SDK 或调整 PATH；也可将整个解压目录加入 PATH。
含 `_slim` 的精简包保留 CLI/helper，需要自行准备
[官方 Platform-Tools](https://developer.android.com/tools/releases/platform-tools)，设置
`AACTL_ADB_PATH` 指向其 ADB，或将其加入 PATH。当前不再单独发布裸 CLI。

本机 `dev-71ea6f7` 实测下载大小（MiB，版本变化会有差异）：

| 平台 | 完整包 | 精简包 |
| --- | ---: | ---: |
| macOS arm64 | 11.02 | 2.83 |
| macOS amd64 | 11.23 | 3.03 |
| Windows amd64 | 7.33 | 3.09 |
| Linux amd64 | 7.53 | 2.99 |

电脑上另一版本 ADB 与随包 ADB 交替使用时，会互相重启 ADB 服务、打断连接。
可设置 `AACTL_ADB_PATH` 指向所有工具共用的同一个 ADB，或改用精简包。
随包官方二进制的来源、许可风险和校验流程见[安全与分发](security-distribution.md)。
本轮只在 Windows 实际运行包；macOS/Linux 仅核对归档结构与摘要，运行兼容性尚待验收。

从源码构建需要 Go `1.26.5`：

```bash
GO=/path/to/go make build VERSION=0.1.0
./bin/aactl version --json
```

Android App 需要 Android 11 / API 30 及以上。App 作为独立的 `ai-auto-android_<version>.apk`
位于同一 Release，不重复放进各平台包；它是 R8 裁剪后、用发布者密钥签名的 release 包。
`v0.0.1` 等早期 Release 发布的是约 72.63 MiB 的 `ai-auto-android_<version>_debug.apk`（调试签名）；
装过它的设备要先卸载旧 App 再安装新包，卸载会清除 App 内的设置与配对数据。签名配置、
本地构建签名包和升级说明见 [App 发布签名](release-signing.md)。源码 debug 产物仍位于
`android/app/build/outputs/apk/debug/app-debug.apk`，只用于开发与验证。

## 快速开始与无线调试

在设备上启用开发者选项和 USB 调试，连接数据线，并在设备端核对、接受当前电脑的
ADB RSA 指纹。所有设备操作都显式指定 `SERIAL`：

```bash
aactl version --json
aactl doctor --json
aactl devices list --json
aactl device info --device SERIAL --json
aactl observe screenshot --device SERIAL --output screenshot.png --json
aactl observe hierarchy --device SERIAL --json
```

- `aactl assist --device SERIAL` 在浏览器查看实时画面并人工操作设备。见 [使用说明](assist.md)。

Android 11+ 无线调试使用设备显示的两个不同 endpoint；配对码由交互式 stdin
读取，不要放进参数或日志：

```bash
aactl devices pair PAIR_HOST:PORT --json
aactl devices connect CONNECT_HOST:PORT --json
```

录制列表要求先开启桌面桥并建立 token 会话；语义观察和人工回放还要求在 App
中接受披露、配置目标包并手动启用无障碍服务：

```bash
aactl bridge open --device SERIAL --json
aactl bridge snapshot --device SERIAL --package com.example.app --json
aactl recording list --device SERIAL --json
aactl recording replay --device SERIAL \
  --script 123e4567-e89b-42d3-a456-426614174000 --json
aactl bridge close --device SERIAL --json
```
