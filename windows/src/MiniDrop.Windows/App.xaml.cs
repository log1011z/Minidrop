using System.Windows;
using H.NotifyIcon;
using MiniDrop.Application;
using MiniDrop.Storage;
using MiniDrop.WebDav;
using MiniDrop.Windows.Infrastructure;
using MiniDrop.Windows.ViewModels;
using MiniDrop.Windows.Views;

namespace MiniDrop.Windows;

using Application = System.Windows.Application;

public partial class App : Application
{
    public App() : this(startServices: true) { }

    // WPF 在首次 Dispatcher 循环中触发 Startup，即使只调用 InitializeComponent。
    public App(bool startServices)
    {
        if (startServices) Startup += OnStartup;
    }

    private SingleInstance? _singleInstance;
    private TaskbarIcon? _tray;
    private byte[]? _trayIconData;
    private UploadPump? _pump;
    private Database? _db;
    private MainViewModel? _mainVm;

    public static AppSettings Settings { get; private set; } = null!;
    public static Database Db { get; private set; } = null!;
    public static WebDav.RequestGate Gate { get; } = new();
    public static IDiagLog Log { get; private set; } = null!;
    public static Func<AppOptions> OptionsFactory { get; private set; } = null!;

    private async void OnStartup(object sender, StartupEventArgs e)
    {
        Settings = AppSettings.Load();
        ApplyTheme(Settings.Theme);
        Log = new FileDiagLog(FileDiagLog.DefaultDir());

        // 全局异常兜底：托盘常驻应用不应因单次异常闪退；全部落诊断日志
        DispatcherUnhandledException += (_, args) =>
        {
            var ex = args.Exception;
            Log.Error("ui", $"{ex.GetType().Name}: {ex.Message} @ {ex.StackTrace?.Split('\n')[^1].Trim()}");
            args.Handled = true;
        };
        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            Log.Error("task", $"{args.Exception.GetType().Name}: {args.Exception.InnerException?.Message ?? args.Exception.Message}");
            args.SetObserved();
        };
        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
        {
            var ex = args.ExceptionObject as Exception;
            Log.Error("fatal", $"{ex?.GetType().Name}: {ex?.Message}");
        };

        // Determine ownership before opening or recovering the shared database.
        var background = e.Args is [ShellShortcuts.BackgroundArgument];
        _singleInstance = new SingleInstance();
        if (!_singleInstance.IsFirstInstance())
        {
            if (!background && !await SingleInstance.TryForwardToFirstInstanceAsync(e.Args, null))
                MessageBox.Show(e.Args.Length == 0 ? "正在运行的 MiniDrop 没有响应，请稍后重试。"
                    : "未能把文件加入 MiniDrop，请打开 MiniDrop 后重试。", "MiniDrop",
                    MessageBoxButton.OK, MessageBoxImage.Warning);
            Shutdown();
            return;
        }

        var dataDir = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        _db = new Database(System.IO.Path.Combine(dataDir, "MiniDrop", "minidrop.db"));
        Db = _db;

        OptionsFactory = () =>
        {
            var s = Settings;
            return new AppOptions
            {
                DeviceId = s.DeviceId,
                DeviceName = s.DeviceName,
                DownloadDir = s.DownloadDir,
                MaxFileBytes = s.MaxFileBytes,
                NotifyOnSendSuccess = s.NotifyOnSendSuccess,
                NotifyOnSendFailure = s.NotifyOnSendFailure,
            };
        };

        // 启动恢复与本地清理（零网络）
        var mutex = new SyncMutex();
        var transfers = new TransferRegistry();
        var recovery = new StartupRecovery(Db, OptionsFactory);
        recovery.Recover();
        recovery.LocalCleanup(DateTimeOffset.UtcNow);

        WebDavClient DavFactory()
        {
            var s = Settings;
            var password = CredentialManager.Load();
            return new WebDavClient(new WebDavOptions
            {
                RootUrl = WebDavClient.NormalizeRootUrl(s.RootUrl),
                Account = s.Account,
                PasswordProvider = () => password,
                UseSystemProxy = s.UseSystemProxy,
            }, Gate);
        }

        _pump = new UploadPump(Db, DavFactory, transfers, Log);
        var sync = new SyncCoordinator(Db, DavFactory, OptionsFactory, mutex, Log);
        var maintenance = new MaintenanceService(Db, DavFactory, OptionsFactory, mutex, sync, Log);
        sync.Maintenance = maintenance;

        var send = new SendService(Db, OptionsFactory, _pump, Log);
        var delete = new DeleteService(Db, DavFactory, OptionsFactory, sync, transfers, Log);
        var download = new DownloadService(Db, DavFactory, OptionsFactory, transfers, Log);

        Services.Configure(Db, OptionsFactory, send, sync, maintenance, delete, download, _pump, transfers);

        // 托盘（代码创建的 TaskbarIcon 必须 ForceCreate 才会真正注册到通知区域）
        _tray = new TaskbarIcon
        {
            ToolTipText = "MiniDrop — 点击打开，右键更多",
        };
        try
        {
            var resource = Application.GetResourceStream(new Uri("pack://application:,,,/app.ico"))
                ?? throw new InvalidOperationException("app.ico resource missing");
            using var ms = new System.IO.MemoryStream();
            resource.Stream.CopyTo(ms);
            _trayIconData = ms.ToArray();
            _tray.Icon = new System.Drawing.Icon(new System.IO.MemoryStream(_trayIconData));
        }
        catch (Exception iconEx)
        {
            Log.Error("tray", $"icon load failed: {iconEx.GetType().Name}");
        }
        _tray.LeftClickCommand = new RelayCommand(ShowMainWindow);
        BuildTrayMenu();
        _tray.Visibility = Visibility.Visible;
        try
        {
            _tray.ForceCreate();
        }
        catch (Exception createEx)
        {
            Log.Error("tray", $"force create failed: {createEx.GetType().Name}");
        }
        Log.Info("tray", $"created={_tray.IsCreated}");

        // 主窗口（热键在窗口 OnSourceInitialized 注册）
        _mainVm = new MainViewModel();
        var window = new MainWindow(_mainVm) { App = this };
        window.UpdateSendShortcut(Settings.SendWithCtrlEnter);
        MainWindow = window;
        ShellShortcuts.Ensure();
        _pump.VersionPublished += () => Dispatcher.BeginInvoke(() => _mainVm.ReloadFromDb());
        _pump.UploadFailed += () => Dispatcher.BeginInvoke(() =>
        {
            _mainVm.StatusText = "有投递未能上传，请查看失败原因并重试";
            if (Settings.NotifyOnSendFailure && !window.IsActive)
                ShowTrayBalloon("MiniDrop 上传失败", _mainVm.StatusText);
        });
        if (Settings.IsConfigured) _pump.StartBackgroundLoop(_appCts.Token);

        // Accept shares only after the view model exists; acknowledge after durable enqueue.
        _singleInstance.StartServer(async (files, text) =>
            await await Dispatcher.InvokeAsync(async () =>
            {
                ShowMainWindow();
                return files.Count == 0 || await _mainVm.SendFilesAsync(files, text);
            }));

        if (background)
        {
            // 创建窗口句柄以注册全局热键，不弹出主窗口。
            window.GetHwnd();
            if (!_tray.IsCreated) window.Show();
            return;
        }
        if (e.Args.Length > 0) await _mainVm.SendFilesAsync(e.Args, null);
        window.Show();
    }

    private readonly CancellationTokenSource _appCts = new();

    private void BuildTrayMenu()
    {
        var menu = new System.Windows.Controls.ContextMenu();
        var open = new System.Windows.Controls.MenuItem { Header = "打开" };
        open.Click += (_, _) => ShowMainWindow();
        var refresh = new System.Windows.Controls.MenuItem { Header = "刷新" };
        refresh.Click += (_, _) => Dispatcher.BeginInvoke(async () => await _mainVm!.RefreshAsyncCommand.ExecuteAsync(null));
        var settings = new System.Windows.Controls.MenuItem { Header = "设置" };
        settings.Click += (_, _) => ShowSettings();
        var exit = new System.Windows.Controls.MenuItem { Header = "退出" };
        exit.Click += (_, _) => ExitApp();
        menu.Items.Add(open);
        menu.Items.Add(refresh);
        menu.Items.Add(settings);
        menu.Items.Add(new System.Windows.Controls.Separator());
        menu.Items.Add(exit);
        _tray!.ContextMenu = menu;
    }

    public void ShowMainWindow()
    {
        if (_settingsWindow is not null) { _settingsWindow.Activate(); return; }
        (MainWindow as MainWindow)?.ShowFromTray();
    }

    public void ToggleMainWindow()
    {
        var w = MainWindow as MainWindow;
        if (w is null)
            return;
        if (w.IsVisible && w.WindowState != WindowState.Minimized && w.IsActive)
            w.HideToTray();
        else
            w.ShowFromTray();
    }

    public void ApplyTheme(string preference)
    {
#pragma warning disable WPF0001 // WPF Fluent theme switching is experimental in .NET 10.
        ThemeMode = preference switch
        {
            "Dark" => ThemeMode.Dark,
            "Light" => ThemeMode.Light,
            _ => ThemeMode.System,
        };
#pragma warning restore WPF0001
    }

    private SettingsWindow? _settingsWindow;

    public void ShowSettings(bool openShortcuts = false)
    {
        if (_settingsWindow is not null) { _settingsWindow.Activate(); return; }
        var wasConfigured = Settings.IsConfigured;
        var vm = new SettingsViewModel(() => Settings.Copy(), saved =>
        {
            saved.Save();
            Settings = saved;
        });
        _settingsWindow = new SettingsWindow(vm) { Owner = MainWindow };
        if (openShortcuts) _settingsWindow.ShowShortcuts();
        try
        {
            if (_settingsWindow.ShowDialog() != true) return;
        }
        finally { _settingsWindow = null; }
        if (!wasConfigured && Settings.IsConfigured) _pump!.StartBackgroundLoop(_appCts.Token);
        ApplyTheme(Settings.Theme);
        if (_mainVm is not null)
        {
            _mainVm.ReloadFromDb();
            _mainVm.SyncIssue = null;
            _mainVm.StatusText = "设置已保存";
        }
        (MainWindow as MainWindow)?.UpdateSendShortcut(Settings.SendWithCtrlEnter);
    }

    public void ShowTrayBalloon(string title, string text)
    {
        try
        {
            _tray?.ShowNotification(title, text);
        }
        catch
        {
            // 通知失败不影响业务
        }
    }

    public void ExitApp()
    {
        _mainVm?.ClearAttachmentsCommand.Execute(null);
        _appCts.Cancel();
        _tray?.Dispose();
        _singleInstance?.Dispose();
        _db?.Dispose();
        Shutdown();
    }
}

/// <summary>组合根服务定位（窗口/VM 共用）。</summary>
public static class Services
{
    public static Database Db { get; private set; } = null!;
    public static Func<AppOptions> Options { get; private set; } = null!;
    public static SendService Send { get; private set; } = null!;
    public static SyncCoordinator Sync { get; private set; } = null!;
    public static MaintenanceService Maintenance { get; private set; } = null!;
    public static DeleteService Delete { get; private set; } = null!;
    public static DownloadService Download { get; private set; } = null!;
    public static UploadPump Pump { get; private set; } = null!;
    public static TransferRegistry Transfers { get; private set; } = null!;

    public static void Configure(
        Database db, Func<AppOptions> options, SendService send, SyncCoordinator sync,
        MaintenanceService maintenance, DeleteService delete, DownloadService download,
        UploadPump pump, TransferRegistry transfers)
    {
        Db = db; Options = options; Send = send; Sync = sync;
        Maintenance = maintenance; Delete = delete; Download = download;
        Pump = pump; Transfers = transfers;
    }
}

/// <summary>极简 ICommand（避免引入额外依赖）。</summary>
public sealed class RelayCommand(Action execute) : System.Windows.Input.ICommand
{
    public event EventHandler? CanExecuteChanged
    {
        add => System.Windows.Input.CommandManager.RequerySuggested += value;
        remove => System.Windows.Input.CommandManager.RequerySuggested -= value;
    }

    public bool CanExecute(object? parameter) => true;
    public void Execute(object? parameter) => execute();
}
