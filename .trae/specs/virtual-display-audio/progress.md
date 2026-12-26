# 虚拟屏声音转发进展

功能用途：按时间追加记录 virtual-display-audio 的设备证据，不改写历史条目。

## 2026-12-26 API 35 模拟器验收

设备：Android Emulator，API 35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，
主屏 320×640/160dpi，en-US，只读启动；虚拟屏 720×1280/240dpi。App、helper 与 `aactl` 均从本分支构建。

出声应用用夹具新增的提示音页（440Hz，每次播放固定音量）；它不申请权限，也不录音。

验收中发现并修复两个问题，见提交 `7c6f4e2`：

- 虚拟设备音频只采到开始采集之后才放声的应用；先放声、后打开声音时一直是静音。现在采集开始时会让该屏应用重新选路。
- 声音屏上没有应用时，读音频的循环空转，占满一个核；探针还把“没有应用”报成路线可用、电平为 0。现在空屏返回
  `DISPLAY_EMPTY`，循环按 20ms 等待。

修复后：

- 虚拟设备音频：先放声再采集 3/3 次有声（峰值 9000）；应用移到主屏后录不到，回到该屏后恢复；helper 占用约 27% CPU。
- 按应用采集：峰值 9000；只在主屏放声时为 0；应用声明禁止采集时为 0。
- `assist --audio`：默认不采集；只有打开声音的查看者收到 Opus 帧，解码后主频约 449Hz；通知随采集出现和变为 stopped；
  关闭声音约 31 秒后停止采集；关屏时提示停止；锁定后停止，解锁约 1.6 秒后恢复。
- 不带 `--display` 使用 `--audio` 返回 `INVALID_ARGUMENT`；MCP 的 20 个工具没有声音参数。

结论：两条路线都可用，保持现有选择：`--virtual-audio` 屏走虚拟设备音频，其它屏按应用采集。

未验证：手机扬声器是否真的不出声（模拟器以无声音设备方式运行）、真机。

## 2026-12-26 API 33 与 34 模拟器补充

设备：API 33 `google/sdk_gphone64_x86_64/emu64x:13/TE1A.240213.009/12342917:userdebug/dev-keys`；
API 34 `google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`；
主屏均为 320×640/160dpi，一次性临时 AVD。

- API 34：虚拟设备音频的全部修复项通过，结果与 API 35 相同。
- API 33：`cmd companiondevice associate` 没有设备档案参数，shell 建不了虚拟设备所需的关联，`display start --virtual-camera`
  因此失败，`--virtual-audio` 返回 `UNSUPPORTED_API`。文档与报错原写“API 33+”，已改为 API 34+。
- API 33 的按应用采集可用：虚拟屏放声时峰值 9000，只在主屏放声时为 0。
