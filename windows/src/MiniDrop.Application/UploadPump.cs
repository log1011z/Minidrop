using System.Security.Cryptography;
using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.WebDav;

namespace MiniDrop.Application;

/// <summary>
/// 上传泵（§5.2–5.4）：同一进程最多一个；SQLite 是唯一队列真相源。
/// 顺序：claim → ensure 月份目录 → 逐文件上传（跳过 uploaded）→ 结构化行序列化 JSON → PUT 消息 JSON → 删除 job。
/// </summary>
public sealed class UploadPump(
    Database db,
    Func<WebDavClient> dav,
    TransferRegistry transfers,
    IDiagLog log) : IUploadTrigger
{
    private readonly SemaphoreSlim _single = new(1, 1);
    private readonly SemaphoreSlim _signal = new(0, 1);
    private readonly MetaDao _meta = new(db);
    private readonly MessageDao _messages = new(db);
    private readonly FileDao _files = new(db);
    private readonly JobDao _jobs = new(db);

    /// <summary>切换数据集时暂停领取任务，已有上传时由设置页提示用户稍后再试。</summary>
    public bool TrySwitchDataset(Action change)
    {
        if (!_single.Wait(0)) return false;
        try
        {
            change();
            return true;
        }
        finally { _single.Release(); }
    }

    public void Wake()
    {
        // 信号已挂起时无需再唤醒（合并语义）；满计数时 Release 会抛异常，必须吞掉
        try { _signal.Release(); }
        catch (SemaphoreFullException) { }
        WakeRequested?.Invoke();
    }

    /// <summary>UI/宿主可挂接该事件做进度刷新等副作用。</summary>
    public event Action? WakeRequested;
    public event Action? UploadFailed;
    public event Action? VersionPublished;

    /// <summary>启动宿主后台循环：唯一消费者。等待 Wake 信号或最近 retry_wait 到期，二者任一触发即消费队列。</summary>
    public void StartBackgroundLoop(CancellationToken ct)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                await DrainAsync(ct).ConfigureAwait(false);
                while (!ct.IsCancellationRequested)
                {
                    // 等待：Wake 信号，或最早 retry_wait 任务到期（§4.3 到期自动重排）
                    var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                    // drain 返回后刚到期的任务也要立即唤醒，不能只查未来时间。
                    var due = _jobs.NextRetryWaitAt(0);
                    var wait = due is { } d
                        ? TimeSpan.FromMilliseconds(Math.Clamp(d - now, 0, int.MaxValue))
                        : Timeout.InfiniteTimeSpan;
                    try
                    {
                        await _signal.WaitAsync(wait, ct).ConfigureAwait(false);
                    }
                    catch (SemaphoreFullException) { }

                    try
                    {
                        await DrainAsync(ct).ConfigureAwait(false);
                    }
                    catch (OperationCanceledException) { throw; }
                    catch (Exception e)
                    {
                        // 单轮失败不终结循环：下一轮继续消费
                        log.Error("pump", $"drain failed: {e.GetType().Name}");
                    }
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception e)
            {
                log.Error("pump", $"background loop crashed: {e.GetType().Name}");
            }
        }, ct);
    }

    /// <summary>消费所有有执行资格的 job；测试与后台循环共用。返回处理的任务数。</summary>
    public async Task<int> DrainAsync(CancellationToken ct)
    {
        var processed = 0;
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            await _single.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                var job = _jobs.ClaimNext(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                if (job is null)
                    return processed;
                processed++;
                await ProcessClaimedAsync(job.MessageId, ct).ConfigureAwait(false);
            }
            finally
            {
                _single.Release();
            }
        }
    }

    // ---------- 单个任务 ----------

    private async Task ProcessClaimedAsync(string messageId, CancellationToken ct)
    {
        var msg = _messages.Get(messageId);
        if (msg is null)
        {
            _jobs.Delete(messageId);
            return;
        }
        var files = _files.GetByMessage(messageId);
        var job = _jobs.Get(messageId);
        if (job is null)
            return;

        var regCt = transfers.RegisterUpload(messageId);
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, regCt);
        try
        {
            await UploadJobAsync(msg, files, job, linked.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (regCt.IsCancellationRequested)
        {
            // 删除正在等待上传停止，不能在下一轮循环中重新领取这条任务。
            _files.SetStateBulk(null!, messageId, FileStates.Uploading, FileStates.Pending);
            _jobs.SetState(messageId, JobState.Failed, job.Attempts, null, errorMessage: "上传已取消");
        }
        catch (OperationCanceledException)
        {
            // 应用停止：保持 uploading 交给启动恢复，或直接复位为 queued
            _files.SetStateBulk(null!, messageId, FileStates.Uploading, FileStates.Pending);
            _jobs.SetState(messageId, JobState.Queued, job.Attempts, null);
        }
        catch (Exception e)
        {
            log.Error("pump", $"unexpected {e.GetType().Name}");
            FailJob(job, ErrorCodes.Protocol, "内部错误", null);
        }
        finally
        {
            transfers.CompleteUpload(messageId);
        }
    }

    private async Task UploadJobAsync(MessageRow msg, IReadOnlyList<FileRow> files, JobRow job, CancellationToken ct)
    {
        using var client = dav();

        // ensure 月份目录（惰性 MKCOL；已存在/已创建都放行）
        var mk = await client.EnsureDirectoryAsync(RemotePaths.ItemsMonthDir(msg.RemoteMonth)).ConfigureAwait(false);
        if (!mk.Ok)
        {
            if (ClassifyTransient(mk, out var code0, out var after0, out var detail0))
                ToRetryWait(job, code0!, after0, detail0);
            else
                FailJob(job, code0!, "月份目录创建失败", null);
            return;
        }

        FileInfo? CheckSource(FileRow file)
        {
            if (file.SourcePath is null || !File.Exists(file.SourcePath))
            {
                FailJob(job, ErrorCodes.SourceMissing, $"找不到「{file.Name}」，请还原到原位置后重试", null);
                return null;
            }
            var fi = new FileInfo(file.SourcePath);
            if (fi.Length != file.Size || new DateTimeOffset(fi.LastWriteTimeUtc).ToUnixTimeMilliseconds() != file.SourceModifiedAt)
            {
                FailJob(job, ErrorCodes.SourceChanged, $"「{file.Name}」已修改，请还原原件或重新投递", null);
                return null;
            }
            return fi;
        }

        // 只以收到成功响应的块为准，传输中的界面进度不作为断点。
        long completed = files.Sum(f => f.State == FileStates.Uploaded ? f.Size : f.UploadedBytes);
        _jobs.SetProgress(job.MessageId, completed);
        foreach (var file in files)
        {
            ct.ThrowIfCancellationRequested();
            if (file.State == FileStates.Uploaded)
                continue;

            var fi = CheckSource(file);
            if (fi is null) return;

            _files.SetState(file.FileId, FileStates.Uploading);
            await using var stream = fi.Open(FileMode.Open, FileAccess.Read, FileShare.Read);
            using var hashing = new HashingReadStream(stream, null);
            var offset = file.UploadedBytes;
            if (offset > 0)
            {
                // 补算本地已传前缀，保持整文件 SHA-256，不再向云端发送这部分。
                var buffer = new byte[64 * 1024];
                while (hashing.Position < offset)
                    await hashing.ReadExactlyAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, offset - hashing.Position)), ct)
                        .ConfigureAwait(false);
            }

            do
            {
                var length = file.ChunkSize == 0 ? file.Size : Math.Min(file.ChunkSize, file.Size - offset);
                var path = RemotePaths.PartPath(file.FileId, offset, file.ChunkSize);
                var put = await client.PutAsync(path, hashing, length, "application/octet-stream",
                    new ProgressThrottle(job.MessageId, completed, _jobs), ct).ConfigureAwait(false);
                if (!put.Ok)
                {
                    _files.SetState(file.FileId, FileStates.Pending);
                    _jobs.SetProgress(job.MessageId, completed);
                    if (ClassifyTransient(put, out var code, out var retryAfter, out var putDetail))
                        ToRetryWait(job, code!, retryAfter, putDetail);
                    else
                        FailJob(job, code!, Describe(put), null);
                    return;
                }
                offset += length;
                completed += length;
                if (offset < file.Size) _files.SaveCheckpoint(file.FileId, offset);
                else _files.SetUploaded(file.FileId, Convert.ToHexStringLower(hashing.FlushHash()));
                _jobs.SetProgress(job.MessageId, completed);
            } while (offset < file.Size);
        }

        // 发布前再核对源文件（前后核对，Windows）
        foreach (var file in files)
            if (CheckSource(file) is null) return;

        // 结构化行 → JSON → PUT（commit）
        var draft = new MessageJson.Draft(
            msg.Id,
            msg.DeviceId,
            msg.DeviceName,
            DateTimeOffset.Parse(msg.CreatedAt, System.Globalization.CultureInfo.InvariantCulture, System.Globalization.DateTimeStyles.AssumeUniversal | System.Globalization.DateTimeStyles.AdjustToUniversal),
            msg.Text,
            _files.GetByMessage(msg.Id).Select(f => new MessageJson.DraftFile(
                f.FileId, f.Name, f.Size, f.Mime, f.Sha256, f.VersionRoot, f.VersionNumber, f.ChunkSize)).ToList());
        var json = MessageJson.Serialize(draft);

        var putJson = await client.PutAsync(RemotePaths.MessagePath(msg.RemoteMonth, msg.Id), json, "application/json").ConfigureAwait(false);
        if (putJson.Ok)
        {
            _jobs.Delete(job.MessageId);
            if (files.Any(f => f.VersionRoot is not null)) VersionPublished?.Invoke();
            log.Info("pump", "published message");
            return;
        }

        if (ClassifyTransient(putJson, out var code2, out var retryAfter2, out var jsonDetail))
        {
            ToRetryWait(job, code2!, retryAfter2, jsonDetail);
            return;
        }
        FailJob(job, code2!, Describe(putJson), null);
    }

    // ---------- 状态转换 ----------

    private static bool ClassifyTransient(DavResult result, out string? errorCode, out TimeSpan? retryAfter, out string? detail)
    {
        errorCode = null;
        retryAfter = null;
        detail = result.Detail;
        switch (result.Status)
        {
            case DavStatus.NetworkError:
                errorCode = ErrorCodes.Network;
                retryAfter = null;
                return true;
            case DavStatus.RateLimited:
                errorCode = ErrorCodes.RateLimit;
                retryAfter = result.RetryAfter;
                return true;
            case DavStatus.ServerError:
                errorCode = ErrorCodes.Server;
                return true;
            case DavStatus.QuotaError:
                errorCode = ErrorCodes.Quota;
                return false;
            case DavStatus.AuthError:
                errorCode = ErrorCodes.Auth;
                return false;
            default:
                errorCode = ErrorCodes.Protocol;
                return false;
        }
    }

    private void ToRetryWait(JobRow job, string code, TimeSpan? retryAfter, string? detail = null)
    {
        var attempts = job.Attempts + 1;
        if (attempts >= ErrorCodes.MaxTransientAttempts)
        {
            FailJob(job, code, "连续失败达到上限", null);
            return;
        }
        var local = ErrorCodes.Backoff[Math.Min(attempts - 1, ErrorCodes.Backoff.Length - 1)];
        var delay = retryAfter is { } ra && ra > local ? ra : local;
        var next = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() + (long)delay.TotalMilliseconds;
        _jobs.SetState(job.MessageId, JobState.RetryWait, attempts, next, errorCode: code, errorMessage: detail);
        log.Warn("pump", $"retry_wait code={code} attempts={attempts} detail={detail}");
    }

    private void FailJob(JobRow job, string code, string detail, TimeSpan? _)
    {
        _jobs.SetState(job.MessageId, JobState.Failed, job.Attempts + 1, null, errorCode: code, errorMessage: detail);
        log.Error("pump", $"failed code={code}");
        UploadFailed?.Invoke();
    }

    private static string Describe(DavResult r) => r.Status switch
    {
        DavStatus.AuthError => "账号或应用密码不可用",
        DavStatus.QuotaError => "账户空间或流量不足",
        _ => "上传失败，请稍后重试",
    };
}

// ---------- 流工具 ----------

/// <summary>读取源文件时同时计算 SHA-256 并回报进度（避免二次读盘）。</summary>
public sealed class HashingReadStream : Stream
{
    private readonly Stream _inner;
    private readonly IncrementalHash _hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
    private readonly IProgress<long>? _progress;
    private long _position;

    public HashingReadStream(Stream inner, IProgress<long>? progress)
    {
        _inner = inner;
        _progress = progress;
    }

    public byte[] FlushHash() => _hash.GetHashAndReset();

    public override int Read(byte[] buffer, int offset, int count)
    {
        var n = _inner.Read(buffer, offset, count);
        if (n > 0)
        {
            _hash.AppendData(buffer, offset, n);
            _position += n;
            _progress?.Report(_position);
        }
        return n;
    }

    public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken ct = default)
    {
        var n = await _inner.ReadAsync(buffer, ct).ConfigureAwait(false);
        if (n > 0)
        {
            _hash.AppendData(buffer.Span[..n]);
            _position += n;
            _progress?.Report(_position);
        }
        return n;
    }

    public override void Flush() { }
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    public override bool CanRead => true;
    public override bool CanSeek => false;
    public override bool CanWrite => false;
    public override long Length => _inner.Length;
    public override long Position { get => _position; set => throw new NotSupportedException(); }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _hash.Dispose();
        base.Dispose(disposing);
    }
}

/// <summary>进度入库节流：每 250ms 或每 1 MiB 一次，满足任一即可。</summary>
public sealed class ProgressThrottle : IProgress<long>
{
    private const long Chunk = 1024 * 1024;
    private readonly JobDao _jobs;
    private readonly string _messageId;
    private readonly long _baseDone;
    private long _lastReportedAt;
    private long _lastReportedBytes;
    private long _current;

    public ProgressThrottle(string messageId, long baseDone, JobDao jobs)
    {
        _messageId = messageId;
        _baseDone = baseDone;
        _jobs = jobs;
        _lastReportedAt = Environment.TickCount64;
    }

    public void Report(long streamPosition)
    {
        Interlocked.Exchange(ref _current, _baseDone + streamPosition);
        var now = Environment.TickCount64;
        var bytesMoved = Interlocked.Read(ref _current) - _lastReportedBytes;
        if (now - _lastReportedAt >= 250 || bytesMoved >= Chunk)
        {
            _lastReportedAt = now;
            _lastReportedBytes = Interlocked.Read(ref _current);
            _jobs.SetProgress(_messageId, _lastReportedBytes);
        }
    }
}
