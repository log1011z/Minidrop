using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using MiniDrop.Windows.ViewModels;

namespace MiniDrop.Windows.Views;

public partial class MainWindow
{
    private bool Selecting => TimelineList.SelectionMode == SelectionMode.Multiple;
    private MessageViewModel? _anchor;
    private bool _changingRange;

    private MessageViewModel[] SelectedCards()
    {
        var selected = TimelineList.SelectedItems.Cast<MessageViewModel>().ToHashSet();
        return _vm.Timeline.Where(selected.Contains).ToArray();
    }

    private void SelectMode_Click(object sender, RoutedEventArgs e)
    {
        if (Selecting) LeaveSelection();
        else BeginSelection();
    }

    private void BeginSelection()
    {
        if (Selecting || TimelineList.Items.Count == 0) return;
        TimelineList.UnselectAll();
        TimelineList.SelectionMode = SelectionMode.Multiple;
        ComposerPanel.Visibility = Visibility.Collapsed;
        SelectionPanel.Visibility = Visibility.Visible;
        SelectModeButton.ToolTip = "退出多选 (Esc)";
        TimelineList.Focus();
        UpdateSelection();
    }

    private void LeaveSelection()
    {
        if (!Selecting) return;
        _anchor = null;
        TimelineList.UnselectAll();
        TimelineList.SelectionMode = SelectionMode.Single;
        ComposerPanel.Visibility = Visibility.Visible;
        SelectionPanel.Visibility = Visibility.Collapsed;
        SelectModeButton.ToolTip = "多选投递 (Ctrl+单击)";
    }

    private void SelectFromMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not MenuItem { DataContext: MessageViewModel card }) return;
        BeginSelection();
        _anchor = card;
        if (!TimelineList.SelectedItems.Contains(card)) TimelineList.SelectedItems.Add(card);
    }

    private void SelectAll_Click(object sender, RoutedEventArgs e)
    {
        if (TimelineList.SelectedItems.Count == TimelineList.Items.Count) TimelineList.UnselectAll();
        else TimelineList.SelectAll();
    }

    private void TimelineList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (Selecting && !_changingRange && e.OriginalSource == TimelineList) UpdateSelection();
    }

    private void UpdateSelection()
    {
        var cards = TimelineList.SelectedItems.Cast<MessageViewModel>().ToArray();
        var count = cards.Length;
        var files = cards.SelectMany(m => m.Files).ToArray();
        SelectionSummary.Text = $"已选 {count} 条" + (files.Length > 0
            ? $"  ·  {files.Length} 个附件  ·  {MainViewModel.FormatBytes(files.Sum(f => f.Size))}" : "");
        SelectAllCards.Content = count > 0 && count == TimelineList.Items.Count ? "取消全选" : "全选";
        SelectionCopy.IsEnabled = cards.Any(m => m.HasText);
        var idle = !cards.Any(m => m.BatchActive) && !files.Any(f => f.Busy);
        SelectionDownload.IsEnabled = idle && cards.Any(m => !m.HasJob && m.Files.Count != 0);
        SelectionFiles.IsEnabled = idle && files.Length > 0;
        var remove = count > 0 && cards.All(m => m.IsFavorite);
        SelectionFavorite.Content = remove ? "取消收藏" : "收藏";
        SelectionFavorite.Tag = remove ? "\uE735" : "\uE734";
        SelectionFavorite.IsEnabled = count > 0;
        SelectionDelete.IsEnabled = count > 0 && !_vm.Busy;
    }

    private void TimelineList_PreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        StopScrollAnimation();
        var keys = _modifiers();
        if (!Selecting && (keys & (ModifierKeys.Control | ModifierKeys.Shift)) == 0) return;
        if (e.OriginalSource is not DependencyObject source ||
            ItemsControl.ContainerFromElement(TimelineList, source) is not ListBoxItem { DataContext: MessageViewModel card } item) return;
        e.Handled = true;
        if (e.ChangedButton != MouseButton.Left) return;
        var previous = TimelineList.SelectedItem as MessageViewModel;
        if (!Selecting)
        {
            BeginSelection();
            if (previous != null && previous != card)
            {
                _anchor = previous;
                TimelineList.SelectedItems.Add(previous);
            }
        }
        item.Focus();
        var start = _anchor == null ? -1 : _vm.Timeline.IndexOf(_anchor);
        if (keys.HasFlag(ModifierKeys.Shift) && start >= 0)
        {
            var end = _vm.Timeline.IndexOf(card);
            _changingRange = true;
            try
            {
                if (!keys.HasFlag(ModifierKeys.Control)) TimelineList.UnselectAll();
                for (var i = Math.Min(start, end); i <= Math.Max(start, end); i++)
                    if (!TimelineList.SelectedItems.Contains(_vm.Timeline[i])) TimelineList.SelectedItems.Add(_vm.Timeline[i]);
            }
            finally { _changingRange = false; }
            UpdateSelection();
        }
        else
        {
            _anchor = card;
            item.IsSelected = !item.IsSelected;
        }
    }

    private void SelectionCopy_Click(object sender, RoutedEventArgs e)
    {
        _vm.CopyText(string.Join("\n\n", SelectedCards().Where(c => c.HasText).Select(c => c.Text)));
        LeaveSelection();
    }

    private void SelectionFavorite_Click(object sender, RoutedEventArgs e)
    {
        var cards = SelectedCards();
        LeaveSelection();
        _vm.ToggleFavorites(cards);
    }

    private async void SelectionDownload_Click(object sender, RoutedEventArgs e)
    {
        var cards = SelectedCards();
        LeaveSelection();
        await _vm.DownloadSelectionAsync(cards);
    }

    private async void SelectionFiles_Click(object sender, RoutedEventArgs e)
    {
        var cards = SelectedCards();
        LeaveSelection();
        await _vm.DownloadSelectionAsync(cards, copy: true);
    }

    private async void SelectionDelete_Click(object sender, RoutedEventArgs e)
    {
        if (await _vm.DeleteSelectionAsync(SelectedCards())) LeaveSelection();
    }

    private bool HandleSelectionKey(KeyEventArgs e)
    {
        var keys = _modifiers();
        if (keys == ModifierKeys.Control && e.Key == Key.A && TimelineList.Items.Count > 0 &&
            (Selecting || e.OriginalSource is ListBoxItem || e.OriginalSource == TimelineList))
        {
            BeginSelection();
            TimelineList.SelectAll();
            return true;
        }
        if (!Selecting) return false;
        var button = (keys, e.Key) switch
        {
            (ModifierKeys.Control, Key.D) => SelectionFavorite,
            (ModifierKeys.Control, Key.S) => SelectionDownload,
            (ModifierKeys.Control, Key.C) => SelectionCopy.IsEnabled ? SelectionCopy : SelectionFiles,
            (ModifierKeys.Control | ModifierKeys.Shift, Key.C) => SelectionFiles,
            (ModifierKeys.None, Key.Delete) => SelectionDelete,
            _ => null
        };
        if (button is null) return false;
        if (button.IsEnabled) button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
        return true;
    }
}
