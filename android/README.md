# Android Application

Kotlin 与 Jetpack Compose Android 应用位于此目录。当前包含 Material 3 App
外壳、页面导航、Provider 配置、OpenAI 兼容请求、严格动作解析和 Android
Keystore 加密存储，以及受目标包白名单约束的 AccessibilityService。

无障碍页会先显示读取与操作范围，要求用户明确同意并配置目标包，再跳转
系统设置启用服务。执行层按需生成脱敏 UI 快照，不长期保存平台节点；节点
动作优先于手势，只有协议显式提供时才使用坐标回退，歧义选择器会明确失败。
密码、验证码和支付相关节点不保留文本或内容描述。

桌面桥默认关闭，只能由用户在 App 的“桌面桥”页面开启。服务显式绑定设备
`127.0.0.1:38383`，不监听 LAN；页面显示 2 分钟有效的一次性码，配对后签发
最长 15 分钟的随机会话 token。桥限制单条 NDJSON 消息为 1 MiB、并发请求为
4，并对错误 token、过期会话和重复 `requestId` 返回稳定协议错误。

工具链基线由 `gradle/libs.versions.toml` 定义，需要 JDK 21 与 Android SDK
36。SDK 路径应通过 `ANDROID_HOME`、`ANDROID_SDK_ROOT` 或未提交的
`local.properties` 提供。

```bash
./gradlew test
./gradlew lintDebug
./gradlew assembleDebug
```

Debug APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。

Release 构建开启 R8 代码与资源裁剪。配置了 `AAA_RELEASE_*` 四个签名环境变量时输出已签名的
`app/build/outputs/apk/release/app-release.apk`，否则输出不可安装的 `app-release-unsigned.apk`；
详见 [App 发布签名](../docs/release-signing.md)。
