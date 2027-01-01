using MiniDrop.Domain;
using MiniDrop.Storage;
using Xunit;

namespace MiniDrop.Tests;

public class FileVersionTests : IDisposable
{
    private readonly AppHarness _h = new();

    private async Task<FileRow> Publish(byte value, string? versionOf = null)
    {
        var path = _h.MakeTempFile("报告.txt", [value]);
        var result = await _h.Send.EnqueueFilesAsync([path], $"改动 {value}", versionOf);
        Assert.True(result.Ok, result.ErrorText);
        await _h.Pump.DrainAsync(default);
        Assert.Null(_h.Jobs.Get(result.MessageId!));
        return Assert.Single(_h.Files.GetByMessage(result.MessageId!));
    }

    [Fact]
    public async Task FoldBeforePagingAndKeepOldVersionsReachable()
    {
        var independent = await Publish(8);
        var v1 = await Publish(1);
        _h.Messages.SetFavorite(v1.MessageId, true);
        var published = 0;
        _h.Pump.VersionPublished += () => published++;
        var v2 = await Publish(2, v1.FileId);
        var v3 = await Publish(3, v2.FileId);
        Assert.Equal(2, published);
        var dao = _h.Messages;
        Assert.Equal(4, dao.Count());
        Assert.Equal(v3.MessageId, Assert.Single(dao.TimelinePage(1, 0)).Message.Id);
        Assert.Equal(independent.MessageId, Assert.Single(dao.TimelinePage(1, 1)).Message.Id);
        Assert.Equal(2, dao.TimelinePage(10, 0, TimelineFilter.Files).Count);
        Assert.Equal(v1.MessageId, Assert.Single(dao.TimelinePage(10, 0, query: "改动 1")).Message.Id);
        Assert.Equal(v1.MessageId, Assert.Single(dao.TimelinePage(10, 0, TimelineFilter.Favorites)).Message.Id);
        Assert.Equal([v3.MessageId, v1.MessageId, independent.MessageId],
            dao.TimelinePage(10, 0, contextId: v1.MessageId).Select(r => r.Message.Id));
        dao.Delete(null, v3.MessageId);
        Assert.Equal(v2.MessageId, Assert.Single(dao.TimelinePage(1, 0)).Message.Id);
        dao.Delete(null, v2.MessageId);
        Assert.True(Assert.Single(dao.TimelinePage(1, 0)).IsFavorite);
    }

    [Fact]
    public async Task FailedRevisionKeepsPublishedCopyAndOriginalSiblingsAvailable()
    {
        var photo = _h.MakeTempFile("照片.jpg", [1]);
        var note = _h.MakeTempFile("说明.txt", [2]);
        var original = await _h.Send.EnqueueFilesAsync([photo, note]);
        await _h.Pump.DrainAsync(default);
        var v1 = _h.Files.GetByMessage(original.MessageId!)[0];
        var revision = await _h.Send.EnqueueFilesAsync([photo], versionOf: v1.FileId);
        var dao = _h.Messages;
        Assert.All(dao.TimelinePage(10, 0), row => Assert.Null(row.FoldedIds));
        _h.Jobs.SetState(revision.MessageId!, JobState.Failed, 1, null);
        Assert.Equal(2, dao.TimelinePage(10, 0, TimelineFilter.Images).Count);
        Assert.Equal(revision.MessageId, Assert.Single(dao.TimelinePage(10, 0, TimelineFilter.Pending)).Message.Id);
        _h.Jobs.SetState(revision.MessageId!, JobState.Queued, 1, null);
        await _h.Pump.DrainAsync(default);
        Assert.Equal(revision.MessageId, Assert.Single(dao.TimelinePage(10, 0, TimelineFilter.Images)).Message.Id);
        var mixed = dao.TimelinePage(10, 0).Single(r => r.Message.Id == original.MessageId);
        Assert.Equal(v1.FileId, Assert.Single(mixed.FoldedIds!));
        Assert.Null(Assert.Single(dao.TimelinePage(10, 0, query: "说明")).FoldedIds);
    }

    [Fact]
    public async Task RestoreCreatesNewRemoteObjectWithoutReadingEditedFilesOrChangingOldOnes()
    {
        var v1 = await Publish(1);
        var v2 = await Publish(2, v1.FileId);
        var v3 = await Publish(3, v1.FileId);
        await _h.Download.DownloadAsync(v2.FileId, default);
        var cached = _h.Files.Get(v2.FileId)!.CachePath!;
        File.WriteAllBytes(cached, [42, 43]);
        File.WriteAllBytes(v2.SourcePath!, [99, 99]);

        var result = await _h.Download.RestoreVersionAsync(v2.FileId, _h.Send, default);
        Assert.True(result.Ok, result.ErrorText);
        var queued = _h.Files.Versions(v1.FileId);
        Assert.Equal([4, 3, 2, 1], queued.Select(r => r.File.VersionNumber));
        Assert.Equal("queued", queued[0].JobState);
        Assert.Equal("从 v2 恢复", queued[0].Note);
        var v4 = queued[0].File;
        Assert.Equal(v1.FileId, v4.VersionRoot);
        Assert.Equal(v2.Name, v4.Name);
        Assert.NotEqual(cached, v4.SourcePath);
        Assert.Equal(new byte[] { 2 }, File.ReadAllBytes(v4.SourcePath!));
        Assert.Equal(new byte[] { 42, 43 }, File.ReadAllBytes(cached));
        Assert.Equal(new byte[] { 99, 99 }, File.ReadAllBytes(v2.SourcePath!));
        Assert.Equal(cached, _h.Files.Get(v2.FileId)!.CachePath);
        await _h.Pump.DrainAsync(default);
        Assert.Equal(new byte[] { 2 }, _h.Server.GetFile($"/MiniDrop/files/{v4.FileId}"));
        Assert.Equal(new byte[] { 3 }, _h.Server.GetFile($"/MiniDrop/files/{v3.FileId}"));

        // 模拟另一台设备先收到新版，稍后补齐最初的投递。
        using var peer = new AppHarness();
        foreach (var row in queued)
        {
            var id = row.File.MessageId;
            var json = _h.Server.GetFile($"/MiniDrop/items/{UlidClock.MonthOf(id)}/{id}.json");
            var parsed = MessageJson.Parse(json!, id);
            Assert.True(parsed.Ok, parsed.Reason);
            peer.Sync.InsertIncomingAsync(parsed.Message!);
        }
        Assert.Equal([4, 3, 2, 1], peer.Files.Versions(v2.FileId).Select(v => v.File.VersionNumber));
        peer.Messages.Delete(null, v1.MessageId);
        Assert.Equal([4, 3, 2], peer.Files.Versions(v3.FileId).Select(v => v.File.VersionNumber));
        Assert.Equal(v4.MessageId, Assert.Single(peer.Messages.TimelinePage(5, 0)).Message.Id);
    }

    [Fact]
    public async Task OnlyTheSelectedFileIsRevisedAndInvalidRequestsDoNotEnqueue()
    {
        var path = _h.MakeTempFile("报告.txt", [10]);
        var original = await _h.Send.EnqueueFilesAsync([path, path]);
        var files = _h.Files.GetByMessage(original.MessageId!);
        var first = files[0].FileId;
        Assert.False((await _h.Send.EnqueueFilesAsync([path], versionOf: first)).Ok);
        await _h.Pump.DrainAsync(default);
        Assert.False((await _h.Send.EnqueueFilesAsync([path, path], versionOf: first)).Ok);
        Assert.False((await _h.Send.EnqueueFilesAsync([path], versionOf: Guid.NewGuid().ToString())).Ok);
        var other = await Publish(5);
        var v2 = await Publish(2, first);
        Assert.Single(_h.Files.Versions(other.FileId));
        Assert.Single(_h.Files.Versions(files[1].FileId));
        var history = _h.Files.Versions(first);
        Assert.Equal([v2.FileId, first], history.Select(v => v.File.FileId));
        Assert.Equal("改动 2", history[0].Note);
        _h.Server.FailNext("GET", 404, 1, $"/MiniDrop/files/{first}");
        Assert.False((await _h.Download.RestoreVersionAsync(first, _h.Send, default)).Ok);
        Assert.Equal(2, _h.Files.Versions(first).Count);
        Assert.Equal(0, await _h.Pump.DrainAsync(default));
    }

    [Fact]
    public async Task ParallelVersionsStaySeparateAndTheNextWriteAdvancesFromTheHighestKnownNumber()
    {
        var first = await Publish(1);
        var left = await Publish(2, first.FileId);
        var right = Guid.NewGuid().ToString();
        var id = Ulid.New();
        _h.SeedRemoteMessage(UlidClock.MonthOf(id), id, "另一台设备的修改",
            [new MessageJson.DraftFile(right, "报告改名.txt", 5, "text/plain", null, first.FileId, 2)]);
        await _h.Sync.RefreshAsync(default);
        var both = _h.Files.Versions(right);
        Assert.Equal([2, 2, 1], both.Select(v => v.File.VersionNumber));
        Assert.Contains(both, v => v.File.FileId == left.FileId);
        Assert.Contains(both, v => v.File.FileId == right);
        Assert.Equal(both[0].File.MessageId, Assert.Single(_h.Messages.TimelinePage(5, 0)).Message.Id);
        var third = await Publish(3, right);
        Assert.Equal(3, third.VersionNumber);
        Assert.Equal(first.FileId, third.VersionRoot);
        Assert.Equal(4, _h.Files.Versions(first.FileId).Count);
    }

    [Fact]
    public async Task LegacyAttachmentBecomesV1WithoutAlteringItsFilesOrFavorites()
    {
        var v1 = await Publish(7);
        string path;
        using (var connection = _h.Db.OpenConnection())
        {
            path = connection.DataSource;
            using var cmd = connection.CreateCommand();
            cmd.CommandText = """
                INSERT INTO favorites VALUES ($id);
                DROP INDEX idx_files_version_root;
                ALTER TABLE files DROP COLUMN version_root;
                ALTER TABLE files DROP COLUMN version_number;
                """;
            cmd.Parameters.AddWithValue("$id", v1.MessageId);
            cmd.ExecuteNonQuery();
        }
        using var migrated = new Database(path);
        var row = Assert.Single(new FileDao(migrated).Versions(v1.FileId));
        Assert.Equal(v1, row.File);
        Assert.True(Assert.Single(new MessageDao(migrated).TimelinePage(5, 0)).IsFavorite);
    }

    public void Dispose() => _h.Dispose();
}
