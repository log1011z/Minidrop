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

    public static ConfirmationWindow ForDeletion(MessageViewModel message, bool localOnly)
    {
        var firstFile = message.Files.FirstOrDefault()?.Name;
        var summary = message.HasText ? message.Text.Trim().Split('\n', 2)[0].TrimEnd() : firstFile;
        var details = $"{message.DeviceName}  ·  {message.TimeText}";
        if (message.Files.Count > 0) details += $"  ·  {message.Files.Count} 个附件";
        return new ConfirmationWindow(localOnly ? "移除待发送投递？" : "删除这条投递？",
            summary ?? "投递", details,
            localOnly ? "移除本机记录和发送任务，保留原始文件。" : "这条投递及其附件会从所有设备删除，无法恢复。",
            localOnly ? "移除" : "删除");
    }

    public bool Ask(Window owner)
    {
        Owner = owner;
        return ShowDialog() == true;
    }

    private void Confirm_Click(object sender, RoutedEventArgs e) => DialogResult = true;
}
