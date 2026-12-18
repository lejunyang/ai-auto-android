# MCP 配置

本页从根 README 拆出，内容未改。

`aactl mcp serve` 通过 stdio 暴露 20 个类型化工具，其中视觉候选工具只读且不会执行
动作。MCP 客户端可使用以下通用配置；
`command` 必须是客户端实际可访问的可执行文件路径，或已在其 `PATH` 中的
`aactl`：

```json
{
  "mcpServers": {
    "android": {
      "command": "aactl",
      "args": ["mcp", "serve"]
    }
  }
}
```

MCP 不提供 ADB 配对、Bridge 建立、权限授予或任意 shell。先由用户通过 CLI 和
App 建立所需信任，再让 MCP 使用已协商的类型化能力。录制列表通过
`android_observe` 的 `kind=recordings` 读取；兼容保留的
`android_recording_replay` 始终返回 `CONFIRMATION_REQUIRED` 且不执行回放。

## 远程主机上的设备

已有受信任 SSH 主机时，可让 MCP 通过 SSH stdio 启动该主机上的 `aactl`。
ADB、Bridge forward 和会话文件均留在设备所在主机，客户端不需要开放 ADB 或 Bridge
网络端口。先在该主机完成设备授权与 `bridge open`；首次 SSH host key 验证也由操作员完成。

```json
{
  "mcpServers": {
    "android-remote": {
      "command": "ssh",
      "args": ["-T", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
        "control-host", "/opt/ai-auto-android/aactl", "mcp", "serve"]
    }
  }
}
```

`control-host` 是用户已有的 SSH 配置别名，路径替换为远端实际路径；远端会话使用同一
操作系统账户。stdout 必须只输出 MCP，远端 shell 启动脚本不要打印欢迎文本。此配置复用
现有 stdio 协议，尚未做真实 SSH/设备端到端验收。内置 LAN 目前仍为邀请、认证和只读
探针入口，未接入 CLI/MCP 持续控制；详见[控制能力评估](control-assessment.md)。
不要把 `ADB_SERVER_SOCKET` 指向远端作为 Bridge 远控方案：当前 Bridge 客户端始终连接
本机 `127.0.0.1` 的 forward 端口，doctor 也检查本机 5037。
