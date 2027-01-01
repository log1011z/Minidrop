using System.Collections.Specialized;
using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using MiniDrop.Windows.Infrastructure;
using MiniDrop.Windows.ViewModels;

namespace MiniDrop.Windows.Views;

public partial class MainWindow : Window
{
    private void Thumbnail_Loaded(object sender, RoutedEventArgs e)
    {
        if (sender is Image { DataContext: FileItemViewModel file }) file.RequestThumbnail();
    }

    private void Thumbnail_Unloaded(object sender, RoutedEventArgs e)
    {
        if (sender is Image { DataContext: FileItemViewModel file }) file.ReleaseThumbnail();
    }

    private void Thumbnail_DataContextChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (e.OldValue is FileItemViewModel old) old.ReleaseThumbnail();
        if (e.NewValue is FileItemViewModel file) file.RequestThumbnail();
    }

    private void MessageText_SizeChanged(object sender, SizeChangedEventArgs e)
        => UpdateMessageText(sender);

    private void MessageText_Loaded(object sender, RoutedEventArgs e)
        => UpdateMessageText(sender);

    private void MessageText_DataContextChanged(object sender, DependencyPropertyChangedEventArgs e)
        => Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () => UpdateMessageText(sender));

    private static void UpdateMessageText(object sender)
    {
        if (sender is not SelectableMessageText { DataContext: MessageViewModel message } text || text.ActualWidth <= 0)
            return;
        var fullText = new TextBlock
        {
            Text = message.Text,
            TextWrapping = TextWrapping.Wrap,
            FontFamily = text.FontFamily,
            FontSize = text.FontSize,
            FontWeight = text.FontWeight,
            FontStyle = text.FontStyle,
            LineHeight = 20,
            MaxHeight = 120,
        };
        fullText.Measure(new Size(text.ActualWidth, double.PositiveInfinity));
        message.ShowTextToggle = fullText.DesiredSize.Height > 100;
    }

    private readonly MainViewModel _vm;
    private readonly Func<ModifierKeys> _modifiers;
    private readonly DispatcherTimer _pollTimer;
    private ScrollViewer? _timelineScroll;
    private double _scrollTarget;
    private long _lastScrollFrame;
    private bool _animatingScroll;
    private (MessageViewModel Message, double Top)? _scrollAnchor;
    private bool _ctrlEnter;
    private bool _expandedInput;
    private int _newCount;
    public required App App { get; init; }

    public MainWindow(MainViewModel vm, Func<ModifierKeys>? modifiers = null)
    {
        _vm = vm;
        _modifiers = modifiers ?? (() => Keyboard.Modifiers);
        InitializeComponent();
        Height = Math.Min(Height, SystemParameters.WorkArea.Height);
        DataContext = vm;
        InputBox.CommandBindings.Add(new CommandBinding(ApplicationCommands.Paste, PasteIntoDraft, CanPasteIntoDraft));
        _vm.Timeline.CollectionChanged += Timeline_CollectionChanged;
        try
        {
            Icon = System.Windows.Media.Imaging.BitmapFrame.Create(
                new Uri("pack://application:,,,/app.ico"));
        }
        catch { /* 图标加载失败不影响主流程 */ }

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _pollTimer.Tick += (_, _) =>
        {
            if (IsVisible && !_animatingScroll) RefreshVisibleTransfers();
        };
        _pollTimer.Start();

        Loaded += (_, _) => InputBox.Focus();
        Activated += (_, _) => _vm.RefreshDraft();
        RootBorder.SizeChanged += (_, _) => UpdateCompactLayout();
        DraftFiles.SizeChanged += (_, _) => UpdateCompactLayout();
        TimelineList.SizeChanged += (_, e) =>
        {
            var available = e.NewSize.Height;
            EmptyIcon.Visibility = available >= 196 ? Visibility.Visible : Visibility.Collapsed;
            EmptyDescription.Visibility = available >= 66 ? Visibility.Visible : Visibility.Collapsed;
            EmptyAction.Visibility = available >= 108 ? Visibility.Visible : Visibility.Collapsed;
        };
        _vm.PropertyChanged += (_, e) =>
        {
            if (e.PropertyName is nameof(_vm.SearchText) or nameof(_vm.Filter))
            {
                LeaveSelection();
                ScrollToLatest();
            }
            if (Selecting && e.PropertyName == nameof(_vm.Busy)) UpdateSelection();
            if (e.PropertyName == nameof(_vm.DraftSummary) && _vm.Attachments.Count == 0)
                SetDraftFilesVisible(true);
            if (e.PropertyName == nameof(_vm.HasDraftIssue)) ShowDraftIssue();
            if (e.PropertyName == nameof(_vm.InputText) && _expandedInput && _vm.SendBusy && _vm.InputText.Length == 0)
                SetInputExpanded(false);
            if (e.PropertyName is nameof(_vm.StatusText) or nameof(_vm.ShowUnconfigured) or nameof(_vm.IsFiltering) or nameof(_vm.TextTooLong))
                UpdateCompactLayout();
        };
    }

    public int RefreshVisibleTransfers()
    {
        var cards = TimelineContainers().Select(item => item.DataContext).OfType<MessageViewModel>().ToArray();
        _vm.PollJobStates(cards);
        if (Selecting) UpdateSelection();
        return cards.Length;
    }

    private IEnumerable<ListBoxItem> TimelineContainers() =>
        FindChild<VirtualizingStackPanel>(TimelineList)?.Children.OfType<ListBoxItem>() ?? [];

    public IntPtr GetHwnd() => new System.Windows.Interop.WindowInteropHelper(this).EnsureHandle();

    public void ShowFromTray()
    {
        Show();
        if (WindowState == WindowState.Minimized)
            WindowState = WindowState.Normal;
        Activate();
        InputBox.Focus();
    }

    public void HideToTray()
    {
        StopScrollAnimation();
        Hide();
    }

    // ---------- 自定义标题栏 ----------

    private void MinimizeButton_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void MaximizeButton_Click(object sender, RoutedEventArgs e) =>
        WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void CloseButton_Click(object sender, RoutedEventArgs e) => HideToTray();

    private void SettingsTitleButton_Click(object sender, RoutedEventArgs e) => App.ShowSettings();

    private void DismissSyncIssue_Click(object sender, RoutedEventArgs e) => _vm.SyncIssue = null;

    private async void ResolveSyncIssue_Click(object sender, RoutedEventArgs e)
    {
        if (_vm.SyncIssue is not { } issue) return;
        if (issue.NeedsSettings) App.ShowSettings();
        else if (issue.LoadingOlder) await _vm.LoadOlderPageAsync(issue.RetryIds);
        else await _vm.RefreshAsync();
    }

    private void Pin_Click(object sender, RoutedEventArgs e)
    {
        Topmost = !Topmost;
        PinButton.Content = Topmost ? "\uE77A" : "\uE718";
        PinButton.ToolTip = Topmost ? "取消置顶" : "窗口置顶";
        PinButton.SetResourceReference(ForegroundProperty, Topmost ? "AccentFillColorDefaultBrush" : "TextFillColorPrimaryBrush");
    }

    private void Lan_Click(object sender, RoutedEventArgs e) => new LanWindow { Owner = this }.ShowDialog();

    private void Downloads_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var path = Services.Options().DownloadDir;
            Directory.CreateDirectory(path);
            Process.Start(new ProcessStartInfo(path) { UseShellExecute = true })?.Dispose();
        }
        catch { _vm.StatusText = "无法打开下载目录，请检查设置"; }
    }

    private void UpdateCompactLayout()
    {
        if (RootBorder.ActualWidth < 448) SearchShortcut.Visibility = Visibility.Collapsed;
        else SearchShortcut.ClearValue(VisibilityProperty);
        bool compact = RootBorder.ActualHeight < 600;
        var normal = compact ? 57 : 122;
        var room = RootBorder.ActualHeight - 288 - DraftFiles.ActualHeight - (_vm.TextTooLong ? 32 : 0);
        InputBox.MaxHeight = _expandedInput ? Math.Max(normal, Math.Min(room, RootBorder.ActualHeight * 0.42)) : normal;
        InputBox.MinHeight = _expandedInput ? InputBox.MaxHeight : compact ? 32 : 47;
        AttachmentScroll.MaxHeight = compact ? 39 : 100;
        RefreshTime.Visibility = (_vm.ShowUnconfigured && !_vm.IsFiltering) || (RootBorder.ActualWidth < 480 && _vm.StatusText.Length > 0)
            ? Visibility.Collapsed : Visibility.Visible;
    }

    public void UpdateSendShortcut(bool ctrlEnter)
    {
        _ctrlEnter = ctrlEnter;
        var multiline = ctrlEnter || _expandedInput;
        ShortcutHint.Text = multiline ? "Ctrl+Enter 发送" : "Enter 发送";
        SendButton.ToolTip = multiline ? "Ctrl+Enter 发送，Enter 换行" : "Enter 发送，Shift+Enter 换行";
        ShortcutHint.ToolTip = SendButton.ToolTip;
    }

    private void SetInputExpanded(bool expanded)
    {
        _expandedInput = expanded;
        ExpandInput.Content = expanded ? "\uE73F" : "\uE740";
        ExpandInput.ToolTip = expanded ? "收起输入框 (Esc)" : "展开输入框 (Ctrl+Shift+E)";
        System.Windows.Automation.AutomationProperties.SetName(ExpandInput, expanded ? "收起输入框" : "展开输入框");
        UpdateSendShortcut(_ctrlEnter);
        UpdateCompactLayout();
        InputBox.Focus();
    }

    private void ExpandInput_Click(object sender, RoutedEventArgs e) => SetInputExpanded(!_expandedInput);

    private void SetDraftFilesVisible(bool visible)
    {
        AttachmentScroll.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
        DraftCaret.Text = visible ? "\uE70E" : "\uE70D";
        DraftSummaryButton.ToolTip = visible ? "收起附件" : "展开附件";
        if (visible) ShowDraftIssue();
    }

    private void ShowDraftIssue()
    {
        if (AttachmentScroll.Visibility != Visibility.Visible ||
            _vm.Attachments.FirstOrDefault(a => a.HasIssue) is not { } item) return;
        Dispatcher.BeginInvoke(DispatcherPriority.Loaded, () =>
            (DraftList.ItemContainerGenerator.ContainerFromItem(item) as FrameworkElement)?.BringIntoView());
    }

    private void DraftSummary_Click(object sender, RoutedEventArgs e) =>
        SetDraftFilesVisible(AttachmentScroll.Visibility != Visibility.Visible);

    protected override void OnStateChanged(EventArgs e)
    {
        base.OnStateChanged(e);
        var maximized = WindowState == WindowState.Maximized;
        if (RootBorder is null) return;
        RootBorder.Margin = maximized ? new Thickness(SystemParameters.WindowResizeBorderThickness.Left +
            SystemParameters.WindowNonClientFrameThickness.Left) : new Thickness(0);
        MaxRestoreButton.Content = maximized ? "\uE923" : "\uE922";
        MaxRestoreButton.ToolTip = maximized ? "还原" : "最大化";
    }

    // ---------- 热键/关闭行为 ----------

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        try
        {
            var source = System.Windows.Interop.HwndSource.FromHwnd(GetHwnd())!;
            var hotkey = new GlobalHotkey(source.Handle);
            source.AddHook(hotkey.HandleMessage);
            hotkey.Pressed += () => Dispatcher.BeginInvoke(App.ToggleMainWindow);
            Closed += (_, _) =>
            {
                source.RemoveHook(hotkey.HandleMessage);
                hotkey.Dispose();
            };
        }
        catch (InvalidOperationException)
        {
            _vm.StatusText = "Ctrl+Shift+D 已被占用，可从托盘打开窗口";
        }
    }

    private void Window_Closing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        // Alt+F4 等系统关闭 → 隐藏到托盘（§9.4）
        e.Cancel = true;
        HideToTray();
    }

    private void AddFilesButton_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog
        {
            Title = "选择要投递的文件",
            Multiselect = true,
        };
        if (dialog.ShowDialog(this) == true && dialog.FileNames.Length > 0)
        {
            _vm.AddAttachments(dialog.FileNames);
            InputBox.Focus();
        }
    }

    // ContextMenu 不在可视树内，命令绑定取不到窗口 VM —— 改用 Click + DataContext
    private void DeleteMenuItem_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is MessageViewModel message)
        {
            _ = _vm.DeleteAsync(message.Id);
        }
    }

    private void CopyMenuItem_Click(object sender, RoutedEventArgs e)
    {
        if ((sender as FrameworkElement)?.DataContext is MessageViewModel message && message.HasText)
        {
            _vm.CopyText(message.Text);
        }
    }

    private void Versions_Click(object sender, RoutedEventArgs e) => ShowVersions(sender, false);
    private void NewVersion_Click(object sender, RoutedEventArgs e) => ShowVersions(sender, true);

    private void ShowVersions(object sender, bool compose)
    {
        if (sender is not FrameworkElement { DataContext: FileItemViewModel file }) return;
        new FileVersionsWindow(_vm, file.FileId, compose) { Owner = this }.ShowDialog();
    }

    private void CopyFileName_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem { DataContext: FileItemViewModel file }) _vm.CopyText(file.Name);
    }

    private async void SaveCopy_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not MenuItem { DataContext: FileItemViewModel file }) return;
        await _vm.SaveCopyAsync(file, name =>
        {
            var dialog = new Microsoft.Win32.SaveFileDialog { Title = "另存副本", FileName = name, OverwritePrompt = true };
            return dialog.ShowDialog(this) == true ? dialog.FileName : null;
        });
    }

    private async void DownloadAll_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem { DataContext: MessageViewModel message })
            await _vm.DownloadAllAsync(message);
    }

    private async void CopyAll_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem { DataContext: MessageViewModel message })
            await _vm.DownloadAllAsync(message, copy: true);
    }

    private void FavoriteMenuItem_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem { DataContext: MessageViewModel message })
            _vm.ToggleFavoriteCommand.Execute(message);
    }

    private void ShowContext_Click(object sender, RoutedEventArgs e)
    {
        if (sender is MenuItem { DataContext: MessageViewModel message }) ShowContext(message.Id);
    }

    private void ShowContext(string id)
    {
        var index = _vm.ShowContext(id);
        if (index < 0) return;
        TimelineList.UpdateLayout();
        FocusMessage(index);
        if (_timelineScroll is { } scroll &&
            TimelineList.ItemContainerGenerator.ContainerFromIndex(index) is FrameworkElement item)
        {
            var offset = item.TranslatePoint(new Point(), scroll).Y;
            scroll.ScrollToVerticalOffset(scroll.VerticalOffset + offset - Math.Max(0, (scroll.ViewportHeight - item.ActualHeight) / 2));
        }
    }

    private void ShowMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { ContextMenu: { } menu } button) return;
        menu.PlacementTarget = button;
        menu.Placement = System.Windows.Controls.Primitives.PlacementMode.Bottom;
        menu.IsOpen = true;
    }

    private void EmptyAction_Click(object sender, RoutedEventArgs e)
    {
        if (_vm.IsFiltering) _vm.ClearFilter();
        else if (_vm.ShowUnconfigured) App.ShowSettings();
        else AddFilesButton_Click(sender, e);
    }

    private void ClearSearch_Click(object sender, RoutedEventArgs e)
    {
        SearchBox.Clear();
        SearchBox.GetBindingExpression(TextBox.TextProperty)?.UpdateSource();
        SearchBox.Focus();
    }

    private void SearchBox_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key is not (Key.Enter or Key.Down)) return;
        SearchBox.GetBindingExpression(TextBox.TextProperty)?.UpdateSource();
        if (e.Key == Key.Down) FocusMessage(0);
        e.Handled = true;
    }

    private void FocusMessage(int index)
    {
        if (TimelineList.Items.Count == 0) return;
        TimelineList.SelectedIndex = Math.Max(index, 0);
        TimelineList.ScrollIntoView(TimelineList.SelectedItem);
        TimelineList.UpdateLayout();
        if (TimelineList.ItemContainerGenerator.ContainerFromIndex(TimelineList.SelectedIndex) is ListBoxItem item)
            item.Focus();
    }

    private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape)
        {
            if (Selecting) LeaveSelection();
            else if (_expandedInput && !SearchBox.IsKeyboardFocusWithin) SetInputExpanded(false);
            else if (SearchBox.Text.Length > 0) ClearSearch_Click(sender, e);
            else if (_vm.IsFiltering) _vm.ClearFilter();
            else if (SearchBox.IsKeyboardFocusWithin) InputBox.Focus();
            else HideToTray();
        }
        else if (!SearchBox.IsKeyboardFocusWithin && HandleSelectionKey(e)) { }
        else if (e.Key == Key.E && _modifiers() == (ModifierKeys.Control | ModifierKeys.Shift))
        {
            LeaveSelection();
            SetInputExpanded(!_expandedInput);
        }
        else if (e.Key == Key.F1) App.ShowSettings(openShortcuts: true);
        else if (e.Key == Key.F5) _ = _vm.RefreshAsyncCommand.ExecuteAsync(null);
        else if (e.Key == Key.F6)
        {
            if (Selecting) LeaveSelection();
            if (TimelineList.IsKeyboardFocusWithin) InputBox.Focus();
            else FocusMessage(TimelineList.SelectedIndex);
        }
        else if (_modifiers() == ModifierKeys.Control)
        {
            switch (e.Key)
            {
                case >= Key.D1 and <= Key.D6: FilterTabs.SelectedIndex = e.Key - Key.D1; break;
                case Key.F: SearchBox.Focus(); SearchBox.SelectAll(); break;
                case Key.V when !SearchBox.IsKeyboardFocusWithin && !InputBox.IsKeyboardFocusWithin:
                    LeaveSelection();
                    InputBox.Focus();
                    ApplicationCommands.Paste.Execute(null, InputBox);
                    break;
                case Key.O: LeaveSelection(); AddFilesButton_Click(sender, e); break;
                case Key.L: Lan_Click(sender, e); break;
                case Key.J: Downloads_Click(sender, e); break;
                case Key.OemComma: App.ShowSettings(); break;
                default: return;
            }
        }
        else return;
        e.Handled = true;
    }

    private async void TextAsFile_Click(object sender, RoutedEventArgs e)
    {
        await _vm.AttachTextAsync();
        InputBox.Focus();
    }

    private void InputBox_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Enter || _modifiers().HasFlag(ModifierKeys.Shift)) return;
        if ((_ctrlEnter || _expandedInput) && !_modifiers().HasFlag(ModifierKeys.Control)) return;
        e.Handled = true;
        if (_vm.SendCommand.CanExecute(null)) _ = _vm.SendCommand.ExecuteAsync(null);
    }

    private void CanPasteIntoDraft(object sender, CanExecuteRoutedEventArgs e)
    {
        try { e.CanExecute = Clipboard.ContainsFileDropList() || Clipboard.ContainsImage() || Clipboard.ContainsText(); }
        catch { e.CanExecute = false; }
        e.Handled = true;
    }

    private void PasteIntoDraft(object sender, ExecutedRoutedEventArgs e)
    {
        e.Handled = true;
        try
        {
            if (Clipboard.GetDataObject() is { } data) PasteIntoDraft(data);
        }
        catch { _vm.StatusText = "粘贴失败，请重试"; }
    }

    public void PasteIntoDraft(IDataObject data, string? screenshotDirectory = null, bool appendText = false)
    {
        try
        {
            if (data.GetData(DataFormats.FileDrop) is string[] { Length: > 0 } files)
            {
                _vm.AddAttachments(files);
            }
            else if (data.GetData(DataFormats.Bitmap) is System.Windows.Media.Imaging.BitmapSource image)
            {
                var directory = screenshotDirectory ?? System.IO.Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MiniDrop", "screenshots");
                _vm.AddAttachments([ClipboardImageStore.Save(image, directory)], isTemporary: true);
            }
            else if (data.GetData(DataFormats.UnicodeText) is string text)
            {
                if (appendText)
                {
                    var draft = InputBox.Text;
                    InputBox.Select(draft.Length, 0);
                    if (draft.Length > 0 && draft[^1] is not ('\n' or '\r') && text.Length > 0 && text[0] is not ('\n' or '\r'))
                        text = Environment.NewLine + text;
                }
                InputBox.SelectedText = text;
                InputBox.CaretIndex = InputBox.SelectionStart + InputBox.SelectionLength;
                InputBox.SelectionLength = 0;
                if (appendText) InputBox.ScrollToEnd();
            }
        }
        catch { _vm.StatusText = "粘贴失败，请重试"; }
    }

    private Point _fileDragStart;

    private void File_DragStart(object sender, MouseButtonEventArgs e)
    {
        _fileDragStart = e.GetPosition((Button)sender);
    }

    private void File_DragMove(object sender, MouseEventArgs e)
    {
        if (sender is not Button { IsMouseCaptured: true, DataContext: FileItemViewModel { IsLocal: true } file } row ||
            e.LeftButton != MouseButtonState.Pressed) return;
        var delta = e.GetPosition(row) - _fileDragStart;
        if (Math.Abs(delta.X) < SystemParameters.MinimumHorizontalDragDistance &&
            Math.Abs(delta.Y) < SystemParameters.MinimumVerticalDragDistance) return;
        row.ReleaseMouseCapture(); // 拖动超过系统阈值后取消本次按钮点击。
        if (file.GetLocalPath() is not { } path) { _vm.StatusText = "文件已变更或移走，请先下载"; return; }
        var data = new DataObject(DataFormats.FileDrop, new[] { path });
        try { DragDrop.DoDragDrop(row, data, DragDropEffects.Copy); }
        finally { DropOverlay.Visibility = Visibility.Collapsed; }
    }

    private string? DropPrompt(DragEventArgs e)
    {
        if (e.Data.GetDataPresent(DataFormats.FileDrop) || e.Data.GetDataPresent(DataFormats.Bitmap))
            return "松开以添加附件";
        if (!e.Data.GetDataPresent(DataFormats.UnicodeText)) return null;
        // 输入框内保留原生的选区拖动和插入位置。
        if (e.OriginalSource is System.Windows.Media.Visual source &&
            (source == InputBox || source == SearchBox || InputBox.IsAncestorOf(source) || SearchBox.IsAncestorOf(source))) return null;
        return InputBox.Text.Length == 0 ? "松开以添加文字" : "松开以追加到草稿";
    }

    private void Window_DragOver(object sender, DragEventArgs e)
    {
        if (DropPrompt(e) is not { } prompt) { DropOverlay.Visibility = Visibility.Collapsed; return; }
        DropHint.Text = prompt;
        DropOverlay.Visibility = Visibility.Visible;
        e.Effects = DragDropEffects.Copy;
        e.Handled = true;
    }

    private void Window_DragLeave(object sender, DragEventArgs e) => DropOverlay.Visibility = Visibility.Collapsed;

    private void Window_Drop(object sender, DragEventArgs e)
    {
        DropOverlay.Visibility = Visibility.Collapsed;
        if (DropPrompt(e) is not null)
        {
            PasteIntoDraft(e.Data, appendText: true);
            InputBox.Focus();
            e.Effects = DragDropEffects.Copy;
            e.Handled = true;
        }
    }

    private void TimelineList_PreviewMouseWheel(object sender, MouseWheelEventArgs e)
    {
        _timelineScroll = FindChild<ScrollViewer>(TimelineList);
        if (_timelineScroll is not { ScrollableHeight: > 0 } scroll)
            return;
        var lines = SystemParameters.WheelScrollLines;
        if (lines == 0) return;
        var step = lines < 0 ? scroll.ViewportHeight : lines * 20d;
        _scrollTarget = Math.Clamp((_animatingScroll ? _scrollTarget : scroll.VerticalOffset)
            - e.Delta / 120d * step, 0, scroll.ScrollableHeight);
        e.Handled = true;
        if (!SystemParameters.ClientAreaAnimation)
        {
            scroll.ScrollToVerticalOffset(_scrollTarget);
            return;
        }
        if (!_animatingScroll)
        {
            _animatingScroll = true;
            _lastScrollFrame = Stopwatch.GetTimestamp();
            CompositionTarget.Rendering += AnimateScroll;
        }
    }

    private void AnimateScroll(object? sender, EventArgs e)
    {
        if (_timelineScroll is not { } scroll || !IsVisible)
        {
            StopScrollAnimation();
            return;
        }
        var now = Stopwatch.GetTimestamp();
        var elapsed = Math.Clamp((now - _lastScrollFrame) / (double)Stopwatch.Frequency, 0, 0.1);
        _lastScrollFrame = now;
        _scrollTarget = Math.Clamp(_scrollTarget, 0, scroll.ScrollableHeight);
        var remaining = _scrollTarget - scroll.VerticalOffset;
        if (Math.Abs(remaining) < 0.5)
        {
            scroll.ScrollToVerticalOffset(_scrollTarget);
            StopScrollAnimation();
            return;
        }
        scroll.ScrollToVerticalOffset(scroll.VerticalOffset + remaining * (1 - Math.Exp(-elapsed * 22)));
    }

    private void StopScrollAnimation()
    {
        CompositionTarget.Rendering -= AnimateScroll;
        _animatingScroll = false;
    }

    private void TimelineList_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        StopScrollAnimation();
        if (Selecting || e.OriginalSource is not ListBoxItem { DataContext: MessageViewModel message }) return;
        switch (_modifiers(), e.Key)
        {
            case (ModifierKeys.Control, Key.C) when message.HasText: _vm.CopyText(message.Text); break;
            case (ModifierKeys.Control | ModifierKeys.Shift, Key.C) when message.CanCopyAll:
                _ = _vm.DownloadAllAsync(message, copy: true);
                break;
            case (ModifierKeys.Control, Key.C) when message.Files.Count == 1:
                message.Files[0].CopyFileCommand.Execute(null);
                break;
            case (ModifierKeys.Control, Key.S) when message.HasMultipleDownloads:
                _ = _vm.DownloadAllAsync(message);
                break;
            case (ModifierKeys.Control, Key.S) when !message.IsOutgoing && message.Files.Count == 1:
                var file = message.Files[0];
                if (file.Busy) file.CancelDownloadCommand.Execute(null);
                else file.DownloadOnlyCommand.Execute(null);
                break;
            case (ModifierKeys.Control, Key.D): _vm.ToggleFavoriteCommand.Execute(message); break;
            case (ModifierKeys.Control, Key.Enter) when message.IsFilterResult: ShowContext(message.Id); break;
            case (ModifierKeys.None, Key.Space) when message.ShowTextToggle: message.ToggleTextCommand.Execute(null); break;
            case (ModifierKeys.None, Key.Enter) when message.Files.Count == 1: message.Files[0].ActionCommand.Execute(null); break;
            case (ModifierKeys.None, Key.Delete): _ = _vm.DeleteAsync(message.Id); break;
            default: return;
        }
        e.Handled = true;
    }

    private void TimelineList_ScrollChanged(object sender, ScrollChangedEventArgs e)
    {
        _timelineScroll = FindChild<ScrollViewer>(TimelineList);
        if (e.OriginalSource is not ScrollViewer scroll || scroll != _timelineScroll) return;
        if (scroll.VerticalOffset < 2) _newCount = 0;
        UpdateBackButton(scroll);
        if (e.VerticalChange > 0 && scroll.ScrollableHeight - scroll.VerticalOffset < scroll.ViewportHeight)
            _vm.LoadMoreLocal();
    }

    private void UpdateBackButton(ScrollViewer scroll)
    {
        BackLabel.Text = _newCount == 0 ? "回到最新" : $"{_newCount} 条新投递";
        BackToTop.Visibility = _newCount > 0 || scroll.VerticalOffset > scroll.ViewportHeight
            ? Visibility.Visible : Visibility.Collapsed;
    }

    private void BackToTop_Click(object sender, RoutedEventArgs e) => ScrollToLatest();

    private void ScrollToLatest()
    {
        StopScrollAnimation();
        _scrollAnchor = null;
        _newCount = 0;
        BackToTop.Visibility = Visibility.Collapsed;
        _timelineScroll?.ScrollToTop();
    }

    private void Timeline_CollectionChanged(object? sender, NotifyCollectionChangedEventArgs e)
    {
        if (_vm.ChangingFilter || e.NewStartingIndex > 0 && e.NewStartingIndex == _vm.Timeline.Count - 1) return;
        _timelineScroll = FindChild<ScrollViewer>(TimelineList);
        if (_timelineScroll is not { VerticalOffset: > 1 } scroll) return;
        // 刷新按从新到旧的顺序插入，整批都在原首条消息之前。
        if (e.Action == NotifyCollectionChangedAction.Add && e.NewStartingIndex <= _newCount)
            _newCount += e.NewItems!.Count;
        else if (e.Action == NotifyCollectionChangedAction.Remove && e.OldStartingIndex < _newCount)
            _newCount -= Math.Min(e.OldItems!.Count, _newCount - e.OldStartingIndex);
        else if (e.Action == NotifyCollectionChangedAction.Reset)
            _newCount = 0;
        UpdateBackButton(scroll);
        if (_scrollAnchor is not null) return;
        foreach (var container in TimelineContainers())
        {
            if (container.DataContext is not MessageViewModel message) continue;
            var top = container.TranslatePoint(new Point(), scroll).Y;
            if (top + container.ActualHeight <= 0 || top >= scroll.ViewportHeight)
                continue;
            _scrollAnchor = (message, top);
            Dispatcher.BeginInvoke(DispatcherPriority.Loaded, RestoreScrollAnchor);
            break;
        }
    }

    private void RestoreScrollAnchor()
    {
        if (_scrollAnchor is not { } anchor || _timelineScroll is not { } scroll)
            return;
        _scrollAnchor = null;
        if (!_vm.Timeline.Contains(anchor.Message)) return;
        if (TimelineList.ItemContainerGenerator.ContainerFromItem(anchor.Message) is not FrameworkElement)
        {
            TimelineList.ScrollIntoView(anchor.Message);
            TimelineList.UpdateLayout();
        }
        if (TimelineList.ItemContainerGenerator.ContainerFromItem(anchor.Message) is FrameworkElement container)
        {
            var adjustment = container.TranslatePoint(new Point(), scroll).Y - anchor.Top;
            scroll.ScrollToVerticalOffset(scroll.VerticalOffset + adjustment);
            if (_animatingScroll) _scrollTarget += adjustment;
        }
    }

    private static T? FindChild<T>(DependencyObject root) where T : DependencyObject
    {
        var queue = new Queue<DependencyObject>();
        queue.Enqueue(root);
        while (queue.Count > 0)
        {
            var current = queue.Dequeue();
            var count = System.Windows.Media.VisualTreeHelper.GetChildrenCount(current);
            for (var i = 0; i < count; i++)
            {
                var child = System.Windows.Media.VisualTreeHelper.GetChild(current, i);
                if (child is T result) return result;
                queue.Enqueue(child);
            }
        }
        return null;
    }
}
