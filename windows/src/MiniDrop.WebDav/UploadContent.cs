using System.Net;

namespace MiniDrop.WebDav;

/// <summary>Renew the upload deadline only when a chunk has been written. The caller owns the source stream.</summary>
internal sealed class UploadContent(Stream source, long length, CancellationTokenSource idle,
    TimeSpan idleTimeout, IProgress<long>? progress) : HttpContent
{
    protected override bool TryComputeLength(out long computedLength)
    {
        computedLength = length;
        return true;
    }

    protected override Task SerializeToStreamAsync(Stream stream, TransportContext? context) =>
        SerializeToStreamAsync(stream, context, idle.Token);

    protected override async Task SerializeToStreamAsync(Stream stream, TransportContext? context,
        CancellationToken cancellationToken)
    {
        using var linked = CancellationTokenSource.CreateLinkedTokenSource(idle.Token, cancellationToken);
        var buffer = new byte[64 * 1024];
        long sent = 0;
        while (sent < length)
        {
            var count = (int)Math.Min(buffer.Length, length - sent);
            var read = await source.ReadAsync(buffer.AsMemory(0, count), linked.Token).ConfigureAwait(false);
            if (read == 0) throw new EndOfStreamException("Upload source ended before Content-Length");
            await stream.WriteAsync(buffer.AsMemory(0, read), linked.Token).ConfigureAwait(false);
            idle.CancelAfter(idleTimeout);
            sent += read;
            progress?.Report(sent);
        }
    }
}
