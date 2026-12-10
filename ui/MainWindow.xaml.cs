using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using Wpf.Ui.Appearance;
using Wpf.Ui.Controls;
using CloudRedirect.Resources;
using TextBlock = System.Windows.Controls.TextBlock;

namespace CloudRedirect;

public partial class MainWindow : FluentWindow
{
    private Services.AppUpdater.CheckResult? _pendingUpdate;
    private Services.ParsedReleaseNotes? _parsedReleaseNotes;
    private readonly Services.LiveTelemetryService _globalTelemetry = new();
    private readonly System.Windows.Threading.DispatcherTimer _globalTelemetryTimer;
    private bool _globalTelemetryPolling;
    public bool AppUpdateAvailable { get; private set; }
    public Task AppUpdateCheckTask { get; private set; } = Task.CompletedTask;

    public MainWindow()
    {
        InitializeComponent();

        _globalTelemetryTimer = new System.Windows.Threading.DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(1000)
        };
        _globalTelemetryTimer.Tick += async (_, _) => await PollGlobalLiveStatusAsync();

        Closed += (_, _) => _globalTelemetryTimer.Stop();

        Loaded += async (_, _) =>
        {
            try
            {
                SystemThemeWatcher.Watch(this);

                AppUpdateCheckTask = CheckForAutoUpdateAsync();
                UpdateGlobalLivePaneLayout();
                _ = PollGlobalLiveStatusAsync();
                _globalTelemetryTimer.Start();

                var mode = await Task.Run(() => MigrateLegacyMode());
                ApplyMode(mode);

                // If relaunched after an app update with --update-dll, deploy the new DLL and restart Steam
                // before navigating to DashboardPage so it doesn't check the old DLL and show a stale update banner.
                bool updatedDllOnStartup = await ApplyPostUpdateDllIfRequestedAsync();

                if (mode == null)
                    RootNavigation.Navigate(typeof(Pages.ChoiceModePage));
                else
                    RootNavigation.Navigate(typeof(Pages.DashboardPage));

                // If cloud_redirect.dll is missing from Steam, offer a popup to install it immediately.
                if (!updatedDllOnStartup)
                    await PromptInstallMissingDllAsync();
            }
            catch { }
        };
    }

    private void RootNavigation_PaneChanged(Wpf.Ui.Controls.NavigationView sender, RoutedEventArgs args)
    {
        UpdateGlobalLivePaneLayout();
    }

    private void UpdateGlobalLivePaneLayout()
    {
        bool open = RootNavigation.IsPaneOpen;
        GlobalLiveLineText.Visibility = open ? Visibility.Visible : Visibility.Collapsed;
        GlobalLiveRow.HorizontalAlignment = open ? HorizontalAlignment.Left : HorizontalAlignment.Center;
        GlobalLiveStatusCard.Padding = open ? new Thickness(10, 6, 10, 6) : new Thickness(0, 7, 0, 7);
        GlobalLiveStatusCard.Margin = open ? new Thickness(8, 2, 8, 6) : new Thickness(6, 2, 6, 6);
    }

    private void GlobalLiveStatusCard_Click(object sender, System.Windows.Input.MouseButtonEventArgs e)
    {
        RootNavigation.Navigate(typeof(Pages.ActivityPage));
    }

    private async Task PollGlobalLiveStatusAsync()
    {
        if (_globalTelemetryPolling) return;
        _globalTelemetryPolling = true;
        try
        {
            var snap = await _globalTelemetry.PollAsync();
            if (!snap.Connected)
            {
                GlobalLiveDot.Fill = new System.Windows.Media.SolidColorBrush(
                    System.Windows.Media.Color.FromRgb(0x88, 0x88, 0x88));
                GlobalLiveLineText.Text = "Offline • Steam not running";
                GlobalLiveStatusCard.ToolTip = "Offline — Steam / DLL not running (click for Live Activity)";
                return;
            }

            string down = Services.LiveTelemetryService.FormatBytes(snap.DownloadBytesPerSec);
            string up = Services.LiveTelemetryService.FormatBytes(snap.UploadBytesPerSec);

            if (snap.ActiveRequests > 0 || snap.ActiveOps.Count > 0)
            {
                GlobalLiveDot.Fill = new System.Windows.Media.SolidColorBrush(
                    System.Windows.Media.Color.FromRgb(0x4C, 0xC2, 0xFF));
                int active = Math.Max(snap.ActiveRequests, snap.ActiveOps.Count);
                GlobalLiveLineText.Text = $"Sync ({active}) • ↓ {down}/s ↑ {up}/s";
                GlobalLiveStatusCard.ToolTip = $"Syncing ({active} active) • {snap.Provider}\n↓ {down}/s  ↑ {up}/s  •  {snap.CacheHits} cache hits  •  {snap.RateLimitHits} 403s";
            }
            else if (snap.RateLimitHits > 0)
            {
                GlobalLiveDot.Fill = new System.Windows.Media.SolidColorBrush(
                    System.Windows.Media.Color.FromRgb(0xF5, 0x9E, 0x0B));
                GlobalLiveLineText.Text = $"Live • ↓ {down}/s ↑ {up}/s • {snap.RateLimitHits} 403s";
                GlobalLiveStatusCard.ToolTip = $"Live • {snap.Provider} ({snap.RateLimitHits} rate-limit hits)\n↓ {down}/s  ↑ {up}/s  •  {snap.CacheHits} cache hits";
            }
            else
            {
                GlobalLiveDot.Fill = new System.Windows.Media.SolidColorBrush(
                    System.Windows.Media.Color.FromRgb(0x6A, 0xCC, 0x5B));
                GlobalLiveLineText.Text = $"Live • ↓ {down}/s ↑ {up}/s";
                GlobalLiveStatusCard.ToolTip = $"Live • {snap.Provider}\n↓ {down}/s  ↑ {up}/s  •  {snap.CacheHits} cache hits";
            }
        }
        catch { }
        finally
        {
            _globalTelemetryPolling = false;
        }
    }

    private static string? MigrateLegacyMode()
    {
        var mode = Services.SteamDetector.ReadModeSetting();

        if (mode == null)
            return null;

        if (mode != "cloud_redirect")
        {
            try
            {
                Services.ModeService.PersistMode("cloud_redirect", cloudRedirectEnabled: true);
                mode = "cloud_redirect";
            }
            catch { }
        }

        Services.ModeService.SaveClientType("thirdparty");

        return mode;
    }

    public void ApplyMode(string? mode, string? clientType = null)
    {
        var configured = mode == "cloud_redirect";
        var vis = configured ? Visibility.Visible : Visibility.Collapsed;
        NavCloudProvider.Visibility = vis;
        NavApps.Visibility = vis;
        NavCleanup.Visibility = Visibility.Collapsed;

        NavManifestPinning.Visibility = Visibility.Collapsed;
        NavChoiceMode.Visibility = Visibility.Collapsed;

        RootNavigation.UpdateLayout();
    }

    /// <summary>True on first run of a new release version; writes a .news-seen marker.</summary>
    private static bool ShouldShowNews()
    {
        try
        {
            var informational = Assembly.GetExecutingAssembly()
                .GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
            if (string.IsNullOrEmpty(informational)) return false;

            var plus = informational.IndexOf('+');
            var version = plus >= 0 ? informational.Substring(0, plus) : informational;

            if (version.Contains("-TEST", StringComparison.OrdinalIgnoreCase)) return false;

            var markerPath = Path.Combine(Services.SteamDetector.GetConfigDir(), ".news-seen");

            if (File.Exists(markerPath))
            {
                var seen = File.ReadAllText(markerPath).Trim();
                if (seen == version) return false;
            }

            Directory.CreateDirectory(Path.GetDirectoryName(markerPath)!);
            File.WriteAllText(markerPath, version);
            return true;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Returns true if the DLL isn't deployed or config.json doesn't exist yet.
    /// </summary>
    private static bool NeedsSetup()
    {
        var steamPath = Services.SteamDetector.FindSteamPath();
        if (steamPath == null) return true;

        if (!File.Exists(Path.Combine(steamPath, "cloud_redirect.dll")))
            return true;

        var configPath = Services.SteamDetector.GetConfigFilePath();
        if (!File.Exists(configPath))
            return true;

        return false;
    }

    /// <summary>
    /// Checks GitHub for a newer version. If found, shows an inline banner
    /// with changelog and Update/Skip buttons.
    /// </summary>
    private async Task CheckForAutoUpdateAsync()
    {
        try
        {
            var result = await Services.AppUpdater.CheckAsync();
            if (result == null || !result.UpdateAvailable || result.DownloadUrl == null)
                return;

            _pendingUpdate = result;
            var notes = Services.ReleaseNotesParser.Parse(
                result.TagName,
                result.ReleaseName,
                result.Body,
                result.LocalVersion,
                result.RemoteVersion,
                result.PublishedAt,
                result.HtmlUrl);
            _parsedReleaseNotes = notes;

            Windows.ReleaseNotesWindow.ApplyUpdateKindBadge(
                UpdateKindBadge, UpdateKindText, notes.UpdateKind, notes.UpdateKindLabel);
            UpdateKindBadge.Visibility = Visibility.Visible;

            UpdateBannerTitle.Text = !string.IsNullOrWhiteSpace(notes.Title)
                ? S.Format("AppUpdate_BannerTitleWithName", notes.VersionTag, notes.Title)
                : S.Format("AppUpdate_BannerTitle", notes.VersionTag);

            UpdateBannerStatus.Text = !string.IsNullOrWhiteSpace(notes.SummaryLine)
                ? notes.SummaryLine
                : S.Get("AppUpdate_BannerReady");

            if (notes.HasNotes || !string.IsNullOrEmpty(result.HtmlUrl))
                UpdateReleaseNotesButton.Visibility = Visibility.Visible;

            AppUpdateAvailable = true;
            UpdateBanner.Visibility = Visibility.Visible;
        }
        catch
        {
            // Auto-update check failures are non-fatal
        }
    }

    private async void UpdateNow_Click(object sender, RoutedEventArgs e)
    {
        if (_pendingUpdate?.DownloadUrl == null) return;

        bool alsoUpdateDll = false;
        var steamPath = await Task.Run(() => Services.SteamDetector.FindSteamPath());
        if (!string.IsNullOrEmpty(steamPath))
        {
            var box = new Wpf.Ui.Controls.MessageBox
            {
                Title = CloudRedirect.Resources.S.Get("AppUpdate_DialogTitle"),
                Content = new TextBlock
                {
                    Text = CloudRedirect.Resources.S.Get("AppUpdate_DialogPrompt"),
                    TextWrapping = TextWrapping.Wrap
                },
                PrimaryButtonText = CloudRedirect.Resources.S.Get("AppUpdate_UpdateAppAndDll"),
                PrimaryButtonAppearance = ControlAppearance.Primary,
                SecondaryButtonText = CloudRedirect.Resources.S.Get("AppUpdate_AppOnly"),
                CloseButtonText = CloudRedirect.Resources.S.Get("Common_Cancel")
            };

            var choice = await box.ShowDialogAsync();
            if (choice == Wpf.Ui.Controls.MessageBoxResult.None)
                return; // Cancelled

            alsoUpdateDll = choice == Wpf.Ui.Controls.MessageBoxResult.Primary;
        }

        await StartPendingUpdateAsync(alsoUpdateDll);
    }

    private async Task StartPendingUpdateAsync(bool alsoUpdateDll = false)
    {
        if (_pendingUpdate?.DownloadUrl == null) return;

        var versionStr = _pendingUpdate.TagName?.TrimStart('v') ?? "unknown";

        // Switch banner to download mode
        UpdateNowButton.Visibility = Visibility.Collapsed;
        UpdateSkipButton.Visibility = Visibility.Collapsed;
        UpdateReleaseNotesButton.Visibility = Visibility.Collapsed;
        UpdateBannerStatus.Text = S.Format("AppUpdate_DownloadingVersion", versionStr);
        UpdateProgressBar.Visibility = Visibility.Visible;
        UpdateProgressBar.IsIndeterminate = true;

        var error = await Services.AppUpdater.DownloadAndApplyAsync(
            _pendingUpdate.DownloadUrl,
            (pct, status) => Dispatcher.Invoke(() =>
            {
                UpdateBannerStatus.Text = status;
                if (pct >= 0)
                {
                    UpdateProgressBar.IsIndeterminate = false;
                    UpdateProgressBar.Value = pct;
                }
                else
                {
                    UpdateProgressBar.IsIndeterminate = true;
                }
            }),
            updateDllAfterRelaunch: alsoUpdateDll,
            expectedSha256: _pendingUpdate.ExpectedSha256);

        if (error != null)
        {
            UpdateBannerTitle.Text = S.Get("Dashboard_UpdateFailed");
            UpdateBannerStatus.Text = error;
            UpdateProgressBar.Visibility = Visibility.Collapsed;
            UpdateBanner.Background = new System.Windows.Media.SolidColorBrush(
                System.Windows.Media.Color.FromArgb(0x33, 0xC4, 0x2B, 0x1C));
            UpdateBanner.BorderBrush = new System.Windows.Media.SolidColorBrush(
                System.Windows.Media.Color.FromRgb(0xC4, 0x2B, 0x1C));
            UpdateNowButton.Visibility = Visibility.Visible;
            UpdateSkipButton.Visibility = Visibility.Visible;
            if (_parsedReleaseNotes != null && (_parsedReleaseNotes.HasNotes || !string.IsNullOrEmpty(_pendingUpdate?.HtmlUrl)))
                UpdateReleaseNotesButton.Visibility = Visibility.Visible;
        }
        // If successful, the process will have exited already
    }

    private async void UpdateReleaseNotes_Click(object sender, RoutedEventArgs e)
    {
        if (_parsedReleaseNotes == null) return;

        bool canUpdateDll = await Task.Run(() => Services.SteamDetector.FindSteamPath() != null);
        var popup = new Windows.ReleaseNotesWindow(
            _parsedReleaseNotes,
            allowUpdate: _pendingUpdate?.DownloadUrl != null,
            canUpdateDll: canUpdateDll)
        {
            Owner = this
        };
        popup.ShowDialog();

        if (popup.UpdateRequested)
            await StartPendingUpdateAsync(alsoUpdateDll: popup.UpdateDllRequested);
    }

    private void UpdateSkip_Click(object sender, RoutedEventArgs e)
    {
        UpdateBanner.Visibility = Visibility.Collapsed;
        _pendingUpdate = null;
        _parsedReleaseNotes = null;
    }

    private async Task<bool> ApplyPostUpdateDllIfRequestedAsync()
    {
        var args = Environment.GetCommandLineArgs();
        bool requested = false;
        for (int i = 1; i < args.Length; i++)
        {
            if (string.Equals(args[i], "--update-dll", StringComparison.OrdinalIgnoreCase))
            {
                requested = true;
                break;
            }
        }
        if (!requested) return false;

        var steamPath = await Task.Run(() => Services.SteamDetector.FindSteamPath());
        if (string.IsNullOrEmpty(steamPath)) return false;

        var res = await Services.DllInstallerService.InstallOrReinstallAsync(steamPath);
        if (!res.Success)
        {
            await Services.Dialog.ShowErrorAsync(CloudRedirect.Resources.S.Get("AppUpdate_DllUpdateFailed"), res.Message);
            return true;
        }

        if (res.SteamWasRunning)
            Services.DllInstallerService.LaunchSteam(steamPath);

        return true;
    }

    private async Task PromptInstallMissingDllAsync()
    {
        var steamPath = await Task.Run(() => Services.SteamDetector.FindSteamPath());
        if (string.IsNullOrEmpty(steamPath)) return;

        var dllPath = Path.Combine(steamPath, "cloud_redirect.dll");
        if (File.Exists(dllPath))
        {
            // Keep NTFS overwrite protection in sync with the user's setting
            // (only lock when the deployed DLL is actually up to date).
            await Task.Run(() =>
            {
                if (Services.EmbeddedDll.IsDeployedCurrent(dllPath) == true)
                    Services.DllProtectionService.SyncProtection(dllPath);
            });
            return;
        }

        bool installNow = await Services.Dialog.ChoiceAsync(
            S.Get("MainWindow_MissingDllTitle"),
            S.Format("MainWindow_MissingDllPrompt", steamPath),
            S.Get("Settings_InstallDll"),
            S.Get("ReleaseNotes_Later"));

        if (!installNow) return;

        var res = await Services.DllInstallerService.InstallOrReinstallAsync(steamPath);
        if (!res.Success)
        {
            await Services.Dialog.ShowErrorAsync(S.Get("MainWindow_InstallFailedTitle"), res.Message);
            return;
        }

        if (res.SteamWasRunning)
        {
            bool restart = await Services.Dialog.ConfirmAsync(
                S.Get("Dashboard_DllUpdatedTitle"),
                S.Get("Dashboard_DllUpdatedRestartPrompt"));
            if (restart)
                Services.DllInstallerService.LaunchSteam(steamPath);
        }
        else
        {
            await Services.Dialog.ShowInfoAsync(S.Get("Dashboard_CloudRedirectDll"), res.Message);
        }

        // Refresh Dashboard so DLL status flips to Installed immediately
        RootNavigation.Navigate(typeof(Pages.DashboardPage));
    }

    public void NavigateToApps()
    {
        RootNavigation.Navigate(typeof(Pages.AppsPage));
    }

    public void ShowRestartSteam()
    {
        // Button is always visible now; kept for callers.
    }

    private async void RestartSteamItem_Click(object sender, RoutedEventArgs e)
    {
        var steamPath = Services.SteamDetector.FindSteamPath();
        if (steamPath == null) return;

        var steamExe = Path.Combine(steamPath, "steam.exe");
        if (!File.Exists(steamExe)) return;

        // Graceful shutdown first
        var procs = Process.GetProcessesByName("steam");
        bool wasRunning = procs.Length > 0;
        foreach (var p in procs) p.Dispose();

        if (wasRunning)
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = steamExe,
                Arguments = "-shutdown",
                UseShellExecute = true
            })?.Dispose();

            // Wait up to 15s for Steam to close
            for (int i = 0; i < 30; i++)
            {
                await Task.Delay(500);
                var check = Process.GetProcessesByName("steam");
                bool still = check.Length > 0;
                foreach (var p in check) p.Dispose();
                if (!still) break;
            }
        }

        try
        {
            Process.Start(new ProcessStartInfo
            {
                FileName = steamExe,
                UseShellExecute = true
            })?.Dispose();
        }
        catch { }

        RestartSteamItem.Visibility = Visibility.Collapsed;
    }
}
