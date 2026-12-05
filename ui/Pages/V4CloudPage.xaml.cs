using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using CloudRedirect.Resources;
using CloudRedirect.Services;

namespace CloudRedirect.Pages;

public partial class V4CloudPage : Page
{
    private sealed record V4GameItem(string System, string Profile, string GameId, string Title, ulong Cn, int FileCount, string DeviceName)
    {
        public override string ToString() =>
            $"[{System.ToUpperInvariant()}] {(string.IsNullOrWhiteSpace(Title) ? GameId : Title)} — CN #{Cn} ({FileCount} file)";
    }

    private sealed record V4SnapshotItem(ulong Cn, long Ts, string DeviceName, string Platform, bool Pinned, int FileCount, string Note)
    {
        public override string ToString()
        {
            var dt = Ts > 0 ? DateTimeOffset.FromUnixTimeSeconds(Ts).LocalDateTime.ToString("dd/MM/yy HH:mm") : "";
            var pin = Pinned ? " ★" : "";
            var noteStr = string.IsNullOrWhiteSpace(Note) ? "" : $" — {Note}";
            return $"CN #{Cn}{pin} • {dt} • {DeviceName} ({Platform}) • {FileCount} file{noteStr}";
        }
    }

    private sealed record BridgeAppItem(string Status, string AppId, string AppName, string System)
    {
        public override string ToString() => $"[{Status}] {AppName} ({AppId}) • system: {System}";
    }

    private string _provider = "gdrive";
    private string _v3AccountId = "";
    private List<V4GameItem> _allGames = new();
    private V4GameItem? _selectedGame;
    private string? _pauseFlagPath;

    public V4CloudPage()
    {
        InitializeComponent();
        Loaded += async (_, _) => await RefreshAsync();
    }

    private static string DetectConfiguredProvider()
    {
        try
        {
            string cfgPath = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "CloudRedirect", "config.json");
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

    private async Task RefreshAsync()
    {
        _provider = DetectConfiguredProvider();
        RefreshBtn.IsEnabled = false;
        StatusSubtitle.Text = S.Format("V4_StatusChecking", _provider.ToUpperInvariant());

        try
        {
            using var fmtDoc = await V4CliService.DetectFormatAsync(_provider);
            string kind = fmtDoc?.RootElement.TryGetProperty("kind", out var kp) == true ? (kp.GetString() ?? "error") : "error";
            StatusSubtitle.Text = S.Format("V4_StatusFormat", _provider.ToUpperInvariant(), kind.ToUpperInvariant());

            if (kind is "v3" or "migration_in_progress")
            {
                if (fmtDoc!.RootElement.TryGetProperty("v3_accounts", out var accts) && accts.ValueKind == JsonValueKind.Array && accts.GetArrayLength() > 0)
                    _v3AccountId = accts[0].GetString() ?? "";
                MigrationCard.Visibility = Visibility.Visible;
                StartMigrateBtn.Content = kind == "migration_in_progress" ? S.Get("V4_ResumeMigration") : S.Get("V4_StartMigration");
            }
            else
            {
                MigrationCard.Visibility = Visibility.Collapsed;
            }

            if (kind == "v4")
            {
                using var lgDoc = await V4CliService.ListGamesAsync(_provider);
                var list = new List<V4GameItem>();
                if (lgDoc?.RootElement.TryGetProperty("games", out var gArr) == true && gArr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var g in gArr.EnumerateArray())
                    {
                        list.Add(new V4GameItem(
                            g.TryGetProperty("system", out var sp) ? sp.GetString() ?? "" : "",
                            g.TryGetProperty("profile", out var pp) ? pp.GetString() ?? "" : "",
                            g.TryGetProperty("game_id", out var gp) ? gp.GetString() ?? "" : "",
                            g.TryGetProperty("title", out var tp) ? tp.GetString() ?? "" : "",
                            g.TryGetProperty("cn", out var cp) ? cp.GetUInt64() : 0UL,
                            g.TryGetProperty("file_count", out var fp) ? fp.GetInt32() : 0,
                            g.TryGetProperty("device_name", out var dp) ? dp.GetString() ?? "" : ""
                        ));
                    }
                }
                _allGames = list;
                RebuildSystemFilterOptions();
                ApplyFilter();

                var profilePairs = list
                    .Where(x => !string.IsNullOrWhiteSpace(x.System) && !string.IsNullOrWhiteSpace(x.Profile))
                    .Select(x => (x.System, x.Profile))
                    .Distinct()
                    .ToList();
                await LoadStatsSummaryAsync(profilePairs);
            }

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

    private void RebuildSystemFilterOptions()
    {
        if (SystemFilterBox == null) return;
        string prevTag = (SystemFilterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "all";
        SystemFilterBox.Items.Clear();
        SystemFilterBox.Items.Add(new ComboBoxItem { Content = S.Get("V4_FilterAll"), Tag = "all" });
        var systems = _allGames
            .Select(g => g.System.ToLowerInvariant())
            .Where(s => !string.IsNullOrWhiteSpace(s))
            .Distinct()
            .OrderBy(s => s)
            .ToList();
        if (systems.Count == 0)
        {
            systems.Add("steam");
            systems.Add("switch");
        }
        int selectIdx = 0;
        for (int i = 0; i < systems.Count; i++)
        {
            string s = systems[i];
            string label = s switch
            {
                "steam" => "Steam",
                "switch" => "Switch",
                "switch2" => "Switch 2",
                "ps2" => "PS2",
                "psp" => "PSP",
                _ => char.ToUpperInvariant(s[0]) + s[1..]
            };
            SystemFilterBox.Items.Add(new ComboBoxItem { Content = label, Tag = s });
            if (s.Equals(prevTag, StringComparison.OrdinalIgnoreCase)) selectIdx = i + 1;
        }
        SystemFilterBox.SelectedIndex = selectIdx;
    }

    private async Task LoadStatsSummaryAsync(List<(string System, string Profile)> profilePairs)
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
                    }
                }
            }
        }
        StatsSummaryText.Text = anyFound
            ? S.Format("V4_StatsSummary", totalMins / 60, totalMins % 60, pcMins / 60, pcMins % 60, androidMins / 60, androidMins % 60)
            : S.Get("V4_NoStats");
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
    }

    private async void ApproveBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        await V4CliService.ApproveBridgeAppAsync(item.AppId, item.AppName, "*");
        await RefreshBridgeAppsAsync();
    }

    private async void BlockBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        await V4CliService.BlockBridgeAppAsync(item.AppId, item.AppName);
        await RefreshBridgeAppsAsync();
    }

    private async void RevokeBridgeAppBtn_Click(object sender, RoutedEventArgs e)
    {
        if (BridgeAppsList.SelectedItem is not BridgeAppItem item) return;
        await V4CliService.RevokeBridgeAppAsync(item.AppId);
        await RefreshBridgeAppsAsync();
    }

    private void ApplyFilter()
    {
        if (GamesList == null || GamesHeader == null || SystemFilterBox == null) return;
        string tag = (SystemFilterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "all";
        var filtered = tag == "all" ? _allGames : _allGames.Where(g => g.System.Equals(tag, StringComparison.OrdinalIgnoreCase)).ToList();
        GamesHeader.Text = S.Format("V4_GamesHeader", filtered.Count);
        GamesList.ItemsSource = filtered;
    }

    private void SystemFilterBox_SelectionChanged(object sender, SelectionChangedEventArgs e) => ApplyFilter();

    private async void RefreshBtn_Click(object sender, RoutedEventArgs e) => await RefreshAsync();

    private async void GamesList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        _selectedGame = GamesList.SelectedItem as V4GameItem;
        if (_selectedGame == null)
        {
            SnapshotsList.ItemsSource = null;
            PinBtn.IsEnabled = false;
            RollbackBtn.IsEnabled = false;
            return;
        }
        TimelineHeader.Text = S.Format("V4_TimelineGame", string.IsNullOrWhiteSpace(_selectedGame.Title) ? _selectedGame.GameId : _selectedGame.Title, _selectedGame.Cn);
        using var doc = await V4CliService.FetchGameStateAsync(_provider, _selectedGame.System, _selectedGame.Profile, _selectedGame.GameId);
        var snaps = new List<V4SnapshotItem>();
        if (doc?.RootElement.TryGetProperty("state", out var st) == true &&
            st.TryGetProperty("recent_snapshots", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            foreach (var s in arr.EnumerateArray())
            {
                snaps.Add(new V4SnapshotItem(
                    s.TryGetProperty("cn", out var c) ? c.GetUInt64() : 0UL,
                    s.TryGetProperty("ts", out var t) ? t.GetInt64() : 0L,
                    s.TryGetProperty("device_name", out var d) ? d.GetString() ?? "" : "",
                    s.TryGetProperty("platform", out var p) ? p.GetString() ?? "" : "",
                    s.TryGetProperty("pinned", out var pin) && pin.GetBoolean(),
                    s.TryGetProperty("file_count", out var fc) ? fc.GetInt32() : 0,
                    s.TryGetProperty("note", out var n) ? n.GetString() ?? "" : ""
                ));
            }
        }
        SnapshotsList.ItemsSource = snaps;
        PinBtn.IsEnabled = snaps.Count > 0;
        RollbackBtn.IsEnabled = snaps.Count > 0;
    }

    private async void PinBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedGame == null || SnapshotsList.SelectedItem is not V4SnapshotItem snap) return;
        await V4CliService.PinSnapshotAsync(_provider, _selectedGame.System, _selectedGame.Profile, _selectedGame.GameId, snap.Cn, !snap.Pinned);
        GamesList_SelectionChanged(sender, null!);
    }

    private async void RollbackBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_selectedGame == null || SnapshotsList.SelectedItem is not V4SnapshotItem snap) return;
        string tempDir = Path.Combine(V4CliService.LocalV4Root, "rollback_tmp", _selectedGame.GameId);
        Directory.CreateDirectory(tempDir);
        await V4CliService.RollbackGameAsync(_provider, _selectedGame.System, _selectedGame.Profile, _selectedGame.GameId, snap.Cn, tempDir);
        await RefreshAsync();
    }

    private async void StartMigrateBtn_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_v3AccountId)) return;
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

        using var resDoc = await V4CliService.MigrateV3Async(_provider, _v3AccountId, progressPath, _pauseFlagPath);
        pollCts.Cancel();
        await poller;

        bool ok = resDoc?.RootElement.TryGetProperty("success", out var sp) == true && sp.GetBoolean();
        MigrationProgressBar.Value = ok ? 100 : MigrationProgressBar.Value;
        MigrationStatusText.Text = ok ? S.Get("V4_MigrationDone") : S.Get("V4_MigrationPaused");
        StartMigrateBtn.IsEnabled = true;
        PauseMigrateBtn.Visibility = Visibility.Collapsed;
        await RefreshAsync();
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
