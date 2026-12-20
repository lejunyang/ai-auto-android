# 进展（append-only）

## 2026-12-20 实现

- 改动：App release 开启 R8 与资源裁剪并按环境变量签名；发布器改用 `:app:assembleRelease`、构建前检查签名、
  资产名 `ai-auto-android_<version>.apk`；Release workflow 从 Secrets 解码 keystore、发布前扫描并校验证书；
  verify CI 新增 `make android-release-check`；新增 docs/release-signing.md 并更新安装、开发、安全分发文档。
- 本地：`go test ./scripts/releasebundles` 通过。本环境未装 Android SDK，R8 构建结果与体积以 verify CI 为准。
- 未做：真实签名 Release 运行（需负责人配置 Secrets）、设备冒烟。
