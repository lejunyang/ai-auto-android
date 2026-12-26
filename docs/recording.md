# 录制与回放

当前录制是“从 AccessibilityEvent 推断语义动作”，不是触摸屏事件的透明复制。
自动录制适合普通原生表单和稳定控件；游戏、自绘 Canvas、高度动态列表可能缺少
语义事件。编辑器可补显式视觉步骤，但回放还需当前运行的新鲜授权与后置验证，
不能把保存坐标视为长期授权。

## 使用前提

- Android 11 / API 30 及以上；
- 用户已在 App 内接受无障碍醒目披露；
- 已配置一个或多个目标包，并在系统设置中手动启用无障碍服务；
- 录制开始时再次选择目标应用；其他包的事件会被忽略；
- 回放时目标应用必须位于允许列表且保持前台。

Android App 可创建、复制、编辑步骤/名称/说明、重排/启停、Undo/Redo、dry-run、
保存和删除脚本；能力见 [N41 接线规格](../.trae/specs/n41-authorized-editor-production/spec.md)。
截图点选要求调用方显式注入短生命周期 observation，普通入口默认不显示截图 surface。
电脑端可以列出脱敏摘要，
再由人工按 UUID 回放，但不能读取步骤、变量或 secret：

```bash
aactl bridge open --device SERIAL --json
aactl recording list --device SERIAL --json
aactl recording replay --device SERIAL \
  --script 123e4567-e89b-42d3-a456-426614174000 --json
aactl bridge close --device SERIAL --json
```

## 选择录制屏幕

默认只录主屏。系统存在其它可见显示时，在开始前选择“录制屏幕”，用电脑端显示列表核对编号。
App 无法验证 helper 归属。API 33+ 按事件显示编号过滤。API 30–32 只有默认显示时直接归主屏，
有其它显示时按窗口编号反查，窗口已关则核对录制期间是否在该屏读到过它，仍查不到时不收录。
关屏会停止录制，已录步骤可以保存。显示编号不会写入脚本。
电脑端用 `recording replay --display N` 指定本次显示，先在目标屏启动应用。
详见[定屏步骤与错误处理](virtual-display.md#按显示录制和回放)。

## 当前有效录制范围

映射器包含以下事件到动作的转换：

| Accessibility 事件 | 脚本动作 |
| --- | --- |
| `TYPE_VIEW_CLICKED` | `ui.click` |
| `TYPE_VIEW_LONG_CLICKED` | `ui.longClick` |
| `TYPE_VIEW_TEXT_CHANGED` | `ui.setText` |
| `TYPE_VIEW_SCROLLED` | `ui.scroll` |
| `TYPE_WINDOW_STATE_CHANGED`、`TYPE_WINDOWS_CHANGED` | `ui.wait`，等待包名 |

发布配置订阅上述六类事件，录制期间另外订阅 `TYPE_WINDOW_CONTENT_CHANGED`，只用来判断保留的
语义树是否过期，停止录制即取消。服务只处理录制运行时已挂载且目标包匹配的事件，并在
接收时转换到与录制开始时间一致的墙钟时间轴。

### 点完就换窗口的步骤

系统会攒 100 ms 才送达事件。点击若关掉弹窗或切换页面，此时窗口已不在，事件取不到来源节点。
录制期间 App 因此在内存里保留目标窗口最近几次脱敏后的语义树，用点击之前的那一次找回控件：

- 窗口编号、包名、类名、文字和内容描述必须全部一致，且只有一个可点（或可长按）的候选；
- 树在点击前 300 ms 以上就已变化且还没重新读取时视为过期，不采用；
- 含敏感内容的节点无法核对，直接算作不唯一。事件里的文字只用于核对，不写入脚本。

找不回来时不猜，草稿在原位置留下 `recording.gap`，界面显示“这里有一步没录到”和缺少的操作类型
（点击、长按或输入文本），不保存目标和文字。带缺口的脚本可以保存，但回放会在执行任何动作前以
`STEP_NOT_RECORDED` 拒绝。请重新录制，确认不需要这一步时在编辑器里停用或删除标记。

语义树只在录制时读取，两次读取至少间隔 250 ms，读取较慢时间隔随之拉长。停止录制后立即清空。

### 系统操作

Back、Home、Recents 由 App 的 Accessibility 执行器成功提交后，会经
`RecordingRuntime` 进入主屏录制的去重状态机。用户通过物理按键或系统导航手势触发的
全局动作没有可靠 Accessibility 事件，因此不会伪装成已录制步骤。

录制期间若有 Bridge 动作打开通知栏或快捷设置、收起通知栏、锁屏或打开电源菜单，脚本不支持回放：
面板打开后读不到目标应用，回放必然停在半路，锁屏后也不能继续。这些操作在原位置留下 `recording.gap`，
`event` 记录是哪种操作，界面显示“脚本不支持的系统操作”。它们不影响保存，回放规则与没录到的步骤相同，
确认不需要时停用或删除标记即可。若后面有用来关闭面板的 Back 步骤，要一起停用，否则它会作用在目标应用上。

Home 和 Recents 适合放在脚本最后，例如做完后回到桌面。它们执行后目标应用离开前台，因此录制时不加默认后置等待，
回放时改为等目标应用离开前台，最多 2 秒，再处理后一步。旧脚本里这两种步骤的 `uiStable` 等待同样不采用，
手动设置的其他条件照常检查。后面还有步骤时仍要求目标应用在前台：在该步原有的等待时间内没有回来，就在提交动作前停止，
错误码 `TARGET_APP_LEFT`，`message` 指出是哪一步离开了应用。录制期间从桌面或最近任务点回目标应用的那一下不属于目标包，
不会录下来，所以这类脚本通常要停用离开的步骤。

## 脚本模型

脚本使用 schema `1.1`，核心结构为：

```text
AutomationScript
  id, schemaVersion, revision, name, description, targetPackages, createdAt, updatedAt, provenance
  requirements, environment?, variables[], steps[]

RecordedStep
  id, recordedAtMs, provenance, enabled, action, visualTarget?, notes?, waitBefore?, waitAfter?, retry, failurePolicy
```

默认要求 `minApiLevel: 30`、`accessibility.snapshot` 和
`accessibility.action`。每个脚本最多 32 个目标包、10,000 个步骤；名称最多
128 字符。

脚本以 JSON 存在 App 私有目录 `filesDir/recordings`，使用文件锁、revision 乐观锁、
临时文件、备份与原子替换，冲突不会覆盖较新版本。
App 禁用 Android 备份和设备迁移数据提取。读取时支持从内部旧格式 `0.9` 或无
版本格式，以及 `1.0` 迁移到 `1.1`；未知版本明确失败。

## 事件归并

- 同一动作和参数在 350 ms 内重复出现时去重；
- 同一目标的连续文本变化在 1,000 ms 内合并，只保留最后值；
- 除 `ui.wait`、Home、Recents 和缺口标记外，步骤默认追加“UI 在 300 ms 内保持稳定”的 `waitAfter`；
- 默认条件超时 5,000 ms；
- 失败策略为 `stop`，可表达 `requestIntervention`。

这些等待通过每 100 ms 重新抓取语义树实现，不按录制时间固定 sleep。

## 回放等待与重试

省略显示、显式 0 和虚拟屏使用同一套规则：

- 每步动作前最多等 2 秒，直到目标应用在前台、目标节点出现，且上一动作的触摸归因已经结束。
  步骤带 `waitBefore` 时先满足该条件；
- 等待和断言遇到窗口短暂缺失或前台包切换会继续轮询到超时，锁屏、丢屏和未授权立即停止；
- 每步动作至多提交一次。动作交给系统后，无论被拒绝、取消、超时还是后置条件不满足都不再重发，
  节点手势失败后也不换录制坐标补点；
- `retry` 只用于提交之前目标又丢失的情况（窗口、前台包或选择器），默认最多查找 2 次，间隔 250 ms。

### 停用的步骤

编辑器里停用的步骤视同不在脚本里：不执行、不等待，不要求输入它的密钥，也不为它申请视觉授权。
定屏能力检查和缺口检查同样跳过它，因此停用 `recording.gap` 后脚本可以回放，是否缺得起这一步由用户判断。
报告仍按脚本顺序列出这些步骤，`status` 为 `skipped`，`attempts` 为 0。`succeeded` 只看启用的步骤。
全部步骤都停用时什么也不执行，`succeeded` 为 `false`，每步带错误码 `NO_ENABLED_STEPS`。

### 后置条件失败

后置条件失败时报告保留 `route`，`message` 以 `Action submitted.` 开头，表示动作可能已经生效，
重新观察后再决定是否继续。

## 选择器

录制器为有源节点构造以下信息：

1. 目标包名；
2. 资源 ID，权重 `0.45`，生成时标为必需；
3. 内容描述，权重 `0.25`；
4. 非敏感文本，权重 `0.20`；
5. 从 class 推导的角色，权重 `0.10`；
6. SHA-256 节点指纹，权重 `0.15`；
7. 节点 `recordedBounds` 和中心相对点 `(0.5, 0.5)`。

匹配分数是命中权重占总权重的比例。默认最低分数为 `0.70`；第一、第二候选的
差值小于 `0.15` 时视为歧义，除非指纹分数至少拉开 `0.25`。必需选择器不匹配
时，该节点直接排除。

匹配器支持 `ancestor` 和 `normalizedScreenPoint`，但当前录制器不生成这两项。
资源 ID 被记录为必需可以降低误点，但应用升级后 ID 改名会让旧脚本明确失败。

### 动作路由

普通 Bridge 动作路由的优先级为：

```text
节点 performAction
  -> 已匹配节点中心手势
  -> recordedBounds 内相对坐标
  -> 屏幕归一化坐标
```

歧义选择器不会进入坐标回退。当前回放引擎会在执行语义动作前先做
选择器预检，并允许窗口和目标节点在 2 秒内就绪。低于阈值或歧义会以 `SELECTOR_LOW_CONFIDENCE` 或
`SELECTOR_AMBIGUOUS` 失败。因此录制脚本当前不会在语义预检失败后自动使用保存
的坐标。显式 visual/coordinate/manual 来源的 tap、long-click、swipe 另走 N45
视觉路径，并由 [fresh rebind](../.trae/specs/n47-recording-visual-rebind/spec.md)
绑定本轮 run/script/revision/step、目标、屏幕和新观察；缺端口或授权时失败关闭，
不会回落到旧像素。报告中的 `route` 是实际成功执行的路由。

## Secret

文本事件满足任一条件时视为敏感：

- `AccessibilityEvent.isPassword`；
- 节点状态为 password 或 sensitive；
- 快照脱敏器从资源 ID、文本或内容描述识别出密码、验证码、PIN、支付、银行卡、
  CVV 等中英文敏感关键词。

敏感文本不会写入脚本。录制器保存：

```json
{
  "type": "ui.setText",
  "params": {
    "target": {},
    "secretRef": "input-<fingerprint-prefix>"
  }
}
```

并在 `variables` 中声明对应的 `type: "secret"`。敏感目标不会生成文本选择器。

App 回放详情页要求用户为每个引用临时输入值；值只存在当前页面内存和本次回放
调用中，不写回脚本。离开详情页后 UI 状态丢弃。

当前桌面限制：

- CLI/MCP 回放请求不接受 secret 值；
- Bridge Android 实现拒绝 `recording.replay` 的 `variables` 参数；
- Bridge 回放使用的 `SecretResolver` 固定返回 `null`。

所以含 `secretRef` 的脚本只能从 App 详情页回放；CLI 回放会以单步 `SECRET_REQUIRED`
失败，MCP 回放工具则在执行前统一返回 `CONFIRMATION_REQUIRED`。不要把密码、验证码
或 token 改成字面量写入脚本，也
不要通过直接 ADB 文本命令绕过。

## 回放报告

回放在首个失败步骤处停止，返回：

```text
scriptId, startedAtMs, finishedAtMs
succeeded, requiresIntervention
steps[]:
  stepId, status, attempts, route?, matchScore?, errorCode?, message?
```

需要重点处理：

- `SELECTOR_LOW_CONFIDENCE`：没有候选达到 `0.70`；
- `SELECTOR_AMBIGUOUS`：多个候选无法唯一确定；
- `STEP_NOT_RECORDED`：脚本含未录到的步骤，未执行任何动作；
- `SECRET_REQUIRED`：本次回放未提供 secret；
- `CONDITION_TIMEOUT`：等待或断言条件超时；
- Accessibility 错误：目标包改变、窗口不可用、动作或手势失败。

`requiresIntervention` 只在失败步骤的 `failurePolicy` 为
`requestIntervention` 时为 true；即使为 false，只要 `succeeded` 为 false
也必须停止，不能跳过失败步骤。

## 已知限制

- 显式全局动作只覆盖由 App Accessibility 执行器发起的 Back、Home、Recents；
  物理系统导航不会被录制。
- App 在点击回调里同步关掉自己的窗口时，系统不会发出点击事件（API 35 模拟器已确认）。
  App 对此毫无线索，草稿里也不会有缺口标记，保存前请核对步骤是否齐全。
- 来源已失效的滚动不收录也不留标记：窗口关闭时列表会自行滚动，无法与用户操作区分。
- 没有原始触摸、多点触控、自由手势、按键序列、分支、循环或子流程。
- WebView、自绘控件和游戏可能没有可用 Accessibility 节点或稳定事件。
- UI 树最多复制 64 层、4,000 个节点；Bridge 输出还会按请求深度 1..100
  截断展示，底层快照的 64 层上限不会因此提高。
- `FLAG_SECURE`、系统保护页面和不可访问窗口可能为空或缺少内容；不得绕过。
- Store/编辑器领域层已有严格导入、脱敏导出与预览；当前 Compose 页面没有外部文件
  导入导出入口。不能把领域 API 当成用户已可操作的 UI。
- 电脑端 `recording list` 只返回脱敏摘要，不能读取或编辑脚本步骤、变量和 secret。

## 隐私操作

- 录制前关闭通知浮层并离开支付、登录、恢复账号和私密消息页面。
- 仅选择完成任务所需的目标包。
- 回放前检查脚本目标包、步骤和所有外部副作用。
- 选择器不唯一、目标包变化或结果未知时停止，不以猜测坐标继续。
- 原始截图、UIAutomator XML 和语义树都可能包含敏感数据，不提交到 Git。

参考：

- [AccessibilityEvent](https://developer.android.com/reference/android/view/accessibility/AccessibilityEvent)
- [AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService)
- [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE)
- [Google Play AccessibilityService API 政策](https://support.google.com/googleplay/android-developer/answer/10964491)
