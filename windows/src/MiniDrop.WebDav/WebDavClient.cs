using System.Collections.Concurrent;
using System.Net;
using System.Net.Http.Headers;
using System.Text;
using System.Xml;
using MiniDrop.Domain;

namespace MiniDrop.WebDav;

/// <summary>
/// WebDAV 适配器。路径段一律百分号编码；PUT 携带 Content-Length。
/// PROPFIND 只请求 resourcetype/getetag/getlastmodified/getcontentlength。
/// </summary>
public sealed class WebDavClient : IDisposable
{
    public const string PropfindBody =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <D:propfind xmlns:D="DAV:">
          <D:prop>
            <D:resourcetype/>
            <D:getetag/>
            <D:getlastmodified/>
            <D:getcontentlength/>
          </D:prop>
        </D:propfind>
        """;

    // 不同操作复用 TCP 连接，每个请求单独填入当前账号的凭据。
    private static readonly HttpClientHandler Direct = new() { UseProxy = false, UseCookies = false };
    private static readonly HttpClientHandler SystemProxy = new() { UseProxy = true, UseCookies = false };
    private readonly WebDavOptions _options;
    private readonly HttpClient _http;
    private readonly HttpClient _uploadHttp;
    private readonly PropfindPager _pager = new();

    public RequestGate Gate { get; }

    public WebDavClient(WebDavOptions options, RequestGate? gate = null)
    {
        _options = options;
        Gate = gate ?? new RequestGate();
        var transport = options.UseSystemProxy ? SystemProxy : Direct;
        _http = new HttpClient(transport, disposeHandler: false) { Timeout = options.Timeout };
        _uploadHttp = new HttpClient(transport, disposeHandler: false) { Timeout = Timeout.InfiniteTimeSpan };
        _http.DefaultRequestHeaders.UserAgent.ParseAdd(options.UserAgent);
        _uploadHttp.DefaultRequestHeaders.UserAgent.ParseAdd(options.UserAgent);
    }

    /// <summary>
    /// 预授权：每个请求直接携带 Basic 凭据。
    /// 若依赖 HttpClient 的 401 挑战重放，PUT 的不可回读内容流会在重放时抛
    /// "The stream was already consumed"（§5.3 边读边算哈希）。
    /// </summary>
    private void AddAuth(HttpRequestMessage req)
    {
        var password = _options.PasswordProvider() ?? "";
        var token = Convert.ToBase64String(Encoding.UTF8.GetBytes($"{_options.Account}:{password}"));
        req.Headers.Authorization = new AuthenticationHeaderValue("Basic", token);
    }

    public static string NormalizeRootUrl(string url)
    {
        url = url.Trim();
        if (!url.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            throw new ArgumentException("只允许 HTTPS 根 URL", nameof(url));
        return url.EndsWith('/') ? url : url + "/";
    }

    public Uri AbsoluteUri(string relativePath)
    {
        var segments = relativePath.Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (segments.Length == 0)
            return new Uri(_options.RootUrl); // 根目录 PROPFIND 不产生双斜杠
        var encoded = string.Join("/", segments.Select(Uri.EscapeDataString));
        return new Uri(_options.RootUrl + encoded + (relativePath.EndsWith('/') ? "/" : ""));
    }

    // ---------- 操作 ----------

    public Task<DavResult> MkColAsync(string relativePath) => Gate.RunAsync(RequestKind.Mkcol, async () =>
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Parse("MKCOL"), AbsoluteUri(relativePath));
            AddAuth(req);
            using var resp = await _http.SendAsync(req).ConfigureAwait(false);
            return Classify(resp, expectBody: false);
        }
        catch (Exception e) { return FromException(e); }
    });

    /// <summary>确保目录存在；409（父目录缺失）时逐级创建后重试一次。</summary>
    public async Task<DavResult> EnsureDirectoryAsync(string relativeDir)
    {
        var result = await MkColAsync(relativeDir).ConfigureAwait(false);
        if (result.Ok || result.Status == DavStatus.NotFound)
            return result;
        if (result.HttpStatusCode == 409)
        {
            var segments = relativeDir.Split('/', StringSplitOptions.RemoveEmptyEntries);
            var acc = "";
            foreach (var seg in segments)
            {
                acc = acc.Length == 0 ? seg : acc + "/" + seg;
                await MkColAsync(acc).ConfigureAwait(false);
            }
            result = await MkColAsync(relativeDir).ConfigureAwait(false);
        }
        return result;
    }

    public async Task<DavResult> PutAsync(string relativePath, byte[] content, string contentType)
    {
        using var stream = new MemoryStream(content);
        return await PutCoreAsync(relativePath, stream, content.Length, contentType, null,
            CancellationToken.None, fileUpload: false).ConfigureAwait(false);
    }

    public Task<DavResult> PutAsync(string relativePath, Stream content, long length, string contentType,
        IProgress<long>? progress, CancellationToken ct) =>
        PutCoreAsync(relativePath, content, length, contentType, progress, ct, fileUpload: true);

    private async Task<DavResult> PutCoreAsync(string relativePath, Stream content, long length, string contentType,
        IProgress<long>? progress, CancellationToken ct, bool fileUpload) => await Gate.RunAsync(RequestKind.Put, async () =>
    {
        using var idle = CancellationTokenSource.CreateLinkedTokenSource(ct);
        if (fileUpload) idle.CancelAfter(_options.UploadIdleTimeout);
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Put, AbsoluteUri(relativePath));
            AddAuth(req);
            HttpContent httpContent = fileUpload
                ? new UploadContent(content, length, idle, _options.UploadIdleTimeout, progress)
                : new StreamContent(content, 64 * 1024);
            httpContent.Headers.ContentType = new MediaTypeHeaderValue(contentType);
            httpContent.Headers.ContentLength = length;
            req.Content = httpContent;
            if (progress is not null)
                req.Options.Set(new HttpRequestOptionsKey<IProgress<long>>("progress"), progress);
            using var resp = await (fileUpload ? _uploadHttp : _http).SendAsync(req,
                HttpCompletionOption.ResponseHeadersRead, fileUpload ? idle.Token : ct).ConfigureAwait(false);
            return Classify(resp, expectBody: false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException) when (fileUpload && idle.IsCancellationRequested)
        {
            return new DavResult(DavStatus.NetworkError, null, Detail: "upload stalled");
        }
        catch (Exception e) { return FromException(e); }
    }, ct).ConfigureAwait(false);

    /// <summary>读取已知对象，上限 maxBytes+1：超出即停止并拒绝。</summary>
    public async Task<(DavResult Result, byte[]? Content)> GetBytesAsync(string relativePath, long maxBytes) =>
        await Gate.RunAsync(RequestKind.GetMeta, async () =>
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, AbsoluteUri(relativePath));
            AddAuth(req);
            using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead).ConfigureAwait(false);
            var classified = Classify(resp, expectBody: true);
            if (!classified.Ok)
                return (classified, (byte[]?)null);
            var length = resp.Content.Headers.ContentLength;
            if (length.HasValue && length.Value > maxBytes)
                return (DavResult.NewOk((int)resp.StatusCode), (byte[]?)null); // 超限：结果为 Ok 但内容 null，由调用方判 TOO_LARGE

            var buffer = new MemoryStream();
            await using (var stream = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false))
            {
                var chunk = new byte[64 * 1024];
                long total = 0;
                int n;
                while ((n = await stream.ReadAsync(chunk).ConfigureAwait(false)) > 0)
                {
                    total += n;
                    if (total > maxBytes)
                        return (DavResult.NewOk((int)resp.StatusCode), (byte[]?)null);
                    buffer.Write(chunk, 0, n);
                }
            }
            return (DavResult.NewOk((int)resp.StatusCode), buffer.ToArray());
        }
        catch (Exception e) { return (FromException(e), (byte[]?)null); }
    }).ConfigureAwait(false);

    /// <summary>流式下载到目标流（下载 .part 用），带实时字节上限、进度与取消。</summary>
    public async Task<DavResult> GetStreamAsync(string relativePath, Stream destination,
        long size, IProgress<long>? progress, CancellationToken ct, long partStart = 0) =>
        await Gate.RunAsync(RequestKind.GetFile, async () =>
    {
        try
        {
            var offset = destination.Position - partStart;
            using var req = new HttpRequestMessage(HttpMethod.Get, AbsoluteUri(relativePath));
            if (offset > 0) req.Headers.Range = new RangeHeaderValue(offset, null);
            AddAuth(req);
            using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            if (resp.StatusCode == HttpStatusCode.PartialContent)
            {
                var range = resp.Content.Headers.ContentRange;
                if (offset <= 0 || range?.Unit != "bytes" || range.From != offset || range.To != size - 1 || range.Length != size)
                    return new DavResult(DavStatus.ProtocolError, 206, Detail: "invalid Content-Range");
            }
            else
            {
                var classified = Classify(resp, expectBody: true);
                if (!classified.Ok) return classified;
                if (offset > 0)
                {
                    // 服务端忽略 Range：仅重写当前对象，保留之前完整的块。
                    destination.SetLength(partStart);
                    destination.Position = partStart;
                    offset = 0;
                }
            }
            if (resp.Content.Headers.ContentLength is { } length && length > size - offset)
                return new DavResult(DavStatus.ProtocolError, (int)resp.StatusCode, Detail: "response exceeds size limit");

            await using var stream = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            using var idle = CancellationTokenSource.CreateLinkedTokenSource(ct);
            var buffer = new byte[64 * 1024];
            var lastPercent = -1;
            while (true)
            {
                idle.CancelAfter(_options.Timeout);
                var n = await stream.ReadAsync(buffer, idle.Token).ConfigureAwait(false);
                if (n == 0) break;
                if (n > size - offset)
                    return new DavResult(DavStatus.ProtocolError, (int)resp.StatusCode, Detail: "response exceeds size limit");
                await destination.WriteAsync(buffer.AsMemory(0, n), ct).ConfigureAwait(false);
                offset += n;
                var percent = (int)(offset * 100d / size);
                if (percent != lastPercent) progress?.Report(partStart + offset);
                lastPercent = percent;
            }
            return offset == size ? DavResult.NewOk((int)resp.StatusCode)
                : new DavResult(DavStatus.NetworkError, (int)resp.StatusCode, Detail: "incomplete response");
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch (IOException e) { return new DavResult(DavStatus.NetworkError, null, Detail: e.Message); }
        catch (Exception e) { return FromException(e); }
    }, ct).ConfigureAwait(false);

    public Task<DavResult> DeleteAsync(string relativePath) => Gate.RunAsync(RequestKind.Delete, async () =>
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Delete, AbsoluteUri(relativePath));
            AddAuth(req);
            using var resp = await _http.SendAsync(req).ConfigureAwait(false);
            var result = Classify(resp, expectBody: false);
            return result.Status == DavStatus.NotFound ? DavResult.NewOk((int)resp.StatusCode) : result;
        }
        catch (Exception e) { return FromException(e); }
    });

    /// <summary>分页 PROPFIND Depth:1；目录不存在返回空集合；分页聚合后返回。</summary>
    public async Task<(DavResult Result, IReadOnlyList<DavItem> Items)> PropfindDirAsync(string relativeDir)
    {
        var items = new List<DavItem>();
        var url = AbsoluteUri(relativeDir + "/");
        var visited = new HashSet<Uri>();
        while (visited.Count < 64 && visited.Add(url))
        {
            var (result, page) = await PropfindPageAsync(url).ConfigureAwait(false);
            if (!result.Ok)
            {
                if (visited.Count > 1 && result.Status == DavStatus.NotFound) break;
                return (result, Array.Empty<DavItem>());
            }
            items.AddRange(page.Items);
            var next = page.NextLink;
            if (next is null)
            {
                if (page.Items.Count >= PropfindPager.ServerPageSize) _pager.WarnedIncomplete = true;
                return (DavResult.NewOk(), items);
            }
            // 分页沿用当前账号，只跟随同源的下一页。
            if (!Uri.TryCreate(url, next, out var target) || target.Scheme != url.Scheme ||
                target.IdnHost != url.IdnHost || target.Port != url.Port || target.UserInfo.Length != 0) break;
            url = target;
        }
        return (new DavResult(DavStatus.ProtocolError, null), Array.Empty<DavItem>());
    }

    private async Task<(DavResult, MultistatusParser.Page)> PropfindPageAsync(Uri uri)
    {
        return await Gate.RunAsync(RequestKind.Propfind, async () =>
        {
            try
            {
                using var req = new HttpRequestMessage(new HttpMethod("PROPFIND"), uri);
                req.Headers.TryAddWithoutValidation("Depth", "1");
                AddAuth(req);
                req.Content = new StringContent(PropfindBody, Encoding.UTF8, "application/xml");
                using var resp = await _http.SendAsync(req).ConfigureAwait(false);
                var classified = Classify(resp, expectBody: true);
                if (classified.Status == DavStatus.NotFound)
                    return (classified, new MultistatusParser.Page([], null));
                if (!classified.Ok)
                    return (classified, new MultistatusParser.Page([], null));
                await using var body = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false);
                return (classified, MultistatusParser.Parse(body));
            }
            catch (XmlException)
            {
                return (DavResult.NewOk(null) with { Status = DavStatus.ProtocolError }, new MultistatusParser.Page([], null));
            }
            catch (Exception e)
            {
                return (FromException(e), new MultistatusParser.Page([], null));
            }
        }).ConfigureAwait(false);
    }

    // ---------- 分类 ----------

    private static DavResult Classify(HttpResponseMessage resp, bool expectBody)
    {
        var code = (int)resp.StatusCode;
        if (code is 200 or 201 or 204 or 207)
            return DavResult.NewOk(code);
        if (code == 404)
            return new DavResult(DavStatus.NotFound, code);
        if (code == 405 && resp.RequestMessage?.Method.Method == "MKCOL")
            return DavResult.NewExists(code); // MKCOL 已存在
        if (code is 401 or 403)
            return new DavResult(DavStatus.AuthError, code);
        if (code == 507)
            return new DavResult(DavStatus.QuotaError, code);
        if (code == 429 || (code == 503 && resp.Headers.RetryAfter is not null))
        {
            TimeSpan? retryAfter = null;
            if (resp.Headers.RetryAfter is { } ra)
            {
                retryAfter = ra.Delta ?? (ra.Date is { } d ? d - DateTimeOffset.UtcNow : null);
                if (retryAfter < TimeSpan.Zero) retryAfter = TimeSpan.Zero;
            }
            return new DavResult(DavStatus.RateLimited, code, retryAfter);
        }
        if (code >= 500)
            return new DavResult(DavStatus.ServerError, code);
        return new DavResult(DavStatus.ClientError, code);
    }

    private static DavResult FromException(Exception e)
    {
        // 递归取最内层异常：真实原因（DNS/代理/连接重置/TLS）在内层
        var root = e;
        while (root.InnerException is { } inner)
            root = inner;
        var kind = e is OperationCanceledException
            ? DavStatus.NetworkError
            : e is HttpRequestException ? DavStatus.NetworkError : DavStatus.ProtocolError;
        var detail = e is OperationCanceledException
            ? "timeout/cancelled"
            : $"{root.GetType().Name}: {root.Message}";
        return new DavResult(kind, null, Detail: detail);
    }

    public void Dispose()
    {
        _http.Dispose();
        _uploadHttp.Dispose();
    }
}

public enum RequestKind
{
    Propfind, GetMeta, GetFile, Put, Mkcol, Delete,
}

/// <summary>
/// 进程级请求闸门：元数据 GET 最大并发 2，上传串行；按操作类型计数（诊断用）。
/// </summary>
public sealed class RequestGate
{
    private readonly SemaphoreSlim _metadata = new(2, 2);
    private readonly SemaphoreSlim _upload = new(1, 1);
    private readonly ConcurrentDictionary<string, long> _counts = new();

    public async Task<T> RunAsync<T>(RequestKind kind, Func<Task<T>> op, CancellationToken ct = default)
    {
        var gate = kind == RequestKind.Put ? _upload : _metadata;
        await gate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            _counts.AddOrUpdate(kind.ToString(), 1, (_, v) => v + 1);
            return await op().ConfigureAwait(false);
        }
        finally
        {
            gate.Release();
        }
    }

    public IReadOnlyDictionary<string, long> SnapshotCounts() => new Dictionary<string, long>(_counts);

    public void ResetCounts() => _counts.Clear();
}
