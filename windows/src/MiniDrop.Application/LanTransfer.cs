using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using MiniDrop.Domain;

namespace MiniDrop.Application;

public sealed record LanFile(int Id, string Name, long Size, string Path);
public sealed record LanAdapter(string Name, IPAddress Address)
{
    public override string ToString() => $"{Name}  ·  {Address}";
}

/// <summary>只监听所选网卡，临时地址随窗口关闭失效。文件清单与 WebDAV 队列完全独立。</summary>
public sealed class LanTransfer : IDisposable
{
    private readonly TcpListener _listener;
    private readonly CancellationTokenSource _stop = new();
    private readonly ConcurrentDictionary<int, LanFile> _shares = new();
    private readonly string _directory;
    private readonly long _limit;
    private readonly string _route = "/" + RandomNumberGenerator.GetInt32(10000000, 100000000);
    private int _nextId;
    public string Url { get; }
    public event Action<LanFile>? Received;
    public event Action<string>? Status;

    public static IEnumerable<LanAdapter> Adapters() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                n.NetworkInterfaceType is not (NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel))
            .OrderByDescending(n => n.GetIPProperties().GatewayAddresses.Count > 0)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses
                .Where(ip => ip.Address.GetAddressBytes() is [10, _, _, _] or [192, 168, _, _] or
                    [172, >= 16 and <= 31, _, _] or [169, 254, _, _] or [100, >= 64 and <= 127, _, _])
                .Select(ip => new LanAdapter(n.Name, ip.Address)));

    public LanTransfer(IPAddress address, string directory, long limit)
    {
        _directory = directory;
        _limit = limit;
        _listener = new TcpListener(address, 0);
        _listener.Start();
        Url = $"http://{_listener.LocalEndpoint}{_route}";
        _ = AcceptAsync(_stop.Token);
    }

    public LanFile Add(string path)
    {
        var file = new FileInfo(path);
        var item = new LanFile(Interlocked.Increment(ref _nextId), file.Name, file.Length, file.FullName);
        _shares[item.Id] = item;
        return item;
    }

    public void Remove(int id) => _shares.TryRemove(id, out _);

    private async Task AcceptAsync(CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                var client = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                _ = Task.Run(() => Handle(client, ct));
            }
        }
        catch (Exception e) when (e is SocketException or OperationCanceledException or ObjectDisposedException)
        {
            if (!ct.IsCancellationRequested) Status?.Invoke("网络已断开，请重新开启直传");
        }
    }

    private void Handle(TcpClient client, CancellationToken ct)
    {
        using var socket = client;
        using var close = ct.Register(client.Dispose);
        try
        {
            client.ReceiveTimeout = client.SendTimeout = 30000;
            using var network = client.GetStream();
            using var input = new BufferedStream(network);
            // 每个连接只处理一个请求。只读到空行，上传内容继续从同一缓冲流读取。
            var header = new StringBuilder();
            while (header.Length < 8192)
            {
                var b = input.ReadByte();
                if (b < 0) return;
                header.Append((char)b);
                if (b == '\n' && header.Length >= 4 && header[^4] == '\r' && header[^3] == '\n' && header[^2] == '\r') break;
            }
            if (header.Length >= 8192) return;
            var lines = header.ToString().Split("\r\n");
            var request = lines[0].Split(' ');
            var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            foreach (var line in lines.Skip(1))
            {
                var i = line.IndexOf(':');
                if (i > 0) fields[line[..i]] = line[(i + 1)..].Trim();
            }
            if (request.Length != 3 || fields.GetValueOrDefault("Host") != client.Client.LocalEndPoint?.ToString())
            {
                Reply(network, 400);
                return;
            }
            var path = request[1].TrimEnd('/');
            if (request[0] == "GET" && path == _route)
            {
                using var page = typeof(LanTransfer).Assembly.GetManifestResourceStream("MiniDrop.Lan.html")!;
                Reply(network, 200, page.Length, "text/html; charset=utf-8");
                page.CopyTo(network);
                Status?.Invoke("对方已打开直传页");
            }
            else if (request[0] == "GET" && path == _route + "/files")
            {
                var files = _shares.Values.OrderBy(f => f.Id).Select(f => new { id = f.Id, name = f.Name, size = f.Size });
                var json = JsonSerializer.SerializeToUtf8Bytes(new { limit = _limit, files });
                Reply(network, 200, json.Length, "application/json");
                network.Write(json);
            }
            else if (request[0] == "GET" && path.StartsWith(_route + "/get/", StringComparison.Ordinal) &&
                     int.TryParse(path.Split('/')[^1], out var id) && _shares.TryGetValue(id, out var item))
            {
                using var file = File.OpenRead(item.Path);
                Reply(network, 200, file.Length, name: item.Name);
                Transfer(file, network, file.Length, $"正在发送 {item.Name}");
                Status?.Invoke($"已发送 {item.Name}");
            }
            else if (request[0] == "POST" && path == _route + "/send")
            {
                var name = Uri.UnescapeDataString(fields.GetValueOrDefault("X-File-Name") ?? "");
                if (string.IsNullOrWhiteSpace(name) || name is "." or ".." || !MessageJson.IsValidFileName(name) ||
                    !long.TryParse(fields.GetValueOrDefault("Content-Length"), out var length) || length < 0 ||
                    fields.ContainsKey("Transfer-Encoding")) { Reply(network, 400); return; }
                if (length > _limit) { Reply(network, 413); return; }
                Directory.CreateDirectory(_directory);
                var temp = Path.Combine(_directory, Guid.NewGuid() + ".part");
                try
                {
                    if (fields.GetValueOrDefault("Expect") == "100-continue") network.Write("HTTP/1.1 100 Continue\r\n\r\n"u8);
                    using (var output = File.Create(temp)) Transfer(input, output, length, $"正在接收 {name}");
                    ct.ThrowIfCancellationRequested();
                    var saved = DownloadService.MovePartToUniquePath(temp, _directory, name);
                    Received?.Invoke(new LanFile(0, Path.GetFileName(saved), length, saved));
                    Status?.Invoke($"已接收 {Path.GetFileName(saved)}");
                    Reply(network, 201);
                }
                finally { File.Delete(temp); }
            }
            else Reply(network, 404);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or SocketException or
                                  OperationCanceledException or ObjectDisposedException or InvalidOperationException)
        {
            if (!ct.IsCancellationRequested) Status?.Invoke("传输中断，请检查连接或下载目录后重试");
        }
    }

    private void Transfer(Stream source, Stream destination, long length, string title)
    {
        var buffer = new byte[64 * 1024];
        Status?.Invoke(title);
        var last = -1;
        long done = 0;
        while (done < length)
        {
            var n = source.Read(buffer, 0, (int)Math.Min(length - done, buffer.Length));
            if (n == 0) throw new EndOfStreamException();
            destination.Write(buffer, 0, n);
            done += n;
            var percent = (int)(done * 100d / length);
            if (last != percent) Status?.Invoke($"{title}  ·  {percent}%");
            last = percent;
        }
    }

    private static void Reply(Stream output, int code, long length = 0, string type = "application/octet-stream", string? name = null)
    {
        var reason = code switch { 200 => "OK", 201 => "Created", 400 => "Bad Request", 413 => "Too Large", _ => "Not Found" };
        var disposition = name == null ? "" : $"Content-Disposition: attachment; filename*=UTF-8''{Uri.EscapeDataString(name)}\r\n";
        output.Write(Encoding.ASCII.GetBytes($"HTTP/1.1 {code} {reason}\r\nContent-Type: {type}\r\nContent-Length: {length}\r\n" +
            $"{disposition}Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n"));
    }

    public void Dispose()
    {
        _stop.Cancel();
        _listener.Stop();
        _stop.Dispose();
    }
}
