# 虚拟摄像头视频输入进度

功能用途：append-only 记录 virtual-camera-video 的设备证据与未验范围。

## 2026-12-26 API 35 模拟器

- 设备：osdk-test-35，`google/sdk_gphone64_x86_64/emu64xa:15/AE3A.240806.043/12960925:userdebug/dev-keys`，只读启动。
- **模拟器注册不了虚拟摄像头**：系统服务报 `GL_EXT_YUV_target not supported`，`display create --camera back` 返回
  `VIRTUAL_CAMERA_UNAVAILABLE`。软件渲染、`-gpu host`、把系统服务切到 ANGLE 三种方式都一样，所以“系统虚拟摄像头 → 应用”这一段没有验证。
- 替代做法：仓库外的驱动以 shell 身份加载 helper APK，直接调用 `VirtualCameraBackend` 的真实配流、`setVideo`、`setImage` 与关闭路径，
  用 `ImageReader` 接收出流并读颜色。摄像头出流以外的代码与正式运行相同。
- 读回：红绿蓝三段视频按约 1 秒一段循环，7 秒内依次读到红绿蓝红绿蓝红；上白左红右蓝的画面四角正确，90° 旋转元数据的画面四角也正确；
  `--once` 停在蓝色并继续出流，状态为 ended；图片与视频互相替换正确。
- 帧率：30fps 源 29.3fps；H.265 1080p60 源抽到 28.7fps；1080p30 解码并以 1920×1080 出流 29.2fps，软件解码下进程 CPU 约 130%。
- 拒绝：MPEG-4 Part 2、只有声音、2560×1440、截断的文件均返回 `CAMERA_VIDEO_INVALID`，原视频继续播放。
- 资源：无人取流时停在首帧，关流后帧数不再增加；连续替换 90 次后描述符回收到 106（第 15 次后为 120），视频线程不累积；关闭后没有残留线程。
- 命令：普通屏返回 `VIRTUAL_CAMERA_NOT_ENABLED`，未知屏返回 `DISPLAY_NOT_FOUND`，非 MP4 在电脑侧拒绝（退出 2），设备上没有临时文件残留。
- 未验：真机、应用经系统摄像头读回、无线调试下推送 64 MiB、各厂商解码器。
