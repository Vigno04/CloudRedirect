using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using CloudRedirect.Resources;
using CloudRedirect.Services;

namespace CloudRedirect.Pages;

public partial class V4CloudPage : Page
{
    private sealed record BridgeAppItem(string Status, string AppId, string AppName, string System)
    {
        public override string ToString() => $"[{Status}] {AppName} ({AppId}) \u2022 system: {System}";
    }

    private string _provider = "gdrive";
    private string _v3AccountId = "";
    private string? _pauseFlagPath;

    private static readonly SolidColorBrush[] HeatmapBrushes =
    {
        FreezeBrush(Color.FromRgb(0x1E, 0x24, 0x2B)), // 0
        FreezeBrush(Color.FromRgb(0x0E, 0x44, 0x29)), // 1
        FreezeBrush(Color.FromRgb(0x00, 0x6D, 0x32)), // 2
        FreezeBrush(Color.FromRgb(0x26, 0xA6, 0x41)), // 3
        FreezeBrush(Color.FromRgb(0x39, 0xD3, 0x53)), // 4+
    };

    private static SolidColorBrush FreezeBrush(Color c)
    {
        var b = new SolidColorBrush(c);
        b.Freeze();
        return b;
    }

    public V4CloudPage()
    {
        InitializeComponent();
        Loaded += async (_, _) =>
        {
            try { await LoadCachedThenRefreshAsync(); }
            catch { }
        };
    }

    private static string DetectConfiguredProvider()
    {
        try
        {
            string cfgPath = SteamDetector.GetConfigFilePath();
            if (File.Exists(cfgPath))
            {
                using var doc = JsonDocument.Parse(File.ReadAllText(cfgPath));
                if (doc.RootElement.TryGetProperty("provider", out var p) && !string.IsNullOrWhiteSpace(p.GetString()))
                    return p.GetString()!;
            }
        }
        catch { }
        return "gdrive";
    }

    private async Task LoadCachedThenRefreshAsync()
    {
        _provider = DetectConfiguredProvider();

        // Paint cached overview immediately so navigation feels instant
        var cached = V4CacheService.Load(_provider);
        if (cached != null)
            ApplyOverviewToUi(cached);

        await RefreshAsync();
    }

    private void ApplyOverviewToUi(V4OverviewCache data)
    {
        string kind = string.IsNullOrWhiteSpace(data.FormatKind) ? "unknown" : data.FormatKind;
        StatusSubtitle.Text = S.Format("V4_StatusFormat", data.Provider.ToUpperInvariant(), kind.ToUpperInvariant());
        _v3AccountId = data.V3AccountId;

        FormatBadge.Visibility = Visibility.Visible;
        if (kind == "v4")
        {
            FormatBadgeText.Text = "v4 Active";
            FormatBadge.Background = new SolidColorBrush(Color.FromArgb(0x33, 0x2F, 0x7A, 0x2F));
            FormatBadge.BorderBrush = new SolidColorBrush(Color.FromArgb(0xAA, 0x6A, 0x9F, 0x42));
            FormatBadgeText.Foreground = new SolidColorBrush(Color.FromRgb(0x9A, 0xDC, 0x6B));
        }
        else if (kind is "v3" or "migration_in_progress")
        {
            FormatBadgeText.Text = kind == "migration_in_progress" ? "Migration Paused" : "v3 Legacy";
            FormatBadge.Background = new SolidColorBrush(Color.FromArgb(0x26, 0xFF, 0xB9, 0x00));
            FormatBadge.BorderBrush = new SolidColorBrush(Color.FromArgb(0x88, 0xFF, 0xB9, 0x00));
            FormatBadgeText.Foreground = new SolidColorBrush(Color.FromRgb(0xFF, 0xD7, 0x6B));
        }
        else
        {
            FormatBadgeText.Text = kind.ToUpperInvariant();
            FormatBadge.Background = new SolidColorBrush(Color.FromArgb(0x28, 0x80, 0x80, 0x80));
            FormatBadge.BorderBrush = new SolidColorBrush(Color.FromArgb(0x66, 0x99, 0x99, 0x99));
            FormatBadgeText.SetResourceReference(TextBlock.ForegroundProperty, "TextFillColorSecondaryBrush");
        }

        if (kind is "v3" or "migration_in_progress")
        {
            MigrationCard.Visibility = Visibility.Visible;
            StartMigrateBtn.Content = kind == "migration_in_progress"
                ? S.Get("V4_ResumeMigration")
                : S.Get("V4_StartMigration");
        }
        else
        {
            MigrationCard.Visibility = Visibility.Collapsed;
        }

        if (kind == "v4" && data.Games.Count > 0)
        {
            var systems = data.Games
                .Select(g => g.System)
                .Where(s => !string.IsNullOrWhiteSpace(s))
                .Distinct(StringComparer.OrdinalIgnoreCase)
                .Select(s => s.Equals("steam", StringComparison.OrdinalIgnoreCase) ? "Steam"
                           : s.Equals("switch", StringComparison.OrdinalIgnoreCase) ? "Switch"
                           : s.ToUpperInvariant())
                .ToList();
            string sysText = systems.Count > 0 ? $" across {string.Join(", ", systems)}" : "";
            OverviewSummaryText.Text =
                $"{data.Games.Count} game{(data.Games.Count == 1 ? "" : "s")} synced in Cloud v4{sysText}. " +
                "Open any game in Apps to view its snapshot timeline, pin snapshots, or roll back.";
        }
        else
        {
            OverviewSummaryText.Text =
                "Per-game Cloud v4 snapshots, pinning, and rollback are available directly inside Apps when you open a game.";
        }

        StatsSummaryText.Text = data.HasStats
            ? S.Format("V4_StatsSummary",
                data.TotalMinutes / 60, data.TotalMinutes % 60,
                data.PcMinutes / 60, data.PcMinutes % 60,
                data.AndroidMinutes / 60, data.AndroidMinutes % 60)
            : S.Get("V4_NoStats");

        // Update KPI cards, platform bar, and 12-week GitHub-style activity heatmap
        var distinctSystems = data.Games
            .Select(g => g.System)
            .Where(s => !string.IsNullOrWhiteSpace(s))
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .Count();
        KpiGamesText.Text = data.Games.Count.ToString();
        KpiSystemsText.Text = distinctSystems.ToString();
        KpiPlaytimeText.Text = data.TotalMinutes >= 60
            ? $"{data.TotalMinutes / 60}h {data.TotalMinutes % 60}m"
            : $"{data.TotalMinutes}m";
        KpiAchievementsText.Text = data.HasStats ? "—" : "0";

        long totalPlatform = data.PcMinutes + data.AndroidMinutes;
        if (totalPlatform > 0)
        {
            PcBarCol.Width = new GridLength(Math.Max(0, data.PcMinutes), GridUnitType.Star);
            AndroidBarCol.Width = new GridLength(Math.Max(0, data.AndroidMinutes), GridUnitType.Star);
        }
        else
        {
            PcBarCol.Width = new GridLength(1, GridUnitType.Star);
            AndroidBarCol.Width = new GridLength(0, GridUnitType.Star);
        }

        RenderActivityHeatmap(data);
    }

    private void RenderActivityHeatmap(V4OverviewCache data)
    {
        if (ActivityHeatmapGrid == null) return;
        ActivityHeatmapGrid.Children.Clear();

        var today = DateTime.Today;
        var counts = new int[84]; // 12 weeks * 7 days

        // Build real per-day activity buckets from cached activity counts and game last_synced_at timestamps.
        if (data.ActivityDayCounts != null && data.ActivityDayCounts.Count > 0)
        {
            for (int dayIndex = 0; dayIndex < 84; dayIndex++)
            {
                var dateKey = today.AddDays(-(83 - dayIndex)).ToString("yyyy-MM-dd");
                if (data.ActivityDayCounts.TryGetValue(dateKey, out int c) && c > 0)
                    counts[dayIndex] = c;
            }
        }
        else
        {
            foreach (var g in data.Games)
            {
                if (g.LastSyncedAt <= 0) continue;
                try
                {
                    var localDate = DateTimeOffset.FromUnixTimeSeconds(g.LastSyncedAt).LocalDateTime.Date;
                    int daysAgo = (int)(today - localDate).TotalDays;
                    if (daysAgo >= 0 && daysAgo < 84)
                        counts[83 - daysAgo]++;
                }
                catch { }
            }
        }

        for (int row = 0; row < 7; row++)
        {
            for (int col = 0; col < 12; col++)
            {
                int dayIndex = col * 7 + row;
                var date = today.AddDays(-(83 - dayIndex));
                int c = counts[dayIndex];
                int level = c <= 0 ? 0 : c == 1 ? 1 : c == 2 ? 2 : c == 3 ? 3 : 4;

                ActivityHeatmapGrid.Children.Add(new Border
                {
                    Width = 14,
                    Height = 14,
                    CornerRadius = new CornerRadius(3),
                    Margin = new Thickness(2),
                    Background = HeatmapBrushes[level],
                    ToolTip = $"{date:yyyy-MM-dd}: {c}"
                });
            }
        }
    }

    private async Task RefreshAsync()
    {
        _provider = DetectConfiguredProvider();
        RefreshBtn.IsEnabled = false;
        if (V4CacheService.Load(_provider) == null)
            StatusSubtitle.Text = S.Format("V4_StatusChecking", _provider.ToUpperInvariant());

        try
        {
            using var fmtDoc = await V4CliService.DetectFormatAsync(_provider);
            string kind = fmtDoc?.RootElement.TryGetProperty("kind", out var kp) == true
                ? (kp.GetString() ?? "error")
                : "error";

            string v3Acct = "";
            if (fmtDoc?.RootElement.TryGetProperty("v3_accounts", out var accts) == true &&
                accts.ValueKind == JsonValueKind.Array && accts.GetArrayLength() > 0)
            {
                v3Acct = accts[0].GetString() ?? "";
            }

            var overview = new V4OverviewCache
            {
                Provider = _provider,
                FormatKind = kind,
                V3AccountId = v3Acct
            };

            if (kind == "v4")
            {
                using var lgDoc = await V4CliService.ListGamesAsync(_provider);
                if (lgDoc?.RootElement.TryGetProperty("games", out var gArr) == true && gArr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var g in gArr.EnumerateArray())
                    {
                        overview.Games.Add(new V4CachedGame
                        {
                            System = g.TryGetProperty("system", out var sp) ? sp.GetString() ?? "" : "",
                            Profile = g.TryGetProperty("profile", out var pp) ? pp.GetString() ?? "" : "",
                            GameId = g.TryGetProperty("game_id", out var gp) ? gp.GetString() ?? "" : "",
                            Title = g.TryGetProperty("title", out var tp) ? tp.GetString() ?? "" : "",
                            Cn = g.TryGetProperty("cn", out var cp) ? cp.GetUInt64() : 0UL,
                            FileCount = g.TryGetProperty("file_count", out var fp) ? fp.GetInt32() : 0,
                            DeviceName = g.TryGetProperty("device_name", out var dp) ? dp.GetString() ?? "" : "",
                            LastSyncedAt = g.TryGetProperty("last_synced_at", out var lsp) && lsp.TryGetInt64(out var lsVal)
                                ? lsVal
                                : (g.TryGetProperty("updated_at", out var up) && up.TryGetInt64(out var uVal) ? uVal : 0L)
                        });
                    }
                }

                foreach (var game in overview.Games)
                {
                    if (game.LastSyncedAt <= 0) continue;
                    try
                    {
                        var key = DateTimeOffset.FromUnixTimeSeconds(game.LastSyncedAt).LocalDateTime.ToString("yyyy-MM-dd");
                        overview.ActivityDayCounts[key] = overview.ActivityDayCounts.GetValueOrDefault(key) + 1;
                    }
                    catch { }
                }

                var profilePairs = overview.Games
                    .Where(x => !string.IsNullOrWhiteSpace(x.System) && !string.IsNullOrWhiteSpace(x.Profile))
                    .Select(x => (x.System, x.Profile))
                    .Distinct()
                    .ToList();

                await PopulateStatsAsync(overview, profilePairs);
            }

            V4CacheService.Save(overview);
            ApplyOverviewToUi(overview);

            await RefreshBridgeAppsAsync();
        }
        catch (Exception ex)
        {
            StatusSubtitle.Text = S.Format("V4_StatusError", ex.Message);
        }
        finally
        {
            RefreshBtn.IsEnabled = true;
        }
    }

    private async Task PopulateStatsAsync(V4OverviewCache overview, List<(string System, string Profile)> profilePairs)
    {
        long totalMins = 0, pcMins = 0, androidMins = 0;
        bool anyFound = false;
        foreach (var (system, profile) in profilePairs)
        {
            using var stDoc = await V4CliService.GetProfileStatsAsync(_provider, system, profile);
            if (stDoc?.RootElement.TryGetProperty("stats", out var statsObj) == true && statsObj.ValueKind == JsonValueKind.Object)
            {
                foreach (var app in statsObj.EnumerateObject())
                {
                    if (app.Value.TryGetProperty("playtime", out var pt) && pt.ValueKind == JsonValueKind.Object)
                    {
                        anyFound = true;
                        if (pt.TryGetProperty("minutes_forever", out var mf)) totalMins += mf.GetInt64();
                        if (pt.TryGetProperty("windows", out var wm)) pcMins += wm.GetInt64();
                        if (pt.TryGetProperty("linux", out var lm)) pcMins += lm.GetInt64();
                        if (pt.TryGetProperty("android", out var am)) androidMins += am.GetInt64();
                        if (pt.TryGetProperty("last_played", out var lp) && lp.TryGetInt64(out var lpVal) && lpVal > 0)
                        {
                            try
                            {
                                var key = DateTimeOffset.FromUnixTimeSeconds(lpVal).LocalDateTime.ToString("yyyy-MM-dd");
                                overview.ActivityDayCounts[key] = overview.ActivityDayCounts.GetValueOrDefault(key) + 1;
                            }
                            catch { }
                        }
                    }
                }
            }
        }
        overview.HasStats = anyFound;
        overview.TotalMinutes = totalMins;
        overview.PcMinutes = pcMins;
        overview.AndroidMinutes = androidMins;
    }

    private async Task RefreshBridgeAppsAsync()
    {
        using var doc = await V4CliService.ListBridgeAppsAsync();
        var items = new List<BridgeAppItem>();
        if (doc != null)
        {
            void AddBucket(string prop, string statusLabel)
            {
                if (doc.RootElement.TryGetProperty(prop, out var arr) && arr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var el in arr.EnumerateArray())
                    {
                        items.Add(new BridgeAppItem(
                            statusLabel,
                            el.TryGetProperty("app_id", out var idp) ? idp.GetString() ?? "" : "",
                            el.TryGetProperty("app_name", out var np) ? np.GetString() ?? "" : "",
                            el.TryGetProperty("system", out var sp) ? sp.GetString() ?? "*" : "*"
                        ));
                    }
                }
            }
            AddBucket("pending", S.Get("V4_StatusPending"));
            AddBucket("approved", S.Get("V4_StatusApproved"));
            AddBucket("blocked", S.Get("V4_StatusBlocked"));
        }
        BridgeAppsList.ItemsSource = items;
        BridgeEmptyText.Visibility = items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        BridgeAppsList.Visibility = items.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
    }

    private void OpenAppsBtn_Click(object sender, RoutedEventArgs e)
    {
        if (Window.GetWindow(this) is MainWindow mw)
            mw.NavigateToApps();
    }

    private async void ApproveBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        try
        {
            await V4CliService.ApproveBridgeAppAsync(item.AppId, item.AppName, "*");
            await RefreshBridgeAppsAsync();
        }
        catch (Exception ex) { await Dialog.ShowErrorAsync(S.Get("Common_Error"), ex.Message); }
    }

    private async void BlockBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        try
        {
            await V4CliService.BlockBridgeAppAsync(item.AppId, item.AppName);
            await RefreshBridgeAppsAsync();
        }
        catch (Exception ex) { await Dialog.ShowErrorAsync(S.Get("Common_Error"), ex.Message); }
    }

    private async void RevokeBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        try
        {
            await V4CliService.RevokeBridgeAppAsync(item.AppId);
            await RefreshBridgeAppsAsync();
        }
        catch (Exception ex) { await Dialog.ShowErrorAsync(S.Get("Common_Error"), ex.Message); }
    }

    private async void RefreshBtn_Click(object sender, RoutedEventArgs e)
    {
        try { await RefreshAsync(); }
        catch { }
    }

    private async void StartMigrateBtn_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_v3AccountId)) return;
        try
        {
            Directory.CreateDirectory(V4CliService.LocalV4Root);
            string progressPath = Path.Combine(V4CliService.LocalV4Root, "migration_progress.json");
            _pauseFlagPath = Path.Combine(V4CliService.LocalV4Root, "migration_pause.flag");
            try { File.Delete(progressPath); File.Delete(_pauseFlagPath); } catch { }

            StartMigrateBtn.IsEnabled = false;
            PauseMigrateBtn.Visibility = Visibility.Visible;
            MigrationProgressBar.Visibility = Visibility.Visible;
            MigrationProgressBar.Value = 0;

            using var pollCts = new CancellationTokenSource();
            var poller = Task.Run(async () =>
            {
                while (!pollCts.IsCancellationRequested)
                {
                    if (File.Exists(progressPath))
                    {
                        try
                        {
                            using var pd = JsonDocument.Parse(File.ReadAllText(progressPath));
                            int pct = pd.RootElement.TryGetProperty("percent", out var pp) ? pp.GetInt32() : 0;
                            int done = pd.RootElement.TryGetProperty("done", out var dp) ? dp.GetInt32() : 0;
                            int tot = pd.RootElement.TryGetProperty("total", out var tp) ? tp.GetInt32() : 0;
                            string cur = pd.RootElement.TryGetProperty("current_app", out var cp) ? cp.GetString() ?? "" : "";
                            Dispatcher.Invoke(() =>
                            {
                                MigrationProgressBar.Value = pct;
                                MigrationStatusText.Text = S.Format("V4_MigrationProgress", done, tot, pct, cur);
                            });
                        }
                        catch { }
                    }
                    await Task.Delay(400, pollCts.Token).ContinueWith(_ => { });
                }
            });

            try
            {
                using var resDoc = await V4CliService.MigrateV3Async(_provider, _v3AccountId, progressPath, _pauseFlagPath);
                bool ok = resDoc?.RootElement.TryGetProperty("success", out var sp) == true && sp.GetBoolean();
                MigrationProgressBar.Value = ok ? 100 : MigrationProgressBar.Value;
                MigrationStatusText.Text = ok ? S.Get("V4_MigrationDone") : S.Get("V4_MigrationPaused");
            }
            finally
            {
                pollCts.Cancel();
                await poller;
                StartMigrateBtn.IsEnabled = true;
                PauseMigrateBtn.Visibility = Visibility.Collapsed;
            }

            V4CacheService.Invalidate();
            await RefreshAsync();
        }
        catch (Exception ex)
        {
            StartMigrateBtn.IsEnabled = true;
            PauseMigrateBtn.Visibility = Visibility.Collapsed;
            await Dialog.ShowErrorAsync(S.Get("Common_Error"), ex.Message);
        }
    }

    private void PauseMigrateBtn_Click(object sender, RoutedEventArgs e)
    {
        if (!string.IsNullOrEmpty(_pauseFlagPath))
        {
            try { File.WriteAllText(_pauseFlagPath, "1"); } catch { }
            MigrationStatusText.Text = S.Get("V4_MigrationPausing");
        }
    }
}
