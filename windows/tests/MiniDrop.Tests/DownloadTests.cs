using MiniDrop.Application;
using MiniDrop.Domain;
using MiniDrop.Storage;
using Xunit;

namespace MiniDrop.Tests;

public class DownloadTests : IDisposable
{
    private readonly AppHarness _h = new();
    private readonly CancellationToken _ct = CancellationToken.None;

    private async Task<(string MessageId, string FileId, byte[] Content)> SeedIncomingFile(int size = 2048)
    {
        var content = AppHarness.Bytes(size, 0x3C);
        var sha = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(content)).ToLowerInvariant();
        var fileId = Guid.NewGuid().ToString("D");
        var id = Ulid.New();
        _h.Server.PutFile($"/MiniDrop/files/{fileId}", content);
        _h.SeedRemoteMessage(UlidClock.MonthOf(id), id, "带附件",
        [
            new MessageJson.DraftFile(fileId, "报告.pdf", content.Length, "application/pdf", sha),
        ]);
        await _h.Sync.RefreshAsync(_ct);
        return (id, fileId, content);
    }

    [Fact]
    public async Task Download_VerifiesSha_AndCachesAtomically()
    {
        var (_, fileId, content) = await SeedIncomingFile();

        var (step, error) = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Equal(DownloadService.DownloadStep.Completed, step);
        Assert.Null(error);

        var file = _h.Files.Get(fileId)!;
        Assert.Equal(FileStates.Cached, file.State);
        Assert.NotNull(file.CachePath);
        Assert.Equal(content, await File.ReadAllBytesAsync(file.CachePath!));
        Assert.Equal("报告.pdf", Path.GetFileName(file.CachePath));
        Assert.False(File.Exists(file.CachePath + ".part"));
    }

    [Fact]
    public async Task Download_CorruptContent_FailsAndCleansPart()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        // 覆盖为错误内容（size 一致、hash 不符）
        var file = _h.Files.Get(fileId)!;
        _h.Server.PutFile($"/MiniDrop/files/{fileId}", AppHarness.Bytes(2048, 0x99));

        var (step, error) = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Equal(DownloadService.DownloadStep.Failed, step);
        Assert.Equal("文件校验失败，请重试", error);
        Assert.Equal(FileStates.Failed, _h.Files.Get(fileId)!.State);
        Assert.False(File.Exists(Path.Combine(_h.Options.DownloadDir, file.FileId + ".part")));
    }

    [Fact]
    public async Task Download_RateLimitAndMissingFileOfferDifferentNextSteps()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        _h.Server.FailNext("GET", 429, 1);
        var limited = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Contains("频繁", limited.ErrorText);
        _h.Server.FailNext("GET", 404, 1);
        var missing = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Contains("刷新", missing.ErrorText);
        Assert.Equal(DownloadService.DownloadStep.Completed, (await _h.Download.DownloadAsync(fileId, _ct)).Step);
    }

    [Fact]
    public async Task Download_ResponseLargerThanDeclared_StopsAndCleansPart()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        var file = _h.Files.Get(fileId)!;
        _h.Server.PutFile($"/MiniDrop/files/{fileId}", AppHarness.Bytes(4096, 0x55));
        var getsBefore = _h.Server.CountRequests("GET /MiniDrop/files/");

        var (step, error) = await _h.Download.DownloadAsync(fileId, _ct);

        Assert.Equal(DownloadService.DownloadStep.Failed, step);
        Assert.Equal("下载失败，请重试", error);
        Assert.Equal(FileStates.Failed, _h.Files.Get(fileId)!.State);
        Assert.False(File.Exists(Path.Combine(_h.Options.DownloadDir, file.FileId + ".part")));
        Assert.Equal(getsBefore + 1, _h.Server.CountRequests("GET /MiniDrop/files/"));
    }

    [Fact]
    public async Task Download_AlreadyCached_SkipsNetwork()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        await _h.Download.DownloadAsync(fileId, _ct);
        var gets1 = _h.Server.CountRequests("GET /MiniDrop/files/");
        await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Equal(gets1, _h.Server.CountRequests("GET /MiniDrop/files/"));
    }

    [Fact]
    public async Task Download_Cancelled_ReturnsToRemote_AndCleansPart()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        using var cts = new CancellationTokenSource();
        cts.Cancel();

        var (step, _) = await _h.Download.DownloadAsync(fileId, cts.Token);
        Assert.Equal(DownloadService.DownloadStep.Failed, step);
        Assert.Equal(FileStates.Remote, _h.Files.Get(fileId)!.State);
        Assert.False(File.Exists(Path.Combine(_h.Options.DownloadDir, fileId + ".part")));
    }

    private sealed class CancelOnProgress(CancellationTokenSource cancel) : IProgress<long>
    {
        public long Bytes { get; private set; }
        public void Report(long value)
        {
            Bytes = value;
            if (value > 0) cancel.Cancel();
        }
    }

    [Fact]
    public async Task Download_CancelAfterProgress_ResumesFromSavedOffset()
    {
        var (_, fileId, content) = await SeedIncomingFile(512 * 1024);
        using var cancel = new CancellationTokenSource();
        var progress = new CancelOnProgress(cancel);
        var result = await _h.Download.DownloadAsync(fileId, cancel.Token, progress);

        Assert.InRange(progress.Bytes, 1, content.Length);
        Assert.Equal(DownloadService.DownloadStep.Failed, result.Step);
        Assert.Null(result.ErrorText);
        Assert.Equal(FileStates.Remote, _h.Files.Get(fileId)!.State);
        Assert.False(_h.Transfers.IsDownloading(fileId));
        var part = Assert.Single(Directory.GetFiles(_h.Options.DownloadDir, "*.part"));
        Assert.Equal(progress.Bytes, new FileInfo(part).Length);

        var retry = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Equal($"bytes={progress.Bytes}-", _h.Server.LastRange);
        Assert.False(File.Exists(part));
        Assert.Equal(DownloadService.DownloadStep.Completed, retry.Step);
        Assert.Equal(content, await File.ReadAllBytesAsync(_h.Files.Get(fileId)!.CachePath!));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task InterruptedDownload_ResumesOrReplacesTheEntireObject(bool ignoresRange)
    {
        var (_, id, content) = await SeedIncomingFile();
        _h.Server.InterruptAfter = 731;
        var interrupted = await _h.Download.DownloadAsync(id, _ct);
        Assert.Equal(DownloadService.DownloadStep.Failed, interrupted.Step);
        var part = Path.Combine(_h.Options.DownloadDir, id + ".part");
        Assert.Equal(731, new FileInfo(part).Length);
        _h.Server.InterruptAfter = null;
        _h.Server.IgnoreRange = ignoresRange;
        var retry = await _h.Download.DownloadAsync(id, _ct);
        Assert.Equal("bytes=731-", _h.Server.LastRange);
        Assert.Equal(DownloadService.DownloadStep.Completed, retry.Step);
        Assert.Equal(content, await File.ReadAllBytesAsync(_h.Files.Get(id)!.CachePath!));
    }

    [Fact]
    public async Task InvalidContentRange_NeverAppendsWrongBytes()
    {
        var (_, id, content) = await SeedIncomingFile();
        Directory.CreateDirectory(_h.Options.DownloadDir);
        var part = Path.Combine(_h.Options.DownloadDir, id + ".part");
        await File.WriteAllBytesAsync(part, content[..312]);
        _h.Server.InvalidRange = true;
        var result = await _h.Download.DownloadAsync(id, _ct);
        Assert.Equal(DownloadService.DownloadStep.Failed, result.Step);
        Assert.False(File.Exists(part));
        Assert.Null(_h.Files.Get(id)!.CachePath);
    }

    [Fact]
    public async Task LargeAttachment_ResumesBothDirectionsAndCleansUpAllParts()
    {
        var payload = new byte[Limits.ChunkSize + 13579];
        new Random(13).NextBytes(payload);
        var source = _h.MakeTempFile("演示.bin", payload);
        var job = await _h.Send.EnqueueFilesAsync([source]);
        var messageId = job.MessageId!;
        var id = Assert.Single(_h.Files.GetByMessage(messageId)).FileId;
        var prefix = $"/MiniDrop/files/{id}.part";
        var item = $"/MiniDrop/items/{UlidClock.MonthOf(messageId)}/{messageId}.json";
        _h.Server.FailNext("PUT", 503, 1, prefix + "1");
        await _h.Pump.DrainAsync(_ct);
        Assert.False(_h.Server.Exists(item));
        Assert.Equal(Limits.ChunkSize, _h.Files.Get(id)!.UploadedBytes);
        Assert.Equal(Limits.ChunkSize, _h.Jobs.Get(messageId)!.BytesDone);
        _h.Jobs.SetState(messageId, JobState.Queued, 0, null);
        await _h.Pump.DrainAsync(_ct);
        Assert.Null(_h.Jobs.Get(messageId));
        Assert.Equal(1, _h.Server.CountRequests("PUT " + prefix + "0"));
        Assert.Equal(2, _h.Server.CountRequests("PUT " + prefix + "1"));
        Assert.True(_h.Server.GetFile(prefix + "0")!.AsSpan().SequenceEqual(payload.AsSpan(0, Limits.ChunkSize)));
        Assert.Equal(payload[Limits.ChunkSize..], _h.Server.GetFile(prefix + "1"));
        var parsed = MessageJson.Parse(_h.Server.GetFile(item)!, messageId);
        Assert.True(parsed.Ok, parsed.Reason);
        var remote = Assert.Single(parsed.Message!.Files);
        Assert.Equal(Convert.ToHexStringLower(System.Security.Cryptography.SHA256.HashData(payload)), remote.Sha256);
        _h.Sync.DeleteLocalMessage(messageId);
        _h.Sync.InsertIncomingAsync(parsed.Message);
        Assert.Equal(Limits.ChunkSize, _h.Files.Get(id)!.ChunkSize);
        _h.Server.FailNext("GET", 503, 1, prefix + "1");
        Assert.Equal(DownloadService.DownloadStep.Failed, (await _h.Download.DownloadAsync(id, _ct)).Step);
        Assert.Equal(DownloadService.DownloadStep.Completed, (await _h.Download.DownloadAsync(id, _ct)).Step);
        Assert.Equal(1, _h.Server.CountRequests("GET " + prefix + "0"));
        Assert.Equal(2, _h.Server.CountRequests("GET " + prefix + "1"));
        var recovered = await File.ReadAllBytesAsync(_h.Files.Get(id)!.CachePath!);
        Assert.True(payload.AsSpan().SequenceEqual(recovered));
        Assert.True((await _h.Delete.DeleteAsync(messageId, _ct)).Ok);
        Assert.False(_h.Server.Exists(prefix + "0"));
        Assert.False(_h.Server.Exists(prefix + "1"));
        Assert.True(File.Exists(source));
    }

    [Fact]
    public async Task EditedDownload_RetrievesOriginalBesideLocalVersion()
    {
        var (_, fileId, content) = await SeedIncomingFile();
        await _h.Download.DownloadAsync(fileId, _ct);
        var cached = _h.Files.Get(fileId)!;
        Assert.Equal(File.GetLastWriteTimeUtc(cached.CachePath!).Ticks, cached.CacheModifiedAt);
        var edited = AppHarness.Bytes(content.Length, 0x55);
        await File.WriteAllBytesAsync(cached.CachePath!, edited);
        File.SetLastWriteTimeUtc(cached.CachePath!, DateTime.UtcNow.AddMinutes(-1));
        Assert.False(DownloadService.HasCachedCopy(cached));
        var result = await _h.Download.DownloadAsync(fileId, _ct);
        Assert.Equal(DownloadService.DownloadStep.Completed, result.Step);
        Assert.Equal(content, await File.ReadAllBytesAsync(_h.Files.Get(fileId)!.CachePath!));
        Assert.Equal(edited, await File.ReadAllBytesAsync(cached.CachePath!));
    }

    [Theory]
    [InlineData(true, true)]
    [InlineData(true, false)]
    [InlineData(false, true)]
    [InlineData(false, false)]
    public async Task Cleanup_RemovesOnlyUnchangedDownloads(bool expired, bool edited)
    {
        var (message, fileId, _) = await SeedIncomingFile();
        await _h.Download.DownloadAsync(fileId, _ct);
        var path = _h.Files.Get(fileId)!.CachePath!;
        if (edited) await File.AppendAllTextAsync(path, "本机编辑");
        if (expired) _h.Recovery.LocalCleanup(DateTimeOffset.UtcNow.AddDays(92));
        else
        {
            _h.SeedRemoteTombstone(UlidClock.MonthOf(message), message);
            await _h.Sync.RefreshAsync(_ct);
        }
        Assert.False(_h.Messages.Exists(message));
        Assert.Equal(edited, File.Exists(path));
    }

    [Fact]
    public async Task ExistingDownloads_SurviveSchemaUpgradeAndRemainReadable()
    {
        var (message, fileId, _) = await SeedIncomingFile();
        await _h.Download.DownloadAsync(fileId, _ct);
        var path = _h.Files.Get(fileId)!.CachePath!;
        string database;
        using (var connection = _h.Db.OpenConnection())
        {
            database = connection.DataSource;
            using var sql = connection.CreateCommand();
            sql.CommandText = "ALTER TABLE files DROP COLUMN cache_modified_at";
            sql.ExecuteNonQuery();
        }
        using var migrated = new Database(database);
        var previous = new FileDao(migrated).Get(fileId)!;
        Assert.Null(previous.CacheModifiedAt);
        Assert.True(DownloadService.HasCachedCopy(previous));
        _h.Sync.DeleteLocalMessage(message);
        Assert.True(File.Exists(path));
    }

    [Fact]
    public async Task CachedFile_MissingOnDisk_ReturnsToRemote()
    {
        var (_, fileId, _) = await SeedIncomingFile();
        await _h.Download.DownloadAsync(fileId, _ct);
        var cachePath = _h.Files.Get(fileId)!.CachePath!;
        File.Delete(cachePath);

        Assert.True(_h.Download.EnsureCacheConsistency(_h.Files.Get(fileId)!));
        Assert.Equal(FileStates.Remote, _h.Files.Get(fileId)!.State);
        Assert.False(_h.Download.EnsureCacheConsistency(_h.Files.Get(fileId)!));
    }

    [Fact]
    public void CacheName_PreservesOriginalAndSanitizesWindowsNames()
    {
        Assert.Equal("报告.pdf", DownloadService.BuildCacheName("报告.pdf"));
        Assert.Equal("a_b_.txt", DownloadService.BuildCacheName("a:b?.txt"));
        Assert.Equal("_CON.txt", DownloadService.BuildCacheName("CON.txt"));
        Assert.Equal("file", DownloadService.BuildCacheName("..."));
    }

    [Fact]
    public async Task Download_NameCollision_PreservesExistingFile_AndUsesOneGet()
    {
        var (_, fileId, content) = await SeedIncomingFile();
        Directory.CreateDirectory(_h.Options.DownloadDir);
        var existingPath = Path.Combine(_h.Options.DownloadDir, "报告.pdf");
        var existingContent = AppHarness.Bytes(32, 0x77);
        await File.WriteAllBytesAsync(existingPath, existingContent);
        var getsBefore = _h.Server.CountRequests("GET /MiniDrop/files/");

        var (step, error) = await _h.Download.DownloadAsync(fileId, _ct);

        Assert.Equal(DownloadService.DownloadStep.Completed, step);
        Assert.Null(error);
        Assert.Equal(existingContent, await File.ReadAllBytesAsync(existingPath));
        var downloadedPath = _h.Files.Get(fileId)!.CachePath!;
        Assert.Equal("报告 (1).pdf", Path.GetFileName(downloadedPath));
        Assert.Equal(content, await File.ReadAllBytesAsync(downloadedPath));
        Assert.Equal(getsBefore + 1, _h.Server.CountRequests("GET /MiniDrop/files/"));
    }

    public void Dispose() => _h.Dispose();
}
