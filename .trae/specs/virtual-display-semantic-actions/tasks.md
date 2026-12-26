# 按显示执行 Bridge 语义动作任务

功能用途：划分 N60.8 本次修改范围，验收证据见 progress.md。

- [x] T1 在只读 API 35 夹具独立任务上，先分别探测 isolated、steal 的节点点击和定向手势。范围 android/device-fixture 与临时 debug 探针。以两屏前后读数为准，测完移除探针。
- [x] T2 依赖 T1，电脑路径与测试。范围 internal/{bridge,service,cli,mcpserver}，验收能力门、前后归属、代号、旧字节和输入校验。
- [x] T3 依赖 T1，App 及测试。范围 android/app 的 accessibility 与 bridge，设备验收节点和手势，单测验证锁屏、触摸归因和 LAN 入口。
- [x] T4 与 T2/T3 同波，协议、样例与校验。范围 protocol，运行 npm test。
- [x] T5 汇合后由集成任务独占规格状态、docs 与 skills，执行全量检查和设备验收，记录失败、关屏停服并结束模拟器。
- [x] T6 依赖 T5 的验收反馈。限 android/app 的 AccessibilityActionRouter、UserTouchMonitor 和对应测试，先复现再修复提交后误报与未知显示归因。Android 全量检查、电脑端归属回归可与两种策略各四轮的串行设备测试并行。集成任务汇总到本规格和 docs，保留提交前授权与电脑端关屏检查。证据见 progress.md 的 T6，建议集成方独立提交此修复。
- [ ] 真机、API 33/34 兼容性另验，本次只允许 emulator-5560。

建议由集成方按协议、App、电脑入口、文档与验收分别提交，本次不提交。失败时停止动作并复查两屏，清理测试显示、helper、模拟器与临时制品。回滚按上述范围撤销本次变更，保留既有协议和其他工作。
