# 按显示录制与回放进度

功能用途：追加记录 N60.8 实际结果、失败和未验范围。

## 2026-12-26 起点与红灯

- 仅在 feat/vdisplay-semantic-actions 工作树，起点 20ef396，开工检查干净。原回放语义后置条件失败可能进入动作重试，原录制入口未识别事件显示。
- T1 新用例 TestRecordingReplayExplicitPrimaryChecksCapabilityAndFailure 首次得到 exit 2 / INVALID_ARGUMENT / Unknown option --display。Bridge 缺 DisplayReplay、service 缺 DisplayID。既有 Go CodeCapabilityMissing 字面值是 CAPABILITY_UNAVAILABLE，新回放须单独输出 CAPABILITY_MISSING。
- T2 在 protocol 运行 npm test，首次显式 0 被 additionalProperties 拒绝，随后能力名与 CAPABILITY_MISSING 各被枚举拒绝。修复后 10 项通过，14 schema、23 正例、44 反例、4 兼容检查。
- 首次 Android 定向测试因新测试的构造参数顺序错误编译失败。修正后 :app:testDebugUnitTest 用 --tests 选 *Recording*Test、*ReplayEngineTest、*AndroidBridgeMethodsTest、*LanBridgeRpcDispatcherTest、*UserTouchMonitorTest，111 项中 4 失败，1 原有忽略。实际复现同包显示 4 点击进入主屏草稿、回放缺能力、LAN 未拒绝、后台无移除监听。

## 2026-12-26 实现及回归

- T1–T3 增加独立能力检查及每次调用绑定的 AndroidReplayGateway。显式 0 与正数均用任务一的同屏窗口与动作入口，正数还须电脑前后核对归属。LAN 对正数 action.execute 和 recording.replay 都拒绝，MCP 回放拒绝策略未改。省略显示不做新协商。TestBridgeDisplayReplayCapabilityAndLegacyWire 比对原始报文及 RPC 次数，TestBridgeDisplayReplayRecognizesMissingCapabilityResponse 首次遇到 unknown stable error code，补识别后通过。
- T3–T4 用 android\gradlew.bat -p android --offline :app:testDebugUnitTest --tests '*Recording*Test' --tests '*ReplayEngineTest' --tests '*AndroidBridgeMethodsTest' --tests '*LanBridgeRpcDispatcherTest' --tests '*UserTouchMonitorTest' 验证。第二轮 119 项中 6 失败，分别是串屏、整脚本预检、跨包过渡、锁屏或丢屏被误当节点消失、前置条件与等待上限、后置超时重发。补同屏读取、检查与等待并在原触摸归因之后按显示过滤，定向 121 项 0 失败、1 原有忽略，assembleDebug 成功。
- T3 设备首次连续跳页的失败见下表前说明。补测上一动作仍待触摸归因时禁止提交下一步，122 项中 1 失败。只读原监视器状态，在动作前最多等 2 秒，每 100 ms 重新观察，不清空触摸预算。定屏语义动作至多提交一次，后置失败保留提交路由，省略保持旧重试。修后 123 项 0 失败、1 原有忽略。
- T4–T5 API 33+ 读取 event.displayId，30–32 反查窗口唯一归属，未知或多解不入稿。原映射逐项比较、主屏全局事件、关屏保留与后台监听均有测试。实测初版在步骤区需手动回到顶部才能看到关屏原因。另发现失效选项的延迟点击可能启动默认录制，新增 a stale display selection never starts a default recording 后 124 项中 1 失败。修后失效选择拒绝，停录页回到提示处。补实际网关的 MockK 测试，前置、动作前、后置和断言共 4 次定屏读取，1 次提交，未调原活动窗口入口。定向测试与构建通过。
- 原始日志在本机 tmp/task2 下的 red.log、red2.log、engine-red.log、pending-red.log、ui-red.log、scoped.log、scoped2.log、final-ui.log。首个红灯是测试编译问题，串屏有独立运行失败证据。

## 2026-12-26 API 35 设备准备

- 仅 emulator-5560。emulator.exe -avd osdk-test-35 -port 5560 -read-only -no-snapshot -no-boot-anim -no-audio -no-window。首次 get-state 为 offline，等待同一实例就绪再核对。指纹 google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys，320×640、160 dpi、en-US、导航模式 2。下文 adb 都带 -s emulator-5560，aactl 都带 --device emulator-5560 --json。
- adb uninstall dev.aiauto.android 成功，等 8 秒后安装本地 debug App 和 device-fixture。node scripts/emulator/provision-bridge.mjs provision --device emulator-5560 --target-packages dev.aiauto.fixture --aactl tmp/task2/aactl.exe --adb E:\osdk-data\data\installs\android-platform-tools\37.0.1\adb.exe 四阶段成功。同签名覆盖安装前关闭 Bridge，install -r 后重新预置。aactl display start --helper android/displayd/build/outputs/apk/debug/displayd-debug.apk 报协议 2，能力 recording.replay.displayId 可用。
- SHA-256 依次记录 App 初版 F7FA15D5AABC44D40556691EE92FC049447E44E98FA973E42C33E895BB010AFA、等待修复版 6CD6659B3DDFBD01A85BE60186C6AC7BCB8EA6D965549B240B0BE094F07ABEF6、界面修复版 695E460AE67236C6B8C96B0B7DA3A779D300993AC4323A90699F6B2945D9C223。夹具 CB08BBCCF9CD6C5C3932A4F2DA5D1F3E413C641A30FA9F83447F4B86D9346931，displayd 0D19DA2731BD57A9C1342E4EBCBCF95AD3E52451C17C302F934BE6DC293F21EA。
- aactl display create --width 720 --height 1280 --dpi 240 --focus isolated 或 steal，display list 核对 2、4、5 为 isolated，3、6 为 steal。用户正常预启动用 aactl action launch --display N --package dev.aiauto.fixture --activity .MainActivity。验收需同包双任务，故使用 adb shell am start -W --display N -f 0x18000000 -n dev.aiauto.fixture/.MainActivity，避免迁移原任务。
- node tmp/task2/probes.mjs seed 仅通过一次性模拟器的 debug run-as 写入无敏感信息的 1.1 测试脚本。最初 exec-in 重定向后读回 No such file，改 shell -T 后逐一读回一致，recording list 见 8 项。未经导入导出，未增加生产入口。T2-N 的脚本 UUID 为 ade07654-cc60-4073-83ac- 加补齐至 12 位的 N。后续的 matrix、loop、draft 均为该脚本的子命令，回放用 aactl recording replay --script UUID [--display N]，两屏用 aactl observe semantic --display 0 或 N 对照。计数、步骤和 CLI 报告摘录在 tmp/task2/measures.jsonl。

## 2026-12-26 定屏回放

- node tmp/task2/probes.mjs matrix 2 和 matrix 3 分别执行。T2-1 的主屏/虚拟屏 CLICK 从 0/0 经省略、显式 0、指定虚拟屏依次变成 1/0、2/0、2/1。T2-7 在目标屏断言包、等待节点、点击后为 2/2。
- T2-3、4、6 首步均为有效点击，第二步分别是 ui.back、app.launch、ui.tap。均在执行前报 CAPABILITY_UNAVAILABLE，exit 6，指出第 2 步及 stepId、attempts 0。两屏代号和计数维持 2/2。用 aactl-final.exe 在 6 再验含 app.launch 的脚本，两屏 1/1 不变。显式视觉来源等其它拒绝分支见单测。
- 夹具新增页面内返回按钮，连续点击 dialog_open_target → dialog_dismiss_target → open_second_page_target → return_first_page_target。T2-2 每步检查下一按钮，T2-8 仅末步检查回首页。初版屏 2 的 T2-2 连过 3 轮，T2-8 首轮前两步成功，第 3 步失败，CLI 报 ACTION_FAILED，步骤报 GESTURE_FAILED / system rejected tap gesture，观察仍在 PAGE:MAIN、DIALOG:DISMISSED。无重发。上一动作尚待归因会拒绝下一提交，已覆盖这个竞态，不能据此证明它是设备失败的唯一原因。
- 修复后 node tmp/task2/probes.mjs loop N 8 或 loop N 2，每组 3 轮。下表为 CLI meta.durationMs，含电脑端核验。共 18 轮 72 步通过，逐步顺序与 ID 一致，NODE_ACTION、matchScore 1、attempts 1。每轮回到首页且弹窗关闭，主屏对照不变。初版结果独立记录，不计入修复后轮数。

| App | 显示与策略 | 脚本 | 三轮耗时（ms） |
| --- | --- | --- | --- |
| 等待修复 | 2 isolated | T2-8 | 2970 / 2795 / 2794 |
| 等待修复 | 2 isolated | T2-2 | 3398 / 2795 / 3197 |
| 等待修复 | 3 steal | T2-8 | 3942 / 3925 / 3813 |
| 等待修复 | 3 steal | T2-2 | 3948 / 3420 / 3753 |
| 界面修复 | 5 isolated | T2-8 | 2690 / 3018 / 2684 |
| 界面修复 | 6 steal | T2-8 | 1898 / 2817 / 2671 |

- 回放 T2-5 分别指定 2 和 5。第一步点击，第二步最多等 15 秒找第二页的返回按钮，第三步再点击。observe screenshot --display N --output 文件确认首步已生效（2 上 2→3，5 上 1→2），等待中执行 display close --display N。两次均 DISPLAY_NOT_FOUND、exit 10，error.details.report 保留尾号 501 成功 1 次，502 失败 0 次动作，503 未执行。发出关屏命令至收到 CLI 报告分别约 1611 / 1576 ms，含关屏通信及后验，不代表 App 检测耗时。主屏 CLICK 分别保持 0、1，代号 s1-815c2dd584276bb9、s1-2a0e17a9160aa20f 均未变。旧编号再次回放也拒绝。见 tmp/task2/replay-close.json、replay-close5.json、before-close5.png、while-wait5.png。

## 2026-12-26 双向录制、后台移除与换号复用

1. 两屏同时运行 dev.aiauto.fixture，在 App 技能页开始录制。aactl bridge action --display N --stdin --expect-generation 代号 使用该屏最新代号和资源选择器。MainT2 缺省主屏，3 的 long_press_target 长按使 LONG_PRESS 从 0 到 1，0 的 click_target 点击使 CLICK 从 0 到 1。预览后保存，node tmp/task2/probes.mjs draft MainT2 读回 f9c901e9-2c64-4c22-beff-ebd4c94f0875，依次是 ui.scroll(vertical_scroll_target)、ui.click(click_target)、ui.wait(dev.aiauto.fixture)。保留打开夹具时的滚动事件，无长按。
2. VirtualT2 选 3，主屏点击 0→1，3 上长按 1→2。预览仅 ui.longClick(long_press_target)。关闭 3 后仍能保存，draft VirtualT2 读回 cd47a896-7bbf-4299-b3cd-2b7138e97936，仍只有该长按。环境记录 720×1280、240 dpi。界面修复版用同一 UUID 分别 --display 0 与 --display 4，主/虚 LONG_PRESS 依次 0/0 → 1/0 → 1/1。
3. 界面修复版 FinalT2 选 4。最新 click_target 边界 [18,148][360,220]，aactl action tap --display 4 --x 189 --y 184 后主/虚 CLICK 从 0/0 到 0/1。预览停在底部，切回夹具，录制页在后台时执行 display close --display 4。回录制页自动看到“显示 4 已关闭，录制已停止。可保存已录步骤。”，不能继续录制。保存后 draft FinalT2 读回 24b90e8c-0e59-4e4d-95a2-0ed8502dad4b，仅 ui.click(click_target)。三份脚本原文均无 displayId。
4. aactl recording replay --script 24b90e8c-0e59-4e4d-95a2-0ed8502dad4b 省略显示，主屏 0→1。新屏 --display 5 只改变 5 的计数 0→1。关掉 5 后重建，--display 6 只改变 6 的计数 0→1，主屏始终 1。另用 aactl-final.exe 在屏 6 对含 app.launch 的脚本验证零动作，再回放 FinalT2，从 1/1 到 1/2。
5. adb -s emulator-5560 exec-out screencap -p 截图后人工查看 tmp/task2/final-without.png、final-with.png、final-closed.png。仅主屏时无选屏控件，存在虚拟屏时能看见可选编号与归属说明。320×640 上控件未重叠，有选屏时需下滚才能看到开始按钮。点击空白后 mInputShown 从 true 到 false。草稿截图为同目录 primary-draft.png、virtual-draft.png、final-draft.png。
6. 结束时 display close --display 6 得 closed=true，display list 为空。bridge close 得 sessionClosed=true、forwardRemoved=true，display stop 得 stopped=true。复核指纹后 adb -s emulator-5560 emu kill 返回 OK，模拟器进程 48068 已退出。临时制品按要求保留在 Git 忽略的 tmp/task2。

## 2026-12-26 汇合验收

- T6 首次 make comments 未认可 internal/service/display_replay_test.go 文件用途注释，补明验证内容。make verify 和 make test 首次解析 Skill 示例时将占位 N 当实值，报 display must be an integer，已改为示例 2 并提示换为实际编号。node scripts/skills.mjs sync 与 check 通过，3 个 Skill 及仓库镜像一致。
- 用关屏返回构造协议正例，首次校验报 $.error.code enum 不含 DISPLAY_NOT_FOUND。补齐 DISPLAY_NOT_FOUND、DEVICE_LOCKED。cd protocol 后 npm test 通过 10/10，14 个 schema、25 个正例、44 个反例、4 项兼容检查。npm 有 allow-scripts 配置警告。
- go test ./...、go vet ./...、make comments、make verify、make test、make build AACTL_BIN=tmp/task2/aactl-final.exe 均退出 0。注释覆盖 732 份手写文件、17 个自测。文档同步后再跑 verify 和 test 通过，含 linux、darwin、windows vet。见 tmp/task2/go-final.log、final-comments.log、final-build.log、docs-verify.log、docs-test.log。
- android\gradlew.bat -p android --offline testDebugUnitTest lintDebug assembleDebug 成功，201 个任务。JUnit XML 分别为 app 631、device-fixture 14、displayd 95、web-fixture 6，共 745 通过，0 失败，1 条原有 @Ignore（RecordingScriptStoreTest 的 version 1_1 protocol fixture round trips through Kotlin，未改动）。lint 错误 0，警告依次 70、18、5、23。见 tmp/task2/android-accept.log。
- 未验真机、OEM、API 30–34、虚拟摄像头屏、真实第三方跨包、设备凭据锁、旧 APK 和真实 LAN 链路。跨包、锁屏、未知显示、旧端、LAN、MCP 拒绝等有单测，不据此判定设备兼容。系统显示枚举不能证明 helper 归属，短暂窗口反查失败可能漏录，慢设备过渡若超过等待上限会停步，最终归属复核无法撤回已经完成的输入。

## 2026-12-26 集成方复核与两处修订

- 集成方反馈修订前在 API 35、30 模拟器独立验收。定屏回放 20/20，覆盖 9 步混合脚本、弹窗跳页、预检拒绝、中途关屏、isolated 与 steal。主屏录制新旧版本逐条一致。集成方在 API 30 未观察到漏录。本次按要求未重跑设备，单屏改动是预防回归。
- T1、T2 纠正前文关于新增错误码的约定。定屏回放缺能力和旧后端统一使用 apperr.CodeCapabilityMissing，线上值固定为 CAPABILITY_UNAVAILABLE，CLI 退出码 6。删除回放专用常量及额外枚举，保留 DISPLAY_NOT_FOUND、DEVICE_LOCKED。旧端仍只查询能力，不提交回放。更新协议样例、文档、Skill 与仓库镜像，省略显示的旧报文测试仍通过。
- Go 先改期望，go test ./internal/bridge ./internal/service ./internal/cli -run Replay 三个包各有一个失败。修复后加 -count=1 重跑三个包通过。先移除错误枚举后在 protocol 运行 npm test，旧端缺能力的正例被拒绝，更新为既有线上值后 10/10 通过，14 个 schema、25 个正例、44 个反例、4 项兼容检查。node scripts/skills.mjs sync 与 check 通过。
- T4 保留原查窗逻辑做回归测试。android\gradlew.bat -p android --offline :app:testDebugUnitTest --tests '*RecordingRuntimeTest' 首轮 6 项中 1 失败。模拟只有默认显示且点击后窗口已关，期望 0、实际 null。这是单测构造的边界，未声称在 API 30 设备复现。修订后 API 30–32 仅在 DisplayManager 列出唯一默认显示时直接归主屏，不读取窗口表。副屏没有窗口也不能当作单屏，仍须唯一匹配。空列表、仅副屏、未知窗口和同号歧义都不能直接归主屏。API 33+ 的事件编号路径、触摸归因和草稿映射不变。
- 定向 :app:testDebugUnitTest 覆盖 RecordingRuntimeTest 7 项、RecordingControllerTest 2 项、UserTouchMonitorTest 17 项，合计 26/26 通过。android\gradlew.bat -p android --offline testDebugUnitTest lintDebug assembleDebug 成功，JUnit 共 749 项，748 通过，0 失败，1 条原有忽略。lint 0 错误、116 警告。日志在 tmp/task2/followup-red.log、followup-targeted.log 和 followup-android.log。
- go test ./...、go vet ./...、make verify、make comments、make test、make build AACTL_BIN=tmp/task2/aactl-followup.exe 均退出 0。注释覆盖 732 个手写文件、17 项自测，三平台 vet 通过。详见 tmp/task2/followup-go.log、followup-verify.log、followup-comments.log、followup-test.log。
