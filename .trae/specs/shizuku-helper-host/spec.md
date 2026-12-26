# 手机端经 Shizuku 启动 displayd

功能用途：定义 App 如何借用户自己装好的 Shizuku，在手机上启动、查询和停止虚拟屏 helper。

## 背景与决策

displayd 需要 shell 身份，原来只能由电脑经 ADB 执行 `aactl display start`。手机重启后要重新连电脑才能恢复。
项目所有者在 2026-12-25 决定继续做 P6；改进方案里 P6 的第一步就是 Shizuku，因此路线图“有意不做”一栏里的
Shizuku 收窄为：**只允许用来启动、查询、停止 displayd**。Root、Device Owner 仍然不做，
无线调试自配对留待后续评估。

## 范围

- “我的 → 虚拟屏服务”页：显示 Shizuku 与 helper 的实际状态，按钮只有请求授权、启动、停止、重新检查。
- Shizuku 用户服务 `IDisplayHost`：只有 `status`、`start`、`stop` 三个无参数方法。
- App 内置与命令行同次构建的 displayd APK（debug 变体，和发布包里的 `aactl-displayd.apk` 相同）。

## 不做

- 不安装、不下载、不启动 Shizuku，不代点授权框，不做开机自启。
- 不支持 root 身份的 Shizuku 或 Sui；helper 只需要 shell，电脑端也只认 shell 属主。
- 不通过 Bridge、MCP、CLI 或 App AI 触发启动与停止。
- 不在手机上建屏、看屏或操作虚拟屏；这些仍由电脑端 `aactl` 完成，电脑需要能用 ADB 连接手机。
- 不从手机启动摄像头模式；它要先由电脑端建立伴生设备关联。

## 规则

1. 前提按顺序判断：Android 13 以上、Shizuku 已安装、正在运行、协议版本不低于 10、shell 身份、已授权。
   界面只显示第一个不满足的前提。Binder 断开或授权失效后立即清掉旧状态并停用按钮。
2. 用户服务不接收路径、命令、文件或摘要。helper 从 App 自己的 APK 读取，写到固定路径
   `/data/local/tmp/aactl-displayd.apk`：先写新建的临时文件并核对 SHA-256，再原子替换。
3. 启动命令与电脑端 `StartDisplayd` 逐字一致，由单测固定。
4. 连接固定套接字后先核对对端 uid 为 2000、进程名为 `aactl-displayd`，不符时报告“被占用”，
   不发送请求，也不停止或替换对方。
5. helper 已在运行时启动不做任何事，只报告它与内置版本是否一致；要换版本由用户先停止。
6. 停止使用协议内的 `shutdown` 并等它退出，之后才删除 APK 与日志；超时不强杀。
   摄像头模式的 helper 拒绝从手机停止，因为伴生关联只有电脑端能清理。
7. 离开页面即移除用户服务，手机上不留常驻的 shell 进程；已经启动的 helper 不受影响。

## 与电脑端的关系

同一发布版本的 App 与 `aactl` 内置同一份 helper，电脑端 `display start` 会认出它正在运行。版本不同时
`display start` 报 `DISPLAYD_IDENTITY_MISMATCH`，需要先停止（手机或电脑均可）再启动。

## 验收

- JVM 单测：前提归并、启动命令、身份核对、启动超时、停止被拒、摄像头模式、并发点击、授权中途撤销。
- 模拟器：用按 Shizuku 公开 AIDL 编写的测试服务端走完整界面流程，结果见 `progress.md`。
- 真机：真实 Shizuku（无线调试启动）、手机重启后的恢复、厂商后台限制，见 `tasks.md`。
