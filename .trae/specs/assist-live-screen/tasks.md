# 浏览器实时画面与人工操作任务

## T1 共享屏幕定位与截图修复

- [x] 解析 SurfaceFlinger 物理 ID 和活动逻辑显示 0，保留单屏抓取参数，异常时重定向设备端 stderr。
- [x] 用 fake adb 固定单屏、双屏、异常输出和旋转尺寸，保留现有 CLI 截图入口。真机验证三星双物理屏 PNG。

允许修改 `internal/adb/` 中截图和显示识别及相关测试，以及现有 CLI 截图参数测试。T2 依赖统一屏幕结构。失败时取消设备抓取、删除临时 PNG，单独回滚本阶段。建议提交 `fix(adb): capture screenshots on multi-display devices`。

## T2 人工会话

- [x] 接入命令与单行公告，监听回环，验证 token 和有界 RFC 6455 消息。
- [x] 按查看者启动 JPEG 或 H.264，广播屏幕变化并回收录像；取证覆盖分片、静止末帧、队列丢帧及编码回落。
- [x] 串行执行类型化输入，覆盖手势阈值、坐标夹取、分辨率变化、操作权、只读和队列清理。
- [x] 真机验证 JPEG、H.264、静止加入、归一化点按、手势回执和退出清理。

允许修改 `internal/assist/`、`internal/cli/`、`cmd/aactl/` 和会话专用 ADB 传输、按键与录像支持。人工操作只使用预先选定的公共设备；折叠需要有人接触设备，不能由 ADB 安全替代。失败时取消会话、回收本会话的 ADB 与 screenrecord，前台回到桌面并删除临时产物。建议提交 `feat(cli): add assist live screen channel`。

## T3 文档与集成

- [x] 发布使用说明和 v1 线协议，链接根文档与命令导航，记录 N54 剩余范围。
- [x] 把内嵌 HTML 纳入 `make comments`。

允许修改 `docs/`、根与命令 README、中文注释检查器以及本规格的四个文件。文档与 T2 后段可以平行准备，集成点是核对真实 CLI/WS 行为与同一份 v1 协议。规格状态只由后端执行者更新。最终查看页由对应 worktree 替换占位文件。失败时只撤回本阶段文档和检查器改动，保留已验收的实现及历史记录。建议提交 `docs(assist): document viewer and host protocol`。
