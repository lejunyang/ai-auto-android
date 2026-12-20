# App 正式签名 release APK 规格

## 目标

GitHub Release 的独立 App 资产从调试签名、未裁剪的 `ai-auto-android_<version>_debug.apk`（v0.0.1 实测
76156488 字节）改为 R8 代码裁剪、资源裁剪并由发布者自管密钥签名的 `ai-auto-android_<version>.apk`。
本规格取代 [release-bundles](../release-bundles/spec.md) 中“App 使用 :app:assembleDebug、App debug APK
单独发布”两条，其余发布契约不变；不回写该规格的历史验收。

## 决策

- 签名只来自环境变量 `AAA_RELEASE_KEYSTORE_FILE`、`AAA_RELEASE_KEYSTORE_PASSWORD`、
  `AAA_RELEASE_KEY_ALIAS`、`AAA_RELEASE_KEY_PASSWORD`；CI 由 Secrets `ANDROID_KEYSTORE_BASE64`、
  `ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 注入。仓库不含 keystore、口令或默认值。
- 签名缺失时发布失败（workflow 预检 + 发布器构建前检查），不回退调试签名或未签名包：换签名会让已安装用户
  无法覆盖升级，静默回退比失败更难发现。
- 未配置签名时 `assembleRelease` 仍产出 `app-release-unsigned.apk`，供 verify CI 检查 R8 规则、零测试入口和体积。
- displayd helper 保持 `:displayd:assembleDebug`、不做 R8：只作 `app_process` CLASSPATH，签名无用；
  大量反射隐藏 API，裁剪收益小、破坏风险高。
- 保留 `material-icons-extended`：R8 会移除未引用图标，手抄图标路径数据维护成本高且无额外体积收益。
- 保留规则只写库未自带的：`OverlayLifecycle` 反射调用的三个 `ViewTree*.set`；Tink jar 无 R8 规则，
  对其可选依赖与注解缺类 `-dontwarn`。kotlinx.serialization、CameraX、Compose 依赖自带 consumer 规则。

## 验收

- `go test ./scripts/releasebundles`：签名四项缺任一项或 keystore 不存在时构建前失败，错误不含口令；资产名无 `_debug`。
- verify CI：`make android-release-check` 通过（R8 成功、`verifyReleaseApk` 0 findings、打印 debug/release 体积）。
- Release workflow（需负责人配置 Secrets 后运行）：零测试入口扫描、`apksigner` 证书非调试证书并打印 SHA-256 摘要。
- 设备验收由负责人完成：卸载旧调试签名 App 后安装新包，冒烟首页、设置/模型配置、扫码配对（CameraX + Tink 回退）、
  悬浮窗（ViewTree 反射）、无障碍服务、Bridge 会话与录制回放，确认无 R8 引起的崩溃。本规格不声称已完成设备验收。

## 回滚

还原 `android/app/build.gradle.kts` 的 `isMinifyEnabled/isShrinkResources/signingConfig`、发布器 App 路径与资产名、
workflow 签名步骤即可回到 debug APK 发布；已用新密钥安装的设备回滚时同样需要卸载。
