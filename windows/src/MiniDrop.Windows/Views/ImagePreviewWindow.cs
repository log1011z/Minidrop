using System.Diagnostics;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using MiniDrop.Windows.Infrastructure;

namespace MiniDrop.Windows.Views;

public partial class ImagePreviewWindow : Window
{
    private readonly IReadOnlyList<(string Path, string Name)> _images;
    private int _index;
    private bool _loading;
    private string CurrentPath => _images[_index].Path;
    private Point? _drag;
    private double _zoom = 1;
    private bool _fit = true;
    private Vector _offset;
    private Point Center => new(Viewport.ActualWidth / 2, Viewport.ActualHeight / 2);
    private double FitScale => Math.Min(1, Math.Min(Viewport.ActualWidth / Picture.Width, Viewport.ActualHeight / Picture.Height));

    public ImagePreviewWindow(string path, string name, List<(string Path, string Name)>? images = null)
    {
        InitializeComponent();
        var selected = images?.FindIndex(item => string.Equals(item.Path, path, StringComparison.OrdinalIgnoreCase)) ?? -1;
        _images = selected < 0 ? [(path, name)] : images!;
        _index = Math.Max(0, selected);
        Title = name;
        Navigation.Visibility = _images.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        Width = Math.Min(Width, SystemParameters.WorkArea.Width);
        Height = Math.Min(Height, SystemParameters.WorkArea.Height);
        Loaded += async (_, _) => await LoadImageAsync();
    }

    public async Task LoadImageAsync()
    {
        if (_loading) return;
        _loading = true;
        Title = _images[_index].Name;
        if (_images.Count > 1) Title = $"{_index + 1} / {_images.Count}  ·  {Title}";
        Previous.IsEnabled = _index > 0;
        Next.IsEnabled = _index + 1 < _images.Count;
        ZoomControls.IsEnabled = false;
        Status.Text = "正在加载图片…";
        Status.Visibility = Visibility.Visible;
        Picture.Source = null;
        Details.Text = "";
        var (bitmap, width, height) = await Task.Run(() => ImagePreview.Read(CurrentPath, 4096));
        _loading = false;
        if (bitmap is null)
        {
            Status.Text = "无法预览此图片，可以使用其他应用打开";
            return;
        }
        Status.Visibility = Visibility.Collapsed;
        Picture.Source = bitmap;
        Picture.Width = width;
        Picture.Height = height;
        ZoomControls.IsEnabled = true;
        Fit();
    }

    public async Task MoveByAsync(int step)
    {
        if (_loading || _index + step < 0 || _index + step >= _images.Count) return;
        _index += step;
        await LoadImageAsync();
    }

    private async void Previous_Click(object sender, RoutedEventArgs e) => await MoveByAsync(-1);
    private async void Next_Click(object sender, RoutedEventArgs e) => await MoveByAsync(1);

    private void Fit()
    {
        _fit = true;
        _offset = new Vector();
        UpdateTransform();
    }

    private void ZoomAt(double zoom, Point pivot)
    {
        if (Picture.Source is null) return;
        _fit = false;
        var next = Math.Clamp(zoom, Math.Min(0.1, FitScale), 8);
        var cursor = pivot - Center;
        _offset = cursor - (cursor - _offset) * (next / _zoom);
        _zoom = next;
        UpdateTransform();
    }

    private void UpdateTransform()
    {
        if (Picture.Source is not BitmapSource bitmap || Viewport.ActualWidth <= 0 || Viewport.ActualHeight <= 0) return;
        if (_fit) _zoom = FitScale;
        var width = Picture.Width * _zoom;
        var height = Picture.Height * _zoom;
        var maxX = Math.Max(0, (width - Viewport.ActualWidth) / 2);
        var maxY = Math.Max(0, (height - Viewport.ActualHeight) / 2);
        _offset.X = Math.Clamp(_offset.X, -maxX, maxX);
        _offset.Y = Math.Clamp(_offset.Y, -maxY, maxY);
        Picture.RenderTransform = new MatrixTransform(_zoom, 0, 0, _zoom,
            Center.X - width / 2 + _offset.X, Center.Y - height / 2 + _offset.Y);
        Viewport.Cursor = maxX > 0 || maxY > 0 ? Cursors.Hand : Cursors.Arrow;
        ZoomLabel.Content = $"{_zoom * 100:0}%";
        Details.Text = (_images.Count > 1 ? $"{_index + 1} / {_images.Count}  ·  " : "") + $"{Picture.Width:0} × {Picture.Height:0}";
        Details.ToolTip = bitmap.PixelWidth < Picture.Width ? $"预览分辨率 {bitmap.PixelWidth} × {bitmap.PixelHeight}" : null;
    }

    private void Viewport_SizeChanged(object sender, SizeChangedEventArgs e) => UpdateTransform();
    private void Fit_Click(object sender, RoutedEventArgs e) => Fit();
    private void Original_Click(object sender, RoutedEventArgs e) => ZoomAt(1, Center);
    private void ZoomOut_Click(object sender, RoutedEventArgs e) => ZoomAt(_zoom / 1.25, Center);
    private void ZoomIn_Click(object sender, RoutedEventArgs e) => ZoomAt(_zoom * 1.25, Center);

    private void Viewport_MouseWheel(object sender, MouseWheelEventArgs e)
    {
        ZoomAt(_zoom * Math.Pow(1.2, e.Delta / 120d), e.GetPosition(Viewport));
        e.Handled = true;
    }

    private void Viewport_Down(object sender, MouseButtonEventArgs e)
    {
        if (Picture.Source is null) return;
        if (e.ClickCount == 2)
        {
            if (_zoom > FitScale + 0.001) Fit();
            else ZoomAt(FitScale < 1 ? 1 : 2, e.GetPosition(Viewport));
            return;
        }
        _drag = e.GetPosition(Viewport);
        Viewport.CaptureMouse();
    }

    private void Viewport_Move(object sender, MouseEventArgs e)
    {
        if (_drag is not { } from || e.LeftButton != MouseButtonState.Pressed || !Viewport.IsMouseCaptured) return;
        var to = e.GetPosition(Viewport);
        _offset += to - from;
        _drag = to;
        UpdateTransform();
    }

    private void Viewport_Up(object sender, MouseButtonEventArgs e)
    {
        _drag = null;
        Viewport.ReleaseMouseCapture();
    }

    private void Preview_KeyDown(object sender, KeyEventArgs e)
    {
        switch (e.Key)
        {
            case Key.Escape: Close(); break;
            case Key.Left: Previous_Click(sender, e); break;
            case Key.Right: Next_Click(sender, e); break;
            case Key.D0 or Key.NumPad0: Fit(); break;
            case Key.D1 or Key.NumPad1: ZoomAt(1, Center); break;
            case Key.Add or Key.OemPlus: ZoomAt(_zoom * 1.25, Center); break;
            case Key.Subtract or Key.OemMinus: ZoomAt(_zoom / 1.25, Center); break;
            case Key.C when Keyboard.Modifiers == ModifierKeys.Control: Copy_Click(sender, e); break;
            default: return;
        }
        e.Handled = true;
    }

    private void Copy_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Clipboard.SetFileDropList(new System.Collections.Specialized.StringCollection { CurrentPath });
            Details.Text = "已复制文件";
        }
        catch { Details.Text = "无法复制文件"; }
    }

    private void Open_Click(object sender, RoutedEventArgs e)
    {
        try { Process.Start(new ProcessStartInfo(CurrentPath) { UseShellExecute = true })?.Dispose(); }
        catch { Details.Text = "请检查文件关联"; }
    }
}
