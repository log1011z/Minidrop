using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.WebDav;

namespace MiniDrop.Application;

public sealed record MaintainOutcome(int Processed, bool ScanError, int Failed);

/// <summary>
/// 远端维护（§12）：无后台定时器；设置页手动触发，或刷新完成后 > 7 天受限执行。
/// 只扫 90 天边界相关及更老月份；单次最多 100 条；与刷新互斥（复用 SyncMutex）。
/// </summary>
public sealed class MaintenanceService(
    Database db,
    Func<WebDavClient> dav,
    Func<AppOptions> options,
    SyncMutex mutex,
    SyncCoordinator coordinator,
    IDiagLog log)
{
    private const int MaxProcessPerRun = 100;
    private const int MonthsPerRun = 12; // 从 90 天边界月份向深回溯的月数上限（§12.3 "及更老"）

    private readonly MetaDao _meta = new(db);

    /// <summary>刷新完成后的受限维护（已在刷新互斥作用域内调用，不再取锁）。</summary>
    public async Task MaybeRunAfterRefreshAsync(CancellationToken ct)
    {
        var last = _meta.Get(MetaDao.LastRemoteMaintenanceAt);
        if (last is not null &&
            DateTimeOffset.TryParse(last, System.Globalization.CultureInfo.InvariantCulture,
                System.Globalization.DateTimeStyles.AssumeUniversal, out var t) &&
            DateTimeOffset.UtcNow - t < TimeSpan.FromDays(7))
        {
            return;
        }
        await RunCoreAsync(ct).ConfigureAwait(false);
    }

    /// <summary>设置页手动触发（与刷新互斥）。</summary>
    public Task<MaintainOutcome> MaintainAsync(CancellationToken ct) =>
        mutex.RunAsync("maintenance", async ct => await RunCoreAsync(ct).ConfigureAwait(false), ct);

    /// <summary>核心算法：调用方必须已持有互斥锁。</summary>
    private async Task<MaintainOutcome> RunCoreAsync(CancellationToken ct)
    {
        var now = DateTimeOffset.UtcNow;
        var cutoffMonth = UlidClock.ExpiryMonth(now);
        var budget = MaxProcessPerRun;
        var processed = 0;
        var scanError = false;
        var failed = 0;
        using var client = dav();

        var month = cutoffMonth;
        for (var i = 0; i < MonthsPerRun && budget > 0; i++)
        {
            MonthScan scan;
            try
            {
                scan = await coordinator.ScanMonthAsync(month, ct).ConfigureAwait(false);
            }
            catch (SyncException e)
            {
                log.Warn("maintain", $"scan failed month={month} code={e.ErrorCode}");
                scanError = true;
                break;
            }

            var tombIds = scan.TombstoneIds;

            // 1) R∩T 收敛
            foreach (var item in scan.Items.Where(x => tombIds.Contains(x.Id)))
            {
                if (budget <= 0) break;
                ct.ThrowIfCancellationRequested();
                if (await coordinator.ConvergeAsync(month, item.Id, ct).ConfigureAwait(false))
                    processed++;
                else failed++;
                budget--;
            }

            // 2) R−T 且 ULID 已过期：GET item → 删文件 → 删 item；损坏 JSON 只删 item（可能孤儿）
            foreach (var item in scan.Items.Where(x => !tombIds.Contains(x.Id) && UlidClock.IsExpired(x.Id, now)))
            {
                if (budget <= 0) break;
                ct.ThrowIfCancellationRequested();
                budget--;
                var itemPath = RemotePaths.MessagePath(month, item.Id);
                var (res, content) = await client.GetBytesAsync(itemPath, Limits.MaxJsonBytes).ConfigureAwait(false);
                if (res.Status == DavStatus.NotFound) continue;
                if (!res.Ok || content is null)
                {
                    failed++;
                    continue;
                }

                var parsed = MessageJson.Parse(content, item.Id, options().MaxFileBytes);
                if (parsed.Ok && parsed.Message is not null)
                {
                    var allDeleted = true;
                    foreach (var f in parsed.Message.Files)
                    foreach (var path in RemotePaths.FileParts(f.Id, f.Size, f.ChunkSize))
                    {
                        var del = await client.DeleteAsync(path).ConfigureAwait(false);
                        if (!del.Ok) allDeleted = false;
                    }
                    if (!allDeleted)
                    {
                        failed++;
                        continue;
                    }
                }
                else log.Warn("maintain", "possible orphan file (corrupt item json)");

                if ((await client.DeleteAsync(itemPath).ConfigureAwait(false)).Ok) processed++;
                else failed++;
            }

            // 3) 孤儿墓碑（R 中无对应 item）：item 不存在才可删
            foreach (var t in scan.Tombstones.Where(x => UlidClock.IsExpired(x.Id, now) && !scan.Items.Any(it => it.Id == x.Id)))
            {
                if (budget <= 0) break;
                ct.ThrowIfCancellationRequested();
                budget--;
                var (res, _) = await client.GetBytesAsync(RemotePaths.MessagePath(month, t.Id), Limits.MaxJsonBytes).ConfigureAwait(false);
                if (res.Status == DavStatus.NotFound)
                {
                    var del = await client.DeleteAsync(RemotePaths.TombstonePath(month, t.Id)).ConfigureAwait(false);
                    if (del.Ok) processed++;
                    else failed++;
                }
                else if (!res.Ok) failed++;
            }

            month = UlidClock.PreviousMonth(month);
        }

        if (!scanError && failed == 0)
            _meta.Set(MetaDao.LastRemoteMaintenanceAt, JobDao.FormatUtc(now));
        return new MaintainOutcome(processed, scanError, failed);
    }
}

/// <summary>删除整条消息（§7.1）：墓碑 commit → 本地删 → 文件 → 最后 item。</summary>
public sealed class DeleteService(
    Database db,
    Func<WebDavClient> dav,
    Func<AppOptions> options,
    SyncCoordinator coordinator,
    TransferRegistry transfers,
    IDiagLog log)
{
    private readonly MessageDao _messages = new(db);
    private readonly FileDao _files = new(db);
    private readonly JobDao _jobs = new(db);

    public sealed record DeleteResult(bool Ok, string? ErrorText);

    public async Task<DeleteResult> DeleteAsync(string messageId, CancellationToken ct, bool localOnly = false)
    {
        var msg = _messages.Get(messageId);
        if (msg is null)
            return new DeleteResult(true, null);

        var opt = options();

        // 1) 取消该消息正在进行的上传/下载
        transfers.CancelMessage(messageId);
        foreach (var f in _files.GetByMessage(messageId))
            transfers.CancelDownload(f.FileId);

        // 2) 未发布的消息（上传失败/等待中/上传中）：远端没有消息对象，无需墓碑，本地删除即可。
        //    半截文件对象按设计 §3.5 接受为孤儿。
        var job = _jobs.Get(messageId);
        if (job is not null)
        {
            if (job.State == JobState.Uploading)
            {
                // 等待泵释放 claim（最多 2 秒）
                for (var i = 0; i < 20; i++)
                {
                    ct.ThrowIfCancellationRequested();
                    var current = _jobs.Get(messageId);
                    if (current is null || current.State != JobState.Uploading)
                        break;
                    await Task.Delay(100, ct).ConfigureAwait(false);
                }
            }
            if (!_messages.DeleteUnpublished(messageId))
                return new DeleteResult(false, "投递状态已改变，请重新确认删除");
            log.Info("delete", "deleted unpublished message locally");
            return new DeleteResult(true, null);
        }

        if (localOnly) return new DeleteResult(false, "投递状态已改变，请重新确认删除");

        // 3) PUT 墓碑 = 删除 commit（墓碑月份目录惰性创建）
        using var client = dav();
        var mkTomb = await client.EnsureDirectoryAsync(RemotePaths.TombstonesMonthDir(msg.RemoteMonth)).ConfigureAwait(false);
        if (!mkTomb.Ok)
        {
            log.Warn("delete", $"tombstone dir failed status={mkTomb.Status}");
            return new DeleteResult(false, "删除失败，请检查网络");
        }
        var tombstone = MessageJson.SerializeTombstone(
            msg.Id, DateTimeOffset.UtcNow, opt.DeviceId.ToString("D"));
        var put = await client.PutAsync(RemotePaths.TombstonePath(msg.RemoteMonth, msg.Id),
            tombstone, "application/json").ConfigureAwait(false);
        if (!put.Ok)
        {
            log.Warn("delete", $"tombstone failed status={put.Status}");
            return new DeleteResult(false, "删除失败，请检查网络");
        }

        var fileRows = _files.GetByMessage(messageId);
        coordinator.DeleteLocalMessage(messageId);

        // 4) DELETE 文件（404 视为成功）
        var allFilesOk = true;
        foreach (var f in fileRows)
        foreach (var path in RemotePaths.FileParts(f.FileId, f.Size, f.ChunkSize))
        {
            ct.ThrowIfCancellationRequested();
            var del = await client.DeleteAsync(path).ConfigureAwait(false);
            if (!del.Ok)
                allFilesOk = false;
        }

        // 5) 全部文件成功（或 404）后最后 DELETE item；失败留给下次扫描收敛
        if (allFilesOk)
            await client.DeleteAsync(RemotePaths.MessagePath(msg.RemoteMonth, msg.Id)).ConfigureAwait(false);

        log.Info("delete", "deleted message");
        return new DeleteResult(true, null);
    }
}

/// <summary>文件下载与打开（§8）：用户动作触发；.part + SHA-256 校验 + 原子改名。</summary>
public sealed class DownloadService(
    Database db,
    Func<WebDavClient> dav,
    Func<AppOptions> options,
    TransferRegistry transfers,
    IDiagLog log)
{
    private readonly FileDao _files = new(db);

    public enum DownloadStep { AlreadyCached, Completed, Failed }

    public readonly record struct DownloadResult(DownloadStep Step, string? ErrorText)
    {
        public DavStatus? RemoteStatus { get; init; }
        internal string? SavedPath { get; init; }
        internal long ModifiedAt { get; init; }
    }

    public async Task<DownloadResult> DownloadAsync(string fileId, CancellationToken ct, IProgress<long>? progress = null)
    {
        var file = _files.Get(fileId);
        if (file is null) return new(DownloadStep.Failed, "文件不存在");
        if (HasCachedCopy(file)) return new(DownloadStep.AlreadyCached, null);

        transfers.CancelDownload(fileId);
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, transfers.RegisterDownload(fileId));
        try
        {
            _files.SetState(fileId, FileStates.Downloading);
            var result = await FetchCopyAsync(file, linked.Token, progress).ConfigureAwait(false);
            if (result.SavedPath is { } path)
            {
                _files.SetCached(fileId, path, result.ModifiedAt);
                log.Info("download", "cached");
            }
            else
                _files.SetState(fileId, result.ErrorText is null ? FileStates.Remote : FileStates.Failed);
            return result;
        }
        finally
        {
            transfers.CompleteDownload(fileId);
        }
    }

    // 恢复必须取回当时投递的内容。原件和下载件都可能已被用户编辑。
    public async Task<SendResult> RestoreVersionAsync(string fileId, SendService send, CancellationToken ct,
        IProgress<long>? progress = null)
    {
        var file = _files.Get(fileId);
        if (file is null) return SendResult.Fail("文件已删除或过期");
        if (file.Size > options().MaxFileBytes) return SendResult.Fail("文件超过当前单文件上限");
        var copy = await FetchCopyAsync(file, ct, progress).ConfigureAwait(false);
        if (copy.SavedPath is not { } path) return SendResult.Fail(copy.ErrorText ?? "已取消恢复");
        return await send.EnqueueFilesAsync([path], $"从 v{file.VersionNumber} 恢复", fileId, keepName: true)
            .ConfigureAwait(false);
    }

    private async Task<DownloadResult> FetchCopyAsync(FileRow file, CancellationToken ct, IProgress<long>? progress)
    {
        var dir = options().DownloadDir;
        if (string.IsNullOrEmpty(dir))
            return new(DownloadStep.Failed, "未设置下载目录");

        var partPath = Path.Combine(dir, file.FileId + ".part");
        try
        {
            ct.ThrowIfCancellationRequested();
            Directory.CreateDirectory(dir);
            await using var part = new FileStream(partPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.Read);
            if (part.Length > file.Size) part.SetLength(0);
            part.Position = part.Length;
            if (part.Position > 0) progress?.Report(part.Position);
            using var client = dav();
            while (part.Position < file.Size || file.Size == 0)
            {
                var start = file.ChunkSize == 0 ? 0 : part.Position / file.ChunkSize * file.ChunkSize;
                var length = file.ChunkSize == 0 ? file.Size : Math.Min(file.ChunkSize, file.Size - start);
                var remotePath = RemotePaths.PartPath(file.FileId, start, file.ChunkSize);
                var result = await client.GetStreamAsync(remotePath, part, length, progress, ct, start).ConfigureAwait(false);
                if (!result.Ok)
                {
                    if (result.Status == DavStatus.ProtocolError || result.HttpStatusCode == 416)
                        part.SetLength(start);
                    part.Close();
                    RemoveEmptyPart(partPath);
                    var reason = result.Status switch
                    {
                        DavStatus.AuthError => "账号或应用密码不可用",
                        DavStatus.NotFound => "云端找不到附件，请刷新投递箱",
                        DavStatus.RateLimited => "下载请求过于频繁，请稍后再试",
                        DavStatus.QuotaError => "账户空间或流量不足",
                        DavStatus.ServerError => "服务器暂时不可用，请稍后重试",
                        DavStatus.NetworkError => "下载中断，重试可继续下载",
                        _ => "下载失败，请重试",
                    };
                    return new(DownloadStep.Failed, reason) { RemoteStatus = result.Status };
                }
                if (file.Size == 0) break;
            }
            await part.FlushAsync(ct).ConfigureAwait(false);
            part.Close();

            // 校验 size 与 sha256
            var fi = new FileInfo(partPath);
            if (fi.Length != file.Size)
            {
                Cleanup(partPath);
                return new(DownloadStep.Failed, "文件校验失败，请重试");
            }
            if (file.Sha256 is not null)
            {
                var actual = Convert.ToHexString(await ComputeShaAsync(partPath, ct).ConfigureAwait(false)).ToLowerInvariant();
                if (actual != file.Sha256)
                {
                    Cleanup(partPath);
                    return new(DownloadStep.Failed, "文件校验失败，请重试");
                }
            }

            ct.ThrowIfCancellationRequested();
            var finalPath = MovePartToUniquePath(partPath, dir, file.Name);
            return new(DownloadStep.Completed, null) { SavedPath = finalPath, ModifiedAt = fi.LastWriteTimeUtc.Ticks };
        }
        catch (OperationCanceledException)
        {
            RemoveEmptyPart(partPath);
            return new(DownloadStep.Failed, null);
        }
        catch (Exception)
        {
            RemoveEmptyPart(partPath);
            return new(DownloadStep.Failed, "下载失败，请重试");
        }
    }

    public static bool HasCachedCopy(FileRow file)
    {
        if (file.State != FileStates.Cached || file.CachePath is null) return false;
        var info = new FileInfo(file.CachePath);
        return info.Exists && info.Length == file.Size &&
            (file.CacheModifiedAt is null || info.LastWriteTimeUtc.Ticks == file.CacheModifiedAt);
    }

    // 编辑过的下载件和旧版未记录修改时间的文件保留在本机。
    internal static void RemoveUnchangedCopy(FileRow file, string downloadDir)
    {
        if (!string.IsNullOrEmpty(downloadDir)) Cleanup(Path.Combine(downloadDir, file.FileId + ".part"));
        if (file.CacheModifiedAt is null) return;
        try { if (HasCachedCopy(file)) File.Delete(file.CachePath!); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    /// <summary>下载件移走或修改后，允许重新下载原件。</summary>
    public bool EnsureCacheConsistency(FileRow file)
    {
        if (file.State == FileStates.Cached && !HasCachedCopy(file))
        {
            _files.SetState(file.FileId, FileStates.Remote);
            return true;
        }
        return false;
    }

    /// <summary>尽量保留原始文件名，同时处理 Windows 非法字符、保留设备名和长度限制。</summary>
    public static string BuildCacheName(string displayName)
    {
        var invalid = Path.GetInvalidFileNameChars();
        var safe = new string(displayName.Select(c => invalid.Contains(c) || char.IsControl(c) ? '_' : c).ToArray())
            .TrimEnd(' ', '.');
        if (string.IsNullOrWhiteSpace(safe) || safe is "." or "..")
            safe = "file";

        var deviceName = safe.Split('.', 2)[0];
        if (ReservedDeviceNames.Contains(deviceName))
            safe = "_" + safe;

        const int maxNameChars = 180;
        if (safe.Length > maxNameChars)
        {
            var ext = Path.GetExtension(safe);
            if (ext.Length is > 0 and < maxNameChars)
            {
                var stemLength = maxNameChars - ext.Length;
                safe = safe[..stemLength].TrimEnd(' ', '.') + ext;
            }
            else
            {
                safe = safe[..maxNameChars].TrimEnd(' ', '.');
            }
        }
        return safe.Length == 0 ? "file" : safe;
    }

    public static string MovePartToUniquePath(string partPath, string dir, string displayName)
    {
        var safeName = BuildCacheName(displayName);
        for (var index = 0; index < 10_000; index++)
        {
            var candidateName = index == 0 ? safeName : AddCollisionSuffix(safeName, index);
            var candidatePath = Path.Combine(dir, candidateName);
            try
            {
                // File.Move 是原子的；若并发下载抢到同名，捕获冲突后尝试下一个序号。
                File.Move(partPath, candidatePath, overwrite: false);
                return candidatePath;
            }
            catch (IOException) when (File.Exists(candidatePath))
            {
                // 保留已有文件，继续尝试 "name (n).ext"。
            }
        }
        throw new IOException("无法为下载文件分配唯一名称");
    }

    private static string AddCollisionSuffix(string safeName, int index)
    {
        const int maxNameChars = 180;
        var ext = Path.GetExtension(safeName);
        var stem = safeName[..^ext.Length];
        var suffix = $" ({index})";
        var maxStemLength = Math.Max(1, maxNameChars - ext.Length - suffix.Length);
        if (stem.Length > maxStemLength)
            stem = stem[..maxStemLength].TrimEnd(' ', '.');
        return stem + suffix + ext;
    }

    private static readonly HashSet<string> ReservedDeviceNames = new(StringComparer.OrdinalIgnoreCase)
    {
        "CON", "PRN", "AUX", "NUL", "CLOCK$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    };

    private static void RemoveEmptyPart(string path)
    {
        try { if (new FileInfo(path) is { Exists: true, Length: 0 }) File.Delete(path); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    private static void Cleanup(string partPath)
    {
        try { if (File.Exists(partPath)) File.Delete(partPath); } catch { }
    }

    private static async Task<byte[]> ComputeShaAsync(string path, CancellationToken ct)
    {
        await using var fs = File.OpenRead(path);
        return await System.Security.Cryptography.SHA256.HashDataAsync(fs, ct).ConfigureAwait(false);
    }
}

/// <summary>启动恢复与本地清理（§4.3 末、§12.1）：零网络。</summary>
public sealed class StartupRecovery(Database db, Func<AppOptions> options)
{
    private readonly JobDao _jobs = new(db);
    private readonly FileDao _files = new(db);
    private readonly MessageDao _messages = new(db);

    /// <summary>uploading → queued；文件 uploading → pending。</summary>
    public int Recover()
    {
        var n = _jobs.RecoverUploading();
        _files.RecoverTransfers();
        return n;
    }

    /// <summary>本地清理：90 天生命周期（按 ULID 时间戳）、孤儿 .part（48h）。</summary>
    public int LocalCleanup(DateTimeOffset now)
    {
        var removed = 0;
        var cutoffMonth = UlidClock.ExpiryMonth(now);

        foreach (var id in _messages.IdsInMonthsUpTo(cutoffMonth))
        {
            if (UlidClock.IsExpired(id, now) && _jobs.Get(id) is null)
            {
                var files = _files.GetByMessage(id);
                db.Write(tx => _messages.DeleteCascade(tx, id));
                foreach (var f in files) DownloadService.RemoveUnchangedCopy(f, options().DownloadDir);
                removed++;
            }
        }

        var dir = options().DownloadDir;
        if (!string.IsNullOrEmpty(dir) && Directory.Exists(dir))
        {
            foreach (var part in Directory.EnumerateFiles(dir, "*.part"))
            {
                try
                {
                    if (Guid.TryParseExact(Path.GetFileNameWithoutExtension(part), "D", out _) &&
                        File.GetLastWriteTimeUtc(part) < now.UtcDateTime - TimeSpan.FromHours(48))
                        File.Delete(part);
                }
                catch { }
            }
        }
        return removed;
    }

}
