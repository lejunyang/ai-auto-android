# 虚拟屏中文输入决策规格（待批准）

功能用途：记录 N60.10 / 改进方案 P4 的方案比较与推荐，供负责人批准后再实现；批准前不写实现代码。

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

## 需要负责人决定

1. 是否同意方案 A，以及整框替换语义是否可接受（可选：读回原文本后在光标处拼接再整框写入，但会丢失输入法组合状态）。
2. Bridge 未安装或未开启无障碍时，assist 是否只报错，还是提示用户去开启。

## 批准后的验收

- JVM/Go 单测：协议 `displayId` 解析、目标屏无焦点或焦点不可编辑时拒绝、主屏未指定时行为不变。
- 模拟器 API 33/34：虚拟屏 fixture 输入框写入中文与 emoji 后读回一致，主屏输入框内容不变。
