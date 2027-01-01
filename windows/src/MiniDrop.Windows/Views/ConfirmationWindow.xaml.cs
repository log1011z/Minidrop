using System.Windows;
using MiniDrop.Windows.ViewModels;

namespace MiniDrop.Windows.Views;

public partial class ConfirmationWindow : Window
{
    public ConfirmationWindow(string title, string summary, string details, string description, string action)
    {
        InitializeComponent();
        Title = Heading.Text = title;
        Summary.Text = summary;
        Details.Text = details;
        Description.Text = description;
        ActionButton.Content = action;
    }

    public static ConfirmationWindow ForDeletion(IReadOnlyList<MessageViewModel> cards, int pending)
    {
        if (cards.Count == 1) return ForDeletion(cards[0], pending == 1);
        var published = cards.Count - pending;
        var folded = cards.Sum(m => m.FoldedCount);
        var files = cards.Sum(m => m.Files.Count) + folded;
        var description = published > 0 ? $"{published} 条已发布的投递及其附件将从所有设备删除，无法恢复。" : "";
        if (pending > 0) description += $"{pending} 条待发投递只移除本机记录和发送任务，保留原始文件。";
        if (folded > 0) description += $"其中包含 {folded} 个已折叠的旧版。";
        return new ConfirmationWindow(published == 0 ? "移除待发送投递？" : "删除选中的投递？",
            $"已选 {cards.Count} 条投递", $"共 {files} 个附件", description, published == 0 ? "移除" : "删除");
    }

    public static ConfirmationWindow ForDeletion(MessageViewModel message, bool localOnly)
    {
        var firstFile = message.Files.FirstOrDefault()?.Name;
        var summary = message.HasText ? message.Text.Trim().Split('\n', 2)[0].TrimEnd() : firstFile;
        var details = $"{message.DeviceName}  ·  {message.TimeText}";
        if (message.Files.Count > 0) details += $"  ·  {message.Files.Count + message.FoldedCount} 个附件";
        var description = localOnly ? "移除本机记录和发送任务，保留原始文件。" : "这条投递及其附件会从所有设备删除，无法恢复。";
        if (message.FoldedCount > 0) description += $"其中包含 {message.FoldedCount} 个已折叠的旧版。";
        return new ConfirmationWindow(localOnly ? "移除待发送投递？" : "删除这条投递？",
            summary ?? "投递", details, description,
            localOnly ? "移除" : "删除");
    }

    public bool Ask(Window owner)
    {
        Owner = owner;
        return ShowDialog() == true;
    }

    private void Confirm_Click(object sender, RoutedEventArgs e) => DialogResult = true;
}
