using MiniDrop.Domain;
using MiniDrop.Storage;

namespace MiniDrop.Application;

public sealed record SendResult(bool Ok, string? ErrorText, string? MessageId = null)
{
    public static SendResult Success(string messageId) => new(true, null, messageId);
    public static SendResult Fail(string text) => new(false, text);
}

/// <summary>
/// 入队（§5.1）：校验 → 生成 ULID/UUID → 单事务写 messages+files+queued job → 唤醒 pump。
/// 纯文字消息也建立 job。
/// </summary>
public sealed class SendService(
    Database db,
    Func<AppOptions> options,
    IUploadTrigger trigger,
    IDiagLog log)
{
    public Task<SendResult> EnqueueTextAsync(string text)
    {
        var trimmed = text?.Trim() ?? "";
        if (trimmed.Length == 0)
            return Task.FromResult(SendResult.Fail("内容为空"));
        if (System.Text.Encoding.UTF8.GetByteCount(text!) > Limits.MaxTextBytes)
            return Task.FromResult(SendResult.Fail("文字太长，请缩短后重试"));

        return EnqueueAsync(text!, []);
    }

    public Task<SendResult> EnqueueFilesAsync(IReadOnlyList<string> paths, string? text = null,
        string? versionOf = null, bool keepName = false)
    {
        if (paths.Count == 0)
            return Task.FromResult(SendResult.Fail("没有文件"));
        if (versionOf is not null && paths.Count != 1)
            return Task.FromResult(SendResult.Fail("回传新版只能选择一个文件"));
        if (paths.Count > Limits.MaxFiles)
            return Task.FromResult(SendResult.Fail($"一次最多 {Limits.MaxFiles} 个文件"));
        if (text is not null && System.Text.Encoding.UTF8.GetByteCount(text) > Limits.MaxTextBytes)
            return Task.FromResult(SendResult.Fail("文字太长，请缩短后重试"));

        var maxBytes = options().MaxFileBytes;
        var infos = new List<(string Path, long Size, long MtimeMs)>(paths.Count);
        foreach (var p in paths)
        {
            try
            {
                var fi = new FileInfo(p);
                if (!MessageJson.IsValidFileName(fi.Name))
                    return Task.FromResult(SendResult.Fail("文件名不支持，请改名后重试"));
                if (!fi.Exists)
                    return Task.FromResult(SendResult.Fail("文件不存在：" + p));
                if (fi.Length > maxBytes)
                    return Task.FromResult(SendResult.Fail($"单个文件不能超过 {FormatBytes(maxBytes)}"));
                // 可读性检查
                using var fs = fi.OpenRead();
                infos.Add((fi.FullName, fi.Length, new DateTimeOffset(fi.LastWriteTimeUtc).ToUnixTimeMilliseconds()));
            }
            catch (Exception)
            {
                return Task.FromResult(SendResult.Fail("文件不可读：" + p));
            }
        }

        return EnqueueAsync(string.IsNullOrWhiteSpace(text) ? null : text, infos, versionOf, keepName);
    }

    private Task<SendResult> EnqueueAsync(string? text, IReadOnlyList<(string Path, long Size, long MtimeMs)> files,
        string? versionOf = null, bool keepName = false)
    {
        var opt = options();
        var id = Ulid.New();
        var month = UlidClock.MonthOf(id);
        var now = JobDao.Now();
        var bytesTotal = files.Sum(f => f.Size);

        var fileRows = files.Select((f, i) => new FileRow(
            FileId: Guid.NewGuid().ToString("D"),
            MessageId: id,
            Idx: i,
            Name: Path.GetFileName(f.Path),
            Size: f.Size,
            Mime: MimeMap.FromPath(f.Path),
            Sha256: null,
            Dir: Direction.Out,
            SourcePath: f.Path,
            SourceModifiedAt: f.MtimeMs,
            CachePath: null,
            State: FileStates.Pending,
            ChunkSize: f.Size > Limits.ChunkSize ? Limits.ChunkSize : 0)).ToList();

        var result = db.Write(tx =>
        {
            var dao = new FileDao(db);
            if (versionOf is not null)
            {
                var history = dao.Versions(versionOf, tx);
                var source = history.FirstOrDefault(r => r.File.FileId == versionOf);
                if (source is null) return SendResult.Fail("原文件已删除或过期");
                if (source.JobState is not null) return SendResult.Fail("请先完成原文件的投递");
                if (history[0].File.VersionNumber == int.MaxValue) return SendResult.Fail("版本号已达上限");
                fileRows[0] = fileRows[0] with
                {
                    Name = keepName ? source.File.Name : fileRows[0].Name,
                    Mime = keepName ? source.File.Mime : fileRows[0].Mime,
                    VersionRoot = source.File.VersionRoot ?? source.File.FileId,
                    VersionNumber = history[0].File.VersionNumber + 1,
                };
            }
            new MessageDao(db).Insert(tx, new MessageRow(
                id, month, opt.DeviceId.ToString("D"), opt.DeviceName,
                now, string.IsNullOrWhiteSpace(text) ? null : text, Direction.Out, now));
            foreach (var f in fileRows)
                dao.Insert(tx, f);
            new JobDao(db).Insert(tx, new JobRow(
                id, JobState.Queued, 0, null, 0, bytesTotal, null, null, now, now));
            return SendResult.Success(id);
        });
        if (!result.Ok) return Task.FromResult(result);

        log.Info("send", $"enqueued type={(files.Count > 0 ? "files+text" : "text")} files={files.Count}");
        trigger.Wake();
        return Task.FromResult(result);
    }

    internal static string FormatBytes(long bytes)
    {
        return bytes switch
        {
            >= 1024L * 1024 * 1024 => $"{bytes / (1024.0 * 1024 * 1024):0.#} GB",
            >= 1024L * 1024 => $"{bytes / (1024.0 * 1024):0.#} MB",
            >= 1024 => $"{bytes / 1024.0:0.#} KB",
            _ => $"{bytes} B",
        };
    }
}

/// <summary>常见扩展名 → MIME（发送时写入消息 JSON，接收端据此选择打开方式）。</summary>
public static class MimeMap
{
    private static readonly Dictionary<string, string> Map = new(StringComparer.OrdinalIgnoreCase)
    {
        [".pdf"] = "application/pdf",
        [".png"] = "image/png",
        [".jpg"] = "image/jpeg",
        [".jpeg"] = "image/jpeg",
        [".gif"] = "image/gif",
        [".webp"] = "image/webp",
        [".svg"] = "image/svg+xml",
        [".bmp"] = "image/bmp",
        [".txt"] = "text/plain",
        [".md"] = "text/markdown",
        [".csv"] = "text/csv",
        [".json"] = "application/json",
        [".xml"] = "application/xml",
        [".html"] = "text/html",
        [".htm"] = "text/html",
        [".doc"] = "application/msword",
        [".docx"] = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        [".xls"] = "application/vnd.ms-excel",
        [".xlsx"] = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        [".ppt"] = "application/vnd.ms-powerpoint",
        [".pptx"] = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        [".zip"] = "application/zip",
        [".7z"] = "application/x-7z-compressed",
        [".rar"] = "application/vnd.rar",
        [".gz"] = "application/gzip",
        [".mp3"] = "audio/mpeg",
        [".wav"] = "audio/wav",
        [".flac"] = "audio/flac",
        [".ogg"] = "audio/ogg",
        [".mp4"] = "video/mp4",
        [".mov"] = "video/quicktime",
        [".mkv"] = "video/x-matroska",
        [".avi"] = "video/x-msvideo",
    };

    public static string? FromPath(string path)
    {
        var ext = Path.GetExtension(path);
        return ext.Length > 0 && Map.TryGetValue(ext, out var mime) ? mime : null;
    }
}

/// <summary>上传泵唤醒接口（Windows: UploadPump 自身；Android: WorkManager）。</summary>
public interface IUploadTrigger
{
    void Wake();
}
