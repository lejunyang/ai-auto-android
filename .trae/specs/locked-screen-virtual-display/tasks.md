# 锁屏后虚拟屏继续运行任务

## T1 实现

- [x] displayd：`whenLocked` 解析、`UnlockPolicy`、`UnlockedDisplayBackend`、锁检查豁免、通知与解锁后自动关闭；纯逻辑单测。
- [x] Go：`vdisplay.CreateUnlocked`、服务层路由与摄像头互斥、CLI `--allow-when-locked`、MCP schema 不暴露；单测。
- [x] 文档：`docs/virtual-display.md`、displayd README、验收清单第 7 步。

本地没有 Android SDK：displayd 对 Android 15 框架 jar 编译通过，纯逻辑单测直接跑通；Gradle 构建与 lint 靠 CI。

## T2 设备验收

- [ ] API 35 设备可行性：`display start --virtual-camera` 后 `display create --allow-when-locked` 成功，或记录 `UNSUPPORTED_API` 的原因。
- [ ] 锁屏后该屏仍可点按与取帧，普通屏仍拒绝；通知可见；解锁后 2 秒内该屏关闭、通知改为已关闭。
