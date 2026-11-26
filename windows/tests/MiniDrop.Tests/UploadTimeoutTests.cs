using MiniDrop.WebDav;
using Xunit;

namespace MiniDrop.Tests;

public sealed class UploadTimeoutTests
{
    private static WebDavClient Client(FakeWebDavServer server, TimeSpan? idle = null) => new(new WebDavOptions
    {
        RootUrl = server.RootUrl,
        Account = "test",
        PasswordProvider = () => "test",
        Timeout = TimeSpan.FromMilliseconds(100),
        UploadIdleTimeout = idle ?? TimeSpan.FromMilliseconds(750),
    });

    [Fact]
    public async Task ActiveUploadCanExceedBothMetadataTimeoutAndIdleInterval()
    {
        using var server = new FakeWebDavServer();
        server.MkCol("/MiniDrop/files/");
        using var client = Client(server);
        var data = AppHarness.Bytes(10 * 64 * 1024);
        using var source = new PacedStream(data, TimeSpan.FromMilliseconds(150));
        var progress = new InlineProgress();
        var result = await client.PutAsync("files/slow.zip", source, data.Length, "application/zip",
            progress, CancellationToken.None).WaitAsync(TimeSpan.FromSeconds(10));
        Assert.True(result.Ok, result.Detail);
        Assert.Equal(data, server.GetFile("/MiniDrop/files/slow.zip"));
        Assert.Equal(data.Length, progress.Values.Last());
        Assert.True(source.CanRead); // caller owns the stream (including hashing state)
    }

    [Fact]
    public async Task StalledUploadTimesOutAndReleasesTheUploadGate()
    {
        using var server = new FakeWebDavServer();
        server.MkCol("/MiniDrop/files/");
        using var client = Client(server, TimeSpan.FromMilliseconds(200));
        using var source = new PacedStream(AppHarness.Bytes(128 * 1024), TimeSpan.Zero, stallAfter: 1);
        var result = await client.PutAsync("files/stalled.zip", source, source.Length, "application/zip",
            null, CancellationToken.None).WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(DavStatus.NetworkError, result.Status);
        Assert.Equal("upload stalled", result.Detail);
        using var retry = new MemoryStream("retry"u8.ToArray());
        Assert.True((await client.PutAsync("files/retry.zip", retry, retry.Length, "application/zip",
            null, CancellationToken.None)).Ok);
    }

    [Fact]
    public async Task UserCancellationStillInterruptsAnUpload()
    {
        using var server = new FakeWebDavServer();
        using var client = Client(server, TimeSpan.FromMinutes(2));
        using var source = new PacedStream(AppHarness.Bytes(1024), TimeSpan.Zero, stallAfter: 0);
        using var cancel = new CancellationTokenSource(TimeSpan.FromMilliseconds(100));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => client.PutAsync("files/cancelled.zip",
            source, source.Length, "application/zip", null, cancel.Token).WaitAsync(TimeSpan.FromSeconds(5)));
    }

    [Fact]
    public async Task MissingServerAcknowledgementStillTimesOut()
    {
        using var server = new FakeWebDavServer { ResponseDelay = TimeSpan.FromSeconds(2) };
        using var client = Client(server, TimeSpan.FromMilliseconds(200));
        using var source = new MemoryStream("file"u8.ToArray());
        var result = await client.PutAsync("files/no-response.zip", source, source.Length, "application/zip",
            null, CancellationToken.None).WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal(DavStatus.NetworkError, result.Status);
        Assert.Equal("upload stalled", result.Detail);
    }

    [Fact]
    public async Task MetadataPutRetainsItsShortTimeout()
    {
        using var server = new FakeWebDavServer { ResponseDelay = TimeSpan.FromSeconds(2) };
        using var client = Client(server, TimeSpan.FromMinutes(2));
        var result = await client.PutAsync("items/message.json", "{}"u8.ToArray(), "application/json")
            .WaitAsync(TimeSpan.FromSeconds(1));
        Assert.Equal(DavStatus.NetworkError, result.Status);
    }

    private sealed class InlineProgress : IProgress<long>
    {
        public List<long> Values { get; } = [];
        public void Report(long value) => Values.Add(value);
    }

    private sealed class PacedStream(byte[] bytes, TimeSpan delay, int? stallAfter = null) : MemoryStream(bytes)
    {
        private int _reads;
        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (stallAfter is { } stop && _reads >= stop)
                await Task.Delay(Timeout.InfiniteTimeSpan, cancellationToken);
            await Task.Delay(delay, cancellationToken);
            _reads++;
            return await base.ReadAsync(buffer[..Math.Min(buffer.Length, 64 * 1024)], cancellationToken);
        }
    }
}
