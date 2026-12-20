# App 发布签名

GitHub Release 中的 `ai-auto-android_<version>.apk` 是经 R8 代码裁剪、资源裁剪，并用发布者
自己的密钥签名的 release 包。仓库里不存放 keystore 和口令：CI 从 GitHub Actions Secrets 读取，
本地构建从环境变量读取。签名缺失时发布直接失败，不会回退成调试签名。

## 1. 生成 keystore（只做一次）

在自己的电脑上用 JDK 自带的 `keytool`：

```bash
keytool -genkeypair -v -keystore aaa-release.jks -alias aaa \
  -keyalg RSA -keysize 4096 -validity 10000
```

按提示设置口令并填写名称等信息。默认格式是 PKCS12，这种格式的 key 口令与 keystore 口令相同，
所以下面的 `ANDROID_KEY_PASSWORD` 填同一个口令。

`aaa-release.jks` 和口令要长期备份在仓库之外（例如密码管理器）。丢失后，之后的版本就无法覆盖
安装已发布的版本，用户只能卸载重装。不要把它提交到 Git。

## 2. 在 GitHub 仓库添加 4 个 Secrets

仓库 Settings → Secrets and variables → Actions → New repository secret：

| 名称 | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `aaa-release.jks` 的 base64 文本 |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 口令 |
| `ANDROID_KEY_ALIAS` | 生成时的 `-alias`，上例为 `aaa` |
| `ANDROID_KEY_PASSWORD` | key 口令（PKCS12 与 keystore 口令相同） |

生成 base64 文本：

```bash
# macOS（复制到剪贴板）
base64 -i aaa-release.jks | pbcopy
# Linux
base64 -w0 aaa-release.jks
```

```powershell
# Windows PowerShell（复制到剪贴板）
[Convert]::ToBase64String([IO.File]::ReadAllBytes("aaa-release.jks")) | Set-Clipboard
```

也可以用 GitHub CLI 直接写入，口令会交互式输入，不进 shell 历史：

```bash
base64 -w0 aaa-release.jks | gh secret set ANDROID_KEYSTORE_BASE64   # macOS 用 base64 -i aaa-release.jks
gh secret set ANDROID_KEYSTORE_PASSWORD
gh secret set ANDROID_KEY_ALIAS --body aaa
gh secret set ANDROID_KEY_PASSWORD
```

之后推送 `v*` tag 或手动运行 Release workflow，即可产出正式签名的 App APK。workflow 会扫描
APK 不含测试控制入口，确认证书不是调试证书，并在日志打印证书 SHA-256 摘要，可据此核对后续
版本是否同一签名。

## 3. 本地构建签名包（可选）

Gradle 只认这 4 个环境变量，齐全时 `assembleRelease` 输出已签名的
`android/app/build/outputs/apk/release/app-release.apk`：

```bash
export AAA_RELEASE_KEYSTORE_FILE=/absolute/path/aaa-release.jks
export AAA_RELEASE_KEYSTORE_PASSWORD='...'
export AAA_RELEASE_KEY_ALIAS=aaa
export AAA_RELEASE_KEY_PASSWORD='...'
make release VERSION=0.1.0
```

缺任意一项时，`make release` 在构建前报错并列出缺少的变量名；单独运行
`make android-release-check` 仍可得到未签名的 `app-release-unsigned.apk`，只用于检查裁剪结果和体积，
不能安装。

## 4. 从调试签名版本升级

`v0.0.1` 等早期 Release 的 App 用的是调试签名。Android 不允许不同签名的同名 App 覆盖安装，
所以装过旧版的设备要先卸载旧 App（设置里卸载，或 `adb -s SERIAL uninstall dev.aiauto.android`），
再安装新的签名包。卸载会清除 App 内的模型配置、配对与录制等数据，需要重新设置。之后同一密钥
签名的版本可以直接覆盖安装。

## 构建说明

- App release 开启 `isMinifyEnabled` 与 `isShrinkResources`；项目规则见
  `android/app/proguard-rules.pro`。同次构建的 `build/outputs/mapping/release/mapping.txt`
  可还原崩溃堆栈，CI 不上传它。
- `aactl-displayd.apk` 仍是 displayd 的 debug 构建：它只作 `app_process` 的 CLASSPATH、不安装，
  签名不影响用途；它大量反射隐藏 API，裁剪收益小、出错风险高，所以不做 R8。
