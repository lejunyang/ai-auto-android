# 任务

功能用途：列出本次修复的步骤、范围与验收证据。单个会话串行完成，没有并行波次。

- [x] T1 在 API 35 复现两个缺陷并用临时日志确认原因。日志改动不提交。
- [x] T2 依赖 T1。先写失败单测，再改 `ReplayEngine`、`AccessibilityActionRouter` 与回放网关。
- [x] T3 依赖 T1。先写失败单测，再加 `RecordingWindowTracker`、缺口映射与服务接线。
- [x] T4 依赖 T3。脚本存储、协议 1.1、可读文案、dry-run 与录制界面支持缺口。
- [x] T5 汇合验收：API 35、API 30 一次性模拟器，主屏与虚拟屏，证据见 progress.md。
- [x] T6 更新 `docs/recording.md`、`docs/virtual-display.md`、`docs/protocol.md`，运行全量检查。
- [ ] 真机、API 31–34 与 OEM 未验。真机授权必须由用户完成。

回滚：撤销本次提交即可。已保存且含 `recording.gap` 的脚本旧版 App 无法读取，回滚前先在编辑器删除标记。
