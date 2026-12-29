using System.IO;
using System.Windows.Media.Imaging;

namespace MiniDrop.Windows.Infrastructure;

public static class ClipboardImageStore
{
    // Keep screenshots outside the OS temp directory: queued uploads must survive a restart.
    public static string Save(BitmapSource image, string directory)
    {
        Directory.CreateDirectory(directory);
        var name = $"截图-{DateTime.Now:yyyyMMdd-HHmmss}";
        var path = Path.Combine(directory, name + ".png");
        for (var i = 2; File.Exists(path); i++) path = Path.Combine(directory, $"{name}-{i}.png");
        try
        {
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(image));
            using var output = File.Create(path);
            encoder.Save(output);
            return path;
        }
        catch
        {
            try { File.Delete(path); } catch { }
            throw;
        }
    }
}
