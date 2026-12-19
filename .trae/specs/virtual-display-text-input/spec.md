# 虚拟屏中文输入规格

功能用途：记录 N60.10 / 改进方案 P4 的方案比较、负责人 2026-12-18 的批准结论与实现契约。

## 现状

- `input text` 只能可靠传 ASCII，`internal/adb/direct.go` 拒绝非 ASCII；isolated 虚拟屏没有输入法。
- App Bridge 的 `ui.setText` 走无障碍 `ACTION_SET_TEXT`，支持任意 Unicode，但只看主屏窗口，不接受 `displayId`。
- 路线图要求：不伪称键盘显示、不借剪贴板绕过，失败时明确拒绝，主屏行为不变。

## 候选方案

| 方案 | 做法 | 优点 | 代价与风险 |
| --- | --- | --- | --- |
| A Bridge 按显示写文本 | Bridge 无障碍服务用 `getWindowsOnAllDisplays()`（API 30+）找到目标屏的焦点可编辑节点，`ACTION_SET_TEXT`；协议给 `ui.setText` 加可选 `displayId` | 复用已授权的 Bridge 与现有 Unicode 通道；不碰输入法设置 | 需要 Bridge 已安装并开启无障碍；`ACTION_SET_TEXT` 是整框替换，不是在光标处插入，组合输入法场景不适用 |
| B displayd 内 UiAutomation | shell 身份的 displayd 自建 UiAutomation 连接，对目标屏焦点节点 `ACTION_SET_TEXT` | 不依赖 App 安装 | 系统同一时刻只允许一个 UiAutomation 连接，会和 `uiautomator dump`（层级、断言、等待都在用）互相顶掉；隐藏 API 反射，OEM 差异大 |
| C 自带 IME | 安装专用输入法，用 `wm set-display-ime-policy` 让目标屏显示它，经输入连接 `commitText` | 光标处插入，最接近真人输入 | 要切换用户的默认输入法或改显示 IME 策略，属于设备设置改动；isolated 屏的 IME 策略各版本行为不一 |

## 推荐

先做 A：改动集中在 Bridge 协议与 Android 无障碍后端，assist 的文字输入在 `--display N` 且 Bridge 声明能力时改走 Bridge，
否则保持 ASCII 限制并对非 ASCII 明确报错。B 因与 `uiautomator dump` 冲突不建议；C 留作需要光标插入时的后续项。

## 负责人决定（2026-12-18）

1. 采用方案 A，并要求光标处插入：读出焦点输入框原文与选区，在光标处拼接（有选中则替换选中），整框写回后把光标放到新文本之后。
2. 只用拼接，不用剪贴板。读不到原文（密码框、显示提示文字）时退回整框替换，并在应答 `mode` 中如实报告 `replace`。
3. Bridge 未建立会话或未开启无障碍时，assist 只打印提示并对非 ASCII 报错，不阻止查看。

## 契约

- Bridge 新方法 `text.insert`，参数 `{displayId, text}`，均必填且不接受其它字段；displayId 为非负整数，text 为 1..10000 UTF-8 字节。
  能力位 `text.insert`，limits `maxBytes`。应答 `{displayId, packageName, mode, cursor, selectionSet}`。
- App 侧用 `getWindowsOnAllDisplays()` 取该屏窗口，先看获得焦点的窗口，取 `FOCUS_INPUT` 节点；节点不在目标包白名单内拒绝，
  不可编辑拒绝，没有焦点拒绝（可重试）。拼接时选区端点不拆代理对；长度过滤截断后光标按实际长度收回。
- Go `bridge.Service.InsertText` 先校验再调用；assist `--display N` 启动时用 `device.info` 探测能力，公告 `device.unicodeText`，
  非 ASCII 文字走 Bridge，ASCII 仍走 `input -d N`，回执带 `mode`，不把包名转给浏览器。

## 验收

- JVM/Go 单测：拼接、选区替换、越界、代理对、读不到原文退回替换；方法参数校验与能力位；Go 校验与转发；assist 路由与回执。
- 模拟器 API 33/34：虚拟屏 fixture 输入框写入中文与 emoji 后读回一致且光标在新文本后，主屏输入框内容不变。
