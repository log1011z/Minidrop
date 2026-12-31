# MiniDrop 使用与构建

本文适用于 Windows 和 Android v1.1.2。安装与升级方式见[更新说明](RELEASE-v1.1.2.md)。

## 发送与接收

在各台设备的「设置」中填写同一 HTTPS WebDAV 目录、账号和应用密码。使用坚果云时，可在网页版「安全选项」中创建应用密码。设备名称会随消息同步，可在「偏好设置」里填写昵称。

- **发送**　输入文字，拖入文件或粘贴截图。附件和说明可一起发送，所有附件上传完毕后才会出现在其他设备上。正文超过 100 KiB 时，可转为 TXT 附件。
- **接收**　点击「刷新」获取最近 20 条投递，点击「加载更早」继续向前查看。附件按需下载。远端图片首次点击下载，再次点击查看大图。
- **查找**　按正文、设备名或文件名搜索本机记录。打开卡片菜单里的「查看上下文」可返回时间线中的原位置。
- **保留文件**　在 Windows 上右键附件，或在 Android 上长按文件名，选择「另存副本」。副本独立于投递记录。收藏仅在本机生效，记录仍按 90 天保留。删除已发布的投递会同步到其他设备。

## Windows 待发与重试

「待发」会显示排队、上传和失败的投递。临时网络故障会显示预计重试时间，账号验证失败时可直接打开设置。

如果原文件被移动或修改，点击「查看原位置」。还原原件后重试会跳过已上传的文件。要发送新版本，请重新投递。

## Windows 快捷键

| 按键 | 操作 |
| --- | --- |
| `Ctrl+Shift+D` | 全局显示或隐藏投递箱 |
| `Ctrl+F`、`Ctrl+1` 至 `Ctrl+6` | 搜索本机记录，切换六个分类 |
| `F1` | 查看应用内快捷键列表 |
| `F5` | 从 WebDAV 刷新 |
| `F6`、搜索框中的 `↓` | 在投递列表和输入框之间切换、进入首条搜索结果 |
| 卡片上的 `↑`、`↓`、`空格`、`Enter` | 上下选择、展开或收起长文、打开唯一附件 |
| 卡片上的 `Ctrl+C`、`Ctrl+D`、`Delete` | 复制全文（无正文且只有一个附件时复制文件）、切换收藏、打开删除确认 |
| 多附件卡片上的 `Ctrl+Shift+C` | 复制全部附件，可在资源管理器等应用中粘贴 |
| 筛选结果上的 `Ctrl+Enter` | 在全部投递中定位这一条，查看上下文 |
| 接收卡片上的 `Ctrl+S` | 仅下载本条投递的附件，下载中再次按下可取消 |
| `Ctrl+O`、`Ctrl+J`、`Ctrl+,` | 添加文件、打开下载目录、打开设置 |
| `Ctrl+Shift+E` | 展开或收起输入框。展开时按 Enter 换行，Ctrl+Enter 发送，Esc 收起 |
| `Enter`、`Shift+Enter` | 发送、换行。也可改为 `Ctrl+Enter` 发送 |
| `Esc` | 清除搜索或筛选、退出预览、隐藏主窗口 |
| 预览中的 `0`、`1`、`+`、`-`、`Ctrl+C` | 适应窗口、100% 查看、放大、缩小、复制文件 |

## 从源码构建

Windows 需要 .NET 10 SDK。在仓库根目录用 PowerShell 执行以下命令。

```powershell
dotnet build windows/MiniDrop.slnx -c Release
dotnet test windows/MiniDrop.slnx -c Release --no-build
dotnet run --project windows/tests/MiniDrop.UiChecks -c Release --no-build -- artifacts/ui
dotnet publish windows/src/MiniDrop.Windows/MiniDrop.Windows.csproj `
  -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true `
  -p:IncludeNativeLibrariesForSelfExtract=true -p:EnableCompressionInSingleFile=true `
  -p:DebugType=None -p:DebugSymbols=false -o windows/publish-sc
```

构建精简版时，将 `--self-contained` 和 `EnableCompressionInSingleFile` 均设为 `false`，输出到 `windows/dist`。

Android 需要 JDK 17 和 Android SDK 35。在 `android` 目录执行 `./gradlew :app:assembleDebug :app:testDebugUnitTest`，Windows 使用 `.\gradlew.bat`。调试版「MiniDrop 预览」使用独立包名，需单独配置连接。正式版使用本地签名配置，密钥与密码不入库。

[协议](PROTOCOL.md) · [设计说明](../DESIGN.md) · [返回首页](../README.md)
