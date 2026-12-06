using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Text.RegularExpressions;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;

namespace CloudRedirect.Services;

/// <summary>
/// Lightweight, zero-dependency, theme-aware Markdown renderer that produces
/// native WPF controls styled to match WPF-UI dark and light themes.
/// Supports headings, paragraphs, bold, italic, strikethrough, inline code,
/// fenced code blocks, bullet/numbered lists (with nesting), blockquotes,
/// horizontal rules, and clickable http(s) links.
/// </summary>
public static class MarkdownRenderer
{
    private static readonly Regex HeadingRegex = new(@"^(#{1,4})\s+(.+?)\s*#*$", RegexOptions.Compiled);
    private static readonly Regex BulletRegex = new(@"^(\s*)[-*+]\s+(.+)$", RegexOptions.Compiled);
    private static readonly Regex NumberedRegex = new(@"^(\s*)(\d+)\.\s+(.+)$", RegexOptions.Compiled);
    private static readonly Regex HrRegex = new(@"^(?:---+|\*\*\*+|___+)$", RegexOptions.Compiled);

    private static readonly Regex InlineTokenRegex = new(
        @"`([^`]+)`" +                              // 1: inline code
        @"|\[([^\]]+)\]\((https?://[^)\s]+)\)" +    // 2,3: markdown link
        @"|\*\*(.+?)\*\*" +                         // 4: **bold**
        @"|__(.+?)__" +                             // 5: __bold__
        @"|~~(.+?)~~" +                             // 6: ~~strike~~
        @"|(?<!\*)\*([^*]+?)\*(?!\*)" +             // 7: *italic*
        @"|(?<!\w)_([^_]+?)_(?!\w)" +               // 8: _italic_
        @"|(https?://[^\s<>\)\]]+)",                // 9: bare URL
        RegexOptions.Compiled);

    private static readonly FontFamily MonoFont = new("Consolas, Cascadia Mono, Courier New");

    public static UIElement Render(string markdown)
    {
        var panel = new StackPanel();
        if (string.IsNullOrWhiteSpace(markdown))
            return panel;

        var lines = markdown.Replace("\r\n", "\n").Replace('\r', '\n').Split('\n');
        int i = 0;

        while (i < lines.Length)
        {
            var rawLine = lines[i];
            var trimmed = rawLine.Trim();

            if (string.IsNullOrEmpty(trimmed))
            {
                i++;
                continue;
            }

            // Fenced code block
            if (trimmed.StartsWith("```", StringComparison.Ordinal))
            {
                var codeLines = new List<string>();
                i++;
                while (i < lines.Length && !lines[i].Trim().StartsWith("```", StringComparison.Ordinal))
                {
                    codeLines.Add(lines[i]);
                    i++;
                }
                if (i < lines.Length) i++; // skip closing fence

                panel.Children.Add(CreateCodeBlock(string.Join('\n', codeLines)));
                continue;
            }

            // Horizontal rule
            if (HrRegex.IsMatch(trimmed))
            {
                var hr = new Border
                {
                    Height = 1,
                    Margin = new Thickness(0, 8, 0, 8)
                };
                hr.SetResourceReference(Border.BackgroundProperty, "ControlStrokeColorDefaultBrush");
                panel.Children.Add(hr);
                i++;
                continue;
            }

            // Heading
            var headingMatch = HeadingRegex.Match(trimmed);
            if (headingMatch.Success)
            {
                int level = headingMatch.Groups[1].Value.Length;
                var text = headingMatch.Groups[2].Value;
                panel.Children.Add(CreateHeading(text, level));
                i++;
                continue;
            }

            // Blockquote
            if (trimmed.StartsWith('>'))
            {
                var quoteLines = new List<string>();
                while (i < lines.Length && lines[i].TrimStart().StartsWith('>'))
                {
                    var q = lines[i].TrimStart();
                    q = q.Length > 1 && q[1] == ' ' ? q[2..] : q[1..];
                    quoteLines.Add(q);
                    i++;
                }
                panel.Children.Add(CreateBlockquote(string.Join('\n', quoteLines)));
                continue;
            }

            // Bullet list item
            var bulletMatch = BulletRegex.Match(rawLine);
            if (bulletMatch.Success)
            {
                int indentSpaces = bulletMatch.Groups[1].Value.Length;
                var itemText = bulletMatch.Groups[2].Value;
                int indentLevel = indentSpaces / 2;
                string marker = indentLevel == 0 ? "\u2022" : "\u25E6";
                panel.Children.Add(CreateListItem(marker, itemText, indentLevel));
                i++;
                continue;
            }

            // Numbered list item
            var numMatch = NumberedRegex.Match(rawLine);
            if (numMatch.Success)
            {
                int indentSpaces = numMatch.Groups[1].Value.Length;
                var marker = numMatch.Groups[2].Value + ".";
                var itemText = numMatch.Groups[3].Value;
                panel.Children.Add(CreateListItem(marker, itemText, indentSpaces / 2));
                i++;
                continue;
            }

            // Paragraph (collect consecutive plain lines)
            var paraLines = new List<string> { trimmed };
            i++;
            while (i < lines.Length)
            {
                var nextRaw = lines[i];
                var nextTrim = nextRaw.Trim();
                if (string.IsNullOrEmpty(nextTrim) ||
                    nextTrim.StartsWith("```", StringComparison.Ordinal) ||
                    nextTrim.StartsWith('>') ||
                    HrRegex.IsMatch(nextTrim) ||
                    HeadingRegex.IsMatch(nextTrim) ||
                    BulletRegex.IsMatch(nextRaw) ||
                    NumberedRegex.IsMatch(nextRaw))
                {
                    break;
                }
                paraLines.Add(nextTrim);
                i++;
            }

            panel.Children.Add(CreateParagraph(string.Join(' ', paraLines)));
        }

        // Remove bottom margin from the last child for clean card padding
        if (panel.Children.Count > 0 && panel.Children[^1] is FrameworkElement last)
        {
            var m = last.Margin;
            last.Margin = new Thickness(m.Left, m.Top, m.Right, 0);
        }

        return panel;
    }

    private static TextBlock CreateHeading(string text, int level)
    {
        var tb = new TextBlock
        {
            FontSize = level switch
            {
                1 => 17,
                2 => 15.5,
                3 => 14,
                _ => 13.5
            },
            FontWeight = FontWeights.SemiBold,
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 8, 0, 4)
        };
        tb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorPrimaryBrush");
        AppendInlines(tb.Inlines, text);
        return tb;
    }

    private static TextBlock CreateParagraph(string text)
    {
        var tb = new TextBlock
        {
            FontSize = 13.5,
            LineHeight = 20,
            TextWrapping = TextWrapping.Wrap,
            Margin = new Thickness(0, 0, 0, 8)
        };
        tb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
        AppendInlines(tb.Inlines, text);
        return tb;
    }

    private static Grid CreateListItem(string marker, string text, int indentLevel)
    {
        var grid = new Grid
        {
            Margin = new Thickness(indentLevel * 16, 0, 0, 5)
        };
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(18) });
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });

        var markerTb = new TextBlock
        {
            Text = marker,
            FontSize = 13.5,
            LineHeight = 20,
            HorizontalAlignment = HorizontalAlignment.Left
        };
        markerTb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
        Grid.SetColumn(markerTb, 0);
        grid.Children.Add(markerTb);

        var contentTb = new TextBlock
        {
            FontSize = 13.5,
            LineHeight = 20,
            TextWrapping = TextWrapping.Wrap
        };
        contentTb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
        AppendInlines(contentTb.Inlines, text);
        Grid.SetColumn(contentTb, 1);
        grid.Children.Add(contentTb);

        return grid;
    }

    private static Border CreateCodeBlock(string code)
    {
        var tb = new TextBlock
        {
            Text = code,
            FontFamily = MonoFont,
            FontSize = 12,
            TextWrapping = TextWrapping.Wrap
        };
        tb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorPrimaryBrush");

        var border = new Border
        {
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(10, 8, 10, 8),
            Margin = new Thickness(0, 2, 0, 8),
            BorderThickness = new Thickness(1),
            Child = tb
        };
        border.SetResourceReference(Border.BackgroundProperty, "CardBackgroundFillColorDefaultBrush");
        border.SetResourceReference(Border.BorderBrushProperty, "ControlStrokeColorDefaultBrush");
        return border;
    }

    private static Border CreateBlockquote(string innerMarkdown)
    {
        var border = new Border
        {
            BorderThickness = new Thickness(3, 0, 0, 0),
            Padding = new Thickness(12, 4, 0, 4),
            Margin = new Thickness(0, 2, 0, 8),
            Child = Render(innerMarkdown)
        };
        border.SetResourceReference(Border.BorderBrushProperty, "AccentFillColorDefaultBrush");
        return border;
    }

    private static void AppendInlines(InlineCollection inlines, string text)
    {
        int pos = 0;
        foreach (Match m in InlineTokenRegex.Matches(text))
        {
            if (m.Index > pos)
                inlines.Add(new Run(text[pos..m.Index]));

            if (m.Groups[1].Success) // `inline code`
            {
                var run = new Run(" " + m.Groups[1].Value + " ")
                {
                    FontFamily = MonoFont,
                    FontSize = 12.2,
                    Background = new SolidColorBrush(Color.FromArgb(0x28, 0x80, 0x80, 0x80))
                };
                run.SetResourceReference(TextElement.ForegroundProperty, "TextFillColorPrimaryBrush");
                inlines.Add(run);
            }
            else if (m.Groups[2].Success && m.Groups[3].Success) // [label](url)
            {
                inlines.Add(CreateHyperlink(m.Groups[2].Value, m.Groups[3].Value));
            }
            else if (m.Groups[4].Success || m.Groups[5].Success) // **bold** or __bold__
            {
                var content = m.Groups[4].Success ? m.Groups[4].Value : m.Groups[5].Value;
                var bold = new Bold();
                bold.SetResourceReference(TextElement.ForegroundProperty, "TextFillColorPrimaryBrush");
                AppendInlines(bold.Inlines, content);
                inlines.Add(bold);
            }
            else if (m.Groups[6].Success) // ~~strikethrough~~
            {
                var run = new Run(m.Groups[6].Value)
                {
                    TextDecorations = TextDecorations.Strikethrough
                };
                inlines.Add(run);
            }
            else if (m.Groups[7].Success || m.Groups[8].Success) // *italic* or _italic_
            {
                var content = m.Groups[7].Success ? m.Groups[7].Value : m.Groups[8].Value;
                var italic = new Italic();
                AppendInlines(italic.Inlines, content);
                inlines.Add(italic);
            }
            else if (m.Groups[9].Success) // bare URL
            {
                var url = m.Groups[9].Value.TrimEnd('.', ',', ';');
                inlines.Add(CreateHyperlink(url, url));
                int trimmedLen = m.Groups[9].Value.Length - url.Length;
                if (trimmedLen > 0)
                    inlines.Add(new Run(m.Groups[9].Value[^trimmedLen..]));
            }

            pos = m.Index + m.Length;
        }

        if (pos < text.Length)
            inlines.Add(new Run(text[pos..]));
    }

    private static Hyperlink CreateHyperlink(string label, string url)
    {
        var link = new Hyperlink(new Run(label));
        link.SetResourceReference(TextElement.ForegroundProperty, "AccentTextFillColorPrimaryBrush");
        if (Uri.TryCreate(url, UriKind.Absolute, out var uri) &&
            (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps))
        {
            link.NavigateUri = uri;
            link.RequestNavigate += (_, e) =>
            {
                try
                {
                    Process.Start(new ProcessStartInfo
                    {
                        FileName = e.Uri.AbsoluteUri,
                        UseShellExecute = true
                    });
                }
                catch { }
                e.Handled = true;
            };
        }
        return link;
    }
}
