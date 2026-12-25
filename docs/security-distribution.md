# 安全与分发

本文是工程安全基线，不是法律意见，也不构成 Google Play 审核保证。政策结论按
2026-07-18 可访问的官方文档整理；随包供应链节另记本次核对日期。发布前必须重新核对最新全文。

## 随包二进制供应链与许可

默认完整包附带官方 Platform-Tools 的 **ADB 运行子集**，精简包不带 ADB；两者都有
同次源码构建的 CLI 与 `aactl-displayd.apk`。App APK（R8 裁剪、发布者签名）独立发布，
所有八归档和 App APK 均列入 SHA256SUMS，不再额外发布裸 CLI。

Platform-Tools 固定在 [osdk.toml](../osdk.toml) 的 `37.0.3`，供应链记录见
[固定清单](../scripts/platform-tools.lock.json)。清单于 2026-12-12 从 Google
[repository2-3.xml](https://dl.google.com/android/repository/repository2-3.xml) 的稳定
`platform-tools` 包获取系统、版本、归档名、字节数和 SHA-1；先核对实际下载的大小与
官方 SHA-1，再计算并固定 SHA-256。完整取值和下载核对过程见
[发布规格进展](../.trae/specs/release-bundles/progress.md)。这些摘要提供固定和一致性校验，
不等同于独立的发布签名或第三方审计。

发布器只允许 `https://dl.google.com/android/repository/` 的 HTTPS 下载，并拒绝离开该
官方目录的重定向。每次使用缓存也重新核对大小、SHA-1、SHA-256；三个系统均通过才
提取。解包前逐条验证归档路径和类型，拒绝绝对路径、`..`、符号链接、非常规条目和重复
路径，只读取固定白名单：ADB、Windows 的 `AdbWinApi.dll` / `AdbWinUsbApi.dll`，以及
原样附带的 `platform-tools/NOTICE.txt`。macOS 两架构共用官方通用 ADB。其它工具、
压缩包、缓存均不进发布包或 Git；本项目不承诺包含完整 Android SDK。

完整包下载或使用缓存之前，发布者必须先阅读
[Android SDK 许可条款](https://developer.android.com/studio/terms)，再显式设置：

```bash
AACTL_ACCEPT_ANDROID_SDK_LICENSE=android-sdk-license make release VERSION=0.1.0
```

CI 显式设置同一变量，与安装工具链的 `accept-license=android-sdk-license` 一致；
`--yes`、缓存已存在或运行测试都不能替代此同意。只生成精简包可设置 `BUNDLES=slim`，
不获取/读取官方归档；Go 与 Gradle 强制离线，工具链和依赖须预先准备。
输出在专属 staging 完成后整体发布，失败清理 staging 与未验证下载；已有输出目录
不会被覆盖。归档固定顺序、权限和 `SOURCE_DATE_EPOCH`（默认提交时间），ZIP 的 DOS
时间精度为两秒；这不等于承诺 Go/Android 上游构建的所有输入均逐字节可复现。

**再分发官方二进制受 Android SDK 许可条款约束。** 负责人已知悉该风险并决定提供
完整包；发布者仍应自行评估适用条款与再分发风险，附带 NOTICE 或设置环境变量不构成
对再分发权利的法律认定。本文不是法律意见，也不替负责人作法律判断。
仓库当前没有 LICENSE，本任务未选择许可证或添加自拟许可文本；项目自身许可证待
负责人决定，已登记到路线图 N60.2 后续项。

完整包优先使用随包 ADB；机器上不同版本的 ADB 交替使用可能互相重启共享服务并打断
连接。用 `AACTL_ADB_PATH` 指向同一官方 ADB，或改用精简包；参见
[排障说明](troubleshooting.md#adb-版本冲突)。本轮只在 Windows 实际运行包，macOS/Linux
只有结构与摘要检查，尚无对应系统上的运行、公证或隔离属性结论。

## 安全模型

主要风险包括：控制错误设备、ADB 或 Bridge 被未授权主机使用、模型生成越权
动作、UI/截图泄露敏感数据、录制保存 secret、供应链 APK 被替换，以及把完整
自主无障碍版本误当作 Google Play 合规版本。

### 已实现控制

| 边界 | 当前控制 |
| --- | --- |
| 设备选择 | 每次设备操作显式携带 serial；多设备不猜测目标 |
| ADB | 依赖设备端 RSA 授权；只调用固定 argv，不暴露任意 shell |
| 无障碍 | App 内独立醒目披露、目标包白名单、前台包复核 |
| Bridge 网络 | 默认关闭，只绑定设备 `127.0.0.1:38383`，通过指定设备的 ADB forward 访问 |
| Bridge 会话 | 120 秒一次性码、900 秒随机 token、300 秒 requestId 防重放 |
| Bridge 资源 | 1 MiB 消息、4 个并发请求、8 个连接、请求 deadline |
| Provider 输出 | 严格 JSON、动作白名单、未知字段拒绝、一次只执行一个动作 |
| 风险动作 | 支付、安装、授权、系统设置等阻断；发送、提交、删除等要求当次确认 |
| API Key | Android Keystore 中不可导出的 AES-256/GCM 密钥加密后写入 SharedPreferences |
| UI 数据 | 密码和敏感节点清除文本/内容描述；Provider 默认接收有界语义摘要，显式截图授权后还可接收最小 PNG 和 observation 元数据（N44/N45） |
| 本地数据 | App 关闭备份和设备迁移提取；截图文件按当前用户读写权限创建 |

App 清单设置 `android:usesCleartextTraffic="false"`，无障碍元数据明确为
`isAccessibilityTool="false"`。后者符合产品不是残障辅助工具的真实定位，不能
为了规避审核而改为 `true`。

### 仍需按敏感数据处理

- Bridge token 以明文保存在当前用户配置目录；macOS/Unix 使用 `0600`，
  Windows 当前仅依赖用户目录 ACL，不使用系统凭据库。
- 录制脚本未单独加密，只位于 App 私有目录；secret 引用不含明文，但普通输入、
  包名、选择器和界面文本仍可能敏感。
- App 回放 secret 在当前详情页和本次调用内存中存在；电脑端不支持传入 secret。
- UIAutomator XML 没有 App 端敏感节点脱敏；截图可能包含通知、键盘建议和浮层。
- Provider 是用户配置的外部数据处理方。语义摘要及显式授权的最小截图会发送到其 Base URL，使用者
  必须评估其隐私政策、数据驻留、日志和保留策略。
- AI 会话 audit 在内存状态中保留最近 100 条阶段消息；N56 另有有界会话历史持久化，
  任务标题固定为“自动化任务”，不保存原始任务文本。两者均不构成持久化合规审计。
- 本项目不绕过 `FLAG_SECURE`，保护页面为空或不可访问时应失败。

## 操作禁区

不论分发渠道，默认禁止自动执行：

- 支付、购买、转账、银行、钱包和凭据恢复；
- 输入、记录或转发密码、验证码、配对码、token；
- 安装、卸载、授予权限、开启无障碍、设备管理或系统安全设置；
- Root、remount、关闭校验、恢复出厂、修改 ADB 信任；
- 选择器歧义时猜测点击，或绕过 Android 隐私/安全控制；
- 任意 shell 和未列入类型化接口的 ADB 命令。

自动化成功必须由动作后的新观察验证。超时可能表示结果未知，涉及外部副作用时
不得盲目重试。

## Google Play 2026 政策禁区

[Google Play AccessibilityService API 政策](https://support.google.com/googleplay/android-developer/answer/10964491)
当前明确禁止使用 Accessibility API 让 App **自主发起、规划并执行动作或决策**。
政策说明允许窄目的、静态人类定义脚本的确定性规则自动化，但这不构成对具体 App
的预先批准。

Play 的
[敏感权限与 API 政策](https://support.google.com/googleplay/android-developer/answer/16558241)
还列出以下禁区：

- 未经用户许可改变设置，或阻止用户禁用/卸载应用；
- 绕过 Android 内建安全、隐私控制和通知；
- 以欺骗方式改变或利用 UI；
- 将 Accessibility API 用于远程通话录音；
- 不是真实残障辅助工具却声明 `isAccessibilityTool=true`。

非 Accessibility Tool 还必须：

- 在正常使用路径、请求权限之前提供独立的 App 内醒目披露；
- 说明读取/收集的数据以及用途和分享方式；
- 通过明确肯定操作取得同意，返回或离开页面不能算同意；
- 完成 Play Console Accessibility 声明并提供演示视频；
- 维护隐私政策和 Data safety 声明。

**对当前仓库的结论**：App 内“观察 -> AI 规划 -> 本地执行 -> 验证”闭环属于上述
自主能力。仓库当前只有一个 application variant，没有移除自主闭环的 Play
变体，因此完整 APK 不应被描述为可公开上架 Google Play。

一个可能提交审核的 Play 变体至少需要在构建产物中移除自主规划与连续执行，只
保留建议、用户逐步选择和每步明确确认；还需单独完成披露、声明和数据安全工作。
该变体当前未实现，不能从文档推定其合规。

## 分发渠道

| 渠道 | 适用性 | 要求与边界 |
| --- | --- | --- |
| Google Play 公开版 | 当前完整版不适用 | 必须先实现并验证裁剪变体；审核结果不可保证 |
| 签名 APK 受控侧载 | 适合开源、高级用户和内部测试 | 发布签名、SHA-256、可信 HTTPS 来源、用户主动安装、升级保持同一签名 |
| ADB 开发安装 | 仅开发和测试 | 官方 2026 FAQ 说明 ADB 安装不要求开发者验证；本项目 `aactl` 不提供安装命令 |
| Managed Google Play 私有 App / EMM | 适合受管企业设备 | 组织管理员审批、限定可见范围、托管更新和撤销；不是所有 EMM 都支持同一发布方式 |
| 企业自有制品库/MDM | 适合受控终端 | 组织签名、设备合规、访问控制、审计、回滚和应急撤销 |

[Managed Google Play 私有 App](https://support.google.com/googleplay/work/answer/9146439)
可通过支持的 EMM 发布 AAB 或 APK，通常只对指定组织可见。私有发布和企业管理员
审批不等于自动豁免所有 Play 条款、隐私法律或组织安全要求。

本 App 不是 Device Policy Controller，没有静默安装、托管配置或设备所有者
能力。企业分发只能管理当前普通 App，不能把未实现的 DPC 能力写入方案。

## 侧载与 2026 开发者验证

Android 官方
[备选分发指南](https://developer.android.com/distribute/marketing-tools/alternative-distribution)
说明 Android 8.0 及以上由用户按安装来源单独允许“安装未知应用”。不要引导用户
全局降低安全设置，也不要自动点击安装或授权界面。

[Android 开发者验证 FAQ](https://developer.android.com/developer-verification/guides/faq)
截至本文日期说明：

- 2026-09-30 的首阶段执行仅针对指定地区和参与商店，直接侧载暂不受该阶段影响；
- 计划在 2027 年扩大全球执行，建议非 Play 分发也提前验证身份并注册包名；
- ADB 开发安装不受验证和高级流程等待期影响；
- 组织商店向受管设备分发的企业 App 不要求该验证，但从其他来源安装时仍建议注册；
- 未验证开发者的高级侧载流程计划包含开发者模式、风险确认、重启认证和等待期。

这些规则处于分阶段上线状态，不能将“当前可侧载”解释为长期不需要注册。

## 当前制品状态

本地 Android 定向验证和构建：

```bash
make android-test
make android-lint
make android-build
```

输出为：

```text
android/app/build/outputs/apk/debug/app-debug.apk
```

当前发布脚本可打包 macOS arm64/amd64、Windows amd64、Linux amd64 CLI、
R8 裁剪并签名的 App release APK 和 `SHA256SUMS`；签名环境变量缺失时直接失败：

```bash
make release VERSION=0.1.0
```

输出目录默认为 `dist/`。Release workflow 可在 `v*` tag 或手动触发时从 GitHub Secrets
读取发布签名、扫描零测试入口、确认证书不是调试证书、验证校验和并发布 GitHub Release。
密钥生成、Secrets 配置和从调试签名版本升级的步骤见 [App 发布签名](release-signing.md)。

`v0.0.1` 等早期 Release 的 App 仍是调试签名的 debug APK，只适合开发验证。发布签名由项目
负责人自管，流水线只证明制品由该密钥签名，不等同于下文渠道要求的全部条件。

## 发布制品最低要求

生产分发前必须完成：

1. 在受控密钥管理系统中保管发布私钥；不提交 keystore、密码或签名配置。
2. 使用稳定 application ID 和同一签名证书发布后续升级。
3. 对 APK 验证签名并记录证书摘要：

   ```bash
   apksigner verify --verbose --print-certs release.apk
   ```

4. 分别生成并发布 SHA-256：

   macOS：

   ```bash
   shasum -a 256 release.apk
   ```

   Windows PowerShell：

   ```powershell
   Get-FileHash -Algorithm SHA256 .\release.apk
   ```

5. 在与 APK 不同的可信通道公布预期 SHA-256 和签名证书摘要。
6. 从干净环境复验 APK、版本号、包名、最低 API、权限、网络安全配置和
   `isAccessibilityTool=false`。
7. 对每个渠道记录可见范围、升级、回滚、撤销、隐私联系人和事件响应负责人。

`apksigner` 的签名必须在最终 APK 修改完成后验证；签名后改动 APK 会使签名失效。
参见官方 [apksigner 文档](https://developer.android.com/tools/apksigner)。

## Secret 与日志清单

虚拟摄像头必须由操作员显式 `display start --virtual-camera` 启用。伴生关联只使用
固定shell包与标记MAC；默认停止精确移除，显式CLI stop --keep-camera-association可保留，
不影响其它关联。启动失败只移除本次新建关联，既有/崩溃遗留原样保留，需默认stop显式移除。
保留期间常驻shell的COMPANION_DEVICE_APP_STREAMING关联及用户此前授予目标应用的
虚拟CAMERA授权，归还/转手前执行不带开关stop（无helper也可）；绝不disassociate-all。
2026-11-19集成方在b6956单台真机验证关联10及虚拟CAMERA授权跨手机/helper重启保留，
无新权限框且实际读回；不保证其它ROM或新关联继承，MCP没有此入口。
BUSY表示尚有活动相机流，helper/文件/图片/关联全部保留，启动失败回滚也不得删除新建关联
来间接注销活动设备；必须先让应用释放相机，由操作员决定是否手动force-stop，产品不执行。
出流时禁止kill helper，崩溃/外部终止可能使A16系统virtual_camera卡死，需负责人重启恢复。
该机70f8ae3构建的close/带开关stop/默认stop三种出流拆除路径各1次未卡死，不代表全部时序安全；
BUSY实际触发/人工释放后恢复、两屏同时shutdown及创建失败残留仍待验。图片只通过CLI
提供主机普通PNG/JPEG，8MiB/4096上限、随机UUID临时路径、拒绝符号链接和失败清理；
不增加模型主机文件入口。helper不授予应用CAMERA，也不自动点权限框；虚拟设备上
的相机授权由用户单独完成。fixture相机页只在测试应用中，生产App/Bridge不增加入口。
三档配置和注册不代表真实画面已验收，分发时应保留[虚拟摄像头限制](virtual-camera.md)。

不得进入 Git、命令参数、聊天、发布日志或工单：

- Provider API Key、发布私钥和 keystore 密码；
- ADB 无线配对码、Bridge 一次性码和 session token；
- 密码、验证码、支付数据和回放 secret；
- 原始截图、完整 UIAutomator XML 和未脱敏语义树；
- 可识别个人的设备 serial、Wi-Fi endpoint 和消息内容。

优先让 `aactl devices pair` 和 `aactl bridge open` 从 stdin 读取码。虽然
`bridge open --code` 语法存在，但会把码放入进程参数和 shell 历史，不应用于
正常流程。

## 参考

- [Google Play AccessibilityService API 政策](https://support.google.com/googleplay/android-developer/answer/10964491)
- [Google Play User Data 政策](https://support.google.com/googleplay/android-developer/answer/10144311)
- [Android 开发者验证](https://developer.android.com/developer-verification)
- [Managed Google Play 私有 App](https://support.google.com/googleplay/work/answer/9146439)
- [Android Keystore](https://developer.android.com/privacy-and-security/keystore)
- [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE)

## App 权限与 MVP 限制

以下两节从根 README 移来，内容未改。

### Android 权限

- INTERNET / ACCESS_NETWORK_STATE 用于 Provider 网络访问与网络状态。
- CAMERA 用于用户主动触发的二维码扫描；无相机或拒绝权限时可手工输入邀请码。
- FOREGROUND_SERVICE / FOREGROUND_SERVICE_SPECIAL_USE 用于有通知、可暂停/停止的会话保活。
- POST_NOTIFICATIONS 用于会话状态通知，Android13+ 运行时授权由用户完成。
- RECORD_AUDIO 用于按需语音输入，未授权时返回权限缺失，不能据清单声明推定已授权。
- SYSTEM_ALERT_WINDOW 用于受控悬浮助理，须用户到系统设置手动授权。
- QUERY_ALL_PACKAGES 用于列出可启动应用并逐包配置授权，不等于获得这些应用的控制权限。
- AccessibilityService 必须由用户先接受 App 内独立醒目披露，再到系统设置手动
  启用；App 不能替用户授权。
- 用户必须配置允许的目标包。前台包不匹配、敏感目标或能力不可用时执行失败关闭。
- 桌面桥默认关闭，只绑定设备 loopback；每次由用户开启并使用一次性码建立短期会话。
- ADB 的 USB/无线调试授权属于电脑与设备间的独立信任，必须由设备用户确认。

### MVP 限制

- 仅支持 Android 11 / API 30 及以上；不支持 Root、Device Owner、
  蓝牙 ADB、互联网远控、OCR 或设备农场。
- Shizuku 是可选项，只用于用户在“虚拟屏服务”页启动、查询和停止 displayd。App 需要用户在 Shizuku 的
  授权框里允许；用户服务只有三个无参数方法，拒绝 root 身份，不接受命令、路径或文件，也不经 Bridge、
  MCP 或 App AI 触发。获授权的 App 理论上可以使用 Shizuku 的全部能力，不需要时请在 Shizuku 里撤销。
- 直接ADB只提供预定义的类型化命令，不提供任意shell；文件传输、判据与虚拟屏同样受各自边界约束。
- 录制订阅点击、长按、文本、滚动和窗口变化；由 App 执行器发起的 Back、Home、
  Recents 也会录制。原始触摸、物理系统导航和自由手势不在录制范围内。
- 普通 Bridge 快照不回传截图；获授权的 debug disposable emulator 原子视觉执行请求
  是例外，可携带有界 PNG 并在校验/执行后清零。App AI 默认发语义摘要，只有显式允许
  截图且取得有效授权时才发送有界图像与 observation 上下文。原始 ADB 截图/XML 可能含敏感内容。
- CLI 可列出但不能编辑录制脚本，也不能向回放传入 secret；MCP 不执行录制回放。
- 支付、购买、安装、授权和系统安全设置被禁止；发送、提交、删除等动作需要当次确认。
