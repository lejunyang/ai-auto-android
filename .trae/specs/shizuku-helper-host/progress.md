# 手机端经 Shizuku 启动 displayd 进展

功能用途：按时间追加记录 shizuku-helper-host 的实现结果与设备证据，不改写历史条目。

## 2026-12-26 实现与模拟器验收

设备：Android Emulator，API 35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，
320×640/160dpi，en-US，只读启动。

没有安装官方 Shizuku。服务端是仓库外的测试程序：以 shell 身份运行，按 Shizuku 13.1.5 的公开 AIDL 实现，
经 `ShizukuProvider` 把 Binder 交给 App，并按类名加载用户服务。它能证明 App 一侧的流程，不能代替真实 Shizuku。

通过的步骤，均从真实界面点击：

- 未安装 Shizuku 时只显示说明；Binder 到达后要求授权，授权前没有绑定用户服务。
- 拒绝并不再询问后引导到 Shizuku；在服务端放行后回到页面即可用。
- 点启动后 helper 以 `shell` 属主运行；`aactl display status` 直接可用，`display start` 认出是同一份，
  建屏、启动夹具和截图正常，页面显示进程号与 1 块屏。
- 离开页面后用户服务被移除，helper 与虚拟屏不受影响。
- 点停止后 `display status` 返回 `DISPLAYD_NOT_RUNNING`，APK 与日志已删除。
- 电脑以摄像头模式启动的 helper 拒绝从手机停止，并继续运行。
- 固定套接字被另一个 shell 进程占用时显示“被占用”，不停止对方；对方退出后可正常启动。
- 服务端退出后页面立即失效，已启动的 helper 继续运行。
- 服务端自报 root 身份时拒绝，且没有绑定用户服务。
- 启动、停止与 root 拒绝在经 R8 处理的 release 包（临时密钥签名）上重跑通过。
- 全程没有调用过 Shizuku 的任意命令接口。

未验证：官方 Shizuku 与它的授权框、真机、手机重启后的恢复。

## 2026-12-26 API 33 与 34 模拟器补充

设备：API 33 `google/sdk_gphone64_x86_64/emu64x:13/TE1A.240213.009/12342917:userdebug/dev-keys`；
API 34 `google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`；
主屏均为 320×640/160dpi，一次性临时 AVD。

用同一个测试服务端重跑：启动、电脑端识别、建屏与截图、离开页面、停止并清理、套接字被占用、服务端退出、root 拒绝都通过。
摄像头模式拒绝停止在 API 34 上通过；API 33 无法以摄像头模式启动 helper，不适用。
