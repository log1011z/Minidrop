using System.Collections.ObjectModel;
using System.Collections.Specialized;
using System.IO;
using System.Windows;
using CommunityToolkit.Mvvm.ComponentModel;
using CommunityToolkit.Mvvm.Input;
using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.Application;
using MiniDrop.WebDav;
using MiniDrop.Windows.Infrastructure;

namespace MiniDrop.Windows.ViewModels;

public sealed record DraftAttachment(string Path, bool IsTemporary, long MaxBytes)
{
    public string Name => System.IO.Path.GetFileName(Path);
    public string FileIcon => FileItemViewModel.IconFor(Name);
    public bool IsImage => FileTypes.IsImage(Name, null);
    public System.Windows.Media.Imaging.BitmapSource? Thumbnail => IsImage ? ImagePreview.Load(Path, 80) : null;
    public string ActionHint => (IsImage ? "点击预览图片" : "在文件夹中显示") + "\n" + Path;
    public long? Size { get; } = new FileInfo(Path) is { Exists: true } info ? info.Length : null;
    public string? Issue => Size is null ? "文件不存在" : !MessageJson.IsValidFileName(Name) ? "请缩短文件名"
        : Size > MaxBytes ? $"单文件上限 {MainViewModel.FormatBytes(MaxBytes)}" : null;
    public bool HasIssue => Issue is not null;
    public string SizeText => Size > MaxBytes ? $"{MainViewModel.FormatBytes(Size.Value)} · 超限"
        : Issue ?? MainViewModel.FormatBytes(Size.GetValueOrDefault());
}

/// <summary>文件卡（§8.2 / §4.5：按下载状态显示）。</summary>
public partial class FileItemViewModel : ObservableObject
{
    [ObservableProperty] private string _fileId = "";
    [ObservableProperty] private string _name = "";
    [ObservableProperty] private string _sizeText = "";
    [ObservableProperty] private string _stateText = "";
    [ObservableProperty] private bool _isLocal;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(LocationHint))]
    private string? _localPath;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(LocationHint))]
    [NotifyPropertyChangedFor(nameof(CanUseFile))]
    private bool _sourceUnavailable;
    public bool CanUseFile => !SourceUnavailable;
    [ObservableProperty] private bool _canRevise;
    [ObservableProperty] private string? _versionLabel;

    public static string? ModifiedCopy(FileRow row)
    {
        if (row.CachePath is { } cached && File.Exists(cached) && !DownloadService.HasCachedCopy(row))
            return cached;
        if (row.SourcePath is not { } path) return null;
        var info = new FileInfo(path);
        return info.Exists && (info.Length != row.Size || row.SourceModifiedAt is { } modified &&
            new DateTimeOffset(info.LastWriteTimeUtc).ToUnixTimeMilliseconds() != modified) ? path : null;
    }
    public string LocationHint => SourceUnavailable ? $"还原原件后可重试\n{_row?.SourcePath}"
        : LocalPath is null ? Name : $"可拖至桌面或其他应用\n{LocalPath}";
    [ObservableProperty] private bool _hasFailed;
    public string FileIcon => IsImage ? "\uEB9F" : IconFor(Name);
    public static string IconFor(string name) => Path.GetExtension(name).ToLowerInvariant() switch
    {
        ".pdf" => "\uEA90",
        ".zip" or ".7z" or ".rar" or ".gz" => "\uF012",
        ".xlsx" or ".xls" or ".csv" => "\uE80A",
        ".mp4" or ".mov" or ".avi" or ".mkv" => "\uE714",
        ".wav" or ".mp3" or ".flac" => "\uE8D6",
        _ => FileTypes.IsImage(name, null) ? "\uEB9F" : "\uE8A5",
    };
    [ObservableProperty] private string _actionText = "下载";
    [ObservableProperty] private bool _busy;
    [ObservableProperty] private double _progress;
    [ObservableProperty] private bool _isImage;
    [ObservableProperty] private System.Windows.Media.Imaging.BitmapSource? _thumbnail;
    [ObservableProperty] private string _previewLabel = "点击加载图片";
    private string? _imageKey;
    private FileRow? _row;
    public long Size => _row?.Size ?? 0;
    private bool _previewRequested;

    public void RequestThumbnail()
    {
        _previewRequested = true;
        if (IsImage) UpdateThumbnail(GetLocalPath());
    }

    public void ReleaseThumbnail()
    {
        _previewRequested = false;
        _imageKey = null;
        Thumbnail = null;
        PreviewLabel = "点击加载图片";
    }

    public event Action<FileItemViewModel>? ActionRequested;
    public event Action<FileItemViewModel, string>? QuickActionRequested;

    // 已发送的附件可能仍指向用户的原文件。编辑后应取回发送时的版本。
    public string? GetLocalPath()
    {
        if (_row is not { } row) return null;
        if (DownloadService.HasCachedCopy(row)) return row.CachePath;
        if (row.SourcePath is not { } path) return null;
        var info = new FileInfo(path);
        if (!info.Exists || info.Length != row.Size) return null;
        return row.SourceModifiedAt is { } modified &&
            new DateTimeOffset(info.LastWriteTimeUtc).ToUnixTimeMilliseconds() != modified ? null : path;
    }

    public void RefreshState(FileRow row, bool hasJob = false)
    {
        _row = row;
        CanRevise = !hasJob;
        VersionLabel = row.VersionNumber > 1 ? $"v{row.VersionNumber}" : null;
        IsImage = FileTypes.IsImage(row.Name, row.Mime);
        LocalPath = GetLocalPath();
        if (IsImage && _previewRequested) UpdateThumbnail(LocalPath);
        IsLocal = LocalPath is not null;
        SourceUnavailable = !IsLocal && (row.State is FileStates.Pending or FileStates.Uploading ||
            row.State == FileStates.Uploaded && hasJob);
        Busy = row.State == FileStates.Downloading;
        var part = IsLocal || Busy || hasJob ? null : new FileInfo(Path.Combine(Services.Options().DownloadDir, row.FileId + ".part"));
        var paused = part is { Exists: true, Length: > 0 };
        HasFailed = SourceUnavailable || (!paused && row.State == FileStates.Failed);
        var edited = !IsLocal && CanRevise && ModifiedCopy(row) is not null;
        StateText = row.State switch
        {
            _ when SourceUnavailable => File.Exists(row.SourcePath) ? "原件已修改" : "原件已移走",
            FileStates.Cached when IsLocal => "已下载",
            _ when paused => $"已下载 {MainViewModel.FormatBytes(part!.Length)}",
            FileStates.Failed => "下载失败",
            _ when edited => "本机已修改",
            FileStates.Uploaded when IsLocal => "本机文件",
            FileStates.Remote or FileStates.Uploaded or FileStates.Cached => "云端",
            _ => "",
        };
        ActionText = SourceUnavailable ? "查看原位置" : IsLocal ? (IsImage ? "预览" : "打开")
            : paused ? "继续下载" : HasFailed ? "重试" : edited ? "取回原件" : IsImage ? "下载图片" : "下载并打开";
        if (!Busy) Progress = 0;
    }

    private async void UpdateThumbnail(string? path)
    {
        var key = path is null ? null : path + File.GetLastWriteTimeUtc(path).Ticks;
        if (_imageKey == key) return;
        _imageKey = key;
        Thumbnail = null;
        PreviewLabel = path is null ? "点击加载图片" : "正在加载图片…";
        if (path is null) return;
        var bitmap = await Task.Run(() => ImagePreview.Load(path, 512));
        if (_imageKey != key) return;
        Thumbnail = bitmap;
        PreviewLabel = bitmap is null ? "无法生成缩略图，点击预览" : "";
    }

    [RelayCommand]
    private void Action() => ActionRequested?.Invoke(this);

    [RelayCommand]
    private void CancelDownload() => Services.Transfers.CancelDownload(FileId);

    [RelayCommand] private void CopyFile() => QuickActionRequested?.Invoke(this, "copy");
    [RelayCommand] private void RevealFile() => QuickActionRequested?.Invoke(this, "reveal");
    [RelayCommand] private void DownloadOnly() => QuickActionRequested?.Invoke(this, "download");
}

/// <summary>消息卡：状态推导（§4.5）。</summary>
public partial class MessageViewModel : ObservableObject
{
    public string Id { get; set; } = "";
    public string Month { get; set; } = "";
    [ObservableProperty] private string _timeText = "";
    public string FullTime { get; private set; } = "";
    public string CreatedAt { get; private init; } = "";
    public bool IsFilterResult { get; private init; }
    public bool HasJob { get; private set; }
    public bool IsOutgoing { get; private set; }
    public string DeviceIcon => IsOutgoing ? "\uE7F8" : "\uE8EA";
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(FavoriteLabel))]
    private bool _isFavorite;
    public string FavoriteLabel => IsFavorite ? "取消收藏" : "收藏到本机";
    [ObservableProperty] private bool _uploading;
    [ObservableProperty] private double _uploadPercent;
    [ObservableProperty] private string _deviceName = "";
    [ObservableProperty] private string _text = "";
    [ObservableProperty] private string _statusText = "";
    [ObservableProperty] private string _errorText = "";
    [ObservableProperty] private bool _hasError;
    [ObservableProperty] private bool _showRetry;
    [ObservableProperty] private string _retryLabel = "重试";
    [ObservableProperty] private bool _needsCredentials;
    [ObservableProperty] private bool _hasText;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(ShowExcerpt))]
    private bool _showTextToggle;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(TextMaxHeight))]
    [NotifyPropertyChangedFor(nameof(TextToggleLabel))]
    [NotifyPropertyChangedFor(nameof(ShowExcerpt))]
    private bool _textExpanded;
    public bool ShowExcerpt => ShowTextToggle && !TextExpanded;
    public double TextMaxHeight => TextExpanded ? double.PositiveInfinity : 100;
    public string TextToggleLabel => TextExpanded ? "收起" : "展开全文";

    [RelayCommand]
    private void ToggleText() => TextExpanded = !TextExpanded;
    public ObservableCollection<FileItemViewModel> Files { get; } = [];
    public int FoldedCount { get; internal set; }

    public MessageViewModel()
    {
        Files.CollectionChanged += (_, _) =>
        {
            OnPropertyChanged(nameof(HasMultipleDownloads));
            OnPropertyChanged(nameof(CanCopyAll));
        };
    }

    public bool HasMultipleDownloads => (!IsOutgoing || BatchActive) && Files.Count > 1;
    public bool CanCopyAll => !BatchActive && Files.Count > 1;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(BatchActionLabel))]
    [NotifyPropertyChangedFor(nameof(HasMultipleDownloads))]
    [NotifyPropertyChangedFor(nameof(CanCopyAll))]
    private bool _batchActive;
    public string BatchActionLabel => BatchActive ? "取消批量下载" : "下载全部附件";

    public static MessageViewModel From(TimelineRow row, bool isFilterResult = false)
    {
        var vm = new MessageViewModel
        {
            Id = row.Message.Id,
            Month = row.Message.RemoteMonth,
            CreatedAt = row.Message.CreatedAt,
            IsFilterResult = isFilterResult,
            IsOutgoing = row.Message.Dir == Direction.Out,
            IsFavorite = row.IsFavorite,
        };
        if (DateTimeOffset.TryParse(row.Message.CreatedAt, System.Globalization.CultureInfo.InvariantCulture, out var at))
        {
            var local = at.LocalDateTime;
            vm.FullTime = local.ToString("yyyy-MM-dd HH:mm:ss");
            vm.TimeText = local.Date == DateTime.Today ? local.ToString("HH:mm")
                : local.Date == DateTime.Today.AddDays(-1) ? $"昨天 {local:HH:mm}" : local.ToString("MM/dd HH:mm");
        }
        vm.DeviceName = row.Message.DeviceName;
        vm.Text = row.Message.Text ?? "";
        vm.HasText = vm.Text.Trim().Length > 0;
        vm.ApplyJob(row.Job);
        return vm;
    }

    public void ApplyJob(JobRow? job)
    {
        HasJob = job is not null;
        RetryLabel = job?.State == JobState.RetryWait ? "立即重试" : "重试";
        NeedsCredentials = job is { State: JobState.Failed, ErrorCode: ErrorCodes.Auth };
        Uploading = job?.State == JobState.Uploading;
        UploadPercent = job is { BytesTotal: > 0 } ? Math.Clamp(100.0 * job.BytesDone / job.BytesTotal, 0, 100) : 0;
        if (job is null)
        {
            StatusText = "";
            HasError = false;
            ShowRetry = false;
            return;
        }
        switch (job.State)
        {
            case JobState.Queued:
                StatusText = "排队中";
                HasError = false;
                ShowRetry = false;
                break;
            case JobState.Uploading:
                StatusText = job.BytesTotal > 0
                    ? $"正在上传 {job.BytesDone * 100 / job.BytesTotal}%"
                    : "正在上传…";
                HasError = false;
                ShowRetry = false;
                break;
            case JobState.RetryWait:
                StatusText = "等待重试";
                if (job.NextAttemptAt is long next && next > DateTimeOffset.UtcNow.ToUnixTimeMilliseconds())
                {
                    var at = DateTimeOffset.FromUnixTimeMilliseconds(next).LocalDateTime;
                    var time = at.ToString(at.Date == DateTime.Today ? "HH:mm:ss" : "MM/dd HH:mm");
                    StatusText = $"预计 {time} 自动重试";
                }
                HasError = false;
                ShowRetry = true;
                break;
            case JobState.Failed:
                StatusText = "上传失败";
                ErrorText = job.ErrorCode is ErrorCodes.SourceMissing or ErrorCodes.SourceChanged
                    && !string.IsNullOrWhiteSpace(job.ErrorMessage) ? job.ErrorMessage : TransferError(job.ErrorCode);
                HasError = true;
                ShowRetry = true;
                break;
        }
    }

    internal static string TransferError(string? code) => code switch
    {
        ErrorCodes.Auth => "账号或应用密码不可用",
        ErrorCodes.SourceMissing => "原文件不存在或已移动",
        ErrorCodes.SourceChanged => "文件在发送后发生变化，请重新发送",
        ErrorCodes.FileTooLarge => "单个文件超过上限",
        ErrorCodes.Quota => "账户空间或流量不足",
        ErrorCodes.Protocol => "请检查 WebDAV 目录和访问权限",
        ErrorCodes.RateLimit => "请求过于频繁，请稍后再试",
        ErrorCodes.Server => "服务器暂时不可用",
        _ => "请检查网络后重试",
    };
}

public sealed record SyncIssue(string? Code, bool LoadingOlder, IReadOnlySet<string>? RetryIds = null, string? FileError = null)
{
    public bool NeedsSettings => Code is ErrorCodes.Auth or ErrorCodes.Protocol;
    public string ActionText => NeedsSettings ? "检查设置" : FileError is not null ? "刷新" : "重试";
    public string Hint => FileError ?? (Code is null && RetryIds is not null
        ? $"{RetryIds.Count} 条历史投递暂时无法读取"
        : (NeedsSettings ? "" : LoadingOlder ? "加载失败，" : "刷新失败，") + MessageViewModel.TransferError(Code));
}

/// <summary>主窗口 VM：时间线、刷新、加载更早、发送、删除、下载。</summary>
public partial class MainViewModel : ObservableObject
{
    private const int LocalPageSize = 200;

    private readonly MessageDao _messages = new(Services.Db);
    private readonly FileDao _files = new(Services.Db);
    private readonly JobDao _jobs = new(Services.Db);
    private readonly MetaDao _meta = new(Services.Db);

    public ObservableCollection<MessageViewModel> Timeline { get; } = [];
    private readonly Dictionary<string, MessageViewModel> _byId = new();
    private readonly Dictionary<string, FileItemViewModel> _activeDownloads = new();
    private readonly Dictionary<string, CancellationTokenSource> _batchDownloads = new();

    [ObservableProperty] private string _inputText = "";
    [ObservableProperty] private bool _textTooLong;
    [ObservableProperty] private string _statusText = "";
    [ObservableProperty] private string _searchText = "";
    [ObservableProperty] private TimelineFilter _filter;
    [ObservableProperty]
    [NotifyPropertyChangedFor(nameof(FooterText))]
    private string _lastRefresh = "";
    public string FooterText => IsFiltering
        ? _localEndReached ? $"找到 {Timeline.Count} 条本地投递" : $"已显示 {Timeline.Count} 条，还有更多"
        : LastRefresh;
    [ObservableProperty] private bool _busy;
    [ObservableProperty] private bool _sendBusy;
    [ObservableProperty] private bool _showLoadOlder = true;
    [ObservableProperty] private bool _showUnconfigured;
    [ObservableProperty] private bool _hasUploadFailures;
    [ObservableProperty] private SyncIssue? _syncIssue;

    public bool NeedsConnectionLink => ShowUnconfigured && (Timeline.Count > 0 || IsFiltering);
    public bool IsFiltering => Filter != TimelineFilter.All || !string.IsNullOrWhiteSpace(SearchText);
    public string EmptyTitle => !string.IsNullOrWhiteSpace(SearchText) ? "没有匹配的投递" : Filter switch
    {
        TimelineFilter.Text => "还没有文字",
        TimelineFilter.Files => "还没有附件",
        TimelineFilter.Images => "还没有图片",
        TimelineFilter.Favorites => "还没有收藏",
        TimelineFilter.Pending => "没有待发送的投递",
        _ => ShowUnconfigured ? "连接你的设备" : "开始第一次投递",
    };
    public string EmptyHint => !string.IsNullOrWhiteSpace(SearchText) ? "试试其他关键词，或切换分类"
        : Filter == TimelineFilter.Favorites ? "点击消息上的星标，将它收藏在本机"
        : Filter == TimelineFilter.Pending ? "排队中、上传中和发送失败的投递会显示在这里"
        : IsFiltering ? "刷新查看其他设备的投递"
        : ShowUnconfigured ? "在设置中连接 WebDAV，同步其他设备的投递" : "拖入文件、粘贴截图，或在下方输入文字";
    private string? DraftIssue => Attachments.Count > Limits.MaxFiles ? $"最多 {Limits.MaxFiles} 个"
        : Attachments.FirstOrDefault(a => a.HasIssue)?.Issue;
    public bool HasDraftIssue => DraftIssue is not null;
    public string DraftSummary => Attachments.Count == 0 ? "" :
        $"{Attachments.Count} 个附件 · {DraftIssue ?? FormatBytes(Attachments.Sum(a => a.Size ?? 0))}";
    public bool ChangingFilter { get; private set; }

    partial void OnFilterChanged(TimelineFilter value) => ChangeFilter();
    partial void OnSearchTextChanged(string value) => ChangeFilter();

    private string _contextId = "";

    private void ChangeFilter()
    {
        _contextId = "";
        if (SyncIssue?.LoadingOlder == true) SyncIssue = null;
        ChangingFilter = true;
        try
        {
            if (!Busy && !SendBusy) StatusText = "";
            Timeline.Clear();
            _byId.Clear();
            ReloadFromDb();
            OnPropertyChanged(nameof(IsFiltering));
        }
        finally { ChangingFilter = false; }
    }

    [RelayCommand]
    public void ClearFilter()
    {
        SearchText = "";
        Filter = TimelineFilter.All;
    }

    public int ShowContext(string id)
    {
        ClearFilter();
        _contextId = id;
        ReloadFromDb();
        while (!_byId.ContainsKey(id) && !_localEndReached) AppendLocalPage();
        if (_byId.TryGetValue(id, out var target)) return Timeline.IndexOf(target);
        StatusText = "这条投递已移除";
        return -1;
    }

    [RelayCommand]
    private void ToggleFavorite(MessageViewModel message) => ToggleFavorites([message]);

    public void ToggleFavorites(IReadOnlyList<MessageViewModel> messages)
    {
        if (messages.Count == 0) return;
        var favorite = !messages.All(m => m.IsFavorite);
        _messages.SetFavorites(messages.Select(m => m.Id), favorite);
        foreach (var message in messages) message.IsFavorite = favorite;
        StatusText = favorite ? "已收藏到本机，仍按 90 天保留" : "已取消收藏";
        if (Filter == TimelineFilter.Favorites) ReloadFromDb();
    }

    private int _localOffset;
    private bool _localEndReached;
    private bool _remoteEndReached;
    private readonly Func<bool> _isConfigured;
    private readonly Action<string, string>? _localFileAction;
    private readonly Action<StringCollection> _copyFiles;
    public ObservableCollection<DraftAttachment> Attachments { get; } = [];

    public void AddAttachments(IEnumerable<string> paths, bool isTemporary = false)
    {
        var maxBytes = Services.Options().MaxFileBytes;
        foreach (var path in paths)
        {
            if (Directory.Exists(path)) { StatusText = "暂不支持文件夹，请选择文件"; continue; }
            if (!Attachments.Any(a => string.Equals(a.Path, path, StringComparison.OrdinalIgnoreCase)))
                Attachments.Add(new DraftAttachment(path, isTemporary, maxBytes));
        }
    }

    public void RefreshDraft()
    {
        if (Attachments.Count == 0) return;
        var maxBytes = Services.Options().MaxFileBytes;
        for (var i = 0; i < Attachments.Count; i++)
        {
            var item = Attachments[i];
            var current = new DraftAttachment(item.Path, item.IsTemporary, maxBytes);
            if (current != item) Attachments[i] = current;
        }
    }

    [RelayCommand]
    private void InspectAttachment(DraftAttachment attachment)
    {
        if (!File.Exists(attachment.Path)) { StatusText = "找不到附件，请重新添加"; return; }
        UseLocalFile(attachment.Name, attachment.IsImage, attachment.IsImage ? "open" : "reveal", attachment.Path);
    }

    [RelayCommand]
    private void RemoveAttachment(DraftAttachment? attachment)
    {
        if (SendBusy || attachment is null || !Attachments.Remove(attachment)) return;
        if (attachment.IsTemporary)
            try { File.Delete(attachment.Path); } catch (IOException) { }
    }

    [RelayCommand]
    private void ClearAttachments()
    {
        foreach (var item in Attachments.ToArray()) RemoveAttachment(item);
    }

    partial void OnBusyChanged(bool value)
    {
        RefreshAsyncCommand.NotifyCanExecuteChanged();
        LoadOlderAsyncCommand.NotifyCanExecuteChanged();
        DeleteCommand.NotifyCanExecuteChanged();
    }

    partial void OnInputTextChanged(string value)
    {
        TextTooLong = System.Text.Encoding.UTF8.GetByteCount(value) > Limits.MaxTextBytes;
        SendCommand.NotifyCanExecuteChanged();
    }

    public async Task AttachTextAsync(string? directory = null)
    {
        if (!TextTooLong || SendBusy) return;
        if (Attachments.Count >= Limits.MaxFiles)
        {
            StatusText = $"一次最多 {Limits.MaxFiles} 个附件，请先移除一个";
            return;
        }
        var text = InputText;
        if (System.Text.Encoding.UTF8.GetByteCount(text) > Services.Options().MaxFileBytes)
        {
            StatusText = "文字大小已超过单文件上限";
            return;
        }
        SendBusy = true;
        try
        {
            directory ??= Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MiniDrop", "staging");
            Directory.CreateDirectory(directory);
            var path = Path.Combine(directory, $"文字-{DateTime.Now:yyyyMMdd-HHmmss-fff}.txt");
            await using (var writer = new StreamWriter(File.Open(path, FileMode.CreateNew, FileAccess.Write)))
                await writer.WriteAsync(text);
            AddAttachments([path], isTemporary: true);
            if (InputText == text) InputText = "";
            StatusText = "文字已转为 TXT 附件，点击发送即可投递";
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            StatusText = "无法创建文本附件，已保留原文";
        }
        finally { SendBusy = false; }
    }
    partial void OnSendBusyChanged(bool value) => SendCommand.NotifyCanExecuteChanged();

    public MainViewModel(Func<bool>? isConfigured = null, Action<string, string>? localFileAction = null,
        Action<StringCollection>? copyFiles = null)
    {
        _isConfigured = isConfigured ?? (() => App.Settings.IsConfigured);
        _localFileAction = localFileAction;
        _copyFiles = copyFiles ?? Clipboard.SetFileDropList;
        RefreshAsyncCommand = new AsyncRelayCommand(RefreshAsync, () => !Busy);
        LoadOlderAsyncCommand = new AsyncRelayCommand(LoadOlderAsync, () => !Busy);
        SendCommand = new AsyncRelayCommand(SendInputAsync,
            () => !SendBusy && !TextTooLong && !HasDraftIssue &&
                  (Attachments.Count != 0 || !string.IsNullOrWhiteSpace(InputText)));
        Attachments.CollectionChanged += (_, _) =>
        {
            SendCommand.NotifyCanExecuteChanged();
            OnPropertyChanged(nameof(DraftSummary));
            OnPropertyChanged(nameof(HasDraftIssue));
        };
        DeleteCommand = new AsyncRelayCommand<string>(DeleteAsync, _ => !Busy);
        RetryCommand = new AsyncRelayCommand<string>(RetryAsync);
        ReloadFromDb();
    }

    public IAsyncRelayCommand RefreshAsyncCommand { get; }
    public IAsyncRelayCommand LoadOlderAsyncCommand { get; }
    public IAsyncRelayCommand SendCommand { get; }
    public IAsyncRelayCommand DeleteCommand { get; }
    public IAsyncRelayCommand RetryCommand { get; }

    // ---------- 本地时间线（打开只读本地，不请求 WebDAV） ----------

    public void ReloadFromDb()
    {
        // Keep existing cards and expansion state so refresh does not reset the scroll viewer.
        var limit = Math.Max(LocalPageSize, Timeline.Count);
        var rows = ReadLocalPage(limit, 0);
        var ids = rows.Select(row => row.Message.Id).ToHashSet();
        foreach (var vm in Timeline.Where(vm => !ids.Contains(vm.Id)).ToList())
        {
            Timeline.Remove(vm);
            _byId.Remove(vm.Id);
        }
        InsertPage(rows);
        _localOffset = rows.Count;
        ShowUnconfigured = !_isConfigured();
        HasUploadFailures = _jobs.Count(JobState.Failed) > 0;
        UpdateHistoryButton();
        LastRefresh = ShowUnconfigured ? "未连接 WebDAV"
            : DateTimeOffset.TryParse(_meta.Get(MetaDao.LastManualRefreshAt), System.Globalization.CultureInfo.InvariantCulture, out var at)
                ? "上次刷新 " + at.LocalDateTime.ToString(at.LocalDateTime.Date == DateTime.Today ? "HH:mm" : "MM/dd HH:mm")
                : "尚未刷新";
        OnPropertyChanged(nameof(EmptyTitle));
        OnPropertyChanged(nameof(EmptyHint));
    }

    private IReadOnlyList<TimelineRow> ReadLocalPage(int limit, int offset)
    {
        var rows = _messages.TimelinePage(limit + 1, offset, Filter, SearchText, _contextId);
        _localEndReached = rows.Count <= limit;
        return _localEndReached ? rows : rows.Take(limit).ToArray();
    }

    public void LoadMoreLocal()
    {
        if (_localEndReached)
            return;
        AppendLocalPage();
    }

    private void AppendLocalPage()
    {
        var rows = ReadLocalPage(LocalPageSize, _localOffset);
        _localOffset += rows.Count;
        InsertPage(rows);
        UpdateHistoryButton();
    }

    private void UpdateHistoryButton()
    {
        ShowLoadOlder = !_localEndReached || (!_remoteEndReached && !IsFiltering && !ShowUnconfigured &&
            (Timeline.Count > 0 || _meta.Get(MetaDao.HistoryInitialized) == "1"));
        OnPropertyChanged(nameof(FooterText));
        OnPropertyChanged(nameof(NeedsConnectionLink));
    }

    private void InsertPage(IReadOnlyList<TimelineRow> rows)
    {
        if (rows.Count == 0) return;
        var attachments = _files.ForTimeline(rows.Select(row => row.Message.Id));
        foreach (var row in rows)
            InsertTimeline(row, attachments[row.Message.Id]);
    }

    private void InsertTimeline(TimelineRow row, IEnumerable<FileRow> files)
    {
        if (_byId.TryGetValue(row.Message.Id, out var existing))
        {
            existing.IsFavorite = row.IsFavorite;
            existing.ApplyJob(row.Job);
            SyncFiles(existing, files, row.FoldedIds);
            return;
        }
        var vm = MessageViewModel.From(row, IsFiltering);
        vm.BatchActive = _batchDownloads.ContainsKey(vm.Id);
        _byId.Add(row.Message.Id, vm);

        var index = Timeline.Count;
        // 与 SQLite 和 Android 的排序一致，同一时间再按 ID 排序。
        while (index > 0)
        {
            var previous = Timeline[index - 1];
            var time = string.CompareOrdinal(previous.CreatedAt, vm.CreatedAt);
            if (time > 0 || time == 0 && string.CompareOrdinal(previous.Id, vm.Id) > 0) break;
            index--;
        }
        Timeline.Insert(index, vm);
        SyncFiles(vm, files, row.FoldedIds);
    }

    private void SyncFiles(MessageViewModel vm, IEnumerable<FileRow> rows, IReadOnlySet<string>? folded)
    {
        vm.FoldedCount = folded?.Count ?? 0;
        if (folded is not null)
            for (var i = vm.Files.Count - 1; i >= 0; i--)
                if (folded.Contains(vm.Files[i].FileId)) vm.Files.RemoveAt(i);
        if (!rows.Any()) return;
        var byFile = vm.Files.ToDictionary(f => f.FileId);
        var index = 0;
        foreach (var row in rows)
        {
            if (folded?.Contains(row.FileId) == true) continue;
            if (!byFile.TryGetValue(row.FileId, out var fvm))
            {
                if (!_activeDownloads.TryGetValue(row.FileId, out fvm))
                {
                    fvm = new FileItemViewModel
                    {
                        FileId = row.FileId,
                        Name = row.Name,
                        SizeText = FormatBytes(row.Size),
                    };
                    fvm.ActionRequested += FileActionAsync;
                    fvm.QuickActionRequested += FileQuickAction;
                }
                vm.Files.Insert(index, fvm);
            }
            index++;
            fvm.RefreshState(row, vm.HasJob);
        }
    }

    private void ShowSentMessage(string id)
    {
        if (IsFiltering) ReloadFromDb();
        else
        {
            InsertTimeline(new TimelineRow(_messages.Get(id)!, _jobs.Get(id)), _files.GetByMessage(id));
            _localOffset++;
            UpdateHistoryButton();
        }
    }

    // ---------- 用户动作 ----------

    public async Task SendInputAsync()
    {
        if (SendBusy) return;
        var text = InputText;
        var attachments = Attachments.ToArray();
        if (text.Trim().Length == 0 && attachments.Length == 0)
            return;
        SendBusy = true;
        try
        {
            var result = attachments.Length == 0
                ? await Services.Send.EnqueueTextAsync(text)
                : await Services.Send.EnqueueFilesAsync(attachments.Select(a => a.Path).ToArray(), text);
            if (!result.Ok)
            {
                RefreshDraft();
                StatusText = result.ErrorText ?? "发送失败";
                NotifySend(false);
                return;
            }
            if (InputText == text) InputText = "";
            foreach (var attachment in attachments) Attachments.Remove(attachment);
            StatusText = _isConfigured() ? "已加入发送队列" : "已在本机排队，连接 WebDAV 后上传";
            ShowSentMessage(result.MessageId!);
            NotifySend(true);
        }
        catch (Exception)
        {
            StatusText = "发送失败，请重试";
            NotifySend(false);
        }
        finally
        {
            SendBusy = false;
        }
    }

    public IReadOnlyList<FileVersionRow> Versions(string fileId) => _files.Versions(fileId);

    public Task OpenVersionAsync(FileRow row)
    {
        var item = _byId.GetValueOrDefault(row.MessageId)?.Files.FirstOrDefault(f => f.FileId == row.FileId)
            ?? new FileItemViewModel { FileId = row.FileId, Name = row.Name };
        return RunFileActionAsync(item, "open", previewAfterDownload: true);
    }

    public async Task<SendResult> SendVersionAsync(FileRow source, string? path, string? note, bool keepName,
        CancellationToken ct, IProgress<long> progress)
    {
        if (path is null && !_isConfigured()) return SendResult.Fail("请先连接 WebDAV 再恢复");
        var result = path is null
            ? await Services.Download.RestoreVersionAsync(source.FileId, Services.Send, ct, progress)
            : await Services.Send.EnqueueFilesAsync([path], note?.Trim(), source.FileId, keepName);
        if (!result.Ok) return result;
        _contextId = "";
        ReloadFromDb();
        StatusText = _isConfigured() ? "新版已加入发送队列" : "新版已在本机排队，连接 WebDAV 后上传";
        NotifySend(true);
        return result;
    }

    public async Task<bool> SendFilesAsync(IReadOnlyList<string> paths, string? text)
    {
        if (paths.Count == 0)
            return false;
        StatusText = $"正在加入 {paths.Count} 个文件…";
        var result = await Services.Send.EnqueueFilesAsync(paths, text);
        if (!result.Ok)
        {
            StatusText = result.ErrorText ?? "发送失败";
            NotifySend(false);
            return false;
        }
        ShowSentMessage(result.MessageId!);
        StatusText = _isConfigured() ? $"已加入 {paths.Count} 个文件" : "已在本机排队，连接 WebDAV 后上传";
        NotifySend(true);
        return true;
    }

    [RelayCommand]
    public async Task RefreshAsync()
    {
        if (Busy || !EnsureConfigured())
            return;
        Busy = true;
        SyncIssue = null;
        StatusText = "正在刷新…";
        try
        {
            var outcome = await Services.Sync.RefreshAsync(CancellationToken.None);
            _contextId = "";
            _remoteEndReached = false;
            ReloadFromDb();
            if (outcome.ScanErrorCode is { } code) SyncIssue = new(code, false);
            StatusText = outcome.Failed > 0
                    ? $"已获取 {outcome.Added} 条，{outcome.Failed} 条暂时无法读取"
                    : outcome.Added > 0
                        ? $"已刷新，新增 {outcome.Added} 条"
                        : outcome.ScanError ? "" : "已是最新";
        }
        catch (OperationCanceledException)
        {
            StatusText = "刷新已取消";
        }
        finally
        {
            Busy = false;
        }
    }

    [RelayCommand]
    public Task LoadOlderAsync() => LoadOlderPageAsync(null);

    public async Task LoadOlderPageAsync(IReadOnlySet<string>? retryIds)
    {
        if (Busy) return;
        if (retryIds is null && !_localEndReached)
        {
            LoadMoreLocal();
            return;
        }
        if (IsFiltering) return;
        if (_meta.Get(MetaDao.HistoryInitialized) != "1")
        {
            await RefreshAsync();
            return;
        }
        if (Busy || !EnsureConfigured())
            return;
        Busy = true;
        SyncIssue = null;
        StatusText = retryIds is null ? "正在加载更早…" : "正在重试…";
        try
        {
            var outcome = await Services.Sync.LoadOlderAsync(CancellationToken.None, retryIds);
            _remoteEndReached = outcome.NoMore && !outcome.ScanError && outcome.Failed == 0;
            ReloadFromDb();
            LoadMoreLocal();
            if (!IsFiltering && (outcome.ScanError || outcome.Failed > 0))
                SyncIssue = new(outcome.ScanErrorCode, true, outcome.Failed > 0 ? outcome.RetryIds : null);
            StatusText = outcome.Added > 0 ? $"已加载 {outcome.Added} 条"
                : SyncIssue is not null ? ""
                : retryIds is not null ? "没有可补充的记录"
                : outcome.NoMore ? "没有更早记录" : "已是本地最早";
        }
        finally
        {
            Busy = false;
        }
    }

    public async Task RetryAsync(string? messageId)
    {
        if (string.IsNullOrEmpty(messageId))
            return;
        if (_jobs.Requeue(messageId))
        {
            Services.Pump.Wake();
            if (_byId.TryGetValue(messageId, out var vm)) vm.ApplyJob(_jobs.Get(messageId));
            StatusText = "已重新排队";
        }
        await Task.CompletedTask;
    }

    public Task DeleteAsync(string? messageId) =>
        messageId is not null && _byId.TryGetValue(messageId, out var message)
            ? DeleteSelectionAsync([message]) : Task.CompletedTask;

    public async Task<bool> DeleteSelectionAsync(IReadOnlyList<MessageViewModel> cards)
    {
        if (Busy || cards.Count == 0) return false;
        // 按确认时的状态决定删除范围，排队期间完成的投递必须重新确认。
        var pending = cards.Where(m => m.HasJob).Select(m => m.Id).ToHashSet();
        if (pending.Count < cards.Count && !EnsureConfigured()) return false;
        var confirmation = Views.ConfirmationWindow.ForDeletion(cards, pending.Count);
        if (!confirmation.Ask(System.Windows.Application.Current.MainWindow)) return false;
        Busy = true;
        try
        {
            var removed = 0;
            string? error = null;
            for (var i = 0; i < cards.Count; i++)
            {
                var id = cards[i].Id;
                _batchDownloads.GetValueOrDefault(id)?.Cancel();
                if (cards.Count > 1) StatusText = $"正在删除 {i + 1}/{cards.Count}";
                var result = await Services.Delete.DeleteAsync(id, CancellationToken.None, localOnly: pending.Contains(id));
                if (result.Ok) removed++;
                else error = result.ErrorText ?? "删除失败";
            }
            ReloadFromDb();
            StatusText = cards.Count == 1 ? error ?? "已删除"
                : error == null ? $"已删除 {removed} 条投递" : $"已删除 {removed}/{cards.Count} 条，{error}";
            return true;
        }
        finally
        {
            Busy = false;
        }
    }

    [RelayCommand]
    public void CopyText(string text)
    {
        try { Clipboard.SetText(text); StatusText = "已复制"; }
        catch { StatusText = "剪贴板被占用，请重试"; }
    }

    private async void FileActionAsync(FileItemViewModel file)
        => await RunFileActionAsync(file, "open");

    private async void FileQuickAction(FileItemViewModel file, string action)
        => await RunFileActionAsync(file, action);

    public async Task SaveCopyAsync(FileItemViewModel file, Func<string, string?> chooseDestination)
    {
        if (file.Busy) return;
        await RunFileActionAsync(file, "download");
        if (file.GetLocalPath() is not { } source) return;
        var target = chooseDestination(DownloadService.BuildCacheName(file.Name));
        if (target is null) { StatusText = "已取消另存"; return; }
        if (string.Equals(source, target, StringComparison.OrdinalIgnoreCase))
        {
            StatusText = "请使用其他文件名或位置保存副本";
            return;
        }
        StatusText = "正在保存副本…";
        try
        {
            await Task.Run(() => File.Copy(source, target, overwrite: true));
            StatusText = $"已保存副本 · {Path.GetFileName(target)}";
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            StatusText = "保存失败，请检查目录和文件占用情况";
        }
    }

    public Task DownloadAllAsync(MessageViewModel message, bool copy = false)
    {
        if (_batchDownloads.TryGetValue(message.Id, out var active))
        {
            active.Cancel();
            return Task.CompletedTask;
        }
        if (copy ? !message.CanCopyAll : !message.HasMultipleDownloads) return Task.CompletedTask;
        return DownloadSelectionAsync([message], copy);
    }

    public async Task DownloadSelectionAsync(IReadOnlyList<MessageViewModel> cards, bool copy = false)
    {
        var messages = cards.Where(m => m.Files.Count > 0 && (copy || !m.HasJob)).ToArray();
        if (messages.Length == 0 || messages.Any(m => m.BatchActive)) return;
        var files = messages.SelectMany(m => m.Files.Select(file => (m.Id, File: file))).ToArray();
        if (files.Any(f => f.File.GetLocalPath() is null) && !EnsureConfigured()) return;
        if (SyncIssue?.FileError is not null) SyncIssue = null;
        using var cancellation = new CancellationTokenSource();
        foreach (var message in messages)
        {
            _batchDownloads.Add(message.Id, cancellation);
            message.BatchActive = true;
        }
        var paths = new StringCollection();
        try
        {
            for (var i = 0; i < files.Length; i++)
            {
                var (id, original) = files[i];
                if (cancellation.IsCancellationRequested || !_messages.Exists(id)) break;
                var file = _byId.GetValueOrDefault(id)?.Files.FirstOrDefault(f => f.FileId == original.FileId) ?? original;
                StatusText = copy ? $"正在准备复制 {i + 1}/{files.Length}" : $"正在下载附件 {i + 1}/{files.Length}";
                await RunFileActionAsync(file, "download", cancellation.Token);
                if (file.GetLocalPath() is { } path) paths.Add(path);
            }
            if (cancellation.IsCancellationRequested) StatusText = $"已取消批量下载，{paths.Count} 个附件可用";
            else if (paths.Count != files.Length) StatusText = $"已完成 {paths.Count}/{files.Length} 个附件，可重试未完成的下载";
            else if (copy)
            {
                try { _copyFiles(paths); StatusText = $"已复制 {paths.Count} 个文件，可直接粘贴"; }
                catch (System.Runtime.InteropServices.ExternalException) { StatusText = "剪贴板被占用，请重试"; }
            }
            else StatusText = $"{paths.Count} 个附件已在本机";
        }
        finally
        {
            foreach (var message in messages)
            {
                _batchDownloads.Remove(message.Id);
                message.BatchActive = false;
                if (_byId.TryGetValue(message.Id, out var current)) current.BatchActive = false;
            }
        }
    }

    public async Task RunFileActionAsync(FileItemViewModel file, string action, CancellationToken ct = default,
        bool previewAfterDownload = false)
    {
        if (file.Busy) return;
        var row = _files.Get(file.FileId);
        if (row is null)
            return;
        if (Services.Download.EnsureCacheConsistency(row))
        {
            row = _files.Get(file.FileId);
            if (row is null) return;
        }

        file.RefreshState(row, row.State == FileStates.Uploaded && _jobs.Get(row.MessageId) is not null);
        if (file.LocalPath is { } local)
        {
            if (action == "download" && !ct.CanBeCanceled) StatusText = "文件已在本机";
            UseLocalFile(file.Name, file.IsImage, action, local, row.MessageId);
            return;
        }
        if (file.SourceUnavailable)
        {
            StatusText = "请还原原件后重试，或重新投递新版";
            if (action is "open" or "reveal")
            {
                if (File.Exists(row.SourcePath)) UseLocalFile(file.Name, false, "reveal", row.SourcePath);
                else if (Path.GetDirectoryName(row.SourcePath) is { } directory && Directory.Exists(directory))
                    UseLocalFile(file.Name, false, "open", directory);
                else StatusText = $"原位置不存在 · {row.SourcePath}";
            }
            return;
        }
        if (row.State == FileStates.Downloading || !EnsureConfigured()) return;

        if (SyncIssue?.FileError is not null && !ct.CanBeCanceled) SyncIssue = null;
        var preserveEdits = File.Exists(row.CachePath);
        _activeDownloads[file.FileId] = file;
        file.Busy = true;
        try
        {
            var progress = new Progress<long>(bytes =>
            {
                if (file.Busy && row.Size > 0) file.Progress = Math.Clamp(bytes * 100d / row.Size, 0, 100);
            });
            var result = await Services.Download.DownloadAsync(file.FileId, ct, progress);
            var fresh = _files.Get(file.FileId);
            if (fresh is null) return;
            file.RefreshState(fresh);
            if (file.IsImage) file.RequestThumbnail();
            if (result.Step == DownloadService.DownloadStep.Failed)
            {
                if (result.ErrorText is null && ct.CanBeCanceled) _batchDownloads.GetValueOrDefault(row.MessageId)?.Cancel();
                if (result.RemoteStatus is DavStatus.AuthError or DavStatus.NotFound && SyncIssue?.RetryIds is null)
                {
                    SyncIssue = new(result.RemoteStatus == DavStatus.AuthError ? ErrorCodes.Auth : null, false, FileError: result.ErrorText);
                    StatusText = "";
                }
                else StatusText = result.ErrorText ?? "下载已暂停，可继续下载";
                return;
            }
            StatusText = preserveEdits ? "已另存原件，保留本机修改" : "下载完成";
            if (fresh.CachePath is { } path && (previewAfterDownload || !file.IsImage || action != "open"))
                UseLocalFile(file.Name, file.IsImage, action, path, row.MessageId);
        }
        finally
        {
            file.Busy = false;
            _activeDownloads.Remove(file.FileId);
        }
    }

    private void UseLocalFile(string name, bool isImage, string action, string path, string? messageId = null)
    {
        if (action == "download") return;
        if (_localFileAction is not null)
        {
            _localFileAction(path, action);
            return;
        }
        try
        {
            if (action == "open")
            {
                if (isImage)
                {
                    var images = messageId is null
                        ? Attachments.Where(f => f.IsImage && File.Exists(f.Path)).Select(f => (f.Path, f.Name)).ToList()
                        : _byId.GetValueOrDefault(messageId)?.Files.Where(f => f.IsImage)
                            .Select(f => (Path: f.GetLocalPath(), f.Name)).Where(f => f.Path is not null)
                            .Select(f => (f.Path!, f.Name)).ToList();
                    new Views.ImagePreviewWindow(path, name, images) { Owner = System.Windows.Application.Current?.MainWindow }.ShowDialog();
                }
                else
                    System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(path) { UseShellExecute = true })?.Dispose();
            }
            else if (action == "copy")
            {
                _copyFiles(new StringCollection { path });
                StatusText = "已复制文件，可直接粘贴";
            }
            else if (action == "reveal")
            {
                using var process = System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
                {
                    FileName = "explorer.exe", Arguments = $"/select,\"{path}\"", UseShellExecute = true,
                });
            }
        }
        catch { StatusText = action == "open" ? "无法打开文件，请检查关联应用" : "文件操作失败，请重试"; }
    }

    // ---------- 辅助 ----------

    private bool EnsureConfigured()
    {
        if (_isConfigured())
            return true;
        StatusText = "请先完成 WebDAV 设置";
        (System.Windows.Application.Current as App)?.ShowSettings();
        return false;
    }

    private void NotifySend(bool ok)
    {
        var settings = Services.Options();
        if (ok ? !settings.NotifyOnSendSuccess : !settings.NotifyOnSendFailure)
            return;
        (System.Windows.Application.Current as App)?.ShowTrayBalloon(
            ok ? "MiniDrop" : "MiniDrop 发送失败",
            StatusText);
    }

    public static string FormatBytes(long bytes) => bytes switch
    {
        >= 1024L * 1024 * 1024 => $"{bytes / (1024.0 * 1024 * 1024):0.#} GB",
        >= 1024L * 1024 => $"{bytes / (1024.0 * 1024):0.#} MB",
        >= 1024 => $"{bytes / 1024.0:0.#} KB",
        _ => $"{bytes} B",
    };

    /// <summary>本地状态轮询（仅读 SQLite，零网络）：刷新可见消息的上传/下载状态。</summary>
    public void PollJobStates(IEnumerable<MessageViewModel>? visibleMessages = null)
    {
        var completed = false;
        HasUploadFailures = _jobs.Count(JobState.Failed) > 0;
        foreach (var vm in visibleMessages ?? Timeline)
        {
            if (vm.HasJob)
            {
                var job = _jobs.Get(vm.Id);
                if (Filter == TimelineFilter.Pending && job is null) completed = true;
                vm.ApplyJob(job);
            }

            foreach (var f in vm.Files)
            {
                var row = _files.Get(f.FileId);
                if (row is not null)
                {
                    if (Services.Download.EnsureCacheConsistency(row))
                        row = _files.Get(f.FileId) ?? row;
                    f.RefreshState(row, vm.HasJob);
                }
            }
        }
        if (completed) ReloadFromDb();
    }
}
