# 虚拟屏语义快照任务

功能用途：P7 的实施步骤与验收勾选；负责人批准 spec.md 的决定前不开始 T1。

## T0 批准

- [ ] 负责人选定取数来源（推荐 A Bridge）与 `whenLocked:"allow"` 屏锁定时的处理（推荐拒绝）。

## T1 实现（建议拆 3 个提交）

- [ ] App：抽出按显示取窗口函数供 `DisplayTextInserter` 与快照共用；`ui.snapshot` 可选 `displayId`、能力位；JVM 单测。
  范围：`android/app/src/main/java/dev/aiauto/android/accessibility/`、`bridge/`。提交 `feat(bridge): snapshot windows on a given display`。
- [ ] Go：`s1-` 代号、`observeDisplay` 的 semantic 分支、`expectGeneration` 按前缀分流、CLI 与 MCP schema；单测。
  范围：`internal/adb/generation.go`、`internal/service/`、`internal/bridge/`、`internal/cli/`、`internal/mcpserver/`。
  提交 `feat(display): semantic snapshot for virtual displays`。
- [ ] 文档：`docs/virtual-display.md`、`docs/protocol.md`、`docs/mcp.md`、改进方案 P7 状态、验收清单加一步。提交 `docs(display): …`。
- [ ] `make test`、`make comments` 本地通过；Android 编译、单测与 lint 看 CI。

## T2 设备验收

- [ ] spec.md「设备验收」第 1-5 步，结果与设备指纹写入本目录 `progress.md`；第 1 步息屏结果如实记录，读不到就改文档措辞。
