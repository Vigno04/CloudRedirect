using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using CloudRedirect.Converters;
using CloudRedirect.Resources;
using CloudRedirect.Services;
using Wpf.Ui.Controls;

namespace CloudRedirect.Windows;

public partial class GameSnapshotsWindow : FluentWindow
{
    private sealed record SnapshotRow(
        ulong Cn,
        long Ts,
        string DeviceName,
        string Platform,
        bool Pinned,
        int FileCount,
        string Note)
    {
        public string HeaderLine => FileCount == 1
            ? S.Format("GameDetails_SnapshotHeaderSingular", Cn, FileCount)
            : S.Format("GameDetails_SnapshotHeaderPlural", Cn, FileCount);
        public string DetailLine
        {
            get
            {
                var dev = string.IsNullOrWhiteSpace(DeviceName) ? S.Get("GameDetails_UnknownDevice") : DeviceName;
                var plat = string.IsNullOrWhiteSpace(Platform) ? "" : $" ({Platform})";
                var notePart = string.IsNullOrWhiteSpace(Note) ? "" : $"  \u2014  {Note}";
                return $"{dev}{plat}{notePart}";
            }
        }
        public string DateLabel => Ts > 0
            ? DateTimeOffset.FromUnixTimeSeconds(Ts).LocalDateTime.ToString("dd/MM/yy HH:mm")
            : "";
        public Visibility PinnedVisibility => Pinned ? Visibility.Visible : Visibility.Collapsed;
    }

    private sealed record AchievementRow(string DisplayName, bool Unlocked, long UnlockUnix)
    {
        private static readonly Brush UnlockedBrush = CreateFrozenBrush(Color.FromRgb(0x6A, 0xCC, 0x5B));
        private static readonly Brush LockedBrush = CreateFrozenBrush(Color.FromArgb(0x88, 0x99, 0x99, 0x99));

        private static Brush CreateFrozenBrush(Color c)
        {
            var b = new SolidColorBrush(c);
            b.Freeze();
            return b;
        }

        public SymbolRegular IconSymbol => Unlocked ? SymbolRegular.CheckmarkCircle20 : SymbolRegular.Circle20;
        public Brush IconBrush => Unlocked ? UnlockedBrush : LockedBrush;
        public string UnlockDate => UnlockUnix > 0
            ? DateTimeOffset.FromUnixTimeSeconds(UnlockUnix).LocalDateTime.ToString("dd/MM/yy HH:mm")
            : (Unlocked ? S.Get("GameDetails_Unlocked") : S.Get("GameDetails_Locked"));
    }

    private readonly string _provider;
    private string _system;
    private string _profile;
    private readonly string _gameId;
    private readonly string _gameTitle;
    private readonly string _localSummary;
    private int _activeTab; // 0 = Playtime, 1 = Achievements, 2 = Snapshots
    private bool _isLoading;

    public GameSnapshotsWindow(
        string gameTitle,
        string appId,
        string accountId,
        string? headerUrl,
        string? currentCn,
        int fileCount = 0,
        string? totalSize = null,
        string system = "steam")
    {
        InitializeComponent();
        _provider = DetectConfiguredProvider();
        _system = system;
        _profile = accountId;
        _gameId = appId;
        _gameTitle = string.IsNullOrWhiteSpace(gameTitle) ? $"App {appId}" : gameTitle;

        var sizePart = string.IsNullOrWhiteSpace(totalSize) ? "" : $" ({totalSize})";
        var cnPart = string.IsNullOrWhiteSpace(currentCn) ? "" : S.Format("GameDetails_LocalCnPart", currentCn);
        var filesPart = fileCount == 1
            ? S.Format("GameDetails_LocalFilesSingular", fileCount)
            : S.Format("GameDetails_LocalFilesPlural", fileCount);
        _localSummary = $"{filesPart}{sizePart}{cnPart}";

        WindowTitleBar.Title = _gameTitle;
        Title = _gameTitle;
        GameTitleText.Text = _gameTitle;
        GameMetaText.Text = $"App {appId}{cnPart}  \u2022  {_provider.ToUpperInvariant()}";
        LocalSaveInfoText.Text = _localSummary;

        if (!string.IsNullOrWhiteSpace(headerUrl))
        {
            var conv = new UrlToImageSourceConverter();
            if (conv.Convert(headerUrl, typeof(ImageSource), "236", CultureInfo.InvariantCulture) is ImageSource img)
                GameArtwork.Source = img;
        }

        Loaded += async (_, _) =>
        {
            try { await LoadAllAsync(); }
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

    private void SelectTab(int idx)
    {
        _activeTab = idx;
        TabPlaytimeBtn.Appearance = idx == 0 ? ControlAppearance.Primary : ControlAppearance.Secondary;
        TabAchievementsBtn.Appearance = idx == 1 ? ControlAppearance.Primary : ControlAppearance.Secondary;
        TabSnapshotsBtn.Appearance = idx == 2 ? ControlAppearance.Primary : ControlAppearance.Secondary;

        if (_isLoading) return;

        PlaytimePanel.Visibility = idx == 0 ? Visibility.Visible : Visibility.Collapsed;
        AchievementsPanel.Visibility = idx == 1 ? Visibility.Visible : Visibility.Collapsed;
        SnapshotsPanel.Visibility = idx == 2 ? Visibility.Visible : Visibility.Collapsed;
        SnapshotActionsBar.Visibility = idx == 2 ? Visibility.Visible : Visibility.Collapsed;
    }

    private void TabPlaytime_Click(object sender, RoutedEventArgs e) => SelectTab(0);
    private void TabAchievements_Click(object sender, RoutedEventArgs e) => SelectTab(1);
    private void TabSnapshots_Click(object sender, RoutedEventArgs e) => SelectTab(2);

    private async Task LoadAllAsync()
    {
        _isLoading = true;
        RefreshButton.IsEnabled = false;
        PinButton.IsEnabled = false;
        RollbackButton.IsEnabled = false;
        PlaytimePanel.Visibility = Visibility.Collapsed;
        AchievementsPanel.Visibility = Visibility.Collapsed;
        SnapshotsPanel.Visibility = Visibility.Collapsed;
        SnapshotActionsBar.Visibility = Visibility.Collapsed;
        LoadingPanel.Visibility = Visibility.Visible;

        try
        {
            await ResolveV4KeyAsync();
            var snapsTask = LoadSnapshotsDataAsync();
            var statsTask = LoadStatsAndAchievementsAsync();
            await Task.WhenAll(snapsTask, statsTask);
        }
        catch { }
        finally
        {
            _isLoading = false;
            LoadingPanel.Visibility = Visibility.Collapsed;
            RefreshButton.IsEnabled = true;
            SelectTab(_activeTab);
        }
    }

    /// <summary>
    /// Ensures we use the exact (system, profile) stored in Cloud v4 if the game
    /// is listed in v4_cache / v4-list-games (handles Steam3 vs Steam64 profile mismatches).
    /// </summary>
    private async Task ResolveV4KeyAsync()
    {
        if (_provider is "local" or "folder") return;

        var cached = V4CacheService.Load(_provider);
        var match = cached?.Games.FirstOrDefault(g =>
            string.Equals(g.GameId, _gameId, StringComparison.OrdinalIgnoreCase));

        if (match == null)
        {
            try
            {
                using var lgDoc = await V4CliService.ListGamesAsync(_provider);
                if (lgDoc?.RootElement.TryGetProperty("games", out var arr) == true && arr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var g in arr.EnumerateArray())
                    {
                        var gid = g.TryGetProperty("game_id", out var gp) ? gp.GetString() ?? "" : "";
                        if (string.Equals(gid, _gameId, StringComparison.OrdinalIgnoreCase))
                        {
                            var sys = g.TryGetProperty("system", out var sp) ? sp.GetString() ?? "" : "";
                            var prof = g.TryGetProperty("profile", out var pp) ? pp.GetString() ?? "" : "";
                            if (!string.IsNullOrWhiteSpace(sys)) _system = sys;
                            if (!string.IsNullOrWhiteSpace(prof)) _profile = prof;
                            return;
                        }
                    }
                }
            }
            catch { }
        }
        else
        {
            if (!string.IsNullOrWhiteSpace(match.System)) _system = match.System;
            if (!string.IsNullOrWhiteSpace(match.Profile)) _profile = match.Profile;
        }
    }

    private async Task LoadSnapshotsDataAsync()
    {
        if (_provider is "local" or "folder")
        {
            ShowSnapshotsEmpty(S.Get("GameDetails_SnapshotsRequireCloud"));
            return;
        }

        try
        {
            using var doc = await V4CliService.FetchGameStateAsync(_provider, _system, _profile, _gameId);
            if (doc == null)
            {
                ShowSnapshotsEmpty(S.Get("GameDetails_CliError"));
                return;
            }

            if (doc.RootElement.TryGetProperty("error", out var errProp) &&
                !string.IsNullOrWhiteSpace(errProp.GetString()))
            {
                ShowSnapshotsEmpty(S.Format("GameDetails_V4Error", errProp.GetString() ?? ""));
                return;
            }

            var snaps = new List<SnapshotRow>();
            if (doc.RootElement.TryGetProperty("state", out var st) &&
                st.TryGetProperty("recent_snapshots", out var arr) && arr.ValueKind == JsonValueKind.Array)
            {
                foreach (var s in arr.EnumerateArray())
                {
                    snaps.Add(new SnapshotRow(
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

            if (snaps.Count == 0)
            {
                ShowSnapshotsEmpty(S.Get("GameDetails_NoSnapshots"));
                return;
            }

            SnapshotsList.ItemsSource = snaps;
            SnapshotsList.Visibility = Visibility.Visible;
            EmptyStateText.Visibility = Visibility.Collapsed;
            TabSnapshotsBtn.Content = S.Format("GameDetails_TabSnapshotsCount", snaps.Count);
        }
        catch (Exception ex)
        {
            ShowSnapshotsEmpty(S.Format("GameDetails_LoadSnapshotsFailed", ex.Message));
        }
    }

    private async Task LoadStatsAndAchievementsAsync()
    {
        long totalMins = 0, winMins = 0, linMins = 0, andMins = 0;
        long lastPlayedUnix = 0;
        var achievements = new List<AchievementRow>();
        uint.TryParse(_gameId, out var numericAppId);
        var schemaNames = numericAppId > 0
            ? await Task.Run(() => AchievementSchema.LoadNames(numericAppId))
            : new Dictionary<ulong, string>();

        bool loadedFromV4 = false;

        // 1. Try Cloud v4 profile stats first
        if (_provider is not ("local" or "folder") && !string.IsNullOrWhiteSpace(_profile))
        {
            try
            {
                using var stDoc = await V4CliService.GetProfileStatsAsync(_provider, _system, _profile);
                if (stDoc?.RootElement.TryGetProperty("stats", out var statsObj) == true &&
                    statsObj.ValueKind == JsonValueKind.Object &&
                    statsObj.TryGetProperty(_gameId, out var gameObj) &&
                    gameObj.ValueKind == JsonValueKind.Object)
                {
                    loadedFromV4 = true;
                    ParseGameStatsJson(gameObj, schemaNames, ref totalMins, ref winMins, ref linMins, ref andMins, ref lastPlayedUnix, achievements);
                }
            }
            catch { }
        }

        // 2. Fallback to local stats.json if v4 had no stats entry
        if (!loadedFromV4)
        {
            try
            {
                var steamPath = SteamDetector.FindSteamPath();
                if (!string.IsNullOrEmpty(steamPath))
                {
                    var localStats = Path.Combine(steamPath, "cloud_redirect", "storage", _profile, _gameId, "stats.json");
                    if (File.Exists(localStats))
                    {
                        using var doc = JsonDocument.Parse(await File.ReadAllTextAsync(localStats));
                        ParseGameStatsJson(doc.RootElement, schemaNames, ref totalMins, ref winMins, ref linMins, ref andMins, ref lastPlayedUnix, achievements);
                    }
                }
            }
            catch { }
        }

        // Apply playtime UI
        TotalPlaytimeText.Text = totalMins > 0 ? FormatMinutes(totalMins) : S.Get("GameDetails_NoPlaytime");
        LastPlayedText.Text = lastPlayedUnix > 0
            ? DateTimeOffset.FromUnixTimeSeconds(lastPlayedUnix).LocalDateTime.ToString("MMM d, yyyy  HH:mm", CultureInfo.CurrentCulture)
            : S.Get("GameDetails_Never");

        var parts = new List<string>();
        if (winMins > 0) parts.Add(S.Format("GameDetails_PlatformWindows", FormatMinutes(winMins)));
        if (linMins > 0) parts.Add(S.Format("GameDetails_PlatformLinux", FormatMinutes(linMins)));
        if (andMins > 0) parts.Add(S.Format("GameDetails_PlatformAndroid", FormatMinutes(andMins)));
        if (parts.Count > 0)
        {
            PlatformBreakdownText.Text = string.Join("   \u2022   ", parts);
            PlatformBreakdownCard.Visibility = Visibility.Visible;
        }
        else
        {
            PlatformBreakdownCard.Visibility = Visibility.Collapsed;
        }

        // Apply achievements UI
        if (achievements.Count > 0)
        {
            achievements.Sort((a, b) =>
            {
                int u = b.Unlocked.CompareTo(a.Unlocked);
                return u != 0 ? u : b.UnlockUnix.CompareTo(a.UnlockUnix);
            });
            int unlocked = achievements.Count(a => a.Unlocked);
            double pct = achievements.Count > 0 ? (unlocked * 100.0 / achievements.Count) : 0;
            AchievementsSummaryText.Text = S.Format("GameDetails_AchievementsSummary", unlocked, achievements.Count);
            AchievementsPctText.Text = $"{pct:0}%";
            AchievementsProgress.Value = pct;
            AchievementsHeader.Visibility = Visibility.Visible;
            AchievementsList.ItemsSource = achievements;
            AchievementsList.Visibility = Visibility.Visible;
            AchievementsEmptyText.Visibility = Visibility.Collapsed;
            TabAchievementsBtn.Content = S.Format("GameDetails_TabAchievementsCount", unlocked, achievements.Count);
        }
        else
        {
            AchievementsHeader.Visibility = Visibility.Collapsed;
            AchievementsList.Visibility = Visibility.Collapsed;
            AchievementsEmptyText.Visibility = Visibility.Visible;
            TabAchievementsBtn.Content = S.Get("GameDetails_TabAchievements");
        }
    }

    private static void ParseGameStatsJson(
        JsonElement gameObj,
        Dictionary<ulong, string> schemaNames,
        ref long totalMins,
        ref long winMins,
        ref long linMins,
        ref long andMins,
        ref long lastPlayedUnix,
        List<AchievementRow> achievements)
    {
        if (gameObj.TryGetProperty("playtime", out var pt) && pt.ValueKind == JsonValueKind.Object)
        {
            if (pt.TryGetProperty("minutes_forever", out var mf) && mf.TryGetInt64(out var mfVal)) totalMins = mfVal;
            if (pt.TryGetProperty("windows", out var wm) && wm.TryGetInt64(out var wmVal)) winMins = wmVal;
            if (pt.TryGetProperty("linux", out var lm) && lm.TryGetInt64(out var lmVal)) linMins = lmVal;
            if (pt.TryGetProperty("android", out var am) && am.TryGetInt64(out var amVal)) andMins = amVal;
            if (pt.TryGetProperty("last_played", out var lp) && lp.TryGetInt64(out var lpVal)) lastPlayedUnix = lpVal;
        }

        if (gameObj.TryGetProperty("achievements", out var achs))
        {
            if (achs.ValueKind == JsonValueKind.Array)
            {
                foreach (var a in achs.EnumerateArray())
                {
                    uint statId = a.TryGetProperty("stat_id", out var sid) && sid.TryGetUInt32(out var sVal) ? sVal : 0;
                    uint bits = a.TryGetProperty("bits", out var bp) && bp.TryGetUInt32(out var bVal) ? bVal : 0;
                    var unlockTimes = new long[32];
                    if (a.TryGetProperty("unlock_times", out var times) && times.ValueKind == JsonValueKind.Array)
                    {
                        int i = 0;
                        foreach (var t in times.EnumerateArray())
                        {
                            if (i >= 32) break;
                            unlockTimes[i++] = t.TryGetInt64(out var tv) ? tv : 0;
                        }
                    }
                    var names = new string[32];
                    if (a.TryGetProperty("names", out var nameArr) && nameArr.ValueKind == JsonValueKind.Array)
                    {
                        int i = 0;
                        foreach (var n in nameArr.EnumerateArray())
                        {
                            if (i >= 32) break;
                            names[i++] = n.GetString() ?? "";
                        }
                    }

                    for (int bit = 0; bit < 32; bit++)
                    {
                        bool unlocked = (bits & (1u << bit)) != 0;
                        if (!unlocked && unlockTimes[bit] == 0) continue;

                        string name = "";
                        if (schemaNames.TryGetValue(((ulong)statId << 32) | (uint)bit, out var sn))
                            name = sn;
                        if (string.IsNullOrEmpty(name)) name = names[bit] ?? $"Achievement #{statId}:{bit}";
                        achievements.Add(new AchievementRow(name, unlocked, unlockTimes[bit]));
                    }
                }
            }
            else if (achs.ValueKind == JsonValueKind.Object)
            {
                // GSE / v4 keyed achievement map: { "ACH_NAME": { "earned": true, "earned_time": 123456 } }
                foreach (var prop in achs.EnumerateObject())
                {
                    if (prop.Value.ValueKind != JsonValueKind.Object) continue;
                    bool earned = prop.Value.TryGetProperty("earned", out var ep) && ep.ValueKind == JsonValueKind.True;
                    long ts = prop.Value.TryGetProperty("earned_time", out var tp) && tp.TryGetInt64(out var tv) ? tv : 0;
                    achievements.Add(new AchievementRow(prop.Name, earned, ts));
                }
            }
        }
    }

    private static string FormatMinutes(long mins)
    {
        if (mins < 60) return $"{mins}m";
        return $"{mins / 60}h {mins % 60}m";
    }

    private void ShowSnapshotsEmpty(string message)
    {
        SnapshotsList.Visibility = Visibility.Collapsed;
        EmptyStateText.Text = message;
        EmptyStateText.Visibility = Visibility.Visible;
        TabSnapshotsBtn.Content = "Snapshots";
    }

    private void SnapshotsList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        bool hasSel = SnapshotsList.SelectedItem is SnapshotRow;
        PinButton.IsEnabled = hasSel;
        RollbackButton.IsEnabled = hasSel;
        if (SnapshotsList.SelectedItem is SnapshotRow row)
            PinButton.Content = row.Pinned ? "Unpin" : "Pin";
    }

    private static string SanitizePathSegment(string segment)
    {
        if (string.IsNullOrWhiteSpace(segment)) return "unknown";
        var sb = new System.Text.StringBuilder(segment.Length);
        foreach (char c in segment)
        {
            sb.Append((char.IsLetterOrDigit(c) || c == '-' || c == '_') ? c : '_');
        }
        var s = sb.ToString().Trim('_');
        return string.IsNullOrEmpty(s) ? "unknown" : s;
    }

    private async void Pin_Click(object sender, RoutedEventArgs e)
    {
        if (SnapshotsList.SelectedItem is not SnapshotRow snap) return;
        PinButton.IsEnabled = false;
        RollbackButton.IsEnabled = false;
        try
        {
            await V4CliService.PinSnapshotAsync(_provider, _system, _profile, _gameId, snap.Cn, !snap.Pinned);
            await LoadSnapshotsDataAsync();
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(S.Get("Common_Error"), ex.Message);
        }
        finally
        {
            bool hasSel = SnapshotsList.SelectedItem is SnapshotRow;
            PinButton.IsEnabled = hasSel;
            RollbackButton.IsEnabled = hasSel;
        }
    }

    private async void Rollback_Click(object sender, RoutedEventArgs e)
    {
        if (SnapshotsList.SelectedItem is not SnapshotRow snap) return;
        try
        {
            bool confirmed = await Dialog.ConfirmAsync(
                "Rollback snapshot",
                $"Create a new rollback snapshot restoring '{_gameTitle}' to CN #{snap.Cn}?\n\nYour current history is preserved non-destructively.");
            if (!confirmed) return;

            PinButton.IsEnabled = false;
            RollbackButton.IsEnabled = false;
            string tempDir = Path.Combine(
                V4CliService.LocalV4Root,
                "rollback_tmp",
                $"{SanitizePathSegment(_gameId)}_{Guid.NewGuid():N}");
            try
            {
                Directory.CreateDirectory(tempDir);
                await V4CliService.RollbackGameAsync(_provider, _system, _profile, _gameId, snap.Cn, tempDir);
                V4CacheService.Invalidate();
                await LoadSnapshotsDataAsync();
            }
            finally
            {
                try { if (Directory.Exists(tempDir)) Directory.Delete(tempDir, true); } catch { }
            }
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync("Rollback failed", ex.Message);
        }
        finally
        {
            bool hasSel = SnapshotsList.SelectedItem is SnapshotRow;
            PinButton.IsEnabled = hasSel;
            RollbackButton.IsEnabled = hasSel;
        }
    }

    private async void Refresh_Click(object sender, RoutedEventArgs e)
    {
        try { await LoadAllAsync(); }
        catch { }
    }

    private void Close_Click(object sender, RoutedEventArgs e)
    {
        Close();
    }
}
