using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using MiniDrop.Application;
using MiniDrop.Domain;
using MiniDrop.Storage;
using MiniDrop.WebDav;
using MiniDrop.Windows;
using MiniDrop.Windows.ViewModels;
using MiniDrop.Windows.Views;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        try { RunChecks(args); return 0; }
        catch (Exception error)
        {
            Console.Error.WriteLine(error);
            return 1;
        }
    }

    private static void RunChecks(string[] args)
    {
        var artifactDir = Path.GetFullPath(args.FirstOrDefault() ?? "artifacts/ui");
        Directory.CreateDirectory(artifactDir);
        var tempDir = Path.Combine(Path.GetTempPath(), "MiniDrop.UiChecks." + Guid.NewGuid());
        SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext());
        var app = new App(startServices: false);
        app.InitializeComponent(); // Load the actual production styles; do not run application startup.
        using var db = new Database(Path.Combine(tempDir, "checks.db"));
        var options = new AppOptions { DeviceId = Guid.NewGuid(), DeviceName = "Desktop", DownloadDir = tempDir };
        var transfers = new TransferRegistry();
        var log = new NullLog();
        WebDavClient Dav() => new(new WebDavOptions { RootUrl = "https://example.invalid/MiniDrop/", Account = "", PasswordProvider = () => null });
        var mutex = new SyncMutex();
        var pump = new UploadPump(db, Dav, transfers, log);
        var sync = new SyncCoordinator(db, Dav, () => options, mutex, log);
        var maintenance = new MaintenanceService(db, Dav, () => options, mutex, sync, log);
        Services.Configure(db, () => options, new SendService(db, () => options, pump, log), sync, maintenance,
            new DeleteService(db, Dav, () => options, sync, transfers, log),
            new DownloadService(db, Dav, () => options, transfers, log), pump, transfers);
        var now = DateTimeOffset.UtcNow;
        db.Write(tx =>
        {
            for (var i = 0; i < 320; i++)
            {
                var at = now.AddSeconds(-i);
                var id = Ulid.NewAt(at.ToUnixTimeMilliseconds());
                var text = i switch
                {
                    0 => "随手记录，随时取用。\n拖选一段文字，或打开 https://example.com/docs?q=1。",
                    1 => string.Join("\n", Enumerable.Repeat("这是一段较长的分享文字，用来检查展开、收起和连续滚动时的布局。", 20))
                        + "\n周五要用的会议终稿已整理好，请查看附件。",
                    2 => "本周的资料已经整理好了。",
                    _ => string.Join("\n", Enumerable.Repeat($"第 {i + 1} 条记录 · 不同高度的卡片也能连续滚动。", 1 + i % 4)),
                };
                new MessageDao(db).Insert(tx, new MessageRow(id, UlidClock.MonthOf(id), options.DeviceId.ToString(),
                    i % 2 == 0 ? "我的电脑" : "我的手机", at.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'"), text,
                    i % 2 == 0 ? Direction.Out : Direction.In, JobDao.Now()));
                if (i == 2)
                {
                    foreach (var (name, index) in new[] { ("项目资料与讨论纪要.pdf", 0), ("下周的工作计划.xlsx", 1) })
                        new FileDao(db).Insert(tx, new FileRow(Guid.NewGuid().ToString(), id, index, name,
                            128 * 1024 * (index + 1), null, null, Direction.In, null, null, null, FileStates.Remote));
                }
            }
        });
        app.ApplyTheme("Light");
        var vm = new MainViewModel(() => true);
        var modifiers = ModifierKeys.None;
        var window = new MainWindow(vm, () => modifiers) { App = app };
        var root = (FrameworkElement)window.Content;
        var list = (ListBox)window.FindName("TimelineList");
        void Layout(double width = 560, double height = 740)
        {
            root.Measure(new Size(width, height));
            root.Arrange(new Rect(0, 0, width, height));
            root.UpdateLayout();
            var frame = new DispatcherFrame();
            Dispatcher.CurrentDispatcher.BeginInvoke(DispatcherPriority.ApplicationIdle, () => frame.Continue = false);
            Dispatcher.PushFrame(frame);
            root.UpdateLayout();
        }
        void Capture(string name, int width, int height, FrameworkElement? page = null)
        {
            if (page is null) Layout(width, height);
            else
            {
                page.Measure(new Size(width, height));
                page.Arrange(new Rect(0, 0, width, height));
                page.UpdateLayout();
            }
            var bitmap = new RenderTargetBitmap(width, height, 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(page ?? root);
            var encoder = new PngBitmapEncoder();
            encoder.Frames.Add(BitmapFrame.Create(bitmap));
            using var output = File.Create(Path.Combine(artifactDir, name));
            encoder.Save(output);
        }
        Layout();
        Check(ReferenceEquals(Services.Db, db) && app.MainWindow == window, "UI checks must stay on the isolated database");
        var scroll = Descendants(list).OfType<ScrollViewer>().First();
        Check(VirtualizingPanel.GetScrollUnit(list) == ScrollUnit.Pixel, "Timeline must scroll by pixels");
        scroll.ScrollToVerticalOffset(37);
        Layout();
        Check(Math.Abs(scroll.VerticalOffset - 37) < 1, $"Expected 37 pixel offset, got {scroll.VerticalOffset}");
        var realized = vm.Timeline.Count(message => list.ItemContainerGenerator.ContainerFromItem(message) != null);
        Check(realized < 60, $"Expected virtualization, got {realized} realized cards");
        var existing = vm.Timeline[1];
        existing.TextExpanded = true;
        vm.ReloadFromDb();
        Check(ReferenceEquals(existing, vm.Timeline[1]) && existing.TextExpanded, "Refresh must reuse expanded cards");
        existing.TextExpanded = false;
        scroll.ScrollToVerticalOffset(600);
        Layout();
        var offset = scroll.VerticalOffset;
        vm.ReloadFromDb();
        Layout();
        Check(Math.Abs(scroll.VerticalOffset - offset) < 1, "Unchanged refresh must preserve scroll offset");
        var originalCard = vm.Timeline.First(message => list.ItemContainerGenerator.ContainerFromItem(message) is FrameworkElement element
            && element.TranslatePoint(new Point(), scroll).Y + element.ActualHeight > 0);
        var originalTop = ((FrameworkElement)list.ItemContainerGenerator.ContainerFromItem(originalCard)).TranslatePoint(new Point(), scroll).Y;
        var addedId = Ulid.NewAt(now.AddMinutes(1).ToUnixTimeMilliseconds());
        db.Write(tx => new MessageDao(db).Insert(tx, new MessageRow(addedId, UlidClock.MonthOf(addedId), options.DeviceId.ToString(),
            "新的投递", JobDao.Now(), "阅读旧消息时收到的新内容", Direction.In, JobDao.Now())));
        vm.ReloadFromDb();
        Layout();
        var updatedTop = ((FrameworkElement)list.ItemContainerGenerator.ContainerFromItem(originalCard)).TranslatePoint(new Point(), scroll).Y;
        Check(Math.Abs(updatedTop - originalTop) < 2, $"New shares must preserve the reading anchor: {originalTop} -> {updatedTop}");
        var newLabel = (TextBlock)window.FindName("BackLabel");
        Check(newLabel.Text == "1 条新投递", "The first unread item must be counted");
        var batch = Enumerable.Range(2, 19).Select(i => Ulid.NewAt(now.AddMinutes(i).ToUnixTimeMilliseconds())).ToList();
        db.Write(tx =>
        {
            foreach (var id in batch)
                new MessageDao(db).Insert(tx, new MessageRow(id, UlidClock.MonthOf(id), options.DeviceId.ToString(),
                    "新投递", JobDao.Now(), "本次刷新的消息", Direction.In, JobDao.Now()));
        });
        vm.ReloadFromDb();
        Layout();
        Check(newLabel.Text == "20 条新投递", $"New badge must count every arrival in a batch, got {newLabel.Text}");
        var batchTop = ((FrameworkElement)list.ItemContainerGenerator.ContainerFromItem(originalCard)).TranslatePoint(new Point(), scroll).Y;
        Check(Math.Abs(batchTop - originalTop) < 2, "Batch arrivals must preserve the visible card and pixel offset");
        Capture("desktop-new-batch.png", 560, 740);
        db.Write(tx => { foreach (var id in batch) new MessageDao(db).Delete(tx, id); });
        vm.ReloadFromDb();
        Layout();
        Check(newLabel.Text == "1 条新投递", "Deleted unread items must leave the badge");
        ((Button)window.FindName("BackToTop")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        Layout();
        Check(scroll.VerticalOffset < 2, "The new-item badge must return to the newest share");
        Capture("desktop.png", 560, 740);
        var selectable = Descendants(list).OfType<MiniDrop.Windows.Views.SelectableMessageText>()
            .First(body => body.MessageText.Contains("https://example.com"));
        var paragraph = (System.Windows.Documents.Paragraph)selectable.Document.Blocks.FirstBlock;
        Check(paragraph.Inlines.OfType<System.Windows.Documents.Hyperlink>().Single().NavigateUri.AbsoluteUri == "https://example.com/docs?q=1",
            "Message links must preserve the URL without trailing punctuation");
        var run = paragraph.Inlines.OfType<System.Windows.Documents.Run>().First(r => r.Text.Length >= 4);
        selectable.Selection.Select(run.ContentStart, run.ContentStart.GetPositionAtOffset(4)!);
        Check(selectable.Selection.Text == run.Text[..4] && selectable.IsReadOnly && selectable.IsDocumentEnabled,
            "Message text must allow partial selection without becoming editable");
        var links = MiniDrop.Windows.Views.SelectableMessageText.WebLinks("中文https://example.com/a?q=1&b=2，另见 (https://example.com/wiki/A_(B)). www.example.org!").ToArray();
        Check(links.Select(link => link.Url).SequenceEqual(new[] { "https://example.com/a?q=1&b=2", "https://example.com/wiki/A_(B)", "https://www.example.org" }),
            "Web links must handle Chinese punctuation, balanced parentheses, queries and www addresses");
        var bar = Descendants(list).OfType<System.Windows.Controls.Primitives.ScrollBar>().First(b => b.Orientation == Orientation.Vertical && b.ActualHeight > 0);
        var thumb = Descendants(bar).OfType<System.Windows.Controls.Primitives.Thumb>().First();
        Console.WriteLine($"Scrollbar: {bar.ActualWidth}x{bar.ActualHeight}; thumb: {thumb.ActualWidth}x{thumb.ActualHeight}; maximum={bar.Maximum}; viewport={bar.ViewportSize}");
        scroll.ScrollToVerticalOffset(290);
        Layout();
        Capture("desktop-files.png", 560, 740);
        scroll.ScrollToBottom();
        Layout();
        Check(vm.Timeline.Count == 321, "Scrolling near the bottom must append older local records");
        scroll.ScrollToTop();
        Layout();
        Capture("desktop-narrow.png", 400, 680);
        Check(Descendants(list).OfType<MiniDrop.Windows.Views.SelectableMessageText>().All(body => body.ActualWidth < list.ActualWidth - 60),
            "Selectable bodies must resize to the narrow viewport without clipping cards");
        Check(existing.ShowTextToggle, "Long messages must expose their expansion control");
        using (var keys = new HwndSource(new HwndSourceParameters("MiniDrop isolated input") { WindowStyle = 0 }))
        {
            var item = (ListBoxItem)list.ItemContainerGenerator.ContainerFromItem(existing);
            Check(item.Focusable && item.ContextMenu != null, "Keyboard navigation must expose card actions");
            void Press(UIElement target, Key key) => target.RaiseEvent(new KeyEventArgs(
                Keyboard.PrimaryDevice, keys, Environment.TickCount, key) { RoutedEvent = Keyboard.PreviewKeyDownEvent });
            Press(item, Key.Space);
            Check(existing.TextExpanded, "Space must expand long text on a focused card");
            Press(item, Key.Space);
            Check(!existing.TextExpanded, "Space must collapse long text");
            modifiers = ModifierKeys.Control;
            Press(item, Key.D);
            Check(existing.IsFavorite, "Ctrl+D must favorite the current card");
            Press(item, Key.D);
            Check(!existing.IsFavorite, "Ctrl+D must also remove a favorite");
            var attachment = new FileItemViewModel { Name = "报告.pdf" };
            string? operation = null;
            attachment.QuickActionRequested += (_, action) => operation = action;
            existing.Files.Add(attachment);
            Press(item, Key.S);
            Check(operation == "download", "Ctrl+S on an incoming file must download it without opening it");
            existing.HasText = false;
            Press(item, Key.C);
            Check(operation == "copy", "Ctrl+C on a file-only card must copy the attachment");
            existing.HasText = true;
            existing.Files.Clear();
            modifiers = ModifierKeys.None;
            var searchInput = (TextBox)window.FindName("SearchBox");
            Press(searchInput, Key.Down);
            Check(ReferenceEquals(list.SelectedItem, vm.Timeline[0]), "Arrow down must select the first search result");
            vm.SearchText = "第 286 条记录";
            Layout();
            var match = vm.Timeline.Single();
            Check(match.IsFilterResult, "Local search should expose a context action on the result");
            var resultItem = (ListBoxItem)list.ItemContainerGenerator.ContainerFromIndex(0);
            modifiers = ModifierKeys.Control;
            Press(resultItem, Key.Enter);
            modifiers = ModifierKeys.None;
            Layout();
            Check(!vm.IsFiltering && list.SelectedItem is MessageViewModel target && target.Id == match.Id
                && list.SelectedIndex == 286 && vm.Timeline[287].Text.Contains("第 287 条记录"),
                "Ctrl+Enter must locate a result beyond the first local page, with surrounding cards");
            var located = (FrameworkElement)list.ItemContainerGenerator.ContainerFromIndex(list.SelectedIndex);
            var position = located.TranslatePoint(new Point(), scroll).Y;
            Check(position >= -1 && position < scroll.ViewportHeight, $"Context target is outside the visible area at {position}");
            Capture("desktop-context.png", 560, 740);
            scroll.ScrollToTop();
            Layout();
        }
        Check(vm.SendCommand.CanExecute(null) == false, "Empty drafts must not enable Send");
        var tabs = (ListBox)window.FindName("FilterTabs");
        tabs.SelectedIndex = 2;
        Layout();
        Check(vm.Filter == TimelineFilter.Files && vm.Timeline.Count == 1, "File tab must show only messages with attachments");
        var note = vm.Timeline.Single();
        vm.ToggleFavoriteCommand.Execute(note);
        tabs.SelectedIndex = 4;
        Layout();
        Check(vm.Timeline.Single().IsFavorite, "Favorites must survive tab switches");
        Check(vm.FooterText == "找到 1 条本地投递", "Filtered footer must show the local result count");
        vm.InputText = "这是讨论稿，稍后在手机上确认。";
        Capture("desktop-favorites.png", 560, 740);
        app.ApplyTheme("Dark");
        Capture("desktop-dark.png", 560, 740);
        var selectedPath = Path.Combine(artifactDir, "desktop-favorites.png");
        var viewer = new ImagePreviewWindow(selectedPath, "投递预览.png", [
            (Path.Combine(artifactDir, "desktop-narrow.png"), "窄屏预览.png"), (selectedPath, "投递预览.png")]);
        var previewRoot = (FrameworkElement)viewer.Content;
        Capture("loading.png", 680, 480, previewRoot);
        ReliabilityChecks.Wait(viewer.LoadImageAsync());
        Capture("preview.png", 680, 480, previewRoot);
        var zoom = (Button)viewer.FindName("ZoomLabel");
        Check(zoom.Content.ToString() != "100%", "Large images must fit the window");
        zoom.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        Check(zoom.Content.ToString() == "100%", "Original size must restore 100% zoom");
        Check(viewer.Title.StartsWith("2 / 2") && !((Button)viewer.FindName("Next")).IsEnabled,
            "Gallery must open at the selected attachment");
        ReliabilityChecks.Wait(viewer.MoveByAsync(-1));
        Capture("preview-gallery.png", 400, 480, previewRoot);
        Check(viewer.Title.EndsWith("窄屏预览.png") && zoom.Content.ToString() != "100%" &&
            !((Button)viewer.FindName("Previous")).IsEnabled && ((Image)viewer.FindName("Picture")).Width == 400,
            "Switching images must reset zoom and update both navigation boundaries");
        ReliabilityChecks.Wait(viewer.MoveByAsync(1));
        Check(viewer.Title.EndsWith("投递预览.png") && ((Image)viewer.FindName("Picture")).Width == 560,
            "Returning to the selected image must restore the matching original");
        vm.SearchText = "资料";
        Capture("desktop-search.png", 560, 600);
        var highlights = Descendants(list).OfType<TextBlock>().SelectMany(label => label.Inlines.OfType<System.Windows.Documents.Run>());
        Check(highlights.Any(r => r.Text == "资料" && r.Background != null), "File name matches must be highlighted");
        Check(Descendants(list).OfType<TextBlock>().Any(label => label.TextWrapping == TextWrapping.Wrap
            && SearchHighlight.GetValue(label) == "项目资料与讨论纪要.pdf"),
            "A matching file name must wrap so its highlighted ending stays visible");
        var resultBody = Descendants(list).OfType<SelectableMessageText>().Single(b => b.MessageText.Contains("本周的资料"));
        Check(((System.Windows.Documents.Paragraph)resultBody.Document.Blocks.FirstBlock).Inlines
                .OfType<System.Windows.Documents.Run>().Any(r => r.Text == "资料" && r.Background != null),
            "Message body matches must be highlighted");
        vm.SearchText = "EXAMPLE";
        Check(vm.Timeline.Count == 0, "Search must remain scoped to the current favorites tab");
        tabs.SelectedIndex = 0;
        Layout();
        var linkBody = Descendants(list).OfType<SelectableMessageText>().First(b => b.MessageText.Contains("https://example.com"));
        var highlightedLink = ((System.Windows.Documents.Paragraph)linkBody.Document.Blocks.FirstBlock).Inlines
            .OfType<System.Windows.Documents.Hyperlink>().Single();
        Check(highlightedLink.NavigateUri.AbsoluteUri == "https://example.com/docs?q=1" &&
              highlightedLink.Inlines.OfType<System.Windows.Documents.Run>().Any(r => r.Text == "example" && r.Background != null),
            "A matching URL must keep its target and original case");
        Capture("desktop-search-link.png", 560, 600);
        vm.SearchText = "会议终稿";
        Capture("desktop-search-excerpt.png", 400, 600);
        var excerpt = Descendants(list).OfType<SelectableMessageText>().Single(b => b.MessageText.Contains("会议终稿"));
        string DisplayedText() => new System.Windows.Documents.TextRange(
            excerpt.Document.ContentStart, excerpt.Document.ContentEnd).Text;
        Check(DisplayedText().StartsWith("… 周五要用的会议终稿") && excerpt.MessageText.StartsWith("这是一段"),
            "A match beyond the collapsed preview must be visible without changing the original");
        vm.Timeline.Single().ToggleTextCommand.Execute(null);
        Layout();
        Check(DisplayedText().StartsWith("这是一段") && DisplayedText().Contains("会议终稿"),
            "Expanding an excerpt must show the entire text");
        vm.SearchText = "电脑";
        Layout();
        Check(Descendants(list).OfType<TextBlock>().Where(b => b.Name == "DeviceName")
                .SelectMany(b => b.Inlines.OfType<System.Windows.Documents.Run>())
                .Any(r => r.Text == "电脑" && r.Background != null), "Device name must show a match");
        vm.SearchText = "找不到的文件";
        Check(vm.StatusText == "" && vm.FooterText == "找到 0 条本地投递", "Stale action text must clear on a new search");
        Capture("desktop-search-empty.png", 400, 510);
        Check(vm.Timeline.Count == 0, "Unmatched searches must return an empty list");
        vm.ClearFilter();
        app.ApplyTheme("Light");
        Layout();
        Check(vm.Timeline.Count == 200 && tabs.SelectedIndex == 0 && vm.InputText.StartsWith("这是"), "Reset must restore all messages and keep draft");
        using (var keys = new HwndSource(new HwndSourceParameters("MiniDrop batch") { WindowStyle = 0 }))
        {
            void ClickCard(int index)
            {
                var item = (ListBoxItem)list.ItemContainerGenerator.ContainerFromIndex(index);
                item.RaiseEvent(new MouseButtonEventArgs(Mouse.PrimaryDevice, Environment.TickCount, MouseButton.Left)
                    { RoutedEvent = Mouse.PreviewMouseDownEvent });
            }
            void KeyPress(Key key) => list.RaiseEvent(new KeyEventArgs(Keyboard.PrimaryDevice, keys, Environment.TickCount, key)
                { RoutedEvent = Keyboard.PreviewKeyDownEvent });
            list.UnselectAll();
            scroll.ScrollToTop();
            Layout();
            modifiers = ModifierKeys.Control;
            ClickCard(1);
            Check(list.SelectedItems.Count == 1 && list.SelectionMode == SelectionMode.Multiple, "Ctrl+click must enter multi-select");
            modifiers = ModifierKeys.Shift;
            ClickCard(3);
            Check(list.SelectedItems.Count == 3 && list.SelectedItems.Cast<MessageViewModel>().Any(m => m.Id == note.Id),
                $"Shift+click must include the range, got {list.SelectedItems.Count} selected");
            var summary = (TextBlock)window.FindName("SelectionSummary");
            Check(summary.Text.Contains("3 条") && summary.Text.Contains("2 个附件"), "Multi-select must report visible file totals");
            Capture("selection.png", 560, 740);
            app.ApplyTheme("Dark");
            Capture("selection-narrow.png", 400, 680);
            app.ApplyTheme("Light");
            var remove = ConfirmationWindow.ForDeletion(list.SelectedItems.Cast<MessageViewModel>().ToArray(), 1);
            var removePage = (FrameworkElement)remove.Content;
            removePage.Measure(new Size(392, double.PositiveInfinity));
            Capture("selection-delete.png", 392, (int)Math.Ceiling(removePage.DesiredSize.Height), removePage);
            remove.Close();
            modifiers = ModifierKeys.Control;
            KeyPress(Key.D);
            Check(vm.Timeline.Skip(1).Take(3).All(m => m.IsFavorite) && list.SelectionMode == SelectionMode.Single,
                "Bulk favorite must include every selected card and leave multi-select");
            ((Button)window.FindName("SelectModeButton")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            KeyPress(Key.A);
            Check(list.SelectedItems.Count == vm.Timeline.Count, "Ctrl+A must select the loaded timeline");
            modifiers = ModifierKeys.None;
            KeyPress(Key.Escape);
            Check(list.SelectedItems.Count == 0 && list.SelectionMode == SelectionMode.Single && vm.InputText.StartsWith("这是"),
                "Escape must restore the composer and the unsent draft");
        }
        vm.InputText = "";
        var startupLink = Path.Combine(tempDir, "login", "MiniDrop.lnk");
        var saved = new MiniDrop.Windows.Infrastructure.AppSettings { Account = "desktop@example.com", DownloadDir = tempDir };
        SettingsViewModel TestOptions() => new(() => saved.Copy(), s => saved = s, () => "placeholder", startupLink);
        var prefs = TestOptions();
        Check(!prefs.StartWithWindows && !prefs.UseSystemProxy, "Startup and proxy must default to off");
        prefs.StartWithWindows = prefs.UseSystemProxy = true;
        Check(!File.Exists(startupLink) && prefs.SaveAsync("", window).GetAwaiter().GetResult().Ok, "Only Save should enable startup");
        dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell")!)!;
        dynamic link = shell.CreateShortcut(startupLink);
        prefs = TestOptions();
        Check(prefs.StartWithWindows && prefs.UseSystemProxy && (string)link.Arguments == "--background" &&
            string.Equals((string)link.TargetPath, Environment.ProcessPath, StringComparison.OrdinalIgnoreCase),
            "Saved startup must run this executable in the background");
        prefs.StartWithWindows = prefs.UseSystemProxy = false;
        Check(prefs.SaveAsync("", window).GetAwaiter().GetResult().Ok && !File.Exists(startupLink) && !saved.UseSystemProxy,
            "Disabling startup removes only the test startupLink");
        var lan = new LanWindow([new LanAdapter("测试热点", System.Net.IPAddress.Loopback)]);
        var lanPage = (FrameworkElement)lan.Content;
        var url = ((TextBlock)lan.FindName("Address")).Text;
        Check(url.StartsWith("http://127.0.0.1:") && ((Image)lan.FindName("Code")).Source != null, "LAN must display a QR code for the bound endpoint");
        Capture("lan.png", 546, 550, lanPage);
        var demoPath = Path.Combine(tempDir, "项目资料与讨论纪要.docx");
        File.WriteAllBytes(demoPath, new byte[640 * 1024]);
        lan.AddFiles([demoPath, demoPath]);
        Check(((ItemsControl)lan.FindName("Shared")).Items.Count == 1, "LAN must skip duplicate paths");
        app.ApplyTheme("Dark");
        Layout();
        lanPage.InvalidateMeasure();
        Capture("lan-dark.png", 546, 550, lanPage);
        lan.Close();
        app.ApplyTheme("Light");
        var offline = new LanWindow([]);
        Check(!((Button)offline.FindName("PickFiles")).IsEnabled, "Offline LAN should disable sharing");
        Capture("lan-offline.png", 470, 456, (FrameworkElement)offline.Content);
        offline.Close();
        var settingsVm = new SettingsViewModel(() => new MiniDrop.Windows.Infrastructure.AppSettings
        {
            DeviceName = "我的电脑", DownloadDir = @"D:\Downloads\MiniDrop", Account = "desktop@example.com", Theme = "Light",
        }, _ => { }, () => "placeholder");
        var settingsWindow = new SettingsWindow(settingsVm);
        var settings = (FrameworkElement)settingsWindow.Content;
        var nav = (ListBox)settingsWindow.FindName("Navigation");
        Capture("settings.png", 608, 526, settings);
        nav.SelectedIndex = 1;
        Capture("preferences.png", 608, 526, settings);
        var themes = (ComboBox)settingsWindow.FindName("ThemeChoice");
        var lightText = ((SolidColorBrush)settings.FindResource("TextFillColorPrimaryBrush")).Color;
        themes.SelectedValue = "Dark";
        Capture("preferences-dark.png", 608, 526, settings);
        Check(settingsVm.Theme == "Dark" && ((SolidColorBrush)settings.FindResource("TextFillColorPrimaryBrush")).Color != lightText,
            "Selecting a new theme must preview it before saving");
        themes.SelectedValue = "Light";
        nav.SelectedIndex = 2;
        Capture("maintenance.png", 608, 526, settings);
        settingsWindow.ShowShortcuts();
        Capture("shortcuts.png", 608, 526, settings);
        var shortcuts = (StackPanel)settingsWindow.FindName("ShortcutPanel");
        var connection = (StackPanel)settingsWindow.FindName("ConnectionPanel");
        var sendKey = shortcuts.Children.OfType<ContentControl>().Single(row => row.Content?.ToString() == "普通输入框发送");
        Check(nav.SelectedIndex == 3 && shortcuts.Visibility == Visibility.Visible && connection.Visibility == Visibility.Collapsed
            && sendKey.Tag?.ToString() == "Enter", "Shortcut help must open without covering other settings");
        settingsVm.SendWithCtrlEnter = true;
        var settingsScroll = (ScrollViewer)settingsWindow.FindName("ContentScroll");
        settingsScroll.ScrollToBottom();
        Capture("shortcuts-narrow.png", 500, 360, settings);
        Check(sendKey.Tag?.ToString() == "Ctrl+Enter" && settingsScroll.ScrollableHeight > 0 &&
             settingsScroll.HorizontalOffset == 0, "Shortcut help must show the current setting and fit narrow windows");
        themes.SelectedValue = "Dark";
        settingsWindow.Close();
        Layout();
        Check(((SolidColorBrush)root.FindResource("TextFillColorPrimaryBrush")).Color == lightText,
            "Closing settings without saving must restore the prior appearance");
        for (var i = vm.Timeline.Count; i < 5000; i++)
            vm.Timeline.Add(new MessageViewModel { Id = $"older-{i}", Text = "更早的投递", HasText = true });
        Layout();
        var visibleCards = window.RefreshVisibleTransfers();
        Check(visibleCards is > 0 and < 60, "Transfer updates must be limited to realized cards");
        var samples = new List<double>();
        for (var i = 0; i < 11; i++)
        {
            var watch = System.Diagnostics.Stopwatch.StartNew();
            window.RefreshVisibleTransfers();
            samples.Add(watch.Elapsed.TotalMilliseconds);
        }
        Console.WriteLine($"Transfer updates: {visibleCards}/{vm.Timeline.Count} cards, median {samples.Order().ElementAt(5):F3} ms");
        var unconfigured = new MainViewModel(() => false);
        unconfigured.Timeline.Clear();
        unconfigured.ShowLoadOlder = false;
        var setupWindow = new MainWindow(unconfigured) { App = app };
        Capture("setup.png", 560, 740, (FrameworkElement)setupWindow.Content);
        vm.StatusText = "";
        vm.Timeline.Clear();
        vm.ShowLoadOlder = false;
        Capture("desktop-empty.png", 560, 740);
        var bitmapDraft = BitmapSource.Create(2, 2, 96, 96, PixelFormats.Bgra32, null,
            new byte[] { 0, 0, 255, 255, 0, 255, 0, 255, 255, 0, 0, 255, 255, 255, 255, 255 }, 8);
        var pasteData = new DataObject(DataFormats.Bitmap, bitmapDraft);
        window.PasteIntoDraft(pasteData, tempDir);
        Check(vm.Attachments.Count == 1 && vm.Attachments[0].IsTemporary, "Pasting a screenshot must create a draft attachment");
        var screenshotPath = vm.Attachments[0].Path;
        var cameraPhoto = Path.Combine(tempDir, "camera.jpg");
        var pixels = BitmapSource.Create(64, 32, 96, 96, PixelFormats.Bgr24, null, new byte[64 * 32 * 3], 64 * 3);
        var metadata = new BitmapMetadata("jpg");
        metadata.SetQuery("/app1/ifd/{ushort=274}", (ushort)6);
        var jpeg = new JpegBitmapEncoder();
        jpeg.Frames.Add(BitmapFrame.Create(pixels, null, metadata, null));
        using (var output = File.Create(cameraPhoto)) jpeg.Save(output);
        var photo = MiniDrop.Windows.Infrastructure.ImagePreview.Read(cameraPhoto, 32);
        Check(photo is { Width: 32, Height: 64, Bitmap: { IsFrozen: true, PixelWidth: 16, PixelHeight: 32 } },
            "EXIF camera rotation must preserve original dimensions and orient the thumbnail");
        var previewBitmap = MiniDrop.Windows.Infrastructure.ImagePreview.Load(screenshotPath, 512);
        Check(previewBitmap is { IsFrozen: true, PixelWidth: 2 }, "Local screenshot must decode into a reusable thumbnail");
        Check(MiniDrop.Windows.Infrastructure.ImagePreview.Load(Path.Combine(tempDir, "missing.png"), 512) is null,
            "Missing images must return a preview fallback");
        var imageVm = new FileItemViewModel
        {
            Name = "截图.png", FileId = "preview-test", IsImage = true,
            ActionText = "下载图片", SizeText = "1.3 MB", StateText = "云端"
        };
        var previewMessage = new MessageViewModel { Id = "preview-card", DeviceName = "我的电脑", HasText = true, Text = "图片支持点击放大预览" };
        previewMessage.Files.Add(imageVm);
        vm.Timeline.Add(previewMessage);
        Capture("desktop-remote-image.png", 400, 680);
        var imageTarget = Descendants(list).OfType<Button>().Single(b => b.Name == "ImageTarget" && b.DataContext == imageVm);
        Check(imageTarget.Visibility == Visibility.Collapsed &&
              Descendants(list).OfType<Button>().Any(b => b.DataContext == imageVm && Equals(b.Content, "下载图片") && b.ActualWidth > 0),
            "Remote images must offer a download action without an empty thumbnail area");
        imageVm.IsLocal = true;
        imageVm.Thumbnail = previewBitmap;
        imageVm.PreviewLabel = "";
        imageVm.ActionText = "预览";
        imageVm.StateText = "已下载";
        Capture("desktop-image-preview.png", 560, 740);
        Capture("desktop-image-preview-narrow.png", 400, 680);
        Check(imageTarget.Visibility == Visibility.Visible && imageTarget.ActualHeight > 0,
            "Downloading an image must reveal its preview in the existing card");
        vm.Timeline.Clear();
        using (var input = File.OpenRead(screenshotPath))
        {
            var decoded = new PngBitmapDecoder(input, BitmapCreateOptions.None, BitmapCacheOption.OnLoad);
            Check(decoded.Frames[0].PixelWidth == 2 && decoded.Frames[0].PixelHeight == 2, "Screenshot must remain a readable PNG");
        }
        var sampleFile = Path.Combine(tempDir, "项目资料与讨论纪要.pdf");
        File.WriteAllBytes(sampleFile, new byte[1024 * 128]);
        vm.AddAttachments([sampleFile]);
        vm.InputText = "这张截图和附件是同一条消息的说明。";
        Layout();
        var draftImage = Descendants(root).OfType<Image>().First(i => i.Name == "DraftThumbnail" &&
            i.DataContext is DraftAttachment { IsImage: true });
        var deadline = DateTime.UtcNow.AddSeconds(3);
        while (draftImage.Source is null && DateTime.UtcNow < deadline) ReliabilityChecks.Wait(Task.Delay(10));
        Check(draftImage.Source is BitmapSource { PixelWidth: 2 }, "Image draft must show a thumbnail before sending");
        Capture("desktop-composer.png", 560, 740);
        Capture("desktop-composer-narrow.png", 400, 680);
        Capture("desktop-compact.png", 400, 440);
        options.MaxFileBytes = 64 * 1024;
        vm.RefreshDraft();
        Check(!vm.SendCommand.CanExecute(null) && vm.Attachments.Count(a => a.HasIssue) == 1
            && vm.DraftSummary.Contains("64 KB"), "Draft must identify the oversize file and current limit before sending");
        Capture("desktop-draft-limit.png", 400, 520);
        Check(((ScrollViewer)window.FindName("AttachmentScroll")).VerticalOffset > 0,
            "The invalid file must scroll into view in a compact draft");
        options.MaxFileBytes = Limits.DefaultMaxFileBytes;
        vm.RefreshDraft();
        Check(vm.SendCommand.CanExecute(null) && !vm.HasDraftIssue, "Raising the limit should unlock the draft");
        var missing = Path.Combine(tempDir, "临时文件.txt");
        vm.AddAttachments([missing]);
        Check(!vm.SendCommand.CanExecute(null) && vm.DraftSummary.Contains("文件不存在"), "A missing file must block the draft");
        File.WriteAllText(missing, "已恢复");
        vm.RefreshDraft();
        Check(vm.SendCommand.CanExecute(null) && vm.Attachments.Count == 3 && vm.InputText.Contains("同一条"),
            "Restoring the file must unlock sending without dropping other attachments or the caption");
        vm.RemoveAttachmentCommand.Execute(vm.Attachments.Last());
        var summaryButton = (Button)window.FindName("DraftSummaryButton");
        var draftTray = (ScrollViewer)window.FindName("AttachmentScroll");
        var editor = (TextBox)window.FindName("InputBox");
        var shortcut = (TextBlock)window.FindName("ShortcutHint");
        summaryButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        Check(draftTray.Visibility == Visibility.Collapsed && vm.Attachments.Count == 2,
            "Collapsing attachments must keep every draft file");
        using (var keys = new HwndSource(new HwndSourceParameters("MiniDrop draft keys") { WindowStyle = 0 }))
        {
            KeyEventArgs PressEditor(UIElement target, Key key)
            {
                var args = new KeyEventArgs(Keyboard.PrimaryDevice, keys, Environment.TickCount, key)
                    { RoutedEvent = Keyboard.PreviewKeyDownEvent };
                target.RaiseEvent(args);
                return args;
            }
            var draft = vm.InputText;
            modifiers = ModifierKeys.Control | ModifierKeys.Shift;
            PressEditor(window, Key.E);
            modifiers = ModifierKeys.None;
            Capture("desktop-expanded-compact.png", 400, 440);
            Check(((Button)window.FindName("EmptyAction")).Visibility == Visibility.Collapsed &&
                  ((Border)window.FindName("EmptyIcon")).Visibility == Visibility.Collapsed,
                "A large draft in a short window must not crop the empty-state illustration or button");
            Check(editor.ActualHeight > 100 && shortcut.Text == "Ctrl+Enter 发送",
                "Expanding a compact draft must give it more room and label its shortcut");
            Check(!PressEditor(editor, Key.Enter).Handled && vm.InputText == draft && vm.Attachments.Count == 2,
                "Unmodified Enter in the expanded editor must not send");
            summaryButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
            Capture("desktop-expanded.png", 560, 740);
            Check(((Border)window.FindName("EmptyIcon")).Visibility == Visibility.Collapsed,
                "Empty-state content must fit the remaining space above draft files");
            Check(editor.ActualHeight > 240 && draftTray.Visibility == Visibility.Visible, "Expanded draft must adapt to a taller window");
            PressEditor(window, Key.Escape);
            Layout(560, 740);
            Check(editor.ActualHeight <= 122 && shortcut.Text == "Enter 发送" && vm.InputText == draft,
                "Esc must restore the send preference and preserve all text");
        }
        vm.RemoveAttachmentCommand.Execute(vm.Attachments[0]);
        Check(!File.Exists(screenshotPath), "Removing an unsent screenshot must remove its temporary file");
        vm.Attachments.Clear();
        vm.InputText = new string('中', Limits.MaxTextBytes / 3) + "a";
        Check(!vm.TextTooLong && vm.SendCommand.CanExecute(null), "The UTF-8 limit is inclusive");
        var longText = "会议记录\r\n" + string.Concat(Enumerable.Repeat("设计评审及附件说明，保留全部原文和换行。\r\n", 2200));
        vm.InputText = longText;
        Capture("desktop-long-text.png", 400, 680);
        Check(vm.TextTooLong && !vm.SendCommand.CanExecute(null), "Excess text must expose conversion before send");
        ReliabilityChecks.Wait(vm.AttachTextAsync(sampleFile));
        Check(vm.InputText == longText && vm.Attachments.Count == 0, "A failed conversion must preserve the original text");
        ReliabilityChecks.Wait(vm.AttachTextAsync(tempDir));
        var textFile = vm.Attachments.Single();
        Check(vm.InputText == "" && vm.SendCommand.CanExecute(null) && textFile.IsTemporary &&
              textFile.Name.EndsWith(".txt") && File.ReadAllText(textFile.Path) == longText,
            "Conversion must preserve all lines and stage the file for review");
        vm.RemoveAttachmentCommand.Execute(textFile);
        Check(!File.Exists(textFile.Path), "Discarding a converted draft must remove its temporary file");
        var inputBox = (TextBox)window.FindName("InputBox");
        inputBox.Text = "before after";
        inputBox.Select(7, 5);
        window.PasteIntoDraft(new DataObject(DataFormats.UnicodeText, "pasted"));
        Check(inputBox.Text == "before pasted", "Text paste must replace the current selection");
        inputBox.SelectAll();
        window.PasteIntoDraft(new DataObject(DataFormats.UnicodeText, "https://example.com/阅读?q=1"), appendText: true);
        Check(inputBox.Text == "before pasted\r\nhttps://example.com/阅读?q=1" && vm.StatusText != "粘贴失败，请重试",
            "Browser links dropped onto the timeline must be appended, keeping the existing selection intact");
        inputBox.Text = "第一行\r\n";
        window.PasteIntoDraft(new DataObject(DataFormats.UnicodeText, "第二行"), appendText: true);
        Check(inputBox.Text == "第一行\r\n第二行", "Dropping text must avoid redundant blank lines");
        // Render everyday content using the same cards, commands and template as the stress cases.
        vm.InputText = "已更新进度表，手机上也能查看。";
        vm.StatusText = "";
        vm.LastRefresh = "上次刷新 " + DateTime.Now.ToString("HH:mm");
        MessageViewModel Example(int minutes, string text, bool outgoing = false)
        {
            var at = now.AddMinutes(-minutes);
            var id = Ulid.NewAt(at.ToUnixTimeMilliseconds());
            var message = MessageViewModel.From(new TimelineRow(new MessageRow(id, UlidClock.MonthOf(id),
                options.DeviceId.ToString(), outgoing ? "我的电脑" : "我的手机", at.ToString("O"), text,
                outgoing ? Direction.Out : Direction.In, JobDao.Now()), null));
            vm.Timeline.Add(message);
            return message;
        }
        var filesCard = Example(2, "下午讨论用的资料，带上最新的版本。");
        void ExampleFile(string name, long size, string state)
        {
            var id = Guid.NewGuid().ToString();
            var file = new FileItemViewModel { Name = name, FileId = id, SizeText = MainViewModel.FormatBytes(size) };
            file.RefreshState(new FileRow(id, filesCard.Id, filesCard.Files.Count, name, size, null, null,
                Direction.In, null, null, null, state));
            filesCard.Files.Add(file);
        }
        ExampleFile("设计方案.pdf", 1340000, FileStates.Remote);
        ExampleFile("进度表.xlsx", 86400, FileStates.Remote);
        filesCard.Files[0].VersionLabel = "v3";
        Example(9, "设计参考\nhttps://example.com/design", true).IsFavorite = true;
        Example(43, "明早 9 点在展厅碰面，记得带相机和充电器。");
        scroll.ScrollToTop();
        Layout();
        Capture("minidrop.png", 560, 740);
        var overlay = (Border)window.FindName("DropOverlay");
        overlay.Visibility = Visibility.Visible;
        Capture("desktop-drop.png", 400, 440);
        overlay.Visibility = Visibility.Collapsed;
        vm.SyncIssue = new(ErrorCodes.Auth, false);
        Capture("sync-auth.png", 400, 600);
        var syncNotice = (Border)window.FindName("SyncNotice");
        var syncAction = (Button)window.FindName("SyncAction");
        Check(syncNotice.Visibility == Visibility.Visible && syncAction.Content.Equals("检查设置"),
            "An authentication problem must show the settings action");
        vm.SyncIssue = new(ErrorCodes.Server, true);
        Capture("sync-server.png", 560, 740);
        Check(syncAction.Content.Equals("重试"), "A temporary failure must offer retry");
        ((Button)window.FindName("DismissSync")).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        Layout();
        Check(syncNotice.Visibility == Visibility.Collapsed && vm.Timeline.Contains(filesCard),
            "Dismissing a notice must leave the user's timeline intact");
        Button CurrentFileTarget() => Descendants(list).OfType<Button>().Single(button =>
            button.Name == "FileTarget" && ReferenceEquals(button.DataContext, filesCard.Files[0]));
        var fileTarget = CurrentFileTarget();
        var dividers = Descendants(list).OfType<Border>().Where(border => border.Name == "FileSeparator").ToList();
        Check(dividers.Count == 2 && dividers[0].Visibility == Visibility.Collapsed && dividers[1].ActualHeight > 0,
            "File groups need one divider between two attachments");
        Check(fileTarget.ActualWidth > 180 && fileTarget.ActualHeight >= 38 &&
              fileTarget.Command == filesCard.Files[0].ActionCommand,
            "Clicks on the icon or filename must use the primary file action");
        Capture("minidrop-wide.png", 1280, 760);
        var center = list.TranslatePoint(new Point(list.ActualWidth / 2, 0), root).X;
        Check(list.ActualWidth <= 960 && Math.Abs(center - 640) < 2, "Wide windows must center the reading column");
        var deletion = ConfirmationWindow.ForDeletion(filesCard, localOnly: false);
        var confirmPage = (FrameworkElement)deletion.Content;
        confirmPage.Measure(new Size(392, double.PositiveInfinity));
        Capture("delete.png", 392, (int)Math.Ceiling(confirmPage.DesiredSize.Height), confirmPage);
        Check(((Button)deletion.FindName("CancelButton")) is { IsDefault: true, IsCancel: true } &&
              ((TextBlock)deletion.FindName("Details")).Text.Contains("2 个附件") &&
              ((TextBlock)deletion.FindName("Description")).Text.Contains("所有设备"),
            "Deletion must name the attachments and scope and default to cancel");
        app.ApplyTheme("Dark");
        Capture("minidrop-dark.png", 560, 740);
        var localDeletion = ConfirmationWindow.ForDeletion(filesCard, localOnly: true);
        var localPage = (FrameworkElement)localDeletion.Content;
        localPage.Measure(new Size(392, double.PositiveInfinity));
        Capture("delete-local.png", 392, (int)Math.Ceiling(localPage.DesiredSize.Height), localPage);
        Check(((TextBlock)localDeletion.FindName("Description")).Text.Contains("本机") &&
              ((Button)localDeletion.FindName("ActionButton")).Content.ToString() == "移除",
            "Removing a pending job must explain that the change is local");
        app.ApplyTheme("Light");
        filesCard.Files[0].Busy = true;
        filesCard.Files[0].Progress = 62;
        Capture("minidrop-compact.png", 400, 680);
        Check(!CurrentFileTarget().IsEnabled, "An in-flight file action must not start a second transfer");
        filesCard.Files[0].Busy = false;
        Layout(400, 680);
        Check(CurrentFileTarget().IsEnabled, "The file target should reactivate after transfer");
        filesCard.Files[0].Busy = true;
        vm.HasUploadFailures = true;
        vm.ShowLoadOlder = true;
        var failure = vm.Timeline[1];
        failure.ApplyJob(new JobRow(failure.Id, JobState.Failed, 1, null, 0, 0, ErrorCodes.Auth, null, JobDao.Now(), JobDao.Now()));
        Capture("minidrop-retry.png", 400, 680);
        Check(Descendants(list).OfType<Button>().Any(b => b.Content?.ToString() == "检查设置" && b.Visibility == Visibility.Visible),
            "Authentication failures must provide a direct path to settings");
        var retryAt = DateTimeOffset.Now.AddMinutes(2);
        failure.ApplyJob(new JobRow(failure.Id, JobState.RetryWait, 1, retryAt.ToUnixTimeMilliseconds(), 0, 0,
            ErrorCodes.Server, null, JobDao.Now(), JobDao.Now()));
        vm.HasUploadFailures = false;
        Capture("minidrop-wait.png", 400, 680);
        Check(failure.StatusText.Contains(retryAt.ToString(retryAt.Date == DateTime.Today ? "HH:mm:ss" : "MM/dd HH:mm"))
              && failure.RetryLabel == "立即重试" && !failure.HasError && !failure.NeedsCredentials,
            "A scheduled retry must show its local time and allow an immediate retry");
        failure.ApplyJob(null);
        Check(!failure.NeedsCredentials && !failure.ShowRetry, "Published shares should hide retry and settings actions");
        Check(tabs.ActualWidth >= 6 * 47, "The sixth tab must fit next to the history action at minimum width");
        filesCard.Files[0].Busy = false;
        vm.HasUploadFailures = true;
        vm.InputText = "";
        var missingSource = new FileItemViewModel { Name = "报价清单.pdf", FileId = Guid.NewGuid().ToString(), SizeText = "96 KB" };
        var pendingFile = new FileRow(missingSource.FileId, failure.Id, 0, missingSource.Name, 98304, null, null,
            Direction.Out, Path.Combine(tempDir, missingSource.Name), null, null, FileStates.Pending);
        missingSource.RefreshState(pendingFile);
        failure.Files.Add(missingSource);
        failure.ApplyJob(new JobRow(failure.Id, JobState.Failed, 1, null, 0, 98304, ErrorCodes.SourceMissing,
            "找不到「报价清单.pdf」，请还原到原位置后重试", JobDao.Now(), JobDao.Now()));
        Capture("minidrop-missing.png", 560, 740);
        Capture("minidrop-missing-narrow.png", 400, 680);
        Check(failure.ErrorText.Contains(missingSource.Name) && missingSource.ActionText == "查看原位置" && !missingSource.CanUseFile,
            "Source failures should identify the attachment and show its original location");
        missingSource.RefreshState(pendingFile with { State = FileStates.Uploaded }, hasJob: true);
        Check(missingSource.SourceUnavailable, "A pending publication still needs the original source after its file PUT");
        missingSource.RefreshState(pendingFile with { State = FileStates.Uploaded });
        Check(!missingSource.SourceUnavailable && missingSource.ActionText == "下载并打开", "Published copies should remain downloadable");
        Console.WriteLine($"UI checks passed: pixel offsets, virtualization ({realized} cards), refresh state, reading anchor, long text, normal/narrow/empty layouts.");
        Console.WriteLine(artifactDir);
        var origin = Guid.NewGuid().ToString();
        var selectedId = Guid.NewGuid().ToString();
        var editPath = Path.Combine(tempDir, "毕业论文.docx");
        File.WriteAllBytes(editPath, new byte[2726298]);
        var notes = new[] { "论文初稿", "修订摘要和目录", "补充实验数据" };
        for (var n = 1; n <= 3; n++)
        {
            var at = now.AddHours((n - 3) * 25 - 1);
            var mid = Ulid.NewAt(at.ToUnixTimeMilliseconds());
            var fid = n == 1 ? origin : n == 3 ? selectedId : Guid.NewGuid().ToString();
            new MessageDao(db).Insert(null, new MessageRow(mid, UlidClock.MonthOf(mid), options.DeviceId.ToString(),
                n == 2 ? "我的手机" : "我的电脑", at.ToString("O"), notes[n - 1], Direction.In, JobDao.Now()));
            new FileDao(db).Insert(null, new FileRow(fid, mid, 0, "毕业论文.docx", (15 + 3 * n) * 104858,
                null, null, Direction.In, null, null, n == 3 ? editPath : null,
                n == 3 ? FileStates.Cached : FileStates.Remote, null, n == 1 ? null : origin, n));
        }
        vm.Filter = TimelineFilter.Files;
        vm.InputText = "";
        vm.SyncIssue = null;
        vm.ClearAttachmentsCommand.Execute(null);
        scroll.ScrollToTop();
        Capture("versions-folded.png", 560, 740);
        Capture("versions-folded-narrow.png", 400, 680);
        var visibleRevision = vm.Timeline.SelectMany(m => m.Files).Single(f => f.Name == "毕业论文.docx");
        Check(visibleRevision.FileId == selectedId && visibleRevision.VersionLabel == "v3" &&
              Descendants(list).OfType<Button>().Any(b => b.Name == "VersionButton" && b.DataContext == visibleRevision && b.ActualWidth > 0),
            "The timeline must show one latest attachment with a working version button");
        vm.SearchText = notes[0];
        var oldId = vm.Timeline.Single().Id;
        var context = vm.ShowContext(oldId);
        Check(context >= 0 && vm.Timeline[context].Files.Single().FileId == origin,
            "Jumping from search must reveal the requested old version");
        vm.Filter = TimelineFilter.Files;
        var versions = new FileVersionsWindow(vm, selectedId);
        var page = (FrameworkElement)versions.Content;
        void CaptureVersions(string file, int width = 536)
        {
            page.UpdateLayout();
            page.InvalidateMeasure();
            page.Measure(new Size(width, 720));
            Capture(file + ".png", width, (int)Math.Ceiling(page.DesiredSize.Height), page);
        }
        void ClickVersionButton(string name) =>
            ((Button)versions.FindName(name)).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        CaptureVersions("versions");
        var restores = Descendants(page).OfType<Button>().Where(b => b.Content?.ToString() == "恢复" && b.Visibility == Visibility.Visible).ToList();
        Check(restores.Count == 2, "Only older versions offer restore");
        restores[0].RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        CaptureVersions("versions-restore");
        Check(((TextBlock)versions.FindName("EditTitle")).Text.Contains("v2 恢复为 v4"), "Restore must append after v3");
        Descendants(page).OfType<Button>().First(b => b.Content?.ToString() == "取消").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        ClickVersionButton("ReturnButton");
        ((TextBox)versions.FindName("Note")).Text = "补充结论和参考文献";
        CaptureVersions("versions-edit");
        app.ApplyTheme("Dark");
        CaptureVersions("versions-dark", 400);
        vm.InputText = "保留投递箱里的草稿";
        ClickVersionButton("Confirm");
        CaptureVersions("versions-queued");
        var newest = vm.Versions(origin).First();
        Check(newest is { File.VersionNumber: 4, Note: "补充结论和参考文献", JobState: "queued" }
              && newest.File.SourcePath == editPath && vm.InputText == "保留投递箱里的草稿",
            "Returning an edit must use its own attachment and note without changing the composer");
        Check(vm.Timeline.SelectMany(m => m.Files).Count(f => f.Name == "毕业论文.docx") == 2,
            "A queued update must remain alongside the published revision");
        new JobDao(db).Delete(newest.File.MessageId);
        vm.ReloadFromDb();
        Check(vm.Timeline.SelectMany(m => m.Files).Single(f => f.Name == "毕业论文.docx").FileId == newest.File.FileId,
            "Publishing a new version must hide the old card");
        versions.Close();
        app.ApplyTheme("Light");

        var mixed = vm.Timeline.Single(m => m.Files.Count == 2);
        var originalFiles = mixed.Files.Select(f => f.FileId).ToArray();
        var updateId = Ulid.New();
        new MessageDao(db).Insert(null, new MessageRow(updateId, UlidClock.MonthOf(updateId), options.DeviceId.ToString(),
            "我的电脑", JobDao.Now(), null, Direction.In, JobDao.Now()));
        new FileDao(db).Insert(null, new FileRow(Guid.NewGuid().ToString(), updateId, 0, "项目资料.pdf", 50000,
            null, null, Direction.In, null, null, null, FileStates.Remote, VersionRoot: originalFiles[0], VersionNumber: 2));
        vm.ReloadFromDb();
        Check(mixed.Files.Single().FileId == originalFiles[1] && !mixed.CanCopyAll && !mixed.HasMultipleDownloads,
            "Only the superseded attachment should disappear in a mixed card");
        var confirmation = ConfirmationWindow.ForDeletion(mixed, localOnly: false);
        Check(((TextBlock)confirmation.FindName("Description")).Text.Contains("1 个已折叠"),
            "Deletion must disclose hidden attachments");
        new MessageDao(db).Delete(null, updateId);
        vm.ReloadFromDb();
        Check(mixed.Files.Select(f => f.FileId).SequenceEqual(originalFiles) && mixed.CanCopyAll,
            "Removing a revision must restore the original file order and batch actions");
        Console.WriteLine("Version history checks passed: folding, mixed cards, restore confirmation, edited copy, note and draft isolation.");
        var hidden = false;
        window.Closing += (_, args) => hidden = args.Cancel && !window.IsVisible;
        window.Close();
        Check(hidden && app.MainWindow == window, "Closing the main window must keep it available from the tray");
        ReliabilityChecks.Run();
        app.Shutdown();
        db.Dispose();
        Directory.Delete(tempDir, recursive: true);
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    private static IEnumerable<DependencyObject> Descendants(DependencyObject root)
    {
        for (var i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
        {
            var child = VisualTreeHelper.GetChild(root, i);
            yield return child;
            foreach (var descendant in Descendants(child)) yield return descendant;
        }
    }

    private sealed class NullLog : IDiagLog
    {
        public void Info(string operation, string detail) { }
        public void Warn(string operation, string detail) { }
        public void Error(string operation, string detail) { }
    }
}
