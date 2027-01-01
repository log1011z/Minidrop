using System.IO;
using System.Windows.Threading;
using MiniDrop.Application;
using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.Tests;
using MiniDrop.Windows;
using MiniDrop.Windows.ViewModels;
using MiniDrop.Windows.Views;
using MiniDrop.Windows.Infrastructure;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;

internal static class ReliabilityChecks
{
    public static void Run()
    {
        Check(new AppSettings().DeviceName == "我的电脑" && new AppOptions().DeviceName == "我的电脑",
            "New profiles must use a generic display name instead of the computer name");
        using var h = new AppHarness();
        Services.Configure(h.Db, () => h.Options, h.Send, h.Sync, h.Maintenance, h.Delete, h.Download, h.Pump, h.Transfers);
        var now = DateTimeOffset.UtcNow;
        for (var i = 0; i < 40; i++)
        {
            var at = now.AddSeconds(-i);
            var id = Ulid.NewAt(at.ToUnixTimeMilliseconds());
            h.SeedRemoteMessage(UlidClock.MonthOf(id), id);
            if (i == 25) h.Server.FailNext("GET", 503, 1, $"/MiniDrop/items/{UlidClock.MonthOf(id)}/{id}.json");
        }
        var vm = new MainViewModel(() => true);
        Wait(vm.RefreshAsync());
        Check(vm.Timeline.Count == 20 && vm.ShowLoadOlder, "First remote page must expose older history");
        Wait(vm.LoadOlderAsync());
        Check(vm.Timeline.Count == 39 && vm.SyncIssue?.Hint.Contains("1 条历史投递") == true,
            "A partial page should offer to retry unreadable records");
        Wait(vm.LoadOlderPageAsync(vm.SyncIssue!.RetryIds));
        Check(vm.Timeline.Count == 40 && vm.SyncIssue is null, "Retry must fill the page and dismiss the issue");
        for (var i = 0; i < 4 && vm.ShowLoadOlder; i++) Wait(vm.LoadOlderAsync());
        Check(!vm.ShowLoadOlder, "Hide older history only after reaching the remote end");
        vm.ReloadFromDb();
        Check(!vm.ShowLoadOlder, "Local refresh must preserve the known remote end");
        Wait(vm.RefreshAsync());
        Check(vm.ShowLoadOlder, "Manual refresh must allow rescanning remote history");

        var draft = new string('a', Limits.MaxTextBytes + 1);
        vm.InputText = draft;
        Wait(vm.SendInputAsync());
        Check(vm.InputText == draft && !vm.Busy, "Failed send must preserve the draft and unlock input");
        vm.InputText = "accepted draft";
        Wait(vm.SendInputAsync());
        Check(vm.InputText.Length == 0 && h.Messages.Count() == 41, "Successful send must clear its submitted draft");
        vm.InputText = "first draft";
        void EditDraft() => vm.InputText = "next draft";
        h.Pump.WakeRequested += EditDraft;
        Wait(vm.SendInputAsync());
        h.Pump.WakeRequested -= EditDraft;
        Check(vm.InputText == "next draft", "Enqueue completion must not erase a newer draft");

        var earliest = now.AddDays(-1);
        h.Db.Write(tx =>
        {
            for (var i = 0; i < 220; i++)
            {
                var at = earliest.AddSeconds(-i);
                var id = Ulid.NewAt(at.ToUnixTimeMilliseconds());
                h.Messages.Insert(tx, new MessageRow(id, UlidClock.MonthOf(id), TestEnv.DeviceId, "Desktop",
                    at.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'"), "local history", Direction.In, JobDao.Now()));
            }
        });
        // Local history remains usable with no account configured and never opens settings.
        var localOnly = new MainViewModel(() => false);
        Check(localOnly.Timeline.Count == 200, "First local page must remain bounded");
        Wait(localOnly.LoadOlderAsync());
        Check(localOnly.Timeline.Count == 262, "Older local records must load without a network request");
        Console.WriteLine("Reliability UI checks passed: remote/local history, remote end, rejected/successful/newer drafts.");
        CheckComposerAndOfflineSettings();
        CheckPendingFilter();
    }

    private static void CheckPendingFilter()
    {
        using var h = new AppHarness();
        Services.Configure(h.Db, () => h.Options, h.Send, h.Sync, h.Maintenance, h.Delete, h.Download, h.Pump, h.Transfers);
        var vm = new MainViewModel(() => true) { Filter = TimelineFilter.Pending, InputText = "重发这条" };
        Wait(vm.SendInputAsync());
        var pending = vm.Timeline.Single();
        Check(!vm.HasUploadFailures && pending.StatusText == "排队中", "Pending must include queued items");
        h.Server.FailNext("PUT", 403, 1, "/MiniDrop/items/");
        Wait(h.Pump.DrainAsync(CancellationToken.None));
        vm.PollJobStates();
        Check(vm.HasUploadFailures && pending.ShowRetry && pending.HasError, "An upload failure must show the retry affordance");
        Wait(vm.RetryAsync(pending.Id));
        Wait(h.Pump.DrainAsync(CancellationToken.None));
        vm.PollJobStates();
        Check(!vm.HasUploadFailures && !vm.Timeline.Any(), "Successful retry must clear the pending tab and failure indicator");
        vm.ClearFilter();
        Check(vm.Timeline.Single().Id == pending.Id, "Published item must remain on the main timeline");
        h.Server.FailNext("PROPFIND", 401, 1);
        Wait(vm.RefreshAsync());
        Check(!vm.Busy && vm.SyncIssue is { NeedsSettings: true } auth && auth.Hint.Contains("应用密码") && vm.Timeline.Single().Id == pending.Id,
            "A failed sign-in must preserve the timeline and tell the user to check credentials");
        h.Server.FailNext("PROPFIND", 429, 1);
        Wait(vm.RefreshAsync());
        Check(!vm.Busy && vm.SyncIssue is { NeedsSettings: false } limit && limit.Hint.Contains("频繁"),
            "Rate limiting must offer a retry instead of a credentials prompt");
        Wait(vm.RefreshAsync());
        Check(vm.SyncIssue is null, "Successful refresh should remove the previous failure");
        Console.WriteLine("Pending filter passed queued, failed, retry and published states.");
    }

    private static void CheckComposerAndOfflineSettings()
    {
        using var h = new AppHarness();
        Services.Configure(h.Db, () => h.Options, h.Send, h.Sync, h.Maintenance, h.Delete, h.Download, h.Pump, h.Transfers);
        var vm = new MainViewModel(() => true);
        var source = h.MakeTempFile("附件.txt", [1, 2, 3]);
        vm.AddAttachments([source]);
        Check(h.Messages.Count() == 0, "Picking attachments must not send immediately");
        vm.InputText = new string('a', Limits.MaxTextBytes + 1);
        Wait(vm.SendInputAsync());
        Check(vm.Attachments.Count == 1 && vm.InputText.Length > 0 && !vm.SendBusy, "Rejected caption must preserve text and attachments");
        Check(vm.TextTooLong && !vm.SendCommand.CanExecute(null), "Excess text should show the conversion option");
        vm.InputText = "附件说明";
        vm.Busy = true; // A remote refresh is in progress; local enqueue must remain available.
        Check(vm.SendCommand.CanExecute(null), "Refreshing must not disable sending");
        Wait(vm.SendInputAsync());
        var message = h.Messages.TimelinePage(1, 0).Single();
        Check(message.Message.Text == "附件说明" && h.Files.GetByMessage(message.Message.Id).Single().SourcePath == source,
            "Text and attachments must belong to one queued message");
        Check(vm.Attachments.Count == 0 && vm.InputText == "" && vm.Busy, "Sending must clear its draft without clearing refresh state");
        vm.AddAttachments([source]);
        vm.RemoveAttachmentCommand.Execute(vm.Attachments[0]);
        Check(File.Exists(source) && vm.Attachments.Count == 0, "Removing an attachment must keep the original file");
        vm.AddAttachments([source]);
        Wait(vm.SendInputAsync());
        Check(h.Messages.Count() == 2 && vm.Attachments.Count == 0, "Attachment-only drafts must send");

        var settings = new AppSettings { RootUrl = "https://127.0.0.1:1/MiniDrop/", Account = "test" };
        AppSettings? saved = null;
        var settingsVm = new SettingsViewModel(() => settings, value => saved = value, () => "test-password");
        settingsVm.DownloadDir = h.Options.DownloadDir;
        settingsVm.RootUrl = settingsVm.RootUrl.TrimEnd('/');
        settingsVm.Theme = "Dark";
        settingsVm.SendWithCtrlEnter = true;
        settingsVm.MaxFileMb = "0";
        var invalid = settingsVm.SaveAsync("", new Window());
        Wait(invalid);
        Check(!invalid.Result.Ok && saved is null && settingsVm.ErrorPage == 1, "Invalid local settings must not save");
        settingsVm.MaxFileMb = "256";
        var save = settingsVm.SaveAsync("", new Window());
        Wait(save);
        Check(save.Result.Ok && saved?.DownloadDir == h.Options.DownloadDir && settingsVm.TestResult == "",
            "Changing only local settings must save without testing the offline connection");

        Check(saved is { Theme: "Dark", SendWithCtrlEnter: true, MaxFileBytes: 268435456 } && settingsVm.CanMaintain,
            "A missing trailing slash must not trigger dataset switching");
        settingsVm.RootUrl = "https://127.0.0.1:2/MiniDrop/";
        var changed = settingsVm.TestConnectionAsync("");
        Wait(changed);
        Check(changed.Result.Error == "请填写账号和应用密码" && !settingsVm.CanMaintain,
            "Saved password must not follow a different server or port");

        var fileId = Guid.NewGuid().ToString();
        var incomingId = Ulid.New();
        var content = new byte[] { 4, 5, 6 };
        h.Server.PutFile($"/MiniDrop/files/{fileId}", content);
        h.SeedRemoteMessage(UlidClock.MonthOf(incomingId), incomingId, "文件快捷操作",
            [new MessageJson.DraftFile(fileId, "资料.txt", content.Length, "text/plain", null)]);
        Wait(h.Sync.RefreshAsync(CancellationToken.None));
        var actions = new List<(string Path, string Action)>();
        var copied = new List<string[]>();
        var filesVm = new MainViewModel(() => true, (path, action) => actions.Add((path, action)),
            paths => copied.Add(paths.Cast<string>().ToArray()));
        filesVm.AddAttachments([source]);
        filesVm.InspectAttachmentCommand.Execute(filesVm.Attachments.Single());
        Check(actions.Single() == (source, "reveal") && filesVm.Attachments.Count == 1,
            "Examining a pending file should reveal its original without sending it");
        actions.Clear();
        var sent = filesVm.Timeline.Single(m => m.Id == message.Message.Id).Files.Single();
        Check(sent.IsLocal && sent.LocalPath == source, "Outgoing files must expose their actual path for drag-out");
        Wait(filesVm.RunFileActionAsync(sent, "open"));
        Check(actions.Single() == (source, "open") && h.Server.CountRequests("GET /MiniDrop/files/") == 0,
            "Local outgoing files should open directly without a download");
        actions.Clear();
        File.Move(source, source + ".moved");
        filesVm.ReloadFromDb();
        Check(sent.SourceUnavailable && sent.StateText == "原件已移走" && sent.ActionText == "查看原位置",
            "An unsent, missing source should offer its original location instead of a download");
        Wait(filesVm.RunFileActionAsync(sent, "open"));
        Check(actions.Single() == (Path.GetDirectoryName(source), "open"), "Locate a missing attachment in its original folder");
        actions.Clear();
        File.WriteAllText(source, "替换内容");
        Wait(filesVm.RunFileActionAsync(sent, "open"));
        Check(sent.StateText == "原件已修改" && actions.Single() == (source, "reveal")
            && h.Server.CountRequests("GET /MiniDrop/files/") == 0, "A changed pending attachment must not open or download");
        File.Move(source + ".moved", source, overwrite: true);
        filesVm.ReloadFromDb();
        Check(sent.CanUseFile && sent.ActionText == "打开" && !sent.HasFailed, "Restored sources should be usable again");
        actions.Clear();
        var fileVm = filesVm.Timeline.Single(m => m.Id == incomingId).Files.Single();
        Wait(filesVm.RunFileActionAsync(fileVm, "open"));
        Check(actions.Count == 1 && actions[0].Action == "open" && File.ReadAllBytes(actions[0].Path).SequenceEqual(content),
            "One click must download before opening the completed file");
        var requests = h.Server.CountRequests("GET /MiniDrop/files/");
        Wait(filesVm.RunFileActionAsync(fileVm, "copy"));
        Wait(filesVm.RunFileActionAsync(fileVm, "reveal"));
        Check(actions.Select(a => a.Action).SequenceEqual(new[] { "open", "copy", "reveal" })
            && h.Server.CountRequests("GET /MiniDrop/files/") == requests, "Cached quick actions must reuse the local file");
        var editedDownload = actions[0].Path;
        File.AppendAllText(editedDownload, "本地补充");
        filesVm.ReloadFromDb();
        Check(fileVm.ActionText == "取回原件" && !fileVm.IsLocal, "Edits should be visible before redownloading");
        Wait(filesVm.RunFileActionAsync(fileVm, "open"));
        Check(actions[^1].Path != editedDownload && File.ReadAllBytes(actions[^1].Path).SequenceEqual(content)
              && File.Exists(editedDownload) && filesVm.StatusText.Contains("保留本机修改"),
            "Opening an edited download must fetch a separate copy");
        File.Delete(actions[^1].Path);
        actions.RemoveAt(actions.Count - 1);
        h.Server.FailNext("GET", 503, 1, $"/MiniDrop/files/{fileId}");
        Wait(filesVm.RunFileActionAsync(fileVm, "open"));
        Check(!fileVm.IsLocal && fileVm.LocalPath is null, "A missing cache file must no longer be offered for dragging");
        Check(actions.Count == 3 && !fileVm.Busy, "A failed download must not open a file or leave the action locked");
        h.Server.FailNext("GET", 401, 1, $"/MiniDrop/files/{fileId}");
        Wait(filesVm.RunFileActionAsync(fileVm, "download"));
        Check(filesVm.SyncIssue is { NeedsSettings: true } && fileVm.HasFailed, "Download auth failures must link to settings");
        h.Server.FailNext("GET", 404, 1, $"/MiniDrop/files/{fileId}");
        Wait(filesVm.RunFileActionAsync(fileVm, "download"));
        Check(filesVm.SyncIssue?.ActionText == "刷新", "A missing remote attachment should offer a timeline refresh");
        Wait(filesVm.RunFileActionAsync(fileVm, "download"));
        Check(filesVm.SyncIssue is null && !fileVm.HasFailed && fileVm.IsLocal, "Retry must clear the download issue");

        var imageId = Guid.NewGuid().ToString();
        var imageMessageId = Ulid.New();
        using var pngStream = new MemoryStream();
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(BitmapSource.Create(1, 1, 96, 96, PixelFormats.Bgra32, null,
            new byte[] { 0, 100, 200, 255 }, 4)));
        encoder.Save(pngStream);
        var png = pngStream.ToArray();
        var localImage = h.MakeTempFile("预览.png", png);
        filesVm.AddAttachments([localImage]);
        filesVm.InspectAttachmentCommand.Execute(filesVm.Attachments.Last());
        Check(actions.Last() == (localImage, "open"), "Inspecting a draft image must preview it before sending");
        actions.RemoveAt(actions.Count - 1);
        h.Server.PutFile($"/MiniDrop/files/{imageId}", png);
        h.SeedRemoteMessage(UlidClock.MonthOf(imageMessageId), imageMessageId, "图片",
            [new MessageJson.DraftFile(imageId, "photo.png", png.Length, "image/png", null)]);
        Wait(h.Sync.RefreshAsync(CancellationToken.None));
        filesVm.ReloadFromDb();
        var imageVm = filesVm.Timeline.Single(m => m.Id == imageMessageId).Files.Single();
        Check(imageVm.ActionText == "下载图片", "Remote image must offer download");
        Directory.CreateDirectory(h.Options.DownloadDir);
        var partial = Path.Combine(h.Options.DownloadDir, imageId + ".part");
        File.WriteAllBytes(partial, png[..16]);
        imageVm.RefreshState(h.Files.Get(imageId)!);
        Check(imageVm.ActionText == "继续下载" && imageVm.StateText.Contains("已下载"),
            "A partial download must expose Resume and show retained progress");
        Wait(filesVm.RunFileActionAsync(imageVm, "open"));
        Check(actions.Count == 3 && h.Files.Get(imageId)!.State == FileStates.Cached,
            "Downloading an image must cache it without opening a viewer");
        Wait(Task.Delay(150));
        Check(imageVm.Thumbnail != null && imageVm.ActionText == "预览", "Downloaded image must show a thumbnail");
        var imageGets = h.Server.CountRequests("GET /MiniDrop/files/");
        Wait(filesVm.RunFileActionAsync(imageVm, "open"));
        Check(actions.Count == 4 && actions[^1].Action == "open" && h.Server.CountRequests("GET /MiniDrop/files/") == imageGets,
            "A second click must open the cached image without downloading again");
        var batchId = Ulid.New();
        var first = Guid.NewGuid().ToString();
        var second = Guid.NewGuid().ToString();
        h.Server.PutFile($"/MiniDrop/files/{first}", content);
        h.Server.PutFile($"/MiniDrop/files/{second}", content);
        h.SeedRemoteMessage(UlidClock.MonthOf(batchId), batchId, "批量下载", [
            new MessageJson.DraftFile(first, "一.txt", content.Length, "text/plain", null),
            new MessageJson.DraftFile(second, "二.txt", content.Length, "text/plain", null)]);
        Wait(h.Sync.RefreshAsync(CancellationToken.None));
        filesVm.ReloadFromDb();
        var batch = filesVm.Timeline.Single(m => m.Id == batchId);
        h.Server.FailNext("GET", 503, 1, $"/MiniDrop/files/{first}");
        Wait(filesVm.DownloadAllAsync(batch, copy: true));
        Check(batch.Files.Count(f => f.IsLocal) == 1 && !batch.BatchActive && filesVm.StatusText.Contains("1/2") && copied.Count == 0,
            "An incomplete batch must not replace the clipboard");
        Wait(filesVm.DownloadAllAsync(batch, copy: true));
        Check(copied.Single().SequenceEqual(batch.Files.Select(file => file.LocalPath)) && filesVm.StatusText.Contains("已复制 2 个文件"),
            "The clipboard must receive all files in attachment order");
        var exportedPath = Path.Combine(h.Options.DownloadDir, "单独保留.txt");
        Wait(filesVm.SaveCopyAsync(batch.Files[1], name => name == "二.txt" ? exportedPath : null));
        Check(File.ReadAllBytes(exportedPath).SequenceEqual(content) && exportedPath != h.Files.Get(second)!.CachePath &&
              filesVm.StatusText.Contains("已保存副本"), "Save As must use an independent destination and reuse downloaded bytes");
        Wait(filesVm.SaveCopyAsync(batch.Files[1], _ => null));
        Check(filesVm.StatusText.Contains("已取消"), "Cancelling the save picker must not start another action");
        Wait(filesVm.DownloadAllAsync(batch));
        Check(batch.Files.All(f => f.IsLocal) && !batch.BatchActive && actions.Count == 4
            && h.Server.CountRequests($"GET /MiniDrop/files/{second}") == 1,
            "Retrying a batch should reuse local attachments and never launch an app");
        foreach (var file in batch.Files) File.Delete(file.LocalPath!);
        h.Server.ResponseDelay = TimeSpan.FromSeconds(1);
        var downloading = filesVm.DownloadAllAsync(batch, copy: true);
        Check(batch.BatchActive && batch.BatchActionLabel == "取消批量下载", "Batch action must change while active");
        Wait(filesVm.DownloadAllAsync(batch));
        Wait(downloading);
        Check(!batch.BatchActive && !batch.Files.Any(f => f.Busy) && filesVm.StatusText.Contains("已取消") && copied.Count == 1
            && h.Server.CountRequests($"GET /MiniDrop/files/{second}") == 1,
            "Cancelling a batch must stop the current download and skip remaining files");
        h.Server.ResponseDelay = TimeSpan.Zero;
        var photo = filesVm.Timeline.Single(m => m.Id == imageMessageId);
        Wait(filesVm.DownloadSelectionAsync([photo, batch], copy: true));
        Check(copied.Count == 2 && copied.Last().SequenceEqual(photo.Files.Concat(batch.Files).Select(f => f.LocalPath)),
            "Multi-card copy must preserve card and attachment order");
        h.Sync.DeleteLocalMessage(batchId);
        Check(File.ReadAllBytes(exportedPath).SequenceEqual(content), "Removing a message must not remove an exported copy");
        Wait(h.Pump.DrainAsync(CancellationToken.None));
        filesVm.PollJobStates();
        Check(h.Files.Get(sent.FileId)?.State == FileStates.Uploaded && sent.GetLocalPath() == source,
            "An unchanged original must remain available after publishing");
        File.WriteAllBytes(source, [7, 8, 9]);
        File.SetLastWriteTimeUtc(source, DateTime.UtcNow.AddMinutes(-1));
        Check(sent.GetLocalPath() is null, "Drag and gallery must not pick up an edited original");
        Wait(filesVm.RunFileActionAsync(sent, "open"));
        Wait(filesVm.RunFileActionAsync(sent, "copy"));
        Check(sent.LocalPath is { } restored && restored != source && File.ReadAllBytes(restored).SequenceEqual(new byte[] { 1, 2, 3 })
            && actions[^2] == (restored, "open") && actions[^1] == (restored, "copy")
            && File.ReadAllBytes(source).SequenceEqual(new byte[] { 7, 8, 9 })
            && h.Server.CountRequests($"GET /MiniDrop/files/{sent.FileId}") == 1,
            "Opening a modified original should fetch the sent version once and leave the edits untouched");
        Console.WriteLine("Workflow checks passed, including thumbnail, open, batch retry, cancellation and sent file versions.");
    }

    internal static void Wait(Task task)
    {
        if (!task.IsCompleted)
        {
            var frame = new DispatcherFrame();
            var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(10) };
            timer.Tick += (_, _) => { if (task.IsCompleted) frame.Continue = false; };
            timer.Start();
            try { Dispatcher.PushFrame(frame); }
            finally { timer.Stop(); }
        }
        task.GetAwaiter().GetResult();
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }
}
