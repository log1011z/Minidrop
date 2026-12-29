using System.Diagnostics;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Data;
using System.Windows.Media;

namespace MiniDrop.Windows.Views;

/// <summary>Read-only message body with native selection and clickable web links.</summary>
public sealed class SelectableMessageText : RichTextBox
{
    public static readonly DependencyProperty MessageTextProperty = DependencyProperty.Register(
        nameof(MessageText), typeof(string), typeof(SelectableMessageText),
        new PropertyMetadata("", (owner, _) => ((SelectableMessageText)owner).Rebuild()));

    public string MessageText
    {
        get => (string)GetValue(MessageTextProperty);
        set => SetValue(MessageTextProperty, value);
    }

    public static readonly DependencyProperty ShowExcerptProperty = DependencyProperty.Register(
        nameof(ShowExcerpt), typeof(bool), typeof(SelectableMessageText),
        new PropertyMetadata(false, (owner, _) => ((SelectableMessageText)owner).Rebuild()));

    public bool ShowExcerpt
    {
        get => (bool)GetValue(ShowExcerptProperty);
        set => SetValue(ShowExcerptProperty, value);
    }

    public SelectableMessageText()
    {
        IsReadOnly = true;
        IsDocumentEnabled = true;
        BorderThickness = new Thickness(0);
        Padding = new Thickness(0);
        Background = Brushes.Transparent;
        VerticalScrollBarVisibility = ScrollBarVisibility.Disabled;
        HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled;
        IsUndoEnabled = false;
    }

    internal void Rebuild()
    {
        var query = SearchHighlight.GetQuery(this);
        var paragraph = new Paragraph { Margin = new Thickness(0), LineHeight = 20 };
        var offset = ShowExcerpt ? ExcerptStart(MessageText, query) : 0;
        if (offset > 0) paragraph.Inlines.Add(new Run("… "));
        foreach (var link in WebLinks(MessageText))
        {
            if (link.Start + link.Length <= offset) continue;
            if (offset < link.Start) SearchHighlight.Append(paragraph.Inlines, MessageText[offset..link.Start], query);
            var hyperlink = new Hyperlink
            {
                NavigateUri = new Uri(link.Url), ToolTip = link.Url,
            };
            SearchHighlight.Append(hyperlink.Inlines, MessageText[Math.Max(offset, link.Start)..(link.Start + link.Length)], query);
            hyperlink.SetResourceReference(ForegroundProperty, "AccentTextFillColorPrimaryBrush");
            hyperlink.RequestNavigate += (_, e) =>
            {
                try { Process.Start(new ProcessStartInfo(e.Uri.AbsoluteUri) { UseShellExecute = true })?.Dispose(); }
                catch { if (DataContext is ViewModels.MessageViewModel) ToolTip = "无法打开链接"; }
                e.Handled = true;
            };
            paragraph.Inlines.Add(hyperlink);
            offset = link.Start + link.Length;
        }
        SearchHighlight.Append(paragraph.Inlines, MessageText[offset..], query);
        var document = new FlowDocument(paragraph) { PagePadding = new Thickness(0) };
        BindingOperations.SetBinding(document, FlowDocument.FontFamilyProperty, new Binding(nameof(FontFamily)) { Source = this });
        BindingOperations.SetBinding(document, FlowDocument.FontSizeProperty, new Binding(nameof(FontSize)) { Source = this });
        BindingOperations.SetBinding(document, FlowDocument.ForegroundProperty, new Binding(nameof(Foreground)) { Source = this });
        Document = document;
    }

    private static int ExcerptStart(string text, string query)
    {
        var match = query.Length == 0 ? -1 : text.IndexOf(query, StringComparison.OrdinalIgnoreCase);
        if (match < 0 || (match <= 32 && text[..match].Count(c => c == '\n') < 3)) return 0;
        var start = Math.Max(match - 22, text.LastIndexOf('\n', match) + 1);
        return start > 0 && char.IsLowSurrogate(text[start]) ? start - 1 : start;
    }

    public static IEnumerable<(int Start, int Length, string Url)> WebLinks(string text)
    {
        foreach (Match match in Regex.Matches(text, @"(?i)(?<![a-z0-9_])(?:https?://|www\.)[^\s<>""“”‘’，。！？；、（）]+"))
        {
            var value = match.Value.TrimEnd('.', ',', '!', '?', ';', ':');
            while (value.EndsWith(')') && value.Count(c => c == ')') > value.Count(c => c == '(')) value = value[..^1];
            while (value.EndsWith(']') && value.Count(c => c == ']') > value.Count(c => c == '[')) value = value[..^1];
            var url = value.StartsWith("www.", StringComparison.OrdinalIgnoreCase) ? "https://" + value : value;
            if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && !string.IsNullOrEmpty(uri.Host))
                yield return (match.Index, value.Length, url);
        }
    }
}

/// <summary>标注本地搜索命中，保留文字选择、超链接和复制原文的行为。</summary>
public static class SearchHighlight
{
    public static readonly DependencyProperty QueryProperty = DependencyProperty.RegisterAttached(
        "Query", typeof(string), typeof(SearchHighlight), new PropertyMetadata("", Update));
    public static readonly DependencyProperty ValueProperty = DependencyProperty.RegisterAttached(
        "Value", typeof(string), typeof(SearchHighlight), new PropertyMetadata("", Update));

    public static string GetQuery(DependencyObject obj) => ((string?)obj.GetValue(QueryProperty))?.Trim() ?? "";
    public static void SetQuery(DependencyObject obj, string value) => obj.SetValue(QueryProperty, value);
    public static string GetValue(DependencyObject obj) => (string?)obj.GetValue(ValueProperty) ?? "";
    public static void SetValue(DependencyObject obj, string value) => obj.SetValue(ValueProperty, value);

    private static void Update(DependencyObject owner, DependencyPropertyChangedEventArgs args)
    {
        if (owner is SelectableMessageText body) body.Rebuild();
        if (owner is TextBlock label)
        {
            var text = GetValue(label);
            var query = GetQuery(label);
            label.TextWrapping = query.Length > 0 && text.Contains(query, StringComparison.OrdinalIgnoreCase)
                ? TextWrapping.Wrap : TextWrapping.NoWrap;
            label.Inlines.Clear();
            Append(label.Inlines, text, query);
        }
    }

    internal static void Append(InlineCollection inlines, string text, string query)
    {
        var offset = 0;
        // 在长正文内搜索单个高频字时，限制生成的 WPF 文本节点数量。
        for (var i = 0; query.Length > 0 && i < 256; i++)
        {
            var start = text.IndexOf(query, offset, StringComparison.OrdinalIgnoreCase);
            if (start < 0) break;
            if (start > offset) inlines.Add(new Run(text[offset..start]));
            offset = start + query.Length;
            var match = new Run(text[start..offset]);
            match.SetResourceReference(TextElement.BackgroundProperty, "SearchMatchBrush");
            inlines.Add(match);
        }
        if (offset < text.Length) inlines.Add(new Run(text[offset..]));
    }
}
