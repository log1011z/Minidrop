using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Threading;
using MiniDrop.Storage;
using MiniDrop.Windows.ViewModels;

namespace MiniDrop.Windows.Views;

public partial class FileVersionsWindow : Window
{
    private readonly MainViewModel _vm;
    private readonly string _fileId;
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(1) };
    private FileRow? _selected;
    private FileRow? _restoring;
    private string? _edited;
    private string? _path;
    private long _next;
    private CancellationTokenSource? _transfer;

    public FileVersionsWindow(MainViewModel vm, string fileId, bool compose = false)
    {
        InitializeComponent();
        _vm = vm;
        _fileId = fileId;
        MaxHeight = Math.Min(720, SystemParameters.WorkArea.Height - 32);
        Width = Math.Min(Width, SystemParameters.WorkArea.Width - 24);
        _timer.Tick += (_, _) => Reload();
        Closed += (_, _) => { _timer.Stop(); _transfer?.Cancel(); };
        Reload();
        if (compose) ContentRendered += (_, _) => StartReturn();
    }

    private sealed record Entry(FileVersionRow Row, bool Latest, bool Parallel)
    {
        public string Number => $"v{Row.File.VersionNumber}";
        public bool Published => Row.JobState is null;
        public bool CanRestore => Published && (!Latest || Parallel);
        public string Title => string.IsNullOrWhiteSpace(Row.Note) ? Row.File.Name : Row.Note.Trim().Split('\n', 2)[0];
        public string Detail => $"{Row.DeviceName}  ·  {LocalTime(Row.CreatedAt)}  ·  {MainViewModel.FormatBytes(Row.File.Size)}";
        public string Tooltip => $"{Row.File.Name}\n{Detail}\n{Row.Note}".TrimEnd();
        public string Status => Row.JobState switch
        {
            "failed" => "发送失败", "uploading" => "上传中", "retry_wait" => "待重试", "queued" => "待发送",
            _ when Parallel => "同版号", _ when Latest => "● 最新", _ => "",
        };

        private static string LocalTime(string time)
        {
            if (!DateTimeOffset.TryParse(time, out var stamp)) return time;
            var at = stamp.LocalDateTime;
            return at.Date == DateTime.Today ? $"今天 {at:HH:mm}"
                : at.Date == DateTime.Today.AddDays(-1) ? $"昨天 {at:HH:mm}" : at.ToString("MM/dd HH:mm");
        }
    }

    private void Reload()
    {
        var rows = _vm.Versions(_fileId);
        var current = rows.FirstOrDefault(r => r.File.FileId == _fileId);
        if (current is null)
        {
            _timer.Stop();
            ReturnButton.IsEnabled = false;
            StateLabel.Text = "文件已删除或过期";
            History.ItemsSource = null;
            return;
        }
        _timer.IsEnabled = rows.Any(r => r.JobState is "queued" or "uploading" or "retry_wait");
        var latest = rows.FirstOrDefault(r => r.JobState is null);
        var parallel = rows.Where(r => r.JobState is null).GroupBy(r => r.File.VersionNumber)
            .Where(g => g.Count() > 1).Select(g => g.Key).ToHashSet();
        History.ItemsSource = rows.Select(r => new Entry(r, r == latest, parallel.Contains(r.File.VersionNumber))).ToList();
        Count.Text = $"{rows.Count} 个版本";
        Retention.Text = rows.Select(r => r.File.VersionNumber).Distinct().Count() < rows[0].File.VersionNumber
            ? "仅显示已同步的版本，可在投递箱加载更早记录。每版保留 90 天"
            : "每个版本从投递日起保留 90 天";
        _selected = current.File;
        _next = (long)rows[0].File.VersionNumber + 1;
        FileIcon.Text = FileItemViewModel.IconFor(_selected.Name);
        FileName.Text = _selected.Name;
        FileName.ToolTip = _selected.Name;
        FileInfoText.Text = $"所选 v{_selected.VersionNumber}  ·  {MainViewModel.FormatBytes(_selected.Size)}";
        var edited = FileItemViewModel.ModifiedCopy(_selected);
        _edited = edited is not null && !rows.Any(r => r.File.VersionNumber > _selected.VersionNumber &&
            string.Equals(r.File.SourcePath, edited, StringComparison.OrdinalIgnoreCase)) ? edited : null;
        ReturnButton.IsEnabled = current.JobState is null;
        ReturnText.Text = _edited is null ? "回传新版" : "回传修改";
        StateLabel.Text = current.JobState is not null ? "尚未投递完成" : _edited is not null ? "本机已修改" : "添加新版";
        StateDetail.Text = current.JobState is not null ? "投递完成后即可回传"
            : _edited is not null ? $"基于 v{_selected.VersionNumber}  ·  {SizeOf(_edited)}"
            : $"选择一个文件作为 v{_next}，保留之前的版本";
        StateDetail.ToolTip = _edited;
    }

    private static string SizeOf(string path) => new FileInfo(path) is { Exists: true } info
        ? MainViewModel.FormatBytes(info.Length) : "文件已移走";

    private void StartReturn()
    {
        if (!ReturnButton.IsEnabled) return;
        if (_edited is not null) Edit(_edited);
        else ChooseFile();
    }

    private void ChooseFile()
    {
        var picker = new Microsoft.Win32.OpenFileDialog { Title = "选择要回传的新版文件", Multiselect = false };
        if (picker.ShowDialog(this) == true) Edit(picker.FileName);
    }

    private void Edit(string path)
    {
        _path = path;
        _restoring = null;
        EditTitle.Text = path == _edited ? $"将本机修改回传为 v{_next}" : $"回传为 v{_next}";
        EditDetail.Text = $"{Path.GetFileName(path)}  ·  {SizeOf(path)}，保留之前的版本。";
        EditDetail.ToolTip = path;
        Confirm.Content = $"回传为 v{_next}";
        ShowEditor(true);
        Note.Focus();
    }

    private void Restore_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: Entry { CanRestore: true } entry }) return;
        _path = null;
        _restoring = entry.Row.File;
        EditTitle.Text = $"将 {entry.Number} 恢复为 v{_next}？";
        EditDetail.Text = $"{entry.Title}  ·  {MainViewModel.FormatBytes(_restoring.Size)}。保留现有版本和本机文件。";
        EditDetail.ToolTip = entry.Tooltip;
        Confirm.Content = $"创建 v{_next}";
        ShowEditor(true);
    }

    private void ShowEditor(bool show)
    {
        NotePanel.Visibility = ChooseAnother.Visibility = _restoring is null ? Visibility.Visible : Visibility.Collapsed;
        Editor.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        Overview.Visibility = show ? Visibility.Collapsed : Visibility.Visible;
        Transfer.Visibility = ErrorText.Visibility = Visibility.Collapsed;
        History.IsEnabled = !show;
        if (show) _timer.Stop();
        Body.ScrollToTop();
    }

    private async void Confirm_Click(object sender, RoutedEventArgs e)
    {
        if (_transfer is not null || _selected is null) return;
        var source = _restoring ?? _selected;
        using var cancel = new CancellationTokenSource();
        _transfer = cancel;
        try
        {
            Editor.Visibility = ErrorText.Visibility = Visibility.Collapsed;
            Transfer.Visibility = Visibility.Visible;
            ProgressLabel.Text = _restoring is null ? "正在加入队列…" : $"正在读取 v{source.VersionNumber}…";
            Progress.Value = 0;
            var progress = new Progress<long>(done =>
            {
                if (source.Size > 0) Progress.Value = done * 100d / source.Size;
            });
            var result = await _vm.SendVersionAsync(source, _path, Note.Text, _path == _edited, cancel.Token, progress);
            if (cancel.IsCancellationRequested) return;
            if (result.Ok)
            {
                Note.Clear();
                ShowEditor(false);
                Reload();
            }
            else ShowError(result.ErrorText ?? "回传失败，请重试");
        }
        catch (Exception) { ShowError("无法创建新版，请重试"); }
        finally
        {
            _transfer = null;
            if (cancel.IsCancellationRequested && IsVisible) ShowEditor(true);
        }
    }

    private void ShowError(string message)
    {
        ShowEditor(true);
        ErrorText.Text = message;
        ErrorText.Visibility = Visibility.Visible;
    }

    private void Cancel_Click(object sender, RoutedEventArgs e)
    {
        if (_transfer is not null) { _transfer.Cancel(); return; }
        Note.Clear();
        ShowEditor(false);
        Reload();
    }

    private void Window_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Escape) return;
        e.Handled = true;
        if (Overview.Visibility == Visibility.Visible) Close();
        else Cancel_Click(sender, e);
    }

    private async void Open_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { DataContext: Entry entry }) return;
        Close();
        await _vm.OpenVersionAsync(entry.Row.File);
    }

    private void Note_Changed(object sender, TextChangedEventArgs e) =>
        Hint.Visibility = Note.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
    private void Choose_Click(object sender, RoutedEventArgs e) => ChooseFile();
    private void Return_Click(object sender, RoutedEventArgs e) => StartReturn();
    private void Close_Click(object sender, RoutedEventArgs e) => Close();
}
