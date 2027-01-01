using System.IO;
using System.Windows;
using CommunityToolkit.Mvvm.ComponentModel;
using MiniDrop.Application;
using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.WebDav;
using MiniDrop.Windows.Infrastructure;

namespace MiniDrop.Windows.Views;

/// <summary>连接变更通过测试后保存；本地偏好可离线保存。</summary>
public partial class SettingsWindow : Window
{
    private readonly SettingsViewModel _vm;

    public SettingsWindow(SettingsViewModel? settings = null)
    {
        InitializeComponent();
        Height = Math.Min(Height, SystemParameters.WorkArea.Height);
        Width = Math.Min(Width, SystemParameters.WorkArea.Width);
        _vm = settings ?? new SettingsViewModel();
        DataContext = _vm;
        var originalTheme = _vm.Theme;
        if (System.Windows.Application.Current is App app)
        {
            _vm.PropertyChanged += (_, e) =>
            {
                if (e.PropertyName == nameof(_vm.Theme)) app.ApplyTheme(_vm.Theme);
            };
            Closed += (_, _) =>
            {
                if (DialogResult != true && _vm.Theme != originalTheme) app.ApplyTheme(originalTheme);
            };
        }
        PasswordBox.PasswordChanged += (_, _) =>
        {
            _vm.ClearResult();
            PasswordHint.Visibility = PasswordBox.Password.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
        };
        Navigation.SelectionChanged += (_, _) => ContentScroll.ScrollToTop();
        PreviewKeyDown += (_, e) =>
        {
            if (e.Key != System.Windows.Input.Key.F1) return;
            ShowShortcuts();
            e.Handled = true;
        };
        Closing += (_, e) => e.Cancel = !IsEnabled;
    }

    public void ShowShortcuts()
    {
        Navigation.SelectedIndex = 3;
        ContentScroll.ScrollToTop();
        ContentScroll.Focus();
    }

    private void BrowseDownloadDir_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFolderDialog
        {
            Title = "选择下载目录",
        };
        if (dialog.ShowDialog(this) == true)
            _vm.DownloadDir = dialog.FolderName;
    }

    private async void TestConnection_Click(object sender, RoutedEventArgs e)
    {
        IsEnabled = false;
        try
        {
            var result = await _vm.TestConnectionAsync(PasswordBox.Password);
            _vm.HasError = !result.Ok;
        }
        finally { IsEnabled = true; }
    }

    private async void Save_Click(object sender, RoutedEventArgs e)
    {
        _vm.ClearResult();
        IsEnabled = false;
        bool saved = false;
        try
        {
            var result = await _vm.SaveAsync(PasswordBox.Password, this);
            saved = result.Ok;
            if (!saved)
            {
                Navigation.SelectedIndex = _vm.ErrorPage;
                _vm.HasError = true;
                _vm.TestResult = result.Error ?? "保存失败";
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.ComponentModel.Win32Exception or System.Runtime.InteropServices.COMException)
        {
            _vm.HasError = true;
            _vm.TestResult = "无法保存设置，请检查目录和凭据";
        }
        finally { IsEnabled = true; }
        if (saved) DialogResult = true;
    }

    private void Cancel_Click(object sender, RoutedEventArgs e) => DialogResult = false;

    private async void MaintainRemote_Click(object sender, RoutedEventArgs e)
    {
        if (!new ConfirmationWindow("清理过期投递？", _vm.Account, _vm.RootUrl,
                "清理此账号中已满 90 天的远端投递和附件，包括收藏。此操作无法撤销。", "清理").Ask(this))
            return;
        _vm.ClearResult();
        _vm.TestResult = "正在清理…";
        IsEnabled = false;
        try
        {
            var outcome = await Services.Maintenance.MaintainAsync(CancellationToken.None);
            _vm.RefreshMaintenanceInfo();
            _vm.HasError = outcome.ScanError || outcome.Failed > 0;
            _vm.TestResult = outcome.ScanError ? $"已清理 {outcome.Processed} 条，扫描中断，请重试"
                : outcome.Failed > 0 ? $"已清理 {outcome.Processed} 条，{outcome.Failed} 条失败，请重试"
                : $"已清理 {outcome.Processed} 条远端记录";
        }
        finally { IsEnabled = true; }
    }

    private void RetryRejected_Click(object sender, RoutedEventArgs e)
    {
        new RejectedDao(Services.Db).ClearQuarantine();
        _vm.ClearResult();
        _vm.TestResult = "已清除标记，下次刷新时将重新尝试";
    }
}

public partial class SettingsViewModel : ObservableObject
{
    [ObservableProperty] private string _rootUrl = "";
    [ObservableProperty] private string _account = "";
    [ObservableProperty] private string _deviceName = "";
    [ObservableProperty] private string _downloadDir = "";
    [ObservableProperty] private string _maxFileMb = "500";
    [ObservableProperty] private bool _useSystemProxy;
    [ObservableProperty] private bool _startWithWindows;
    [ObservableProperty] private bool _notifyOnSendSuccess = true;
    [ObservableProperty] private bool _notifyOnSendFailure = true;
    [ObservableProperty] private string _theme = "System";
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(SendKey))]
    private bool _sendWithCtrlEnter;
    public string SendKey => SendWithCtrlEnter ? "Ctrl+Enter" : "Enter";
    [ObservableProperty] private bool _hasError;
    [ObservableProperty] private string _testResult = "";
    [ObservableProperty] private string _maintenanceInfo = "";

    public int ErrorPage { get; private set; }
    private static Uri? DirectoryUri(string url)
    {
        if (!Uri.TryCreate(url.Trim().TrimEnd('/') + "/", UriKind.Absolute, out var uri) ||
            uri.Scheme != Uri.UriSchemeHttps || uri.Host.Length == 0 || uri.Query.Length > 0 ||
            uri.Fragment.Length > 0 || uri.UserInfo.Length > 0) return null;
        return uri;
    }

    private bool SameAccount => Account.Trim() == _originalAccount;
    private bool SameDirectory => _originalRoot is not null && _originalRoot.Equals(DirectoryUri(RootUrl));
    private bool CanReusePassword => SameAccount && _originalPassword.Length > 0 && _originalRoot is not null &&
        DirectoryUri(RootUrl)?.Authority == _originalRoot.Authority;
    public string PasswordPlaceholder => CanReusePassword ? "已保存，留空保持不变" : "请输入应用密码";
    public bool CanMaintain => !string.IsNullOrEmpty(_originalAccount) && SameAccount && SameDirectory;

    private string ResolvePassword(string password) =>
        password.Length == 0 && CanReusePassword ? _originalPassword : password;

    public void ClearResult()
    {
        TestResult = "";
        HasError = false;
    }

    partial void OnUseSystemProxyChanged(bool value) => ClearResult();
    partial void OnAccountChanged(string value) => ConnectionEdited();
    partial void OnRootUrlChanged(string value) => ConnectionEdited();
    private void ConnectionEdited()
    {
        ClearResult();
        OnPropertyChanged(nameof(CanMaintain));
        OnPropertyChanged(nameof(PasswordPlaceholder));
    }

    private readonly string _startupPath;
    private readonly string _originalAccount;
    private readonly Uri? _originalRoot;
    private readonly string _originalPassword;
    private readonly Func<AppSettings> _loadSettings;
    private readonly Action<AppSettings> _saveSettings;

    public SettingsViewModel(Func<AppSettings>? loadSettings = null, Action<AppSettings>? saveSettings = null,
        Func<string?>? loadPassword = null, string? startupPath = null)
    {
        _startupPath = startupPath ?? ShellShortcuts.StartupPath;
        StartWithWindows = File.Exists(_startupPath);
        _loadSettings = loadSettings ?? AppSettings.Load;
        _saveSettings = saveSettings ?? (settings => settings.Save());
        var s = _loadSettings();
        RootUrl = s.RootUrl;
        Account = s.Account;
        DeviceName = s.DeviceName;
        DownloadDir = s.DownloadDir;
        MaxFileMb = (s.MaxFileBytes / (1024 * 1024)).ToString();
        UseSystemProxy = s.UseSystemProxy;
        NotifyOnSendSuccess = s.NotifyOnSendSuccess;
        NotifyOnSendFailure = s.NotifyOnSendFailure;
        Theme = s.Theme;
        SendWithCtrlEnter = s.SendWithCtrlEnter;
        _originalAccount = s.Account;
        _originalRoot = DirectoryUri(s.RootUrl);
        _originalPassword = (loadPassword ?? CredentialManager.Load)() ?? "";
        RefreshMaintenanceInfo();
    }

    public void RefreshMaintenanceInfo()
    {
        var meta = new MetaDao(Services.Db);
        var last = meta.Get(MetaDao.LastRemoteMaintenanceAt);
        MaintenanceInfo = DateTimeOffset.TryParse(last, System.Globalization.CultureInfo.InvariantCulture, out var at)
            ? $"上次清理 {at.LocalDateTime:yyyy-MM-dd HH:mm}" : "尚未清理。手动刷新时，每隔 7 天会自动清理一次。";
    }

    /// <summary>测试连接（§11.2）：PROPFIND 根 → 确保三个一级目录；不扫描消息。</summary>
    public async Task<(bool Ok, string? Error)> TestConnectionAsync(string password)
    {
        ClearResult();
        var root = DirectoryUri(RootUrl);
        if (root is null) return (false, TestResult = "请填写有效的 HTTPS 目录地址");
        password = ResolvePassword(password);
        if (string.IsNullOrWhiteSpace(Account) || string.IsNullOrWhiteSpace(password))
            return (false, TestResult = "请填写账号和应用密码");
        TestResult = "正在测试连接…";
        try
        {
            using var dav = new WebDavClient(new WebDavOptions
            {
                RootUrl = root.AbsoluteUri,
                UseSystemProxy = UseSystemProxy,
                Account = Account.Trim(),
                PasswordProvider = () => password,
                Timeout = TimeSpan.FromSeconds(15),
            }, App.Gate);
            var propfind = await dav.PropfindDirAsync("");
            if (propfind.Result.Status == DavStatus.AuthError)
            {
                TestResult = "测试失败：账号或应用密码不可用";
                return (false, "账号或应用密码不可用");
            }
            if (!propfind.Result.Ok && propfind.Result.Status != DavStatus.NotFound)
            {
                TestResult = $"测试失败：服务不可达（{propfind.Result.Status}）";
                return (false, "服务不可达");
            }
            if (propfind.Result.Status == DavStatus.NotFound && !(await dav.MkColAsync("")).Ok)
                return (false, TestResult = "无法创建根目录，请检查地址和写入权限");
            foreach (var dir in new[] { RemotePaths.ItemsRoot, RemotePaths.TombstonesRoot, RemotePaths.FilesRoot })
            {
                var mk = await dav.MkColAsync(dir);
                if (!mk.Ok && mk.HttpStatusCode != 405)
                {
                    TestResult = $"测试失败：无法创建目录 {dir}（{mk.Status}）";
                    return (false, TestResult);
                }
            }
            TestResult = "连接成功";
            return (true, null);
        }
        catch (ArgumentException)
        {
            TestResult = "测试失败：只允许 HTTPS 根 URL";
            return (false, "只允许 HTTPS 根 URL");
        }
        catch (Exception)
        {
            TestResult = "测试失败：网络不可用";
            return (false, "网络不可用");
        }
    }

    public async Task<(bool Ok, string? Error)> SaveAsync(string password, Window owner)
    {
        ErrorPage = 1;
        if (DeviceName.Trim().Length is 0 or > 32) return (false, "设备名称需为 1 到 32 个字符");
        if (!long.TryParse(MaxFileMb, out var mb) || mb <= 0 || mb > long.MaxValue / (1024 * 1024))
            return (false, "单文件上限需为有效的正整数");
        if (!Path.IsPathFullyQualified(DownloadDir.Trim()))
            return (false, "请选择完整的下载目录");
        try { Directory.CreateDirectory(DownloadDir.Trim()); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            return (false, "下载目录不可用，请重新选择");
        }

        ErrorPage = 0;
        password = ResolvePassword(password);
        var datasetChanged = !SameAccount || !SameDirectory;
        var connectionChanged = datasetChanged || password != _originalPassword;
        if (connectionChanged)
        {
            var (ok, error) = await TestConnectionAsync(password);
            if (!ok) return (false, error);
        }

        var s = _loadSettings();

        // 账号或根 URL 变更 = 切换数据集（§11.3）
        var switching = datasetChanged && _originalAccount.Length > 0;
        if (switching)
        {
            if (!new ConfirmationWindow("切换到新的投递箱？", Account.Trim(), RootUrl.Trim(),
                    "将清空本机投递记录、待发送队列、收藏和同步进度。原始文件和原账号的远端记录会保留。", "切换并保存").Ask(owner))
                return (false, "已取消");
        }

        s.RootUrl = DirectoryUri(RootUrl)!.AbsoluteUri;
        s.Account = Account.Trim();
        s.DeviceName = DeviceName.Trim();
        s.DownloadDir = DownloadDir.Trim();
        s.MaxFileBytes = mb * 1024 * 1024;
        s.Theme = Theme;
        s.SendWithCtrlEnter = SendWithCtrlEnter;
        s.UseSystemProxy = UseSystemProxy;
        s.NotifyOnSendFailure = NotifyOnSendFailure;
        s.NotifyOnSendSuccess = NotifyOnSendSuccess;
        void Save()
        {
            if (StartWithWindows != File.Exists(_startupPath)) ShellShortcuts.SetStartup(_startupPath, StartWithWindows);
            if (password != _originalPassword) CredentialManager.Save(password);
            _saveSettings(s);
        }
        void SwitchDataset() => Services.Db.Write(tx =>
        {
            using var cmd = tx.Connection!.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = "DELETE FROM messages; DELETE FROM rejected_items; DELETE FROM sync_months; DELETE FROM meta;";
            cmd.ExecuteNonQuery();
            Save();
        });

        if (!switching) Save();
        else if (Services.Sync.Mutex.IsBusy || Services.Transfers.HasActiveTransfers ||
                 !Services.Pump.TrySwitchDataset(SwitchDataset))
            return (false, "请等待同步和传输完成后再切换账号");

        if (connectionChanged)
        {
            new JobDao(Services.Db).RequeueAuthFailed();
            Services.Pump.Wake();
        }

        return (true, null);
    }
}
