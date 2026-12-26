# 虚拟屏中文输入进展

功能用途：按时间追加记录 virtual-display-text-input 的设备证据，不改写历史条目。

## 2026-12-26 API 35 模拟器验收

设备：Android Emulator，API 35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，
主屏 320×640/160dpi，en-US，只读启动；虚拟屏 720×1280/240dpi。App、helper 与 `aactl` 均从本分支构建。

- `bridge open` 后 `unicodeText` 为 true。没有焦点输入框时返回错误，输入框内容不变。
- 输入 `abcd`，把光标移到 `b` 与 `c` 之间再输入 `中文😀`，读回 `ab中文😀cd`，回执 `mode:"insert"`；
  再输入一个字紧跟在 `😀` 之后，随后的 ASCII 也落在光标处。
- 密码框回执 `mode:"replace"`，框里只有新输入的文字。
- 主屏层级代号前后一致。

未验证：真机与第三方应用的输入框。

## 2026-12-26 API 33 与 34 模拟器补充

设备：API 33 `google/sdk_gphone64_x86_64/emu64x:13/TE1A.240213.009/12342917:userdebug/dev-keys`；
API 34 `google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys`；
主屏均为 320×640/160dpi，一次性临时 AVD。

光标处插入、无焦点拒绝、中文后接 ASCII 在两个版本上都通过。

API 33 上点虚拟屏输入框会让系统输入法出现在主屏，这是该版本没有焦点隔离造成的，与中文插入无关；API 34 上主屏不变。
