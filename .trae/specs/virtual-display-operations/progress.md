# 虚拟屏滚动、手势、判据与视觉动作进度

功能用途：append-only 记录 virtual-display-operations 的设备证据与未验范围。

## 2026-12-26 API 35 模拟器

- 设备：osdk-test-35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，主屏 320×640/160dpi，只读启动。
- 虚拟屏：720×680、1280×720、720×1280，均为 240dpi、isolated；夹具 `dev.aiauto.fixture`。
- 手势：`scroll` 使 720×680 屏列表偏移 0→160→0，1280×720 屏 0→122；`drag` 0→136；`path-gesture` 136→266；
  `multi-tap` 使点击计数 0→2；`tel:` 深链在虚拟屏打开拨号盘（未拨号），主屏仍是桌面。
- 判据：先等待再启动成立；空屏 `notExists` 成立，空屏 `scroll-until` 报 `DISPLAY_EMPTY`；`scroll-until` 约 14 秒找到第 12 项；
  主屏文字在虚拟屏判为不存在；未知屏与等待期间关屏均报 `DISPLAY_NOT_FOUND`；`assert` 失败详情带 `displayId`。
- 真实 MCP stdio：`ui.scroll`、`uiStable`、视觉候选、视觉点按成立（`route:"adb-display-input"`）；
  包名不符、未知屏、0、`null` 均零提交。主屏界面全程未变（忽略时钟文字）。
- 首轮失败及处理：uiautomator 每次读取都给窗口重新编号，视觉取证一直报 `OBSERVATION_ID_DRIFT`；取证摘要去掉窗口 `id` 后通过。
  夹具列表只占屏幕上部，`scroll` 从屏幕中心起手，720×1280 屏上够不到列表，因此改用较矮的屏验证，不是滚动本身的问题。
- 未验：API 33/34、真机、steal 屏、输入法遮挡的真实场景、旋转后的虚拟屏。

## 2026-12-26 API 33 与 34 模拟器补充

设备：API 33 `google/sdk_gphone64_x86_64/emu64x:13/TE1A.240213.009/12342917:userdebug/dev-keys`；
API 34 `google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`；
主屏均为 320×640/160dpi，一次性临时 AVD。

- 两个版本都通过：`scroll` 双向、`drag`、`path-gesture`、`multi-tap`、深链、先等待再启动、空屏语义、`scroll-until`（约 13 秒找到
  第 11 项）、未知屏与等待期间关屏、MCP 滚动与 `uiStable`、视觉候选与视觉点按，以及包名不符、未知屏、0、`null` 的零提交。
- 夹具内容在这两个版本上整体低 84 像素，验证用 720×850 的屏，使手势落在列表内。
- API 33 没有焦点隔离，点虚拟屏输入框后输入法出现在主屏，“主屏全程未变”一项因此不成立；API 34 成立。
- 仍未验：真机、steal 屏、旋转后的虚拟屏。
