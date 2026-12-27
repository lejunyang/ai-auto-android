# 回放跳过已停用的步骤

功能用途：约定编辑器里停用的步骤在真实回放中的行为，使它与 dry-run 和说明生成一致。

## 问题

`ScriptDryRunEngine` 和 `SkillLanguageGenerator` 都跳过 `enabled = false` 的步骤，`ReplayEngine` 没有读这个字段。
API 35 旧包上，两步都停用的脚本仍执行了一次点击和一次长按，并报告回放完成。

## 规则

- 停用的步骤视同不在脚本里：不提交动作，不读界面，不等待，不读取 secret，不进入视觉授权请求。
- 缺口（`STEP_NOT_RECORDED`）和定屏能力（`CAPABILITY_UNAVAILABLE`）预检只看启用的步骤。
  停用缺口等于用户确认不需要这一步，与删除标记的效果相同，也与 dry-run 一致。
- 报告按脚本顺序列出停用的步骤，状态 `skipped`，`attempts` 为 0。`succeeded` 只由启用的步骤决定。
  某步失败后仍立即停止，后续步骤不列入报告。
- 全部停用时什么也没执行，不能说回放完成：`succeeded` 为 `false`，每步 `skipped` 并带 `NO_ENABLED_STEPS`。
  dry-run 对这种脚本仍报告没有失败，因为它本来就不执行动作。
- 详情页标出停用的步骤，只为启用的步骤要求输入密钥。回放结果的序号按步骤在脚本中的位置显示。

## 不做

- 不改脚本格式、`enabled` 默认值、编辑器操作和 Bridge 报告结构。`skipped` 是报告已有的状态。
