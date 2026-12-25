using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;
using CloudRedirect.Resources;
using CloudRedirect.Services;
using Wpf.Ui.Controls;

namespace CloudRedirect.Pages;

public partial class ActivityPage : Page
{
    private sealed record ActiveOpRow(string OpLabel, string AppLabel, string Target, string ElapsedDisplay);

    private static readonly Brush DisconnectedBgBrush = Freeze(Color.FromArgb(0x22, 0x88, 0x88, 0x88));
    private static readonly Brush DisconnectedBorderBrush = Freeze(Color.FromArgb(0x66, 0x88, 0x88, 0x88));
    private static readonly Brush DisconnectedFgBrush = Freeze(Color.FromRgb(0xAA, 0xAA, 0xAA));
    private static readonly Brush LiveBgBrush = Freeze(Color.FromArgb(0x33, 0x2F, 0x7A, 0x2F));
    private static readonly Brush LiveBorderBrush = Freeze(Color.FromArgb(0xAA, 0x6A, 0x9F, 0x42));
    private static readonly Brush LiveFgBrush = Freeze(Color.FromRgb(0x9A, 0xDC, 0x6B));
    private static readonly Brush WarnFgBrush = Freeze(Color.FromRgb(0xF5, 0x9E, 0x0B));

    private static SolidColorBrush Freeze(Color c)
    {
        var b = new SolidColorBrush(c);
        b.Freeze();
        return b;
    }

    private readonly LiveTelemetryService _telemetry = LiveTelemetryService.Shared;
    private readonly DispatcherTimer _timer;
    private CancellationTokenSource? _cts;
    private bool _paused;
    private bool _polling;

    public ActivityPage()
    {
        InitializeComponent();

        _timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
        _timer.Tick += async (_, _) =>
        {
            try { await PollOnceAsync(); }
            catch { }
        };

        Loaded += async (_, _) =>
        {
            try
            {
                _cts = new CancellationTokenSource();
                if (_telemetry.LastSnapshot != null && !_paused)
                    ApplySnapshot(_telemetry.LastSnapshot);
                await PollOnceAsync();
                if (!_paused) _timer.Start();
            }
            catch { }
        };

        Unloaded += (_, _) =>
        {
            _timer.Stop();
            _cts?.Cancel();
            _cts?.Dispose();
            _cts = null;
        };
    }

    private async Task PollOnceAsync()
    {
        if (_paused || _polling || _cts == null) return;
        _polling = true;
        try
        {
            var snap = await _telemetry.PollAsync(_cts.Token);
            ApplySnapshot(snap);
        }
        catch { }
        finally
        {
            _polling = false;
        }
    }

    private void ApplySnapshot(TelemetrySnapshot snap)
    {
        if (!snap.Connected)
        {
            ConnectionBadgeText.Text = S.Get("Activity_NotRunning");
            ConnectionBadge.Background = DisconnectedBgBrush;
            ConnectionBadge.BorderBrush = DisconnectedBorderBrush;
            ConnectionBadgeText.Foreground = DisconnectedFgBrush;
            ProviderLabel.Text = string.Format(S.Get("Activity_Provider"), "—");
            DownSpeedText.Text = "0 B/s";
            UpSpeedText.Text = "0 B/s";
            ConcurrencyText.Text = string.Format(S.Get("Activity_ActiveCount"), 0);
            ConcurrencyDetailText.Text = "0 DL • 0 UL";
            ActiveOpsList.Visibility = Visibility.Collapsed;
            IdleText.Visibility = Visibility.Visible;
            IdleText.Text = S.Get("Activity_WaitingDll");
            return;
        }

        ConnectionBadgeText.Text = $"Live • PID {snap.Pid}";
        ConnectionBadge.Background = LiveBgBrush;
        ConnectionBadge.BorderBrush = LiveBorderBrush;
        ConnectionBadgeText.Foreground = LiveFgBrush;

        ProviderLabel.Text = $"{string.Format(S.Get("Activity_Provider"), snap.Provider)}  •  127.0.0.1:{snap.Port}";

        DownSpeedText.Text = $"{LiveTelemetryService.FormatBytes(snap.DownloadBytesPerSec)}/s";
        DownTotalText.Text = string.Format(S.Get("Activity_Total"), LiveTelemetryService.FormatBytes(snap.BytesDownloaded));

        UpSpeedText.Text = $"{LiveTelemetryService.FormatBytes(snap.UploadBytesPerSec)}/s";
        UpTotalText.Text = string.Format(S.Get("Activity_Total"), LiveTelemetryService.FormatBytes(snap.BytesUploaded));

        ConcurrencyText.Text = string.Format(S.Get("Activity_ActiveCount"), snap.ActiveRequests);
        ConcurrencyDetailText.Text = $"{snap.ActiveDownloads} DL • {snap.ActiveUploads} UL";

        CacheHitsText.Text = string.Format(S.Get("Activity_CacheHits"), snap.CacheHits);
        RateLimitText.Text = $"{snap.CloudFetches} cloud • {snap.RateLimitHits} 403s";
        if (snap.RateLimitHits > 0)
            RateLimitText.Foreground = WarnFgBrush;
        else
            RateLimitText.SetResourceReference(System.Windows.Controls.TextBlock.ForegroundProperty, "TextFillColorTertiaryBrush");

        if (snap.ActiveOps.Count == 0)
        {
            ActiveOpsList.Visibility = Visibility.Collapsed;
            IdleText.Visibility = Visibility.Visible;
            IdleText.Text = S.Get("Activity_Idle");
        }
        else
        {
            IdleText.Visibility = Visibility.Collapsed;
            ActiveOpsList.Visibility = Visibility.Visible;
            ActiveOpsList.ItemsSource = snap.ActiveOps.Select(o => new ActiveOpRow(
                o.Op.ToUpperInvariant(),
                $"App {o.AppId}",
                o.Target,
                $"{o.ElapsedMs / 1000.0:0.1}s")).ToList();
        }

        if (snap.Events.Count == 0)
        {
            EventsBox.Text = "No telemetry events recorded yet this session.";
        }
        else
        {
            var sb = new StringBuilder();
            for (int i = snap.Events.Count - 1; i >= 0; i--)
            {
                var ev = snap.Events[i];
                sb.AppendLine($"[{ev.Time}] [{ev.Level.ToUpperInvariant()}] {ev.Message}");
            }
            EventsBox.Text = sb.ToString().TrimEnd();
        }
    }

    private void PauseButton_Click(object sender, RoutedEventArgs e)
    {
        _paused = !_paused;
        if (_paused)
        {
            _timer.Stop();
            PauseButton.Content = S.Get("Activity_Resume");
            PauseButton.Icon = new SymbolIcon(SymbolRegular.Play20);
        }
        else
        {
            _telemetry.ResetSpeedBaseline();
            _timer.Start();
            PauseButton.Content = S.Get("Activity_Pause");
            PauseButton.Icon = new SymbolIcon(SymbolRegular.Pause20);
        }
    }

    private void OpenLog_Click(object sender, RoutedEventArgs e)
    {
        var steamPath = SteamDetector.FindSteamPath();
        if (steamPath == null) return;
        var logPath = Path.Combine(steamPath, "cloud_redirect.log");
        if (File.Exists(logPath))
        {
            try
            {
                Process.Start(new ProcessStartInfo(logPath) { UseShellExecute = true })?.Dispose();
            }
            catch { }
        }
    }
}
