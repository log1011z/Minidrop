using System.Net;
using System.Net.Sockets;
using System.Text;
using MiniDrop.WebDav;
using Xunit;

namespace MiniDrop.Tests;

public class WebDavConnectionTests
{
    [Fact]
    public async Task SystemProxySettingRoutesMetadataAndFileUploadsSeparatelyFromDirectRequests()
    {
        using var destination = new FakeWebDavServer();
        using var proxy = new FakeWebDavServer();
        var previous = HttpClient.DefaultProxy;
        try
        {
            HttpClient.DefaultProxy = new WebProxy(proxy.RootUrl);
            var options = new WebDavOptions { RootUrl = destination.RootUrl, Account = "test", PasswordProvider = () => "test" };
            using var direct = new WebDavClient(options);
            using var system = new WebDavClient(options with { UseSystemProxy = true });
            destination.PutFile("/MiniDrop/item", [1]);
            proxy.FailNext("GET", 503, 1);
            proxy.FailNext("PUT", 503, 1);
            Assert.True((await direct.GetBytesAsync("item", 128)).Result.Ok);
            Assert.Equal(DavStatus.ServerError, (await system.GetBytesAsync("item", 128)).Result.Status);
            using var source = new MemoryStream([1, 2, 3]);
            var uploaded = await system.PutAsync("attachment", source, source.Length, "application/octet-stream", null, default);
            Assert.Equal(DavStatus.ServerError, uploaded.Status);
            Assert.Equal(1, proxy.CountRequests("GET "));
            Assert.Equal(1, proxy.CountRequests("PUT "));
            Assert.Equal(1, destination.CountRequests("GET "));
            Assert.Equal(0, destination.CountRequests("PUT "));
        }
        finally { HttpClient.DefaultProxy = previous; }
    }

    [Fact]
    public async Task ServiceUnavailable_IsRateLimitedOnlyWithRetryAfter()
    {
        using var server = new FakeWebDavServer();
        using var client = new WebDavClient(new WebDavOptions
        {
            RootUrl = server.RootUrl, Account = "demo", PasswordProvider = () => "demo",
        });
        server.FailNext("GET", 503, 2);
        var (unavailable, _) = await client.GetBytesAsync("item", 10);
        Assert.Equal(DavStatus.ServerError, unavailable.Status);
        server.RetryAfterSeconds = 45;
        var (limited, _) = await client.GetBytesAsync("item", 10);
        Assert.Equal(DavStatus.RateLimited, limited.Status);
        Assert.Equal(TimeSpan.FromSeconds(45), limited.RetryAfter);
    }

    [Theory]
    [InlineData("path")]
    [InlineData("query")]
    [InlineData("repeat")]
    [InlineData("missing")]
    [InlineData("another-port")]
    public async Task Pagination_ResolvesLinksAndRejectsIncompleteResults(string kind)
    {
        using var server = new FakeWebDavServer { ForcePageSize = 1 };
        server.MkCol("/MiniDrop/items");
        for (var i = 1; i <= 3; i++) server.PutFile($"/MiniDrop/items/{i}.json", [1]);
        server.PageLink = uri => kind switch
        {
            "path" => uri.PathAndQuery,
            "query" => uri.Query + "&source=timeline",
            "repeat" => uri.AbsolutePath,
            "missing" => "/MiniDrop/missing/?page=2",
            _ => "http://127.0.0.1:1/MiniDrop/items/?page=2",
        };
        using var client = new WebDavClient(new WebDavOptions
        {
            RootUrl = server.RootUrl, Account = "demo", PasswordProvider = () => "demo",
        });
        var result = await client.PropfindDirAsync("items");
        if (kind is "repeat" or "missing" or "another-port")
        {
            Assert.Equal(DavStatus.ProtocolError, result.Result.Status);
            Assert.Empty(result.Items);
            Assert.Equal(kind == "missing" ? 2 : 1, server.CountRequests("PROPFIND"));
        }
        else
        {
            Assert.True(result.Result.Ok);
            Assert.Equal(new[] { "1.json", "2.json", "3.json" }, result.Items.Select(item => item.Name));
        }
    }

    [Fact]
    public void ListingHandlesAdjacentFieldsAndFindsTheActualContinuation()
    {
        var xml = """
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/items/1.json</D:href><D:propstat><D:prop>
                  <D:getetag>abc</D:getetag><D:getcontentlength>12</D:getcontentlength>
                </D:prop></D:propstat>
                <D:responsedescription>OK</D:responsedescription>
              </D:response>
              <D:responsedescription><a href="?page=2&amp;source=list">next</a></D:responsedescription>
            </D:multistatus>
            """;
        using var stream = new MemoryStream(Encoding.UTF8.GetBytes(xml));
        var page = MultistatusParser.Parse(stream);
        var item = Assert.Single(page.Items);
        Assert.Equal("abc", item.Etag);
        Assert.Equal(12L, item.Length);
        Assert.Equal("?page=2&source=list", page.NextLink);
    }

    [Fact]
    public async Task StalledDownloadPreservesBytesForRangeRetry()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        using var client = new WebDavClient(new WebDavOptions
        {
            RootUrl = $"http://{listener.LocalEndpoint}/dav/",
            Account = "test", PasswordProvider = () => "test", Timeout = TimeSpan.FromSeconds(1),
        });
        using var part = new MemoryStream();
        var download = client.GetStreamAsync("test", part, 6, null, timeout.Token);
        using var socket = await listener.AcceptTcpClientAsync(timeout.Token);
        var stream = socket.GetStream();
        using var reader = new StreamReader(stream, Encoding.ASCII);
        while (await reader.ReadLineAsync(timeout.Token) is { Length: > 0 }) { }
        await stream.WriteAsync("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\nabc"u8.ToArray(), timeout.Token);
        Assert.Equal(DavStatus.NetworkError, (await download).Status);
        Assert.Equal("abc", Encoding.ASCII.GetString(part.ToArray()));
    }

    [Fact]
    public async Task SeparateClients_ReuseTheSocket_ButNotAccountHeaders()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        var accounts = new[] { "first", "第二台" };

        async Task ServeTwoRequestsOnOneSocket()
        {
            using var socket = await listener.AcceptTcpClientAsync(timeout.Token);
            var stream = socket.GetStream();
            using var reader = new StreamReader(stream, Encoding.ASCII);
            foreach (var account in accounts)
            {
                var headers = new List<string>();
                while (await reader.ReadLineAsync(timeout.Token) is { Length: > 0 } line) headers.Add(line);
                Assert.StartsWith("GET /dav/test ", headers[0]);
                var token = Convert.ToBase64String(Encoding.UTF8.GetBytes($"{account}:demo"));
                Assert.Equal($"Authorization: Basic {token}", Assert.Single(headers, h => h.StartsWith("Authorization:")));
                Assert.DoesNotContain(headers, h => h.StartsWith("Cookie:"));
                var reply = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nSet-Cookie: account=test\r\nConnection: keep-alive\r\n\r\nOK";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(reply), timeout.Token);
            }
        }

        var serving = ServeTwoRequestsOnOneSocket();
        foreach (var account in accounts)
        {
            using var client = new WebDavClient(new WebDavOptions
            {
                RootUrl = $"http://{listener.LocalEndpoint}/dav/",
                Account = account, PasswordProvider = () => "demo",
                Timeout = TimeSpan.FromSeconds(4),
            });
            var response = await client.GetBytesAsync("test", 10);
            Assert.True(response.Result.Ok, response.Result.Detail);
            Assert.Equal("OK", Encoding.ASCII.GetString(response.Content!));
        }
        await serving;
    }
}
