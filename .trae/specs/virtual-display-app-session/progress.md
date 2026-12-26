# App 内 AI 会话按显示执行进度

功能用途：按时间追加 N60.8 手机端实测、失败与未验范围。

## 2026-12-26 起点与先导

- 起点 4e35663，feat/vdisplay-semantic-actions 干净，任务一、二已在分支。下文 adb 都使用 -s emulator-5560，aactl 都用 --device emulator-5560 --json。osdk-test-35 只读无快照，google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys，320×640、160 dpi、en-US、导航模式 2。
- 首轮离线 assembleDebug 与 :app:testDebugUnitTest 选 UserTouchMonitorTest、SessionHistoryStoreTest、LocalDemoProviderTest、OpenAICompatibleProviderTest，45 项中 6 项失败，跨屏清理预算 2、旧新历史混读 1、演示 2、能力提示 1。见 tmp/task3/probe-red.log。单跑 assembleDebug 成功。
- 卸载预装 dev.aiauto.android，等待 8 秒，装本地夹具和探针 debug 包。仅在该一次性设备 run-as 写入 provider.type=LOCAL_DEMO。provision-bridge 四阶段成功，仅允许 dev.aiauto.fixture。display start --helper 本地 displayd-debug.apk 协议 2。display create --width 720 --height 1280 --dpi 240 --focus isolated 得 2。am start -W --display 2 -f 0x18000000 -n dev.aiauto.fixture/.MainActivity 成功。observe semantic --display 2 触发临时调试探针，09:51:57.400 UTC 记录 takeScreenshot(2) 返回 720×1280，立即关闭 HardwareBuffer，未存图。
- 探针版主屏首页点击“提取页面重点”再开始安全会话。09:52:28.442 accepted=true，原主屏启动操作复用已在 2 上的唯一夹具任务，主屏仍是本应用，旧历史 8b2947f4… 为 Stopped、stepCount=0、无显示字段。原演示的首次 ui.wait 参数与解析器不相容，且协调器在终态收集之前可能用空 Stopped 覆盖结果。不能将该记录当作主屏任务成功。

## 红灯与实现汇合

- 探针已移除。Android 使用 JAVA_HOME 指向本机 JDK 21、ANDROID_HOME 指向指定 SDK、GRADLE_USER_HOME 指向已有的用户 .gradle，运行 android\gradlew.bat -p android --offline。定向 :app:testDebugUnitTest 用 --tests 选 *Session*Test、*UserTouchMonitorTest、*AccessibilityScreenshotControllerTest、*OpenAICompatibleProviderTest、*LocalDemoProviderTest。
- tmp/task3/engine-red.log 共 177 项 5 失败，涉及本应用误放行、虚拟屏启动与全局动作、跨屏接管与截图授权、模型能力、快速终态丢失。首轮的 6 项通过。shot-red.log 180 项 5 失败。真实的按屏截图用例失败，另有空队列测试替身、引擎退出时取消了测试父协程、旧调试替身增量编译后签名不匹配 AbstractMethodError 及其连带失败。修正测试输入、调试替身和停止路径，first.log 的 180 项、assembleDebug 均通过。未跳过旧测试。
- 操作前与操作后分开取同屏快照，空窗、包不符每 100 ms 重读，最多 2 秒，动作前还要等原有触摸预算。暂停、确认、规划与执行时每 400 ms 检查。窗口等待不会触发输入。测试替身模拟关窗、过渡到本应用、恢复、待归因、跳页，两个动作只提交两次。主屏请求体按 UTF-8 完整字节固定，副屏仅在本轮有视觉证据时提示视觉动作。
- 由公共演示屏类别筛选有效、非私有、编号大于 0 的显示，不能证明类型或 helper 归属。虚拟屏用户触摸暂停，未知归主屏。会话历史仅保存结构信息和固定摘要，旧记录按 0 读取，主屏写入省略该字段。协调器在引擎退出时保留已发出的真实终态，防止抢先写空 Stopped 掩盖停止原因。

## API 35 设备记录

- 每次替换调试包先 bridge close，adb install -r 后执行 node scripts/emulator/provision-bridge.mjs provision --device emulator-5560 --target-packages dev.aiauto.fixture --aactl tmp/task3/aactl.exe --adb 指定的绝对路径，四阶段成功。设备只用 LOCAL_DEMO，无外网模型、密钥和额外权限。首个实现版 App SHA-256 441DB3A373BAF1E7ADCAC1D5A9425107672CB733D94D28C65C228E6B6DBE9F70，夹具 CB08BBCCF9CD6C5C3932A4F2DA5D1F3E413C641A30FA9F83447F4B86D9346931，displayd 0D19DA2731BD57A9C1342E4EBCBCF95AD3E52451C17C302F934BE6DC293F21EA。
- 下文命令用本地量测脚本 node tmp/task3/check.mjs，观测摘录在 tmp/task3/results.jsonl。用主屏最新 hierarchy 找按钮。prepare N 从“助理”选择显示并进入会话页，run N 场景从“开始安全会话”或同编号“重试”启动，首步 uiStable 5 秒，再点击一次夹具 click_target，等待稳定 5 秒，结束。每步校验使用同一屏，结果从 observe semantic --display N 与调试包 run-as 只读历史交叉核对。
- 首次 prepare 的系统 hierarchy 没有反映已选 RadioButton，selected 均为 false。以首页截图和会话表单编号核对。首次 run 3 simple 于 10:05:19.849 启动，373 ms 后 Failed，期间 10:05:20.131 UiAutomation 注册，10:05:21.370 恢复原服务。运行中不再用 uiautomator dump，改用 screencap、dumpsys 及同屏无障碍快照。未为此放宽服务失效检查。
- 关闭 2 后无副屏首页 without.png 与改前 baseline.png 对比，主屏内容区 x=0..319、y=24..603 共 185600 像素，差异 0。缺省主屏开始后确实启动主屏夹具，最初脚本又在启动后立刻 dump，得到 Failed、stepCount=1 和窗口变化原因，未视为成功。
- 显示 3 为 isolated 720×1280、240 dpi。run 3 simple 10980 ms Completed，4 步，CLICK 0→1。首轮 dual 在新建独立任务后立即取得过渡尺寸，长按 x=539 超过主屏宽度，CLI 拒绝，未完成干扰测试。该轮会话 11010 ms Completed，主/副 CLICK 为 0/2。后续等界面稳定且核对坐标范围再操作。
- run 3 dual 在会话执行中通过 am start -W --display 0 -f 0x18000000 -n dev.aiauto.fixture/.MainActivity 打开独立同包任务。主屏 long_press_target 中点 (234,122)，input -d 0 swipe 234 122 234 122 700 使主屏 LONG_PRESS 0→1，点击仍 0。10:07:15.219 和 10:07:23.083 两次主屏代号均 s1-d88015679cca9dba，显示 3 上 CLICK 2→3、LONG_PRESS 仍为 0，10705 ms Completed。
- run 3 manual 在等待中从同屏最新 click_target 取中心，以 aactl action tap --display 3 模拟电脑接管。CLICK 3→4，takeover.png 可见“会话已暂停”。核对当前截图后点击“立即停止”，历史 Stopped、1 步，计数仍 4。未直接操作 assist 图形窗口。
- run 3 leave 首步内 action key --display 3 --key BACK，任务列表显示该屏已无前台应用。会话总长 5847 ms，Stopped，leave.png 提示目标应用不在显示 3 且需先在电脑打开。重新从电脑启动夹具。run 3 close 首步内 display close --display 3 返回 closed=true，会话总长 3012 ms，Stopped。close.png 可见“显示 3 已关闭，会话已停止”。返回首页仍提示失效与显式“改用主屏”，未自动切换。
- history.png 显示副屏终态和编号，滚到末尾 history-old.png 显示 09:52 的真实旧记录为“主屏”、0 步。选择编号的截图为 with.png，运行中为 running-simple.png。
- run 3 lock 首次 KEYCODE_SLEEP 后整机仍 Awake，主屏实际 OFF、副屏 ON，旧判断漏掉此情况，会话错误地完成 4 步，耗时 10613 ms。power-red.log 13 项中 1 项失败。补查主屏电源状态及 KeyguardManager，主屏电源仅用于安全检查，不获取该屏应用内容。power-green.log 定向 182 项及 assembleDebug 通过。
- 修订 App SHA-256 885BB7BF7B9199B6CA4C4FF6B2740D248445700E62B361EC5E1F221FAB276E28。新建同参数显示 4，run 4 lock 后 mWakefulness=Awake、显示 OFF/ON，showing=false、secure=false，2488 ms Stopped。KEYCODE_WAKEUP 后核对 ON/ON，lock.png 显示“手机已锁屏或熄屏，会话已停止”，CLICK 仍为 0。无密码锁，未设置或绕过任何凭据。凭据锁分支仅单测。
- 回首页选 4，在会话页开启本次截图，allowed.png 核对开关。run 4 screenshot 为 Completed、4 步、11621 ms，CLICK 0→1。此结果说明授权开启后能走通，未记录模型载荷，不能据此证明每帧都进入模型。平台取帧尺寸由前述探针直接确认。

## API 35 补测与执行边界

- 显示 4 保持截图授权，run 4 dual 总长 11905 ms、4 步 Completed。副屏 CLICK 1→2。主屏同包独立任务 (234,122) 长按 700 ms 后 LONG_PRESS 0→1，CLICK 仍为 0，后续代号 s1-d88015679cca9dba 不变。run 4 leave 总长 5873 ms Stopped，重新启动夹具再 run 4 close 总长 3184 ms Stopped。下文毫秒均为整次会话时长，不是事件发生到停止的延迟。同名截图以最后一次写入为准。
- 无副屏且手动选择主屏后，prepare 0 和 primary 复测。10:17:26 主屏 topResumedActivity 是 dev.aiauto.fixture/.MainActivity，CLICK 0。历史不写显示字段，第 2 步 Failed、242 ms。primary-result.png 为“模型返回的操作无法执行”。对照源码，主屏 LocalDemoProvider 仍给出 kind=duration、durationMs=2500，ProviderActionParser.validatePredicate 要求 operator 且不接受 durationMs。保持既有模型请求、启动与演示序列，不更改解析器。已证主屏启动、旧记录读取和首页外观，不能声称主屏演示完整成功或全部表现等价。协调器修复会使快速终态显示实际失败，旧竞态曾显示空停止记录。
- consent-red.log 为 23 项 1 失败。副屏等待确认时人工接管暂停，恢复后必须回到原确认，拒绝后提交次数为 0。scroll-red.log 为 43 项 1 失败。没有选择器的整屏滚动也须在校验和提交时锁定目标包。仅 App 内副屏会话为 Scroll 指定 expectedPackage，未改外部报文。final-targets.log 定向 204 项通过。
- 复测包 SHA-256 CF803155679F49AC75327BF28E0622DF44BC7AD767E5FF55B9438A03C5C13B6A。重复装包、预置。home-primary.png 与 baseline.png 同一区域对照 185600 像素差异 0。电脑创建 isolated 显示 5 并启动独立夹具。prepare 5 home-display 选定显示，home-display.png 可见预先在电脑打开应用及归属提示。
- run 5 dual 总长 11092 ms，Completed、4 步。10:23:13.790 主屏 CLICK/LONG_PRESS 0/0，input -d 0 swipe 234 122 234 122 700 后 0/1，10:23:14.847 和 10:23:22.418 主屏代号均 s1-d88015679cca9dba。副屏 0/0→1/0，s1-433a4a770593bb27→s1-dc590488b3bef062。running-dual.png 显示会话正在显示 5 上运行。
- run 5 lock 用 KEYCODE_SLEEP，mWakefulness=Awake，主屏 OFF、副屏 ON，2982 ms Stopped、1 步。唤醒后 lock.png 提示锁屏或熄屏，CLICK 仍为 1。run 5 leave 用 action key --display 5 --key BACK，核对显示 5 无前台任务，6288 ms Stopped、1 步。leave.png 提示目标不在该屏。重新在电脑打开应用，再 run 5 close，display close --display 5 返回 closed=true，3203 ms Stopped、1 步。close.png 为“显示 5 已关闭，会话已停止”。stale.png 提示失效和“改用主屏”。history-final.png 标注显示 5。上述截图已目检。
- display list 为空，bridge close 的 sessionClosed、forwardRemoved 均为 true，display stop 为 stopped=true。adb -s emulator-5560 emu kill 返回 OK，启动进程 21920 退出。

## 截图回调复查与第二轮冷启动

- 语义观察之后，截图回调复核仍可能遇到空窗。image-transition-red.log 的 AndroidSessionAdaptersTest 共 15 项 2 失败。恢复后仅重取同屏画面，丢弃并清零过渡帧，原授权、原目标和原层级都要复核，窗口持续为空时 2 秒内不再截取或发给模型。授权失效、敏感内容和安全窗口仍直接拒绝。image-transition-green.log 定向 206 项全过，含路由与会话。临时空窗发生在截图回调的精确时序由替身验证。
- 第二次以相同参数冷启只读 osdk-test-35，等待启动完成并核对原指纹。按要求卸载旧 App，等 8 秒装本地 debug 包与夹具，预置 LOCAL_DEMO、仅 dev.aiauto.fixture，provision 四阶段全部通过。最终 App SHA-256 2A72883165FC07D24D905B435A30D617BD0E5854DC2C6936D650D2FB517CC770，夹具与 helper 同第一轮。display start、create 得显示 2，720×1280、240 dpi、isolated。recheck-home.png 默认主屏。电脑启动夹具后 prepare 2 recheck-selected，选屏、授权截图见 recheck-selected.png、recheck-allowed.png。
- node tmp/task3/check.mjs run 2 dual 的两个前台任务分别为 t16（主屏）和 t15（副屏）。主屏 LONG_PRESS 0→1，CLICK 一直 0，10:33:22.885 和 10:33:31.746 主屏代号不变。显示 2 上 CLICK 0→1，LONG_PRESS 仍 0，4 步 Completed、11455 ms。运行中截图 running-recheck-dual.png。
- run 2 lock 时主屏 OFF、副屏 ON、整机 Awake，Stopped、1 步、2476 ms，唤醒后 CLICK 仍 1。run 2 leave 通过指定屏 BACK 使其为空，Stopped、1 步、5340 ms，提示在电脑上打开应用。见 recheck-lock.png、recheck-leave.png。重新打开夹具后 run 2 manual，通过电脑在同屏最新节点中心执行 action tap --display 2，CLICK 0→1，会话暂停，见 recheck-takeover.png。

- 确认主屏前台和暂停页截图未变，点“立即停止”，Stopped、1 步、18016 ms，CLICK 仍为 1，见 recheck-stop.png。run 2 close 后 closed=true、列表为空，Stopped、1 步、2781 ms。见 recheck-close.png 的“显示 2 已关闭，会话已停止”、recheck-stale.png 的显式重选、recheck-history.png 的停止记录。点击“已完成”筛选后量测脚本错误查找“任务已完成”，未匹配。重读页面为“已完成”，显示 2、4 步，与历史文件一致，见 recheck-done.png。截图均在 tmp/task3/，已目检。
- 收尾核对 display list 空，bridge close 的 sessionClosed、forwardRemoved 均为 true，display stop 为 stopped=true。adb -s emulator-5560 emu kill 返回 OK，进程 48900 退出。两轮均只操作该序列号，临时截图探针已移除。

## 汇合验证

- go test ./...、go vet ./... 均返回 0。make comments、make verify、make test、make build AACTL_BIN=tmp/task3/aactl-checked.exe 均返回 0，复跑日志 recheck-{comments,verify,test,build}.log。注释覆盖 736 个手写文件，检查器 17 例。3 个 Skill 镜像一致。未改变任何命令语法或 Skill，未执行 sync。
- cd protocol 后 npm test --offline，10/10 通过，14 schema、25 正例、44 反例、4 兼容检查通过。仅更新文档，外部协议、MCP、权限、P6、依赖与 Provider 网络白名单未变。
- android\gradlew.bat -p android --offline testDebugUnitTest lintDebug assembleDebug，recheck-full.log 为 BUILD SUCCESSFUL in 1m 43s。app 663、device-fixture 14、displayd 95、web-fixture 6，共 778 项，777 通过、无失败、1 项仓库原有 @Ignore（RecordingScriptStoreTest 的 1_1 fixture 往返，未改动）。lint 0 错误、116 警告，各模块依次为 70、18、5、23。git diff --check 通过。
- 未验真机、API 30–34、不同厂商、真实凭据锁、外接屏与第三方应用、真实模型、视觉坐标点击、assist 图形窗口以及通知和悬浮窗按钮的实际点击。模拟器实际验证了主屏熄屏、电脑同屏输入和会话内“立即停止”。主屏演示的第 2 步仍失败。用户要求保留工作区，未提交。
