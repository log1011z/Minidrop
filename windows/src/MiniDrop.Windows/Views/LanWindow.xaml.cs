using System.Diagnostics;
using System.IO;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media.Imaging;
using Microsoft.Win32;
using MiniDrop.Application;
using MiniDrop.Windows.ViewModels;
using Net.Codecrete.QrCodeGenerator;

namespace MiniDrop.Windows.Views;

public partial class LanWindow : Window
{
    private sealed record Entry(LanFile File)
    {
        public string Size => MainViewModel.FormatBytes(File.Size);
        public string Action => File.Id == 0 ? "定位" : "移除";
    }

    private LanTransfer? _server;
    private readonly AppOptions _settings = Services.Options();

    public LanWindow(IEnumerable<LanAdapter>? adapters = null)
    {
        InitializeComponent();
        Closed += (_, _) => _server?.Dispose();
        RefreshNetworks(adapters);
    }

    private void RefreshNetworks(IEnumerable<LanAdapter>? adapters = null)
    {
        var previous = Network.SelectedItem as LanAdapter;
        Network.SelectedIndex = -1;
        try { Network.ItemsSource = (adapters ?? LanTransfer.Adapters()).ToArray(); }
        catch (NetworkInformationException) { Network.ItemsSource = null; }
        Network.Visibility = Network.Items.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        if (Network.Items.Count == 0)
        {
            ShowOffline("未找到局域网");
            return;
        }
        Network.SelectedIndex = previous == null ? 0 : Math.Max(0, Network.Items.IndexOf(previous));
    }

    private void Network_Changed(object sender, SelectionChangedEventArgs e)
    {
        _server?.Dispose();
        _server = null;
        if (Network.SelectedItem is not LanAdapter adapter) return;
        try
        {
            var server = new LanTransfer(adapter.Address, _settings.DownloadDir, _settings.MaxFileBytes);
            _server = server;
            server.Status += text => Dispatcher.InvokeAsync(() => { if (_server == server) Status.Text = text; });
            server.Received += file => Dispatcher.InvokeAsync(() =>
            {
                Inbox.Items.Insert(0, new Entry(file));
                ReceiveHint.Visibility = Visibility.Collapsed;
                InboxHeading.Text = $"本次接收  ·  {Inbox.Items.Count}";
            });
            QrBox.Visibility = CopyLink.Visibility = Address.Visibility = Visibility.Visible;
            ConnectTitle.Text = "扫码或在浏览器打开";
            ConnectHint.Text = "两台设备需在同一可互访的网络";
            Address.Text = server.Url;
            var qr = QrCode.EncodeText(server.Url, QrCode.Ecc.Medium);
            using var png = new MemoryStream(qr.ToPngBitmap(6, 4));
            Code.Source = BitmapFrame.Create(png, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
            CopyLink.IsEnabled = PickFiles.IsEnabled = true;
            Status.Text = "等待连接";
            var previous = Shared.Items.Cast<Entry>().Select(item => item.File.Path).ToArray();
            Shared.Items.Clear();
            AddFiles(previous);
        }
        catch (SocketException)
        {
            ShowOffline("无法使用此网络");
        }
    }

    private void ShowOffline(string title)
    {
        QrBox.Visibility = CopyLink.Visibility = Address.Visibility = Visibility.Collapsed;
        PickFiles.IsEnabled = false;
        ConnectTitle.Text = title;
        ConnectHint.Text = "请连接 Wi-Fi 或热点，再点右上角刷新。";
        Status.Text = "直传未开启";
    }

    private void Refresh_Click(object sender, RoutedEventArgs e) => RefreshNetworks();

    private void Copy_Click(object sender, RoutedEventArgs e)
    {
        try { Clipboard.SetText(Address.Text); Status.Text = "已复制临时地址"; }
        catch (System.Runtime.InteropServices.COMException) { Status.Text = "剪贴板正忙，请重试"; }
    }

    private void Pick_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new OpenFileDialog { Multiselect = true, Title = "选择本次直传的文件" };
        if (dialog.ShowDialog(this) == true) AddFiles(dialog.FileNames);
    }

    private void Files_Drop(object sender, DragEventArgs e)
    {
        if (e.Data.GetData(DataFormats.FileDrop) is string[] paths) AddFiles(paths);
    }

    public void AddFiles(IEnumerable<string> paths)
    {
        if (_server == null) return;
        foreach (var path in paths)
        {
            if (Shared.Items.Cast<Entry>().Any(x => string.Equals(x.File.Path, path, StringComparison.OrdinalIgnoreCase))) continue;
            try { Shared.Items.Add(new Entry(_server.Add(path))); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                Status.Text = "文件不可读，请选择本机文件";
            }
        }
        UpdateList();
    }

    private void UpdateList()
    {
        SendHint.Visibility = Shared.Items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        SendHeading.Text = Shared.Items.Count == 0 ? "共享给对方" : $"共享给对方  ·  {Shared.Items.Count}";
    }

    private void FileAction_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: Entry item }) return;
        if (item.File.Id == 0) OpenFolder(item.File.Path);
        else
        {
            _server?.Remove(item.File.Id);
            Shared.Items.Remove(item);
            UpdateList();
        }
    }

    private void Folder_Click(object sender, RoutedEventArgs e) => OpenFolder(null);

    private void OpenFolder(string? path)
    {
        try
        {
            Directory.CreateDirectory(_settings.DownloadDir);
            var info = path == null ? new ProcessStartInfo(_settings.DownloadDir) { UseShellExecute = true }
                : new ProcessStartInfo("explorer.exe", $"/select,\"{path}\"");
            Process.Start(info)?.Dispose();
        }
        catch (Exception) { Status.Text = "无法打开下载目录，请检查设置"; }
    }

    private void Close_Click(object sender, RoutedEventArgs e) => Close();
}
