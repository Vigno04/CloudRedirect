using System;
using System.Diagnostics;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using CloudRedirect.Resources;
using CloudRedirect.Services;
using Wpf.Ui.Controls;
using TextBlock = System.Windows.Controls.TextBlock;

namespace CloudRedirect.Windows;

public partial class ReleaseNotesWindow : FluentWindow
{
    private readonly ParsedReleaseNotes _notes;

    /// <summary>True if the user clicked "Update Now" from inside the dialog.</summary>
    public bool UpdateRequested { get; private set; }

    /// <summary>True if the user opted to also update cloud_redirect.dll (which restarts Steam).</summary>
    public bool UpdateDllRequested { get; private set; }

    public ReleaseNotesWindow(ParsedReleaseNotes notes, bool allowUpdate = true, bool canUpdateDll = false)
    {
        InitializeComponent();
        _notes = notes;
        MaxHeight = SystemParameters.WorkArea.Height - 48;

        if (!allowUpdate)
        {
            UpdateNowButton.Visibility = Visibility.Collapsed;
            LaterButton.Content = S.Get("Common_Close");
        }
        else if (canUpdateDll)
        {
            AlsoUpdateDllCheckBox.Visibility = Visibility.Visible;
        }

        PopulateHeader();
        PopulateBody();

        if (!string.IsNullOrEmpty(_notes.HtmlUrl))
            GitHubButton.Visibility = Visibility.Visible;
    }

    private void PopulateHeader()
    {
        WindowTitleBar.Title = S.Format("AppUpdate_BannerTitle", _notes.VersionTag);
        Title = WindowTitleBar.Title;

        ApplyUpdateKindBadge(UpdateKindBadge, UpdateKindText, _notes.UpdateKind, _notes.UpdateKindLabel);

        VersionText.Text = !string.IsNullOrEmpty(_notes.InstalledVersion)
            ? $"v{_notes.InstalledVersion}  \u2192  v{_notes.VersionTag}"
            : $"v{_notes.VersionTag}";

        if (_notes.PublishedAt.HasValue)
        {
            PublishedDateText.Text = "\u2022  " + _notes.PublishedAt.Value.ToLocalTime()
                .ToString("MMM d, yyyy", CultureInfo.InvariantCulture);
            PublishedDateText.Visibility = Visibility.Visible;
        }

        if (!string.IsNullOrWhiteSpace(_notes.Title))
        {
            ReleaseTitleText.Text = _notes.Title;
            ReleaseTitleText.Visibility = Visibility.Visible;
        }
    }

    private void PopulateBody()
    {
        ContentHost.Children.Clear();

        if (!_notes.HasNotes)
        {
            var empty = new TextBlock
            {
                Text = S.Get("ReleaseNotes_NoNotes"),
                FontSize = 13.5,
                TextWrapping = TextWrapping.Wrap
            };
            empty.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
            ContentHost.Children.Add(empty);
            return;
        }

        if (!string.IsNullOrWhiteSpace(_notes.IntroMarkdown))
        {
            var introEl = MarkdownRenderer.Render(_notes.IntroMarkdown);
            if (introEl is FrameworkElement fe)
                fe.Margin = new Thickness(0, 0, 0, 14);
            ContentHost.Children.Add(introEl);
        }

        foreach (var section in _notes.Sections)
        {
            if (section.Tier == ReleaseSectionTier.Breaking)
            {
                ContentHost.Children.Add(CreateBreakingCard(section));
            }
            else if (section.ExpandedByDefault)
            {
                ContentHost.Children.Add(CreateExpandedSection(section));
            }
            else
            {
                ContentHost.Children.Add(CreateCollapsedSection(section));
            }
        }
    }

    private static UIElement CreateBreakingCard(ReleaseSection section)
    {
        var stack = new StackPanel();

        var header = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Margin = new Thickness(0, 0, 0, 8)
        };
        header.Children.Add(new SymbolIcon
        {
            Symbol = SymbolRegular.Warning20,
            Foreground = new SolidColorBrush(Color.FromRgb(0xFF, 0xC8, 0x3D)),
            Margin = new Thickness(0, 0, 8, 0),
            VerticalAlignment = VerticalAlignment.Center
        });
        header.Children.Add(new TextBlock
        {
            Text = section.Heading,
            FontSize = 14.5,
            FontWeight = FontWeights.SemiBold,
            Foreground = new SolidColorBrush(Color.FromRgb(0xFF, 0xD7, 0x6B)),
            VerticalAlignment = VerticalAlignment.Center
        });
        stack.Children.Add(header);
        stack.Children.Add(MarkdownRenderer.Render(section.Markdown));

        return new Border
        {
            Background = new SolidColorBrush(Color.FromArgb(0x22, 0xFF, 0xB9, 0x00)),
            BorderBrush = new SolidColorBrush(Color.FromArgb(0x88, 0xFF, 0xB9, 0x00)),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(8),
            Padding = new Thickness(14, 12, 14, 12),
            Margin = new Thickness(0, 0, 0, 14),
            Child = stack
        };
    }

    private static UIElement CreateExpandedSection(ReleaseSection section)
    {
        var stack = new StackPanel { Margin = new Thickness(0, 0, 0, 16) };

        var headerRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Margin = new Thickness(0, 0, 0, 8)
        };

        var title = new TextBlock
        {
            Text = section.Heading,
            FontSize = 15,
            FontWeight = FontWeights.SemiBold,
            VerticalAlignment = VerticalAlignment.Center
        };
        title.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorPrimaryBrush");
        headerRow.Children.Add(title);

        if (section.ItemCount > 0)
            headerRow.Children.Add(CreateCountPill(section.ItemCount));

        stack.Children.Add(headerRow);
        stack.Children.Add(MarkdownRenderer.Render(section.Markdown));
        return stack;
    }

    private static UIElement CreateCollapsedSection(ReleaseSection section)
    {
        var headerRow = new StackPanel { Orientation = Orientation.Horizontal };

        var title = new TextBlock
        {
            Text = section.Heading,
            FontSize = 14,
            FontWeight = FontWeights.SemiBold,
            VerticalAlignment = VerticalAlignment.Center
        };
        title.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorPrimaryBrush");
        headerRow.Children.Add(title);

        if (section.ItemCount > 0)
            headerRow.Children.Add(CreateCountPill(section.ItemCount));

        return new CardExpander
        {
            Header = headerRow,
            IsExpanded = false,
            Margin = new Thickness(0, 0, 0, 8),
            Content = MarkdownRenderer.Render(section.Markdown)
        };
    }

    private static Border CreateCountPill(int count)
    {
        var tb = new TextBlock
        {
            Text = count.ToString(CultureInfo.InvariantCulture),
            FontSize = 11,
            FontWeight = FontWeights.SemiBold
        };
        tb.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");

        return new Border
        {
            Background = new SolidColorBrush(Color.FromArgb(0x28, 0x80, 0x80, 0x80)),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(7, 1, 7, 1),
            Margin = new Thickness(8, 0, 0, 0),
            VerticalAlignment = VerticalAlignment.Center,
            Child = tb
        };
    }

    internal static void ApplyUpdateKindBadge(Border badge, TextBlock label, UpdateKind kind, string text)
    {
        label.Text = text;
        switch (kind)
        {
            case UpdateKind.Major:
                badge.Background = new SolidColorBrush(Color.FromArgb(0x33, 0x38, 0x98, 0xFF));
                badge.BorderBrush = new SolidColorBrush(Color.FromArgb(0xAA, 0x4C, 0xC2, 0xFF));
                label.Foreground = new SolidColorBrush(Color.FromRgb(0x7A, 0xD3, 0xFF));
                break;
            case UpdateKind.Minor:
                badge.Background = new SolidColorBrush(Color.FromArgb(0x33, 0x2F, 0x7A, 0x2F));
                badge.BorderBrush = new SolidColorBrush(Color.FromArgb(0xAA, 0x6A, 0x9F, 0x42));
                label.Foreground = new SolidColorBrush(Color.FromRgb(0x9A, 0xDC, 0x6B));
                break;
            default:
                badge.Background = new SolidColorBrush(Color.FromArgb(0x28, 0x80, 0x80, 0x80));
                badge.BorderBrush = new SolidColorBrush(Color.FromArgb(0x66, 0x99, 0x99, 0x99));
                label.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
                break;
        }
    }

    private void GitHub_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_notes.HtmlUrl)) return;
        if (!Uri.TryCreate(_notes.HtmlUrl, UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            return;
        }
        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = uri.AbsoluteUri,
                UseShellExecute = true
            })?.Dispose();
        }
        catch { }
    }

    private void UpdateNow_Click(object sender, RoutedEventArgs e)
    {
        UpdateRequested = true;
        UpdateDllRequested = AlsoUpdateDllCheckBox.Visibility == Visibility.Visible
                             && AlsoUpdateDllCheckBox.IsChecked == true;
        DialogResult = true;
        Close();
    }

    private void Later_Click(object sender, RoutedEventArgs e)
    {
        UpdateRequested = false;
        DialogResult = false;
        Close();
    }
}
