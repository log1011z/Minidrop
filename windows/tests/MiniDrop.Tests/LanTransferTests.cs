using System.Net;
using System.Text.Json;
using MiniDrop.Application;
using Xunit;

namespace MiniDrop.Tests;

public sealed class LanTransferTests
{
    [Fact]
    public async Task SessionSharesOnlySelectedFilesAndReceivesUniqueNames()
    {
        using var h = new AppHarness();
        using var server = new LanTransfer(IPAddress.Loopback, h.Options.DownloadDir, 8192);
        using var client = new HttpClient(new HttpClientHandler { UseProxy = false });
        var bytes = AppHarness.Bytes(2048);
        var name = "假期 计划.txt";
        var selected = server.Add(h.MakeTempFile(name, bytes));
        Assert.Contains("局域网直传", await client.GetStringAsync(server.Url));
        var catalog = await client.GetStringAsync(server.Url + "/files");
        Assert.DoesNotContain("path", catalog.ToLowerInvariant());
        var item = JsonDocument.Parse(catalog).RootElement.GetProperty("files")[0];
        Assert.Equal(name, item.GetProperty("name").GetString());
        var link = $"{server.Url}/get/{selected.Id}";
        Assert.Equal(bytes, await client.GetByteArrayAsync(link));
        server.Remove(selected.Id);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync(link)).StatusCode);
        var received = new List<LanFile>();
        server.Received += received.Add;
        async Task<HttpStatusCode> Send(string filename, int size = 2048)
        {
            using var body = new ByteArrayContent(AppHarness.Bytes(size));
            body.Headers.Add("X-File-Name", Uri.EscapeDataString(filename));
            using var reply = await client.PostAsync(server.Url + "/send", body);
            return reply.StatusCode;
        }
        Assert.Equal(HttpStatusCode.Created, await Send(name));
        Assert.Equal(HttpStatusCode.Created, await Send(name));
        Assert.Equal(HttpStatusCode.BadRequest, await Send("../other.bin"));
        Assert.Equal(HttpStatusCode.RequestEntityTooLarge, await Send("big.bin", 8193));
        Assert.Equal([name, "假期 计划 (1).txt"], received.Select(f => f.Name));
        Assert.All(received, file => Assert.Equal(bytes, File.ReadAllBytes(file.Path)));
        Assert.Empty(Directory.GetFiles(h.Options.DownloadDir, "*.part"));
        Assert.Equal(0, h.Messages.Count());
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync(new Uri(new Uri(server.Url), "/files"))).StatusCode);
    }

    [Fact]
    public async Task ClosingSessionStopsRequestsAndDiscardsInterruptedUploads()
    {
        using var h = new AppHarness();
        var server = new LanTransfer(IPAddress.Loopback, h.Options.DownloadDir, 8192);
        var url = new Uri(server.Url);
        using var socket = new System.Net.Sockets.TcpClient();
        await socket.ConnectAsync(url.Host, url.Port);
        using var stream = socket.GetStream();
        var started = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        server.Status += _ => started.TrySetResult();
        var request = $"POST {url.AbsolutePath}/send HTTP/1.1\r\nHost: {url.Authority}\r\nX-File-Name: test.txt\r\nContent-Length: 132\r\n\r\nhello";
        await stream.WriteAsync(System.Text.Encoding.ASCII.GetBytes(request));
        await started.Task.WaitAsync(TimeSpan.FromSeconds(5));
        server.Dispose();
        using var client = new HttpClient(new HttpClientHandler { UseProxy = false });
        await Assert.ThrowsAsync<HttpRequestException>(() => client.GetAsync(url));
        Assert.True(SpinWait.SpinUntil(() => Directory.GetFiles(h.Options.DownloadDir).Length == 0, 2000));
    }
}
