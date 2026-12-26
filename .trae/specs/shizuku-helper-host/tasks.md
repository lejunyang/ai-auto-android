# 手机端经 Shizuku 启动 displayd 任务

功能用途：记录 shizuku-helper-host 的实施步骤与验收勾选。

## T1 实现

- [x] App 内置同次构建的 helper，登记 Shizuku provider 与 AIDL。范围 `android/app/`、`android/displayd/build.gradle.kts`。
- [x] shell 侧启动、查询、停止与身份核对；JVM 单测。范围 `android/app/src/main/java/dev/aiauto/android/displayhost/`。
- [x] “虚拟屏服务”页、授权与 Binder 失效处理；JVM 单测。范围 `ui/displayhost/`、`ui/settings/`、`ui/AiAutoAndroidApp.kt`。
- [x] 更新路线图边界、架构、安全与使用文档。

## T2 设备验收

- [x] 模拟器上用测试服务端验证授权、启动、停止、占用、摄像头模式、root 拒绝和 Shizuku 退出，见 `progress.md`。
- [ ] 真机安装官方 Shizuku，用无线调试启动并在授权框里允许，重复启动与停止。安装和授权必须由用户完成。
- [ ] 真机重启后，按页面提示重新启动 Shizuku 与 helper，再由电脑连接使用。
- [ ] 记录厂商系统上 Shizuku 退出后 helper 是否继续运行。

回滚：删除本页与依赖即可，电脑端启动方式不变；手机上残留的 helper 用 `aactl display stop` 清理。
