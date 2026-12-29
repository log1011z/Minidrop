<div align="center">

# MiniDrop

已发布的 **v1.1** · [下载安装包](https://github.com/log1011z/Minidrop/releases/tag/v1.1) · [更新说明](docs/RELEASE-v1.1.md)

**个人多设备间的 self-chat 式文件与文字投递工具**

以聊天时间线为界面、以坚果云 WebDAV 为公共存储。
电脑上丢进一段文字或一个文件，拿起手机点一下刷新即可取用——反之亦然。

`Windows` · `Android` · `WebDAV` · `WPF` · `Jetpack Compose`

</div>

---

## 当前源码预览

Windows 使用 .NET 10 WPF 的 Fluent 主题和 WinUI 3 风格控件，Android 保留 Jetpack Compose。两端沿用同一套 WebDAV 协议。下面是用示例数据渲染的客户端界面，顶部的 v1.1 下载包不含这些改动。

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/windows-dark.png">
    <img src="docs/screenshots/windows.png" alt="Windows 投递箱，包含附件、收藏和编辑区" width="55%">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/android-dark.png">
    <img src="docs/screenshots/android.png" alt="Android 投递箱，包含文件分享和图片预览" width="34%">
  </picture>
</p>

## 特性

- **投递箱**支持文字和多个附件一起发送。选择、粘贴或拖入文件后可以先检查草稿，点击图片预览，点击发送后进入本机队列。
- **查找与收藏**支持按正文、设备名、文件名搜索全部本地记录，可按文字、文件、图片、收藏或待发筛选。搜索长文时卡片会展示命中词附近的内容，展开和复制仍保留全文。收藏仅保存在本机，仍遵循 90 天保留期。
- **手动同步**每次查看最近 20 条投递。如果两次刷新之间新增了 35 条，点击「加载更早」可以补齐中间 15 条。某几条历史记录读取失败时，点击提示条的「重试」只补这些记录，下一页的位置保持不变。打开应用只读本机记录，接收端不在后台轮询。
- **待发**汇总排队、上传、等待重试和失败的投递。未配置 WebDAV 时先留在本机。连接后按队列发送，所有文件上传完成才发布消息。临时故障时显示预计自动重试时间，也可点击「立即重试」。
- **按需下载**支持查看进度、取消、重试和复用本机文件。含多个附件的接收卡片可通过「更多操作 → 下载全部附件」依次下载，无需逐个打开。再次执行只补齐缺失的附件。Android 可通过系统目录选择器指定下载位置。
- **整组附件**在卡片的「更多操作」中选择「复制全部附件」（Windows）或「分享全部附件」（Android）。按原顺序准备好全部文件后才写入剪贴板或打开分享面板。中途取消会保留已下载的文件。
- **删除**会区分未发布的本机任务和已发布的投递。已发布的投递通过墓碑协议在各设备间同步删除。
- **连接**使用 HTTPS。应用密码由 Windows 凭据管理器或 Android Keystore 保护。切换账号或服务器地址时需确认数据集变更。

## 工作原理

```
Windows (WPF)                         Android (Compose)
┌──────────────────┐                 ┌──────────────────┐
│ 时间线 / 托盘 / 热键 │                 │ 时间线 / 分享接收    │
│ 上传泵 / 手动同步   │                 │ 上传泵(WorkManager) │
│ SQLite 队列       │                 │ Room 队列          │
└────────┬─────────┘                 └────────┬─────────┘
         └────────── 坚果云 WebDAV ────────────┘
              items/<月份>/<ULID>.json
              tombstones/<月份>/<ULID>.json
              files/<uuid>
```

- 消息 ULID 的时间戳决定月份目录与 90 天生命周期
- 创建：文件全部上传成功后才发布消息 JSON（一次 PUT 即提交）
- 删除：墓碑 → 文件 → 消息 JSON（最后删除），任一步骤中断下次扫描自动收敛
- 协议细节见 [docs/PROTOCOL.md](docs/PROTOCOL.md)，完整设计见 [DESIGN.md](DESIGN.md)

## 构建

### Windows（.NET 10 + WPF）

```powershell
cd windows
dotnet build MiniDrop.slnx -c Release
dotnet test MiniDrop.slnx -c Release --no-build
dotnet run --project tests/MiniDrop.UiChecks -c Release --no-build -- ../artifacts/ui

# 依赖框架版（约 3.5 MB，需安装 .NET Desktop Runtime 10）
dotnet publish src/MiniDrop.Windows/MiniDrop.Windows.csproj `
  -c Release -r win-x64 --self-contained false `
  -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o dist

# 自包含版（约 64 MB，免安装运行时）
dotnet publish src/MiniDrop.Windows/MiniDrop.Windows.csproj `
  -c Release -r win-x64 --self-contained true `
  -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true `
  -p:EnableCompressionInSingleFile=true -o publish-sc
```

### Android（Kotlin + Compose，minSdk 26）

```bash
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest
./gradlew :app:lintDebug
./gradlew assembleRelease     # 配置本机 keystore.properties 后生成正式签名 APK
./gradlew testReleaseUnitTest # 与 C# 共享同一批协议夹具
```

调试版 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`，名称为「MiniDrop 预览」，包名为 `com.minidrop.app.preview`。可与正式版共存，首次使用需要单独设置连接。未提供签名配置时，Release 构建生成未签名包。

要求 JDK 17+（Android Studio 自带 JBR 25 时，请在 Gradle 设置中选择 JDK 17/21）。
国内网络可在 `gradle/wrapper/gradle-wrapper.properties` 使用腾讯镜像（本仓库默认已配置）。

## 使用

1. 在坚果云网页的「安全选项」中生成应用密码。也可填写其他支持本协议所需操作的 HTTPS WebDAV 目录。
2. 在电脑和手机上打开「设置」，填写相同的服务器目录和账号，输入应用密码并保存。设备名称、下载目录等本机偏好可以离线修改。「偏好设置」中可即时预览浅色、深色或跟随系统，取消会恢复原来的外观。
3. 在任意一端发送，另一端点击刷新。Android 也支持下拉刷新。同步中断时可从提示条重试或检查设置。搜索会高亮当前分类下的本地匹配项。需要更多云端历史时，先回到「全部」加载更早的投递。
4. 点击文件可下载并打开。远端图片首次点击会下载并显示缩略图，再次点击打开大图。图片预览显示静态帧，支持双击缩放和拖动。可以在同一条投递或草稿的本机图片之间切换。Windows 使用左右方向键，Android 可横滑换图、双指缩放。
5. 在「待发」中查看未完成的任务。上传失败时标签带红点，可修正配置或网络问题后重试。切换到不同数据集会清空本机消息、队列和收藏，原始文件保留。

**待发附件丢失或改动时**，卡片会标出受影响的文件。Windows 点击「查看原位置」，还原文件后重试，已上传的附件会跳过。要发送修改后的版本，请重新投递。Android 点击「重新选择」会将选中的文件加入当前草稿，原任务保留，可从「待发」中手动移除。

两端输入框内的正文上限为 100 KiB，按 UTF-8 字节计算。超出上限时点击「转为文本附件」，可以把原文和换行保存为 TXT 草稿，再补充说明或直接发送。

在搜索、收藏等筛选结果里，打开卡片的「更多操作 → 查看上下文」即可回到「全部」，直接定位到这条投递并查看前后的记录。Android 也可以点按筛选结果顶部的设备名。定位只读取本机记录，保留正在编辑的草稿。

**长期保留附件**可以使用「另存副本」。在 Windows 上右键附件，在 Android 上长按文件名，然后选择保存位置。云端文件会先下载到本机。另存的副本独立于投递记录，删除投递或记录到期时会保留。

**Windows** 可以把文件拖到投递箱，或按 `Ctrl+V` 粘贴文字、文件和截图。从浏览器拖入链接或选中的文字，放在列表区域会追加到草稿末尾。点击草稿中的普通文件可定位原件。文件缺失、超限或名称过长时，草稿会标出对应附件。修正后切回窗口即可继续发送。

右键文件卡可仅下载、复制文件、复制文件名或打开所在文件夹。本机文件还可以拖到桌面或其他应用。如果原文件或本版下载的文件大小或修改时间发生变化，再从历史投递打开时会另存发送时的版本。删除或过期清理会保留已修改的下载件，以及旧版本没有记录修改时间的下载件。

关闭主窗口后程序留在托盘，重新启动程序可以唤起窗口。资源管理器中的「发送到 → MiniDrop」会直接入队。

**Android** 可以通过系统分享菜单投递网页链接、文字和文件。超长文字会先询问是否转为 TXT 附件。使用支持图片粘贴的输入法时，粘贴的截图会先加入附件草稿。添加附件时可取消本次复制，保留原有草稿。输入栏中的附件可以点开检查，点击附件数量可收起或展开列表。

点击文件右侧的分享按钮可将文件交给其他应用。长按文件名可仅下载或复制文件名。长按正文可选择文字，点击消息右上角的菜单可复制、分享全文或删除。阅读旧投递时有新记录到达，点击新投递提示或顶部标题即可返回最新位置。

### Windows 快捷键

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

## 仓库结构

```
├── DESIGN.md            # 详细设计文档（v1.1，冻结）
├── docs/PROTOCOL.md     # 跨端协议契约（路径/Schema/错误码/状态机）
├── docs/M0-RESULTS.md   # 真实服务实测结论模板
├── fixtures/            # 跨端共享协议夹具（C# 与 Kotlin 测试读同一批文件）
├── m0/MiniDrop.M0/      # 坚果云实测控制台工具
├── windows/             # WPF 客户端（Domain/Storage/WebDav/Application/UI 分层）
└── android/             # Compose 客户端（core/data/webdav/sync/ui）
```

两端不共享实现代码，共享：远端协议、SQLite DDL 语义、状态机与测试夹具，
由 fixtures 驱动的两端测试保证行为一致。

## 测试

- Windows 通过 xUnit 覆盖协议夹具、上传重试、同步窗口、删除、下载进度和取消、分类搜索与收藏、进程间唤起。
- Windows 界面检查直接加载应用样式并关闭正式服务启动，使用独立 SQLite 数据库和本地模拟 WebDAV。检查虚拟化、滚动定位、长文本、草稿、缩略图、待发队列与离线设置，截图输出到命令指定的目录。
- Android 通过 JUnit 和 Robolectric 检查协议、Room 升级、搜索分页、附件分享、图片预览、待发队列和传输重试。渲染结果位于 `android/app/build/reports/minidrop-ui/`。
- 可选的真实服务检查见 [M0 工具说明](docs/M0-RESULTS.md)。

## 许可证

[MIT](LICENSE)
