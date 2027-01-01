# MiniDrop

在 Windows 和 Android 之间传递文字、图片和文件。跨网络用自己的 WebDAV 投递箱，同一局域网内可扫码直传文件。

## [下载 v1.3.0](../../releases/tag/v1.3.0)

| 安装包 | 大小 | 适用环境 |
| --- | ---: | --- |
| **[Windows 免安装版](../../releases/download/v1.3.0/MiniDrop-1.3.0-windows-x64.exe)** | 63.8 MiB | Windows x64，内含运行时，下载后直接打开 |
| [Windows 精简版](../../releases/download/v1.3.0/MiniDrop-1.3.0-windows-x64-framework-dependent.exe) | 3.8 MiB | 已安装 .NET Desktop Runtime 10 x64 |
| **[Android 正式版](../../releases/download/v1.3.0/MiniDrop-1.3.0-release.apk)** | 1.9 MiB | Android 8.0 及以上，可覆盖安装旧正式版 |

**使用 WebDAV 时请先升级所有设备。** 超过 8 MiB 的新附件会分块上传，旧版无法读取包含分块附件的整条投递。

## 开始使用

- **局域网直传**　点顶部的设备图标（Windows 可按 `Ctrl+L`），另一台设备扫码打开临时网页即可双向传文件。只在可信网络使用，退出直传后链接失效。
- **WebDAV 投递箱**　在两端设置相同的 HTTPS WebDAV 目录、账号和应用密码。一端发送，另一端点「刷新」。支持断点续传、文件版本历史、卡片多选和安卓拍照上传。

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/windows-dark.png">
  <img src="docs/screenshots/windows.png" alt="Windows 投递箱与文件版本入口" width="380">
</picture>
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/android-dark.png">
  <img src="docs/screenshots/android.png" alt="Android 投递箱与拍照上传入口" width="232">
</picture>

[使用与构建](docs/GUIDE.md) · [更新与升级](docs/RELEASE-v1.3.0.md) · [同步协议](docs/PROTOCOL.md) · [MIT 许可](LICENSE)
