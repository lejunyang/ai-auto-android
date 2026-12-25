# 虚拟屏中文输入任务

## T1 实现

- [x] App：`TextSplice` 纯逻辑与 `DisplayTextInserter`，Bridge `text.insert` 方法、能力位与分发；JVM 单测。
- [x] Go：`bridge.Service.InsertText` 与单测；assist 能力探测、非 ASCII 路由、回执 `mode`，CLI 注入已建立的 Bridge 会话。
- [x] 文档：`docs/assist.md`、`docs/protocol.md`、请求 schema 方法枚举。

本地没有 Android SDK 与 Kotlin 编译器，App 侧编译与单测只能靠 CI 的 Android 作业。

## T2 设备验收

- [x] 模拟器或授权设备：`bridge open` 后 `assist --display N`，在虚拟屏输入框光标中间输入中文与 emoji，读回内容与光标位置正确。
- [x] 同上，密码框回 `mode:"replace"`；没有焦点时回错误且主屏输入框不变。
