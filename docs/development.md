# 开发与验证

本页从根 README 拆出，内容未改。

固定工具链为 Go `1.26.5`、JDK `21`、Android SDK `36`、AGP `9.1.1` 和
Gradle `9.3.1`。本机 SDK 路径不得提交到仓库。

使用最新正式版 osdk；CI 通过官方 `lejunyang/one-sdk@main` Action 和
`version: latest` 安装，不再手写下载器或固定 osdk 程序版本。Go/JDK/Android 等项目
工具链继续由 `osdk.toml` 固定。Action 只负责 osdk，本项目的工具安装和许可证选项由后续
显式步骤执行。安装前可用
`osdk android licenses show android-platforms` 查阅许可证；`--yes` 只处理普通确认，
不会替代 Android SDK 许可证同意。以下安装命令显式限定为本请求的 `android-sdk-license`：

```bash
osdk --yes trust .
osdk --yes install go node java android-platforms android-build-tools android-platform-tools -o accept-license=android-sdk-license
osdk exec -t go -t node -- make test verify build
make android-verify
```

Windows 的 `conda:m2-base` 用 `when` 限定平台；Windows 开发者另执行 `osdk --yes install`，
在激活 osdk 的 shell 中使用 Makefile。模拟器和镜像设为 lazy，只有设备测试需要时才运行
`osdk --yes install android-emulator android-system-images -o accept-license=android-sdk-license`。
系统安装工具链时仍可直接使用原有入口：

```bash
make test
make verify
make build
ANDROID_HOME=/path/to/android-sdk ./android/gradlew -p android \
  --no-daemon testDebugUnitTest assembleDebug lintDebug
AACTL_ACCEPT_ANDROID_SDK_LICENSE=android-sdk-license make release VERSION=0.1.0
# 仅精简包：不下载 Platform-Tools；Go/Gradle 依赖和工具链必须已在本地准备好。
make release VERSION=0.1.0 BUNDLES=slim DIST_DIR=dist-slim
```

App release APK 需要发布签名：`make release` 前设置 `AAA_RELEASE_KEYSTORE_FILE` 等四个环境变量，
见 [App 发布签名](release-signing.md)。`make android-release-check` 不需要签名，构建未签名的 R8 包，
扫描零测试入口并打印体积，用于检查裁剪规则。

`make test` 运行协议、Skills、Go 格式、单测和 vet；`make verify` 运行协议与
Skills smoke、fake ADB 定向测试和工具链元数据检查；`make doctor` 检查本机完整
工具链。发布器要求新的专属 `DIST_DIR`，不会覆盖已有目录；`SOURCE_DATE_EPOCH` 未设置时
取提交时间，归档固定排序、权限和时间。Windows 源码构建应显式传入真实 `GO=.../go.exe`，
避免无扩展名垫片无法被子进程定位。仅精简构建限制 Go/Gradle 离线；工具链需事先安装。
默认发布目录 `dist/` 被忽略；自定义目录请使用忽略的 `artifacts/` 或仓库外位置，所有产物和
下载缓存均不应提交。完整包下载/使用缓存前必须显式同意上述许可变量，CI 同样显式传入。
