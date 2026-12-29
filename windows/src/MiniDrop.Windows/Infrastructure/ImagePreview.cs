using System.IO;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace MiniDrop.Windows.Infrastructure;

public static class ImagePreview
{
    public static BitmapSource? Load(string path, int maxPixels) => Read(path, maxPixels).Bitmap;

    public static (BitmapSource? Bitmap, int Width, int Height) Read(string path, int maxPixels)
    {
        try
        {
            using var stream = File.OpenRead(path);
            var frame = BitmapFrame.Create(stream, BitmapCreateOptions.DelayCreation, BitmapCacheOption.None);
            var width = frame.PixelWidth;
            var height = frame.PixelHeight;
            var orientation = Orientation(frame);
            stream.Position = 0;
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            image.StreamSource = stream;
            if (Math.Max(width, height) > maxPixels)
            {
                if (width >= height) image.DecodePixelWidth = maxPixels;
                else image.DecodePixelHeight = maxPixels;
            }
            image.EndInit();
            image.Freeze();
            var transform = orientation switch
            {
                2 => new Matrix(-1, 0, 0, 1, 0, 0),
                3 => new Matrix(-1, 0, 0, -1, 0, 0),
                4 => new Matrix(1, 0, 0, -1, 0, 0),
                5 => new Matrix(0, 1, 1, 0, 0, 0),
                6 => new Matrix(0, 1, -1, 0, 0, 0),
                7 => new Matrix(0, -1, -1, 0, 0, 0),
                8 => new Matrix(0, -1, 1, 0, 0, 0),
                _ => Matrix.Identity,
            };
            if (transform.IsIdentity) return (image, width, height);
            var rotated = new TransformedBitmap(image, new MatrixTransform(transform));
            rotated.Freeze();
            return orientation >= 5 ? (rotated, height, width) : (rotated, width, height);
        }
        catch { return default; }
    }

    private static int Orientation(BitmapFrame frame)
    {
        var query = frame.Decoder switch
        {
            JpegBitmapDecoder => "/app1/ifd/{ushort=274}",
            TiffBitmapDecoder => "/ifd/{ushort=274}",
            _ => null,
        };
        if (query is null) return 1;
        try { return (frame.Metadata as BitmapMetadata)?.GetQuery(query) is ushort orientation ? orientation : 1; }
        catch (Exception ex) when (ex is NotSupportedException or IOException or System.Runtime.InteropServices.COMException)
        {
            return 1;
        }
    }
}
