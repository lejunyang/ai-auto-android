# 按显示执行 Bridge 语义动作进度

功能用途：按时间追加 N60.8 实测事实、失败与未验范围。

## 2026-12-26 T1 环境

- 起点 `0ad444c9`，工作树干净。osdk-test-35，emulator-5560，read-only、no-snapshot，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，320×640、160 dpi，navigation_mode=2。
- 卸载预装旧签名 App 成功。夹具 MainActivity 原先共用进程计数，两个任务重绘会同步结果。用 MULTIPLE_TASK 独立副本分开计数。
- osdk 的 GRADLE_USER_HOME 离线报 Shizuku 13.1.5 未缓存。切到已有的 %USERPROFILE%\.gradle 后，--offline 构建三个 debug APK 成功。ro.product.locale=en-US。安装夹具与 App，provision-bridge 四阶段成功，白名单仅 dev.aiauto.fixture。

## T1 先导测量与决定

- `display create --width 320 --height 640 --dpi 160 --focus isolated|steal` 得到 2、3。对 0、2、3 各执行 `am start -W --display N -f 0x18000000 -n dev.aiauto.fixture/.MainActivity`。以下每步前后 `observe semantic --display N` 读取两屏。临时探针用 windowsOnAllDisplays[N] 找 click_target，按钮 Rect(12,98 - 160,146)，手势取当次中心点，时长 80ms。
- logcat 05:05:20 / 05:05:28 UTC 屏 2，ACTION_CLICK accepted=true，CLICK 0→1。Builder.setDisplayId(2) accepted=true，1→2。屏 0 始终 CLICK:0，s1-815c2dd584276bb9。
- 05:05:43 / 05:05:52 屏 3 同两项 accepted=true，0→1→2。手势提交后立即读取仍为 1，等待 550 ms 后读到 2。屏 0 仍为 0 且代号相同，屏 2 仍为 2。两屏均实证节点点击和手势落点，允许定向手势及后备路径，逐批指定显示并等待完成。steal 仍可能抢焦点，未测主屏正在输入。已移除临时探针源码。

## T2 至 T4 红灯与边界

- CLI 新例 `TestBridgeCommandsExplicitPrimary` 首次返回 INVALID_ARGUMENT / Unknown bridge action option。另有 16 种 set-text 缺值场景将 --display 或 --expect-generation 吞作上个值，实际调用了 1 次 RPC。修复后均为 0，字面量可写 --text=--display=7。一次 CLI 测试出现 link.exe exit 1，原样重跑通过。
- Go 新增定向用例初始缺 DisplayAction 与 BridgeActionOptions。补齐后四包测试通过。旧 App 替身 TestBridgeDisplayActionCapabilityAndLegacyWire 对显式 0、7 验证缺失或不可用均为 CAPABILITY_MISSING，仅一次 device.info。省略只发 action.execute，以实际随机键比对旧 params 字节。TestBridgeDisplayActionGenerationBindsBothRoutes 覆盖 s1-/h1-、两种命令的漂移零提交。TestBridgeDisplayActionChecksOwnershipAndRechecksAfterClose 模拟提交后关闭，返回 DISPLAY_NOT_FOUND，无主屏调用。
- Android 首轮定向 54 项中 6 项失败，覆盖能力、错误参数、LAN、跨屏同节点回执、全局动作与提交后失效。补充后端用例初次编译时 executeOnDisplay 尚未接入，接入后 3 项中 2 项失败，实际调用 getRootInActiveWindow 和 WindowManager。改用同屏快照与 DisplayManager 后通过。
- LAN 使用同一 BridgeDispatcher 和 AndroidBridgeMethods。已认证传输不做 rpc.hello，P6 仅报告数量，LAN 不经电脑 RequireDisplay。认证后校验 action.execute.displayId，0 进共用处理器，正数 PERMISSION_DENIED，不调用网关。LanBridgeRpcDispatcherTest 覆盖未认证、缺失或不可用能力、非法编号及透传。未做真实网络互联。
- 协议先在新增有效样例报 additionalProperties: displayId，修复后能力位因旧小写正则被拒。仅给 ui.snapshot.displayId 和 action.execute.displayId 加精确例外。npm test 10/10，14 schema、18 正例、41 反例、4 兼容检查。

## API 35 CLI 与真实 MCP stdio

- 关闭探针屏并装无探针 debug 包。屏 4 isolated 720×1280/240 dpi，主屏 320×640/160 dpi，均用上述独立任务命令。bridge info 的两个 displayId 能力为 available=true。所有命令指定 emulator-5560，下文省略 --device 和 --json。
- `bridge action --stdin --display 4 --expect-generation s1-433a4a770593bb27`，ui.click 命中 dev.aiauto.fixture:id/click_target，nodeAction [0,3]，主/虚计数 0/0→0/1。再带旧代号得到 OBSERVATION_STALE，actual=s1-dc590488b3bef062，仍 0/1。省略参数再点得 1/1。
- `bridge set-text --display 4 --expect-generation s1-dc590488b3bef062 --resource-id dev.aiauto.fixture:id/text_input --text 虚拟屏中文` 返回 nodeAction [0,1]，虚屏读到 INPUT:虚拟屏中文。observe hierarchy --display 4 得 h1-e27df43c0d219272，带此代号 ui.longClick 命中 long_press_target [0,4]，LONG_PRESS 0→1。主屏 s1-2a0e17a9160aa20f 未变。
- ui.scrollIntoView 首次报 ACTION_FAILED / The system rejected the swipe gesture，偏移 0→182，停在第 3–6 项。ui.back --display 4 得 CAPABILITY_UNAVAILABLE，主屏与屏 4 代号仍为 s1-2a0e17a9160aa20f、s1-cdecd92d1184958e。新增滚动预算和多击包名用例，59 项中 2 项失败。同一会话同屏同节点的连续滚动才允许更新已提交额度，显式手势失败不重复点按。修复后定向测试通过，重装并在新任务复测 ui.scrollIntoView，以 vertical_scroll_target 为 container，forward，maxScrolls=8，目标 text=Vertical item 12。5236ms 返回 [0,7,2]，偏移 0→682，显示第 10–12 项，主屏代号 s1-815c2dd584276bb9 不变。
- 通过 scripts/emulator/mcp-stdio.mjs 拉起实际 `aactl mcp serve`，initialize 2025-11-25，tools/list 20。tools/call android_observe semantic 每步复核。android_bridge_action ui.click 带屏 4、s1-349f46d04d730eae 时 0/0→0/1，再传旧代号 OBSERVATION_STALE 仍 0/1。省略后 1/1。999999 得 DISPLAY_NOT_FOUND。两工具 null 均被 schema 拒绝，1/1 不变。android_bridge_set_text 带屏 4 和 s1-2e48906603444a10，读回 INPUT:语义写入，主屏代号不变。
- CLI 复验屏 4 长按 0→1。显式 0 点击 1/1→2/1。屏 4 ui.multiTap 按 click_target 连击 2 次，screenGesture，2/1→2/3。stdio android_display_close 关闭屏 4，随后 android_bridge_action 返回 DISPLAY_NOT_FOUND。CLI 同样拒绝 4 和 999999，主屏始终 CLICK:2。
- 屏 5 steal 同尺寸，打开 dev.aiauto.android/.accessibility.ActionSurfaceFixtureActivity，未加入白名单。observe semantic、ui.click（不传包名）和再次观察均 PERMISSION_DENIED，data:null，错误无包名、节点或页面内容。主屏仍 s1-204d3c0d2b2aba76。
- 另在屏 5 启动白名单夹具，按最新按钮中心 (189,184) 提交协议像素 ui.tap 得 INVALID_ARGUMENT / Missing fields: visualTarget。Bridge 原先复用 AI 解析器，后者要求 visualTarget，和 action.schema.json 的 tap/swipe 像素参数不同。新增单测首次 15 项中 1 项失败。仅显式显示的 Bridge 路径按协议严格解析像素，不改变省略路径、AI 契约或 MCP 准入。

## 末轮复验与清理

- 首次修复像素解析后，MockK 的 any<Tap> 与 any<Swipe> 都匹配到两次调用，60 项中 1 项失败。改为校验两个完整命令的像素、时长及总调用次数，60 项定向测试通过。最终 APK SHA-256 为 app-debug 15D00E59487F53F6786580A9C8E46FB32B43D7C4E256BF9EE3D8769B7EF7B9A3、device-fixture-debug 8646D46CCA7899FE06221D6710F77869963250E2D7F5F75E81A9BA971206BBCF。
- 重新安装与预置后屏 5 steal，主屏新开夹具。每次从最新语义快照取点，`bridge action --display 5 --stdin` 的 ui.tap (189,184) 返回 screenGesture，0/0→0/1。列表边界 (18,249)–(702,429)，ui.swipe (360,409)→(360,269) 450ms 返回 screenGesture，偏移 0→151，x 超过主屏宽度 320。主屏代号 s1-815c2dd584276bb9 未变。再试 ui.back 返回 CAPABILITY_UNAVAILABLE，屏 5 代号 s1-d59c732e4334b32a 不变。
- MCP stdio 复测屏 5，工具 20。点击 0/1→0/2，旧 s1- 拒绝后仍 0/2，省略后 1/2，未知编号和两个 null 均拒绝。set_text 读到 INPUT:语义写入。CLI 以 h1-783adc994f241f98 长按成功，屏 5 LONG_PRESS:1。复用旧 h1- 点击得 OBSERVATION_STALE，actual=h1-68e4bd9bb8df9369，计数仍 1/2。scrollIntoView 再测 3749ms 找到第 12 项，偏移 151→682，主屏 s1-2a0e17a9160aa20f 不变。
- stdio 关闭屏 5 后再点报 DISPLAY_NOT_FOUND。display list 返回空列表，bridge close 返回 sessionClosed=true、forwardRemoved=true，display stop 返回 stopped=true。复查设备指纹一致后 `adb -s emulator-5560 emu kill` 返回 OK，进程已退出。
- go test ./...、go vet ./...、make test（含 linux、darwin、windows vet）、make build 均成功。首轮 comments/verify 因 bridge_action.go 用途注释缺少检查器认可的动词失败，补充实际校验职责后 make comments、make verify 通过，729 个文件、17 个自测。node scripts/skills.mjs sync 同步仓库内镜像，3 份校验通过。
- `android\gradlew.bat -p android --offline testDebugUnitTest lintDebug assembleDebug` 成功，201 tasks。JUnit 报告 app 612、device-fixture 14、displayd 95、web-fixture 6，共 726 通过、0 失败、1 项原有 @Ignore（RecordingScriptStoreTest 的 1.1 fixture round trip，未改）。lint 0 错误，四模块分别有 47、15、5、0 条警告。
- 未验真机、API 33/34、OEM、虚拟摄像头屏、锁屏设备、真实 LAN 互联和所有手势组合。跨屏用户触摸、提交后关屏竞态、旧 App 和凭据锁定用单测替身验证。观察到提交不是原子事务，提交后关屏只能报告失效，不能撤回已执行动作。

## 2026-12-26 T6 关窗回执与未知来源屏

- 集成方反馈关窗已执行但上轮 APK 报错。检查发现路由器在显式显示的动作成功后再次用旧包名执行准入校验，误把界面变化当作提交失败。另发现 API 30–32 的事件节点仍在但窗口已消失时，无法建立触摸身份。
- 先改回归测试，运行 `android\gradlew.bat -p android --offline :app:testDebugUnitTest`，用 `--tests` 选择 AccessibilityActionRouterTest、UserTouchMonitorTest、AndroidAccessibilityBackendTest、AndroidBridgeMethodsTest 和 LanBridgeRpcDispatcherTest。首次 61 项中 2 项失败，分别是 `a committed click stays successful when the window closes or switches packages` 和 `unknown event display after window closes matches only the legacy primary action`。改实现后同组 61 项通过。
- 路由器保留提交前的 validateTarget、窗口、包名、锁屏和节点校验，删除成功后的 validateTarget。显式 0 和 4 分别模拟后续窗口不可见、包不允许，断言前验一次、会话一次、仅一次 CLICK 且无手势。事件优先采用有效事件显示号、再取来源窗口显示号。两者未知但节点存在时归入主屏，缺失节点仍不推断身份。模拟 SDK 32、窗口编号 7，点击后节点窗口变 null，省略显示时用户触摸通知 0 次，显示 4 时通知 1 次。
- 电脑端逻辑未改。`go test ./internal/service -run TestBridgeDisplayAction -count=1 -v` 的 ChecksOwnershipAndRechecksAfterClose、GenerationBindsBothRoutes 均 PASS。替身在提交后关闭显示，第二次归属校验返回 DISPLAY_NOT_FOUND，结果为空，再次请求无新提交。

### 5560 复现与复测

- 只读 osdk-test-35，emulator-5560，API 35，指纹 `google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，主屏 320×640、160 dpi、en-US、导航 2。启动初期 adb 尚未就绪，待同一 serial 启动完成再操作。卸载预装 App，等 8 秒后安装修前 App 和夹具。换修复包时先关闭 Bridge，用 `adb -s emulator-5560 install -r` 覆盖同签名调试包。两次均用 provision-bridge.mjs 对该 serial 预置并检查四阶段成功，白名单仅 dev.aiauto.fixture。
- 修前 app-debug SHA-256 `15D00E59487F53F6786580A9C8E46FB32B43D7C4E256BF9EE3D8769B7EF7B9A3`。屏 2 isolated 从 PAGE:MAIN、DIALOG:READY 开始，开窗回 nodeAction [0,13]，观察 DIALOG:OPEN。关闭仅点击一次，回 `CAPABILITY_UNAVAILABLE / No accessibility window is visible on the requested display`、retryable=true，但同屏已是 PAGE:MAIN、DIALOG:DISMISSED，关闭按钮已消失。停止动作并更换 APK。
- 修后 app-debug SHA-256 `5BCA7086DCA495569C8B3F9CFC0E02D0115FB98C540771DDA576793938ACDCE9`，夹具 `8646D46CCA7899FE06221D6710F77869963250E2D7F5F75E81A9BA971206BBCF`。使用 `aactl display create --device emulator-5560 --width 720 --height 1280 --dpi 240 --focus F --json`，按 list 核对模式与编号。用 `adb -s emulator-5560 shell am start -W --display N -f 0x18000000 -n dev.aiauto.fixture/.MainActivity` 启动对应任务。屏 2 沿用修前夹具首页，屏 3 新开。
- 每步从 `aactl observe semantic --device emulator-5560 --display N --json` 确认目标，调用一次 `aactl bridge action --device emulator-5560 --stdin --display N --json`，传 ui.click、包 dev.aiauto.fixture 和完整 resourceId。只读同屏快照核对效果，后置观察作为下一步前置。开窗时首页标记不可见，核对 DIALOG:OPEN 和 dialog_dismiss_target。关窗后核对 PAGE:MAIN、DIALOG:DISMISSED 且关闭按钮消失。跳页核对 PAGE:SECOND 和 open_third_page_target。每轮末用直连 `aactl action key --device emulator-5560 --display N --key BACK --json` 复位，核对 PAGE:MAIN 及首页两个入口。

| 策略与编号 | dialog_open_target → OPEN | dialog_dismiss_target → DISMISSED | open_second_page_target → SECOND | BACK → MAIN | 四轮累计用时（秒） |
| --- | --- | --- | --- | --- | --- |
| isolated 2 | 4/4 | 4/4 | 4/4 | 4/4 | 22、38、57、74 |
| steal 3 | 4/4 | 4/4 | 4/4 | 4/4 | 16、29、40、51 |

- 两组 24 次点击全部 ok=true。逐次检查 data 仅有 route=nodeAction、matchedPath（按上表三列依次为 [0,13]、[2,0]、[0,14]）、matchScore=1，无后续窗口内容。无重发。8 次直连 BACK 均成功，不计入 Bridge 点击。
- `display close --display 3`、`display close --display 2` 均 closed=true，list 最后为空。bridge close 回 sessionClosed=true、forwardRemoved=true，display stop 回 stopped=true。复查指纹一致，`adb -s emulator-5560 emu kill` 返回 OK，启动进程 39860 已退出。

### T6 检查与未验范围

- `android\gradlew.bat -p android --offline testDebugUnitTest lintDebug assembleDebug` 成功，201 tasks。app 613、device-fixture 14、displayd 95、web-fixture 6，共 727 通过、0 失败、1 项原有 RecordingScriptStoreTest 忽略。lint 0 错误，四模块警告 70、18、5、23。其中版本提示 AndroidGradlePluginVersion、GradleDependency、NewerVersionAvailable 合计 49 条，其余 67 条，未指向本次修复的四个 Kotlin 文件。
- `go test ./...`、`go vet ./...`、`make test`（含三平台 vet）、`make build`、`make comments`（729 文件、17 自测）、`make verify`、`cd protocol && npm test`（10 测试、63 项契约校验）均通过。
- 本轮仅在 API 35 夹具验证开关弹窗与同包跳页。未知来源屏、切到白名单外应用、提交后关屏竞态为单测模拟。真机、API 30–34、真实跨包跳转与 AI 会话暂停时序未验。
- 临时复测脚本已移除。清理临时目录和按名删除制品两次均被自动审批拒绝，返回 `approval request failed`。修前 APK 副本、日志和隔离缓存留在 Git 忽略的 `tmp/`，其中 aactl 目录无配对文件。工作树无暂存，HEAD 为 0ad444c。
