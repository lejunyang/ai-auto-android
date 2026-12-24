# 虚拟屏语义快照规格

功能用途：记录改进方案 P7 的现状、候选做法、推荐与待负责人决定的问题；批准前不写实现代码。

## 现状

- 主屏的 `observe kind=semantic` 走 App Bridge 的 `ui.snapshot`：无障碍服务的 `service.windows` 只看主屏，
  返回 `accessibility-tree` JSON，受目标包白名单约束。
- 虚拟屏（`displayId>0`）只支持 `screenshot` 与 `hierarchy`，`internal/service/display.go` 明确拒绝 semantic。
  hierarchy 用 `uiautomator dump --windows` 后按显示筛选（`internal/adb/direct.go`），格式 `uiautomator-windows-xml`。
- 已知缺口（[virtual-display](../../../docs/virtual-display.md)「层级、空屏与无输出」）：isolated 屏在主屏息屏时
  dump 没有输出，返回 `WINDOWS_UNAVAILABLE`；目前只能唤醒主屏或改用会抢焦点的 steal 重建。
- P5 的界面代号 `h1-…` 只从 hierarchy XML 算出；`expectGeneration` 核对时重新 dump。上面的缺口出现时，
  绑定观察的动作也随之失败。
- P4 已让 Bridge 用 `getWindowsOnAllDisplays()` 按显示找焦点输入框（`DisplayTextInserter`），说明 Bridge 能看到虚拟屏窗口，
  但主屏息屏时能不能看到还没有实测。

## 目标

1. 虚拟屏提供与主屏同格式的语义快照，供 AI 按节点文字、id、bounds 定位，而不必解析 uiautomator XML。
2. 尽量补上 isolated + 主屏息屏读不到界面的缺口；补不上时返回稳定错误，不伪称可用。
3. 语义快照带自己的界面代号，动作的 `expectGeneration` 可以绑定它，主屏与 hierarchy 的现有行为不变。

## 候选做法

| 做法 | 内容 | 优点 | 代价与风险 |
| --- | --- | --- | --- |
| A Bridge 按显示快照 | `ui.snapshot` 加可选 `displayId`，App 用 `getWindowsOnAllDisplays().get(displayId)` 逐窗口快照 | 复用已授权的无障碍服务、现有 JSON 模型、白名单与 P4 的取窗逻辑；不和 `uiautomator dump` 冲突 | 需要 App 已安装、无障碍已开、Bridge 会话已建立；息屏能否看到 isolated 屏未知 |
| B displayd 内 UiAutomation | shell 身份的 displayd 每个请求临时注册 UiAutomation，读该屏窗口后立即注销 | 不依赖 App，和 displayd 一样即插即用 | 系统同一时刻只允许一个 UiAutomation：与 `uiautomator dump`、仪器测试互相顶掉，需要设备级互斥；默认会暂停其它无障碍服务（Bridge 掉线），必须带 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`；隐藏 API，OEM 差异大；displayd 要新增节点序列化与白名单 |
| C 不做 | 维持 hierarchy；息屏挂机继续用 steal | 无改动 | 缺口保留 |

A 与 B 底层都读系统无障碍窗口表，息屏时看不看得到 isolated 屏，大概率两者结果相同；B 的唯一额外好处是不需要 App。

## 推荐

A。理由：虚拟屏的语义快照与主屏同源同格式，白名单和锁屏暂停边界自动沿用；不引入 UiAutomation 抢占问题。
B 只在设备验收证明 A 息屏看不到、而 B 看得到时再单独提案。

息屏能否读到只能在设备上回答。按 A 实现后先做第 1 步验收；如果息屏仍读不到，A 照样交付（主屏亮着时可用），
文档如实写「isolated 息屏返回 `WINDOW_UNAVAILABLE`」，不宣称补上了缺口。

## 待负责人决定

1. 采用 A（Bridge），还是 B（displayd UiAutomation）。推荐 A。
2. 对 P10 `whenLocked:"allow"` 的屏，凭据锁定时语义快照是否也拒绝。推荐拒绝：保持 Bridge「锁屏即暂停会话」的既有边界
   （[virtual-display-screen-off](../virtual-display-screen-off/spec.md) 决策第 1 条），锁屏挂机只用取帧与坐标输入。

## 负责人决定（2026-12-25）

负责人批准两项都按推荐：取数来源用 A（Bridge）；`whenLocked:"allow"` 的屏凭据锁定时也拒绝语义快照。设备验收由负责人稍后自己做。

## 实现与草案的差异

- CLI 入口是 `aactl observe semantic --device SERIAL --display N [--max-depth N]`，走服务层归属核对与代号；`bridge snapshot` 不变。
- App 的 `WINDOW_UNAVAILABLE` 经 Bridge 协议落到 `CAPABILITY_UNAVAILABLE`（可重试），锁定落到 `PERMISSION_DENIED`（可重试），
  与 Bridge 现有错误码映射一致，没有新增线上错误码。
- 输出字段名为 `displaySnapshot`（窗口里是 `windowId, kind, layer, active, focused, bounds, root`），不在窗口上另放 `packageName`，用 `root.packageName`。

## 契约草案（按推荐 A）

- Bridge `ui.snapshot` 新增可选 `displayId`（非负整数）；省略时行为与现在完全一致（`service.windows`，主屏）。
  给出时用 `getWindowsOnAllDisplays().get(displayId)`，按 layer 降序逐窗口快照，复用 `WindowSnapshotter` 的窗口数上限与
  `maxDepth` 1..100。能力位 `ui.snapshot.displayId`，旧 App 没有能力位时 Go 侧返回 `CAPABILITY_MISSING`，不退回主屏。
- 只返回目标包白名单内的窗口；该屏一个白名单窗口都没有时回 `PACKAGE_NOT_ALLOWED`，没有任何窗口时回 `WINDOW_UNAVAILABLE`（可重试）。
  不返回 `com.android.systemui` 窗口。
- 应答在现有快照外加 `displayId` 与 `windows:[{windowId, kind, layer, packageName, root}]`；节点字段沿用 `UiNodeSnapshot`。
- Go `service.observeDisplay` 对 `kind=semantic` 先用 `RequireDisplay` 核对归属（与 hierarchy 相同），再调 Bridge；
  `displayId=0` 走现有主屏 semantic。`format` 为 `accessibility-windows`，与主屏 `accessibility-tree` 区分。
- 界面代号：新增 `s1-` + 16 位十六进制，按节点的 package、class、viewId、text、contentDescription、bounds、
  checked、selected、enabled 与窗口顺序计算，忽略焦点与 systemui；同一界面重复读取得到同一代号。
  `expectGeneration` 以 `s1-` 开头时重新读语义快照核对，以 `h1-` 开头时仍重新 dump，两种代号不互相比较。
- MCP `android_observe` 的 `kind:"semantic"` 允许与 `displayId` 同用；schema 与 CLI `bridge snapshot --display N` 同步（工具说明里「只有 screenshot/hierarchy 接受 displayId」一并改）。
- 不新增语义动作：虚拟屏上的点按仍用坐标，坐标来自快照 bounds。按选择器点按留作后续项。

## 与现有代码的关系

- hierarchy（uiautomator XML）保持原样，semantic 是另一种观察，二者格式和代号都不同，调用方显式选择，失败时不互相回退。
- P5 的 `h1-` 计算与核对代码不改；`s1-` 是平行实现，`ValidGeneration` 扩展为接受两种前缀。
- P4 的 `DisplayTextInserter` 与本项共用「按显示取窗口」逻辑，实现时抽成一个函数，两处都用。

## 安全与隐私

- 语义快照会带出界面文字，范围与主屏 semantic 相同：只限白名单包；密码框的文字由系统无障碍层屏蔽，不另行读取。
- 不新增权限，不改无障碍服务配置（已声明 `flagRetrieveInteractiveWindows`）。
- 凭据锁定时按决定 2 拒绝；不尝试唤醒或解锁。

## 不用设备能测的

- Kotlin JVM 单测：给定假窗口表，按 displayId 取窗口、按 layer 排序、白名单过滤、systemui 剔除、空屏与无窗口的错误码；
  省略 displayId 时调用路径与现在相同。
- Go 单测：参数校验、归属核对先于 Bridge 调用、旧 App 无能力位的错误、`s1-` 代号稳定性（同输入同代号、文字或位置变化代号变化、
  焦点变化不影响）、`expectGeneration` 按前缀分流、`h1-` 回归不变。
- MCP schema 测试：semantic 与 displayId 同用通过，其它组合按现状拒绝。

## 设备验收

在模拟器 API 34 与 35（固定 profile、记录指纹）上，用仓库 device-fixture 应用：

1. 息屏可行性：`display create`（isolated），在该屏启动 fixture，`bridge open` 后
   `bridge snapshot --display N` 成功；主屏 `KEYCODE_SLEEP`（无 PIN）后再读，记录成功或 `WINDOW_UNAVAILABLE`。
   steal 屏做同样两次作对照。
2. 主屏亮时，虚拟屏语义快照的节点与同屏 hierarchy 的可见节点一一对应（文字、bounds 一致）。
3. 拿 `s1-` 代号后在虚拟屏改变界面，再带 `expectGeneration` 点按，返回 `OBSERVATION_STALE` 且未执行；界面不变时正常执行。
4. 设 PIN 并锁定：语义快照按决定 2 返回错误；解锁后恢复。
5. 关闭无障碍或不建 Bridge 会话：返回 `CAPABILITY_MISSING`，不回退主屏；主屏 semantic 的旧用法结果不变。

## 回滚

改动集中在 Bridge 一个可选参数、Go 观察分支与代号函数；去掉能力位即可让 Go 侧回到「虚拟屏不支持 semantic」。
不改协议版本，不动 displayd。
