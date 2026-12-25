using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Documents;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using CloudRedirect.Resources;
using CloudRedirect.Services;

namespace CloudRedirect.Pages;

public partial class AppsPage : Page
{
    private bool _hasDeletedThisSession;
    private bool _hasPrunedThisSession;
    private bool _backupsLoaded;
    private List<BackupInfo>? _backups;
    private string? _steamPath;
    private readonly SteamStoreClient _storeClient = SteamStoreClient.Shared;
    private Dictionary<uint, StoreAppInfo> _backupAppNames = new();

    // Full lists for search filtering
    private List<AppInfo>? _allApps;
    private string _selectedSystem = "all";

    public AppsPage()
    {
        InitializeComponent();
        Loaded += async (_, _) =>
        {
            try { await LoadAppsAsync(); }
            catch { }
        };
    }

    private void RestoreSavesButton_Click(object sender, RoutedEventArgs e)
    {
        AppListPanel.Visibility = Visibility.Collapsed;
        RestorePanel.Visibility = Visibility.Visible;

        if (!_backupsLoaded)
            _ = LoadDeleteBackupsAsync();
    }

    private void BackToApps_Click(object sender, RoutedEventArgs e)
    {
        RestorePanel.Visibility = Visibility.Collapsed;
        AppListPanel.Visibility = Visibility.Visible;
    }

    private async Task LoadAppsAsync()
    {
        var apps = await Task.Run(() =>
        {
            var steamPath = SteamDetector.FindSteamPath();
            if (steamPath == null) return null;

            _steamPath = steamPath;

            var storagePath = Path.Combine(steamPath, "cloud_redirect", "storage");
            var blobsPath = Path.Combine(steamPath, "cloud_redirect", "blobs");

            var result = new List<AppInfo>();

            if (Directory.Exists(storagePath))
            {
                foreach (var accountDir in Directory.GetDirectories(storagePath))
                {
                    var accountId = Path.GetFileName(accountDir);

                    foreach (var appDir in Directory.GetDirectories(accountDir))
                    {
                        var appId = Path.GetFileName(appDir);
                        if (appId == "0") continue;
                        var info = new AppInfo { AppId = appId, AccountId = accountId };

                        var cnPath = Path.Combine(appDir, "cn.cloudredirect");
                        if (!File.Exists(cnPath))
                            cnPath = Path.Combine(appDir, "cn.dat"); // legacy fallback
                        try
                        {
                            if (File.Exists(cnPath))
                                info.ChangeNumber = File.ReadAllText(cnPath).Trim();
                        }
                        catch (IOException) { /* file may be locked by the DLL */ }

                        var rtPath = Path.Combine(appDir, "root_token.dat");
                        try
                        {
                            if (File.Exists(rtPath))
                                info.RootTokens = File.ReadAllText(rtPath).Trim().Replace("\n", ", ");
                        }
                        catch (IOException) { /* file may be locked by the DLL */ }

                        // Count files from both the unified storage dir and legacy blobs dir
                        long totalBytes = 0;
                        int fileCount = 0;

                        // Unified storage (current DLL layout): blobs live alongside metadata
                        var storageFiles = Directory.GetFiles(appDir, "*", SearchOption.AllDirectories);
                        foreach (var f in storageFiles)
                        {
                            var name = Path.GetFileName(f);
                            // Skip metadata files -- only count save data
                            if (name is "cn.dat" or "cn.cloudredirect" or "root_token.dat" or "file_tokens.dat"
                                or "manifest.cloudredirect") continue;
                            fileCount++;
                            totalBytes += new FileInfo(f).Length;
                        }

                        // Legacy blobs dir (pre-unification): may still have old data
                        var appBlobDir = Path.Combine(blobsPath, accountId, appId);
                        if (Directory.Exists(appBlobDir))
                        {
                            var legacyFiles = Directory.GetFiles(appBlobDir, "*", SearchOption.AllDirectories);
                            fileCount += legacyFiles.Length;
                            foreach (var f in legacyFiles)
                                totalBytes += new FileInfo(f).Length;
                        }

                        info.FileCount = fileCount;
                        info.TotalSize = FileUtils.FormatSize(totalBytes);

                        result.Add(info);
                    }
                }
            }

            return result;
        });

        // Always initialize list and trigger v4 multi-system cloud loading even when
        // no local Steam v3 apps exist yet (e.g. fresh PC or non-Steam v4 systems).
        _allApps = apps ?? new List<AppInfo>();
        _appsView = null;            // rebind view to the freshly loaded source
        RebuildSystemTabs();
        ApplyAppFilter();
        _ = LoadV4MultiSystemGamesAsync();

        if (_allApps.Count == 0)
            return;

        // Fetch names + header images from Steam store API (batch, cached)
        try
        {
            var appIds = apps
                .Select(a => uint.TryParse(a.AppId, out var id) ? id : 0)
                .Where(id => id != 0)
                .Distinct()
                .ToList();

            if (appIds.Count > 0)
            {
                var storeInfo = await _storeClient.GetAppInfoAsync(appIds);

                foreach (var app in apps)
                {
                    if (uint.TryParse(app.AppId, out var id) && storeInfo.TryGetValue(id, out var info))
                    {
                        app.Name = info.Name;
                        app.HeaderUrl = info.HeaderUrl;
                    }
                }

                // Refresh the list to pick up new names/images
                ApplyAppFilter();
            }
        }
        catch
        {
            // Store API failure is non-fatal -- cards still show app IDs
        }
    }

    private void AppSearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        ApplyAppFilter();
    }

    private System.Windows.Data.ListCollectionView? _appsView;

    private void ApplyAppFilter()
    {
        if (_allApps == null) return;

        // Live-filtered CollectionView avoids rebuilding cards (which re-decodes images).
        if (_appsView == null || _appsView.SourceCollection != (System.Collections.IEnumerable)_allApps)
        {
            _appsView = (System.Windows.Data.ListCollectionView)
                System.Windows.Data.CollectionViewSource.GetDefaultView(_allApps);
            _appsView.Filter = AppFilter;
            AppList.ItemsSource = _appsView;
        }
        else
        {
            _appsView.Refresh();
        }
    }

    private bool AppFilter(object item)
    {
        if (item is not AppInfo a) return false;
        if (!string.Equals(_selectedSystem, "all", StringComparison.OrdinalIgnoreCase) &&
            !string.Equals(a.System, _selectedSystem, StringComparison.OrdinalIgnoreCase))
            return false;

        var query = AppSearchBox?.Text?.Trim() ?? "";
        if (string.IsNullOrEmpty(query)) return true;
        return a.DisplayName.Contains(query, StringComparison.OrdinalIgnoreCase)
            || a.AppId.Contains(query, StringComparison.OrdinalIgnoreCase)
            || a.System.Contains(query, StringComparison.OrdinalIgnoreCase);
    }

    private void RebuildSystemTabs()
    {
        if (SystemTabsPanel == null) return;
        SystemTabsPanel.Children.Clear();

        var systems = (_allApps ?? new List<AppInfo>())
            .Select(a => string.IsNullOrWhiteSpace(a.System) ? "steam" : a.System.ToLowerInvariant())
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .OrderBy(s => s == "steam" ? 0 : 1)
            .ThenBy(s => s, StringComparer.OrdinalIgnoreCase)
            .ToList();

        var tabKeys = new List<(string Key, string Label)> { ("all", S.Get("Games_AllSystems")) };
        foreach (var sys in systems)
            tabKeys.Add((sys, sys.ToUpperInvariant()));

        foreach (var (key, label) in tabKeys)
        {
            var isSelected = string.Equals(_selectedSystem, key, StringComparison.OrdinalIgnoreCase);
            var btn = new Wpf.Ui.Controls.Button
            {
                Content = label,
                Appearance = isSelected ? Wpf.Ui.Controls.ControlAppearance.Primary : Wpf.Ui.Controls.ControlAppearance.Secondary,
                Margin = new Thickness(0, 0, 6, 4),
                Padding = new Thickness(12, 5, 12, 5),
                Tag = key
            };
            btn.Click += (_, _) =>
            {
                _selectedSystem = key;
                RebuildSystemTabs();
                ApplyAppFilter();
            };
            SystemTabsPanel.Children.Add(btn);
        }
    }

    private async Task LoadV4MultiSystemGamesAsync()
    {
        try
        {
            var cfg = await Task.Run(() => SteamDetector.ReadConfig());
            var prov = cfg?.Provider;
            if (string.IsNullOrEmpty(prov) || prov == "local") return;

            using var doc = await V4CliService.ListGamesAsync(prov);
            if (doc == null) return;

            var v4Items = new List<AppInfo>();
            {
                if (doc.RootElement.TryGetProperty("games", out var arr) && arr.ValueKind == JsonValueKind.Array)
                {
                    foreach (var g in arr.EnumerateArray())
                    {
                        var sys = g.TryGetProperty("system", out var sp) ? (sp.GetString() ?? "steam") : "steam";
                        var gid = g.TryGetProperty("game_id", out var gp) ? (gp.GetString() ?? "") : "";
                        var prof = g.TryGetProperty("profile", out var pp) ? (pp.GetString() ?? "default") : "default";
                        var title = g.TryGetProperty("title", out var tp) ? (tp.GetString() ?? "") : "";
                        var cn = g.TryGetProperty("cn", out var cp) ? cp.ToString()
                               : (g.TryGetProperty("head_cn", out var hcp) ? hcp.ToString() : "0");
                        var fileCount = g.TryGetProperty("file_count", out var fcp) && fcp.TryGetInt32(out var fc) ? fc : 0;
                        if (string.IsNullOrEmpty(gid)) continue;

                        v4Items.Add(new AppInfo
                        {
                            System = sys.ToLowerInvariant(),
                            AppId = gid,
                            AccountId = prof,
                            Name = title,
                            ChangeNumber = cn,
                            FileCount = fileCount
                        });
                    }
                }
            }

            if (v4Items.Count == 0 || _allApps == null) return;

            bool added = false;
            foreach (var item in v4Items)
            {
                bool exists = _allApps.Any(a =>
                    string.Equals(a.System, item.System, StringComparison.OrdinalIgnoreCase) &&
                    string.Equals(a.AppId, item.AppId, StringComparison.OrdinalIgnoreCase));
                if (!exists)
                {
                    _allApps.Add(item);
                    added = true;
                }
            }

            if (added)
            {
                RebuildSystemTabs();
                ApplyAppFilter();
            }
        }
        catch { }
    }

    private void RestoreSearchBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        ApplyRestoreFilter();
    }

    private void ApplyRestoreFilter()
    {
        if (_backups == null || !_backupsLoaded) return;

        var query = RestoreSearchBox?.Text?.Trim() ?? "";
        IReadOnlyList<BackupInfo> filtered;

        if (string.IsNullOrEmpty(query))
        {
            filtered = _backups;
        }
        else
        {
            filtered = _backups
                .Where(b => MatchesBackup(b, query, _backupAppNames))
                .ToList();
        }

        BackupListPanel.Children.Clear();
        if (filtered.Count == 0)
        {
            RestoreStatus.Text = S.Get("Apps_NoDeleteBackups");
            return;
        }

        BackupListBuilder.Build(
            BackupListPanel,
            filtered,
            appId => _backupAppNames.TryGetValue(appId, out var si) ? si : null,
            FindResource,
            RunDeleteBackupPreview,
            RunDeleteBackupRestore);

        RestoreStatus.Text = S.Format("Apps_BackupCountFormat", filtered.Count);
    }

    private static bool MatchesBackup(BackupInfo b, string query, Dictionary<uint, StoreAppInfo> nameCache)
    {
        // Match against app IDs
        foreach (var id in b.AppIds)
        {
            if (id.ToString().Contains(query, StringComparison.OrdinalIgnoreCase))
                return true;
            if (nameCache.TryGetValue(id, out var info)
                && !string.IsNullOrEmpty(info.Name)
                && info.Name.Contains(query, StringComparison.OrdinalIgnoreCase))
                return true;
        }
        return false;
    }

    private async void DeleteApp_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: AppInfo app }) return;

        try
        {
            if (!await SteamDetector.EnsureSteamClosedAsync()) return;

            var steamPath = SteamDetector.FindSteamPath();
            if (steamPath == null) return;

            // Resolve all deletion targets BEFORE showing the dialog
            var targets = await Task.Run(() => ResolveDeletionTargets(steamPath, app));

            // Build a rich-text summary of the deletion targets
            var tb = new TextBlock { TextWrapping = TextWrapping.Wrap };

            tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptHeader", app.DisplayName, app.AppId)));

            tb.Inlines.Add(new Run(S.Get("Apps_DeletePromptWillDelete")));
            tb.Inlines.Add(new Bold(new Run(S.Get("Apps_DeletePromptDelete"))));
            tb.Inlines.Add(new Run(":\n"));

            tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptLocalStorage", app.FileCount, app.TotalSize)));

            var providerName = CloudProviderClient.GetProviderDisplayName();
            if (providerName != null)
            {
                tb.Inlines.Add(new Run("  - "));
                tb.Inlines.Add(new Bold(new Run(S.Format("Apps_DeletePromptCloudCopies", providerName))));
                tb.Inlines.Add(new Run("\n"));
            }

            if (targets.UserdataDir != null)
                tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptUserdata", targets.UserdataDir)));

            foreach (var sp in targets.GameSavePaths)
                tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptGameSaves", sp)));

            if (targets.GameSaveFiles.Count > 0)
            {
                foreach (var sf in targets.GameSaveFiles.Take(10))
                    tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptGameSaves", sf)));
                if (targets.GameSaveFiles.Count > 10)
                    tb.Inlines.Add(new Run($"  - ... and {targets.GameSaveFiles.Count - 10} more save file(s)\n"));
            }

            if (targets.SkippedRoots.Count > 0)
                tb.Inlines.Add(new Run(S.Format("Apps_DeletePromptSkipped", targets.SkippedRoots.Count, string.Join(", ", targets.SkippedRoots))));

            tb.Inlines.Add(new Run("\n"));
            tb.Inlines.Add(new Bold(new Run(S.Get("Apps_DeletePromptWarning"))));
            tb.Inlines.Add(new Run("\n\n"));

            tb.Inlines.Add(new Run(S.Get("Apps_DeletePromptExplanation") + "\n\n"));

            tb.Inlines.Add(new Run(S.Get("Apps_DeletePromptConsequence") + "\n\n"));

            tb.Inlines.Add(new Bold(new Run(S.Get("Apps_DeletePromptBeSure"))));

            var confirmed = await Dialog.ConfirmDangerAsync(S.Get("Apps_DeleteAllSavesTitle"), tb);
            if (!confirmed) return;

            var countdown = _hasDeletedThisSession ? 0 : 3;
            var reallyConfirmed = await Dialog.ConfirmDangerCountdownAsync(
                S.Get("Apps_FinalConfirmTitle"),
                S.Format("Apps_FinalConfirmMessage", app.DisplayName, app.AppId),
                countdown);
            if (!reallyConfirmed) return;

            var errors = new List<string>();
            uint.TryParse(app.AppId, out uint numericAppId);
            var safeAppSeg = SanitizeDirSegment(app.AppId);
            var safeAcctSeg = SanitizeDirSegment(app.AccountId);

            // Back up everything before deleting
            var backupTimestamp = DateTime.UtcNow.ToString("yyyyMMdd_HHmmss");
            var backupDir = Path.Combine(BackupPaths.GetAppDeleteRoot(steamPath),
                safeAcctSeg, $"{safeAppSeg}_{backupTimestamp}");
            var undoOps = new List<UndoOperation>();

            await Task.Run(() =>
            {
                Directory.CreateDirectory(backupDir);

                if (string.Equals(app.System, "steam", StringComparison.OrdinalIgnoreCase))
                {
                    // Back up CloudRedirect local storage
                    var storageDir = Path.Combine(steamPath, "cloud_redirect", "storage", app.AccountId, app.AppId);
                    if (Directory.Exists(storageDir))
                        BackupDirectory(storageDir, Path.Combine(backupDir, "storage"), undoOps, numericAppId);

                    var blobsDir = Path.Combine(steamPath, "cloud_redirect", "blobs", app.AccountId, app.AppId);
                    if (Directory.Exists(blobsDir))
                        BackupDirectory(blobsDir, Path.Combine(backupDir, "blobs"), undoOps, numericAppId);

                    // Back up Steam userdata
                    if (targets.UserdataDir != null && Directory.Exists(targets.UserdataDir))
                        BackupDirectory(targets.UserdataDir, Path.Combine(backupDir, "userdata"), undoOps, numericAppId);
                }

                // Back up game local save subdirectories (never rootPath itself)
                for (int i = 0; i < targets.GameSavePaths.Count; i++)
                {
                    var savePath = targets.GameSavePaths[i];
                    if (Directory.Exists(savePath))
                        BackupDirectory(savePath, Path.Combine(backupDir, $"game_saves_{i}"), undoOps, numericAppId);
                }

                // Back up individual root-level matched save files
                if (targets.GameSaveFiles.Count > 0)
                {
                    var filesBackupDir = Path.Combine(backupDir, "game_save_files");
                    Directory.CreateDirectory(filesBackupDir);
                    for (int i = 0; i < targets.GameSaveFiles.Count; i++)
                    {
                        var srcFile = targets.GameSaveFiles[i];
                        if (!File.Exists(srcFile)) continue;
                        var destFile = Path.Combine(filesBackupDir, $"{i}_{Path.GetFileName(srcFile)}");
                        File.Copy(srcFile, destFile, overwrite: true);
                        undoOps.Add(new UndoOperation
                        {
                            Type = "file_move",
                            SourcePath = srcFile,
                            DestPath = destFile,
                            AppId = numericAppId
                        });
                    }
                }

                // Write undo log atomically (compatible with existing cleanup restore system)
                var undoLog = new UndoLog
                {
                    Timestamp = DateTime.UtcNow.ToString("o"),
                    Version = 1,
                    Operations = undoOps
                };
                var json = JsonSerializer.Serialize(undoLog, CleanupJsonContext.Default.UndoLog);
                FileUtils.AtomicWriteAllText(Path.Combine(backupDir, "undo_log.json"), json);
            });

            // Now delete everything
            // 1. Delete CloudRedirect local storage (unified + legacy, Steam only)
            if (string.Equals(app.System, "steam", StringComparison.OrdinalIgnoreCase))
            {
                await Task.Run(() =>
                {
                    var storageDir = Path.Combine(steamPath, "cloud_redirect", "storage", app.AccountId, app.AppId);
                    var blobsDir = Path.Combine(steamPath, "cloud_redirect", "blobs", app.AccountId, app.AppId);

                    if (Directory.Exists(storageDir))
                        Directory.Delete(storageDir, true);
                    if (Directory.Exists(blobsDir))
                        Directory.Delete(blobsDir, true);
                });
            }

            // 2. Delete cloud storage (no local backup possible for this)
            if (providerName != null && string.Equals(app.System, "steam", StringComparison.OrdinalIgnoreCase))
            {
                var client = new CloudProviderClient();
                var result = await client.DeleteAppDataAsync(app.AccountId, app.AppId);
                if (!result.Success)
                    errors.Add($"Cloud ({providerName}): {result.Error}");
            }

            // 3. Delete Steam userdata
            if (targets.UserdataDir != null)
            {
                try
                {
                    await Task.Run(() =>
                    {
                        if (Directory.Exists(targets.UserdataDir))
                            Directory.Delete(targets.UserdataDir, true);
                    });
                }
                catch (Exception ex)
                {
                    errors.Add($"Steam userdata: {ex.Message}");
                }
            }

            // 4. Delete game local save subdirectories (verified non-root)
            foreach (var savePath in targets.GameSavePaths)
            {
                try
                {
                    await Task.Run(() =>
                    {
                        if (Directory.Exists(savePath))
                            Directory.Delete(savePath, true);
                    });
                }
                catch (Exception ex)
                {
                    errors.Add($"Game saves ({savePath}): {ex.Message}");
                }
            }

            // 5. Delete individual matched save files
            foreach (var saveFile in targets.GameSaveFiles)
            {
                try
                {
                    await Task.Run(() =>
                    {
                        if (File.Exists(saveFile))
                            File.Delete(saveFile);
                    });
                }
                catch (Exception ex)
                {
                    errors.Add($"Game save ({saveFile}): {ex.Message}");
                }
            }

            if (errors.Count > 0)
            {
                await Dialog.ShowWarningAsync(S.Get("Apps_PartialDeleteTitle"),
                    S.Format("Apps_PartialDeleteMessage",
                        string.Join("\n", errors.Select(err => $"  - {err}")),
                        backupDir));
            }
            else
            {
                await Dialog.ShowInfoAsync(S.Get("Apps_DeletedTitle"),
                    S.Format("Apps_DeletedMessage", app.DisplayName, app.AppId, backupDir));
            }

            _hasDeletedThisSession = true;
            _backupsLoaded = false; // invalidate backup cache
            await LoadAppsAsync();
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(S.Get("Apps_DeleteFailedTitle"), $"Error: {ex.Message}");
        }
    }

    /// <summary>Opens the game details/snapshots window when a game card is clicked.</summary>
    private void AppCard_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: AppInfo app })
        {
            e.Handled = true;
            ShowGameSnapshots(app);
        }
    }

    private void ShowGameSnapshots(AppInfo app)
    {
        var popup = new Windows.GameSnapshotsWindow(
            app.DisplayName,
            app.AppId,
            app.AccountId,
            app.HeaderUrl,
            app.ChangeNumber,
            app.FileCount,
            app.TotalSize,
            system: string.IsNullOrWhiteSpace(app.System) ? "steam" : app.System)
        {
            Owner = Window.GetWindow(this)
        };
        popup.ShowDialog();
    }

    private void OrphansToggle_Click(object sender, RoutedEventArgs e)
    {
        // Safe under virtualization (no visual-tree walking).
        if (sender is FrameworkElement { DataContext: AppInfo app })
            app.OrphansExpanded = !app.OrphansExpanded;
    }

    /// <summary>
    /// Scan every local app's cloud blobs for orphans. Serialized to respect
    /// provider rate limits; Steam-closed gate is checked once upfront so
    /// in-flight uploads can't race the listing. Apps with incomplete or
    /// errored scans never get HasOrphans set.
    /// </summary>
    private async void ScanOrphans_Click(object sender, RoutedEventArgs e)
    {
        if (_allApps == null || _allApps.Count == 0) return;

        ScanOrphansButton.IsEnabled = false;
        var originalContent = ScanOrphansButton.Content;
        try
        {
            // Short-circuit: local-only providers have no cloud to scan.
            var providerName = CloudProviderClient.GetProviderDisplayName();
            if (providerName == null)
            {
                await Dialog.ShowInfoAsync(
                    S.Get("Apps_ScanLocalOnlyTitle"),
                    S.Get("Apps_ScanLocalOnlyMessage"));
                return;
            }

            // Explain what an orphan is up front. The button alone said nothing
            // about what would happen, so a user who clicked out of curiosity
            // got handed a "close Steam" warning with no context.
            if (!await Dialog.ConfirmAsync(
                    S.Get("Apps_ScanOrphansExplainTitle"),
                    S.Get("Apps_ScanOrphansExplainMessage")))
            {
                return;
            }

            // Single Steam-closed gate for the whole batch; no point
            // scanning the rest if the user refuses.
            if (!await SteamDetector.EnsureSteamClosedAsync()) return;

            var steamPath = SteamDetector.FindSteamPath();
            if (steamPath == null) return;

            ScanStatusText.Text = "";

            // Reuse a single CloudProviderClient across all per-app
            // listings -- one warm HttpClient, one auth refresh.
            var client = new CloudProviderClient();
            var svc = new OrphanBlobService(client, steamPath);

            int scannedOk = 0;
            int scanFailed = 0;
            int totalOrphans = 0;
            int appsWithOrphans = 0;
            int i = 0;

            // Clear any prior scan state so stale orphans from a
            // previous scan can't linger on apps that are now clean.
            foreach (var a in _allApps)
            {
                a.HasOrphans = false;
                a.OrphanFiles = new List<string>();
                a.OrphanSummary = "";
            }

            foreach (var app in _allApps)
            {
                i++;
                ScanOrphansButton.Content = S.Format(
                    "Apps_ScanningOrphansFormat", i, _allApps.Count);

                try
                {
                    var scan = await svc.ScanAsync(app.AccountId, app.AppId);

                    if (!scan.ListingComplete || scan.Error != null)
                    {
                        scanFailed++;
                        continue;
                    }

                    scannedOk++;
                    if (scan.Orphans.Count > 0)
                    {
                        app.HasOrphans = true;
                        // Raw filenames for delete; sanitized for preview only.
                        app.OrphanFiles = scan.Orphans.ToList();
                        app.OrphanFilesPreview = scan.Orphans
                            .Select(SanitizeForPreview)
                            .ToList();
                        app.OrphanSummary = S.Format(
                            "Apps_OrphanSummaryFormat", scan.Orphans.Count);
                        totalOrphans += scan.Orphans.Count;
                        appsWithOrphans++;
                    }
                }
                catch (OperationCanceledException)
                {
                    return;
                }
                catch
                {
                    scanFailed++;
                }
            }

            // Rebind so the expander visibility + summaries refresh.
            ApplyAppFilter();

            // Status text next to the button summarises the run.
            if (appsWithOrphans == 0 && scanFailed == 0)
            {
                ScanStatusText.Text = S.Format(
                    "Apps_ScanCompleteCleanFormat", scannedOk);
            }
            else
            {
                var parts = new List<string>();
                if (appsWithOrphans > 0)
                    parts.Add(S.Format("Apps_ScanCompleteFoundFormat",
                        totalOrphans, appsWithOrphans));
                if (scanFailed > 0)
                    parts.Add(S.Format("Apps_ScanCompletePartialFormat", scanFailed));
                ScanStatusText.Text = string.Join("  ", parts);
            }
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(
                S.Get("Apps_ScanFailedTitle"), ex.Message);
        }
        finally
        {
            ScanOrphansButton.IsEnabled = true;
            ScanOrphansButton.Content = originalContent;
        }
    }

    /// <summary>
    /// Prune scanned orphans for one app. Uses the scan-time snapshot
    /// (no re-scan) to avoid a TOCTOU where a newly-uploaded blob would
    /// be deleted without the user seeing it.
    /// </summary>
    private async void PruneOrphans_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: AppInfo app } fe) return;
        if (fe is not System.Windows.Controls.Primitives.ButtonBase btn) return;

        if (!app.HasOrphans || app.OrphanFiles.Count == 0) return;

        btn.IsEnabled = false;

        try
        {
            var providerName = CloudProviderClient.GetProviderDisplayName();
            if (providerName == null) return; // scan would have refused too

            if (!await SteamDetector.EnsureSteamClosedAsync()) return;

            var steamPath = SteamDetector.FindSteamPath();
            if (steamPath == null) return;

            // First prune of the session pays the 3s countdown; the flag
            // only advances on verified progress so retries still pay.
            var countdown = _hasPrunedThisSession ? 0 : 3;
            var confirmed = await Dialog.ConfirmDangerCountdownAsync(
                S.Get("Apps_PruneFinalConfirmTitle"),
                S.Format("Apps_PruneFinalConfirmMessageFormat",
                    app.OrphanFiles.Count, app.DisplayName),
                countdown);
            if (!confirmed) return;

            var client = new CloudProviderClient();
            var svc = new OrphanBlobService(client, steamPath);

            OrphanBlobService.PruneResult result;
            try
            {
                result = await svc.PruneAsync(app.AccountId, app.AppId, app.OrphanFiles);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception ex)
            {
                await Dialog.ShowErrorAsync(
                    S.Get("Apps_PruneFailedTitle"),
                    S.Format("Apps_PruneFailedMessageFormat",
                        0, app.DisplayName, ex.Message));
                return;
            }

            if (result.Failed == 0)
            {
                // Full success: clear orphan state so the expander
                // disappears without a re-scan.
                app.HasOrphans = false;
                app.OrphanFiles = new List<string>();
                app.OrphanFilesPreview = new List<string>();
                app.OrphanSummary = "";
                ApplyAppFilter();

                await Dialog.ShowInfoAsync(
                    S.Get("Apps_PruneCompleteTitle"),
                    S.Format("Apps_PruneCompleteMessageFormat",
                        result.Deleted, app.DisplayName));
            }
            else if (result.Deleted > 0)
            {
                // Partial success: retain only failed files for retry.
                app.OrphanFiles = result.FailedFilenames.ToList();
                app.OrphanFilesPreview = app.OrphanFiles
                    .Select(SanitizeForPreview)
                    .ToList();
                app.HasOrphans = app.OrphanFiles.Count > 0;
                app.OrphanSummary = app.HasOrphans
                    ? S.Format("Apps_OrphanSummaryFormat", app.OrphanFiles.Count)
                    : "";
                ApplyAppFilter();

                var failedSample = string.Join("\n",
                    result.FailedFilenames.Take(20).Select(f => $"  {f}"));
                if (result.FailedFilenames.Count > 20)
                    failedSample += $"\n  ...and {result.FailedFilenames.Count - 20} more";

                await Dialog.ShowWarningAsync(
                    S.Get("Apps_PrunePartialTitle"),
                    S.Format("Apps_PrunePartialMessageFormat",
                        result.Deleted,
                        result.Deleted + result.Failed,
                        app.DisplayName,
                        result.Failed,
                        failedSample,
                        result.Error ?? "(no details)"));
            }
            else
            {
                await Dialog.ShowErrorAsync(
                    S.Get("Apps_PruneFailedTitle"),
                    S.Format("Apps_PruneFailedMessageFormat",
                        app.OrphanFiles.Count, app.DisplayName,
                        result.Error ?? "(no details)"));
            }

            if (result.Deleted > 0)
                _hasPrunedThisSession = true;
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(S.Get("Apps_PruneFailedTitle"), $"Error: {ex.Message}");
        }
        finally
        {
            btn.IsEnabled = true;
        }
    }

    /// <summary>
    /// Strip control chars and bidi overrides from a filename for safe
    /// preview display. Display-only; prune uses the raw filename.
    /// </summary>
    private static string SanitizeForPreview(string name)
    {
        if (string.IsNullOrEmpty(name)) return "";
        // Fast path: the common case is ASCII-printable filenames.
        bool needsSanitize = false;
        foreach (var c in name)
        {
            if (char.IsControl(c) || c == '\u202A' || c == '\u202B' ||
                c == '\u202C' || c == '\u202D' || c == '\u202E' ||
                c == '\u2066' || c == '\u2067' || c == '\u2068' || c == '\u2069')
            {
                needsSanitize = true;
                break;
            }
        }
        if (!needsSanitize) return name;
        var sb = new System.Text.StringBuilder(name.Length);
        foreach (var c in name)
        {
            if (char.IsControl(c)) { sb.Append('?'); continue; }
            // Explicit bidi overrides (LRE/RLE/PDF/LRO/RLO) and bidi
            // isolates (LRI/RLI/FSI/PDI) can reorder surrounding text
            // visually -- replace with a visible placeholder.
            if (c == '\u202A' || c == '\u202B' || c == '\u202C' ||
                c == '\u202D' || c == '\u202E' ||
                c == '\u2066' || c == '\u2067' || c == '\u2068' || c == '\u2069')
            {
                sb.Append('?');
                continue;
            }
            sb.Append(c);
        }
        return sb.ToString();
    }

    private async void RefreshBackupsButton_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            _backupsLoaded = false;
            await LoadDeleteBackupsAsync();
        }
        catch { }
    }

    private async Task LoadDeleteBackupsAsync()
    {
        _steamPath ??= await Task.Run(() => SteamDetector.FindSteamPath());
        if (_steamPath == null)
        {
            RestoreStatus.Text = S.Get("Apps_SteamNotFound");
            return;
        }

        RefreshBackupsButton.IsEnabled = false;
        RestoreStatus.Text = "";
        BackupListPanel.Children.Clear();
        RestoreLoadingPanel.Visibility = Visibility.Visible;

        try
        {
            _backups = await Task.Run(() => BackupDiscovery.ListAppDeleteBackups(_steamPath));
            _backupsLoaded = true;

            if (_backups.Count == 0)
            {
                RestoreStatus.Text = S.Get("Apps_NoDeleteBackups");
                RestoreLoadingPanel.Visibility = Visibility.Collapsed;
                return;
            }

            // Resolve app names for backup cards
            var backupAppIds = new HashSet<uint>();
            foreach (var b in _backups)
                foreach (var id in b.AppIds)
                    backupAppIds.Add(id);

            if (backupAppIds.Count > 0)
            {
                try { _backupAppNames = await _storeClient.GetAppInfoAsync(backupAppIds.ToList()); }
                catch { _backupAppNames = new(); }
            }

            BuildDeleteBackupList();

            RestoreStatus.Text = S.Format("Apps_BackupCountFormat", _backups.Count);
        }
        catch (Exception ex)
        {
            RestoreStatus.Text = S.Format("Apps_FailedLoadBackups", ex.Message);
        }
        finally
        {
            RestoreLoadingPanel.Visibility = Visibility.Collapsed;
            RefreshBackupsButton.IsEnabled = true;
        }
    }

    private void BuildDeleteBackupList()
    {
        // If there's an active search query, apply the filter instead
        var query = RestoreSearchBox?.Text?.Trim() ?? "";
        if (!string.IsNullOrEmpty(query))
        {
            ApplyRestoreFilter();
            return;
        }

        BackupListBuilder.Build(
            BackupListPanel,
            _backups,
            appId => _backupAppNames.TryGetValue(appId, out var si) ? si : null,
            FindResource,
            RunDeleteBackupPreview,
            RunDeleteBackupRestore);
    }

    private async Task RunDeleteBackupPreview(BackupInfo backup, StackPanel detailPanel, Wpf.Ui.Controls.Button previewBtn)
    {
        if (detailPanel.Visibility == Visibility.Visible)
        {
            detailPanel.Visibility = Visibility.Collapsed;
            previewBtn.Content = S.Get("Backup_Preview");
            return;
        }

        previewBtn.IsEnabled = false;
        previewBtn.Content = S.Get("Backup_Loading");

        try
        {
            var logLines = new List<string>();
            RevertResult result = null;

            await Task.Run(() =>
            {
                var revert = new CloudCleanupRevert(_steamPath!, RevertConflictMode.Skip, msg => logLines.Add(msg));
                result = revert.RestoreFromLog(backup.UndoLogPath, dryRun: true);
            });

            detailPanel.Children.Clear();

            // Summary
            var summary = new TextBlock
            {
                Text = result != null
                    ? S.Format("Preview_SummaryFormat", result.FilesRestored, result.FilesSkipped, result.RemotecachesRestored)
                    : S.Get("Preview_Failed"),
                FontSize = 13,
                FontWeight = FontWeights.SemiBold,
                Foreground = (Brush)FindResource("TextFillColorSecondaryBrush"),
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 0, 0, 8)
            };
            detailPanel.Children.Add(summary);

            // Show log output
            if (logLines.Count > 0)
            {
                var logBorder = new Border
                {
                    Background = (Brush)FindResource("ControlFillColorDefaultBrush"),
                    BorderBrush = (Brush)FindResource("ControlStrokeColorDefaultBrush"),
                    BorderThickness = new Thickness(1),
                    CornerRadius = new CornerRadius(4),
                    Padding = new Thickness(8),
                    MaxHeight = 300
                };
                var logScroll = new ScrollViewer { VerticalScrollBarVisibility = ScrollBarVisibility.Auto };
                var logText = new TextBlock
                {
                    Text = string.Join("\n", logLines),
                    FontFamily = new FontFamily("Cascadia Code,Consolas,Courier New"),
                    FontSize = 11,
                    Foreground = (Brush)FindResource("TextFillColorSecondaryBrush"),
                    TextWrapping = TextWrapping.Wrap
                };
                logScroll.Content = logText;
                logBorder.Child = logScroll;
                detailPanel.Children.Add(logBorder);
            }

            if (result?.Errors.Count > 0)
            {
                var errText = new TextBlock
                {
                    Text = S.Format("Preview_ErrorsHeader", string.Join("\n", result.Errors)),
                    Foreground = new SolidColorBrush(Color.FromRgb(230, 80, 80)),
                    TextWrapping = TextWrapping.Wrap,
                    Margin = new Thickness(0, 8, 0, 0)
                };
                detailPanel.Children.Add(errText);
            }

            detailPanel.Visibility = Visibility.Visible;
            previewBtn.Content = S.Get("Backup_HidePreview");
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(S.Get("Preview_FailedTitle"), ex.Message);
            previewBtn.Content = S.Get("Backup_Preview");
        }
        finally
        {
            previewBtn.IsEnabled = true;
        }
    }

    private async Task RunDeleteBackupRestore(BackupInfo backup, Wpf.Ui.Controls.Button restoreBtn)
    {
        if (!await SteamDetector.EnsureSteamClosedAsync()) return;

        string timestampText = backup.Timestamp != DateTime.MinValue
            ? backup.Timestamp.ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss")
            : backup.Id;

        // Experimental warning + Steam cloud disable requirement
        bool confirmed = await Dialog.ConfirmDangerAsync(
            S.Get("Apps_RestoreSavesExperimentalTitle"),
            S.Format("Apps_RestoreConfirmMessage", timestampText, backup.FileCount, FileUtils.FormatSize(backup.TotalBytes), string.Join(", ", backup.AppIds)));

        if (!confirmed) return;

        restoreBtn.IsEnabled = false;
        restoreBtn.Content = S.Get("Apps_Restoring");

        try
        {
            RevertResult? result = null;
            await Task.Run(() =>
            {
                var revert = new CloudCleanupRevert(_steamPath!, RevertConflictMode.Skip, _ => { });
                result = revert.RestoreFromLog(backup.UndoLogPath, dryRun: false);
            });

            string msg = S.Format("Apps_RestoredFormat", result!.FilesRestored);
            if (result.RemotecachesRestored > 0)
                msg += S.Format("Apps_RestoredRemotecacheFormat", result.RemotecachesRestored);
            if (result.FilesSkipped > 0)
                msg += S.Format("Apps_SkippedFormat", result.FilesSkipped);
            if (result.Errors.Count > 0)
                msg += S.Format("Apps_ErrorsFormat", result.Errors.Count, string.Join("\n", result.Errors.Take(5)));

            await Dialog.ShowInfoAsync(S.Get("Apps_RestoreCompleteTitle"), msg);
        }
        catch (Exception ex)
        {
            await Dialog.ShowErrorAsync(S.Get("Apps_RestoreFailedTitle"), ex.Message);
        }
        finally
        {
            restoreBtn.IsEnabled = true;
            restoreBtn.Content = S.Get("Apps_Restore");
        }
    }

    /// <summary>Copy sourceDir into destDir, recording each file_move in the undo log.</summary>
    private static void BackupDirectory(string sourceDir, string destDir, List<UndoOperation> ops, uint appId)
    {
        Directory.CreateDirectory(destDir);
        foreach (var file in Directory.GetFiles(sourceDir, "*", SearchOption.AllDirectories))
        {
            var relativePath = Path.GetRelativePath(sourceDir, file);
            var destFile = Path.Combine(destDir, relativePath);
            Directory.CreateDirectory(Path.GetDirectoryName(destFile)!);
            File.Copy(file, destFile, overwrite: true);

            ops.Add(new UndoOperation
            {
                Type = "file_move",
                SourcePath = file,
                DestPath = destFile,
                AppId = appId
            });
        }
    }

    private static string SanitizeDirSegment(string seg)
    {
        if (string.IsNullOrWhiteSpace(seg)) return "unknown";
        var sb = new System.Text.StringBuilder(seg.Length);
        foreach (char c in seg)
            sb.Append((char.IsLetterOrDigit(c) || c == '-' || c == '_') ? c : '_');
        var s = sb.ToString().Trim('_');
        return string.IsNullOrEmpty(s) ? "unknown" : s;
    }

    /// <summary>Resolve all filesystem paths to delete for an app (background, file I/O).</summary>
    private static DeletionTargets ResolveDeletionTargets(string steamPath, AppInfo app)
    {
        var targets = new DeletionTargets();

        // Only Steam games have Steam userdata / AutoCloud rules.
        if (!string.Equals(app.System, "steam", StringComparison.OrdinalIgnoreCase))
            return targets;

        // Steam userdata/{accountId}/{appId}/remote/
        var userdataAppDir = Path.Combine(steamPath, "userdata", app.AccountId, app.AppId);
        if (Directory.Exists(userdataAppDir))
            targets.UserdataDir = userdataAppDir;

        // Parse AutoCloud rules to find game save locations
        var appInfoPath = Path.Combine(steamPath, "appcache", "appinfo.vdf");
        if (!File.Exists(appInfoPath)) return targets;

        if (!uint.TryParse(app.AppId, out uint appIdNum)) return targets;

        AppCloudConfig? config;
        try { config = AppInfoParser.ParseSingle(appInfoPath, appIdNum); }
        catch { return targets; }

        if (config == null || config.SaveFiles.Count == 0) return targets;

        // Resolve game install dir (needed for "gameinstall" root)
        string? gameInstallDir = null;
        if (config.SaveFiles.Any(r => r.Root.Equals("gameinstall", StringComparison.OrdinalIgnoreCase)))
        {
            gameInstallDir = AppCloudConfig.FindGameInstallDir(steamPath, appIdNum);
        }

        var seenDirs = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var seenFiles = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        foreach (var rule in config.SaveFiles)
        {
            // Skip default root -- those saves live in userdata/remote/ which we already handle
            if (string.IsNullOrEmpty(rule.Root)) continue;

            var rootPath = AppCloudConfig.RootToFilesystemPath(rule.Root, gameInstallDir);
            if (string.IsNullOrEmpty(rootPath))
            {
                targets.SkippedRoots.Add(rule.Root);
                continue;
            }

            string normRoot;
            try { normRoot = Path.GetFullPath(rootPath).TrimEnd('\\', '/'); }
            catch { targets.SkippedRoots.Add(rule.Root); continue; }

            var trimmedRel = (rule.Path ?? "").Trim().Replace('/', '\\').Trim('\\');
            var pattern = string.IsNullOrWhiteSpace(rule.Pattern) ? "*" : rule.Pattern.Trim();

            // CRITICAL SAFETY GUARD: Never allow recursive Directory.Delete on rootPath itself
            // (e.g. MyDocuments, AppData\Local, AppData\Roaming, or gameinstall)!
            // When rule.Path is empty, or when the rule filters by a specific file pattern
            // instead of "*", enumerate only matching files inside that directory.
            if (string.IsNullOrEmpty(trimmedRel) || trimmedRel == "." || trimmedRel.Contains(".."))
            {
                // If pattern is wildcard "*" on a shared root with empty path, refuse to wipe the root!
                if (pattern is "*" or "*.*")
                {
                    targets.SkippedRoots.Add($"{rule.Root} (empty path)");
                    continue;
                }
                if (Directory.Exists(normRoot))
                {
                    try
                    {
                        var opt = rule.Recursive ? SearchOption.AllDirectories : SearchOption.TopDirectoryOnly;
                        foreach (var f in Directory.EnumerateFiles(normRoot, pattern, opt))
                        {
                            if (seenFiles.Add(f))
                                targets.GameSaveFiles.Add(f);
                        }
                    }
                    catch { }
                }
                continue;
            }

            string savePath;
            try { savePath = Path.GetFullPath(Path.Combine(normRoot, trimmedRel)).TrimEnd('\\', '/'); }
            catch { targets.SkippedRoots.Add(rule.Root); continue; }

            // Containment & non-root check: savePath MUST be strictly deeper than normRoot.
            if (string.Equals(savePath, normRoot, StringComparison.OrdinalIgnoreCase) ||
                !savePath.StartsWith(normRoot + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
            {
                targets.SkippedRoots.Add(rule.Root);
                continue;
            }

            if (!Directory.Exists(savePath)) continue;

            // Only delete the entire save subdirectory if the pattern covers all files recursively;
            // otherwise delete only files matching the rule's pattern/recursion.
            if ((pattern is "*" or "*.*") && rule.Recursive)
            {
                if (seenDirs.Add(savePath))
                    targets.GameSavePaths.Add(savePath);
            }
            else
            {
                try
                {
                    var opt = rule.Recursive ? SearchOption.AllDirectories : SearchOption.TopDirectoryOnly;
                    foreach (var f in Directory.EnumerateFiles(savePath, pattern, opt))
                    {
                        if (seenFiles.Add(f))
                            targets.GameSaveFiles.Add(f);
                    }
                }
                catch { }
            }
        }

        return targets;
    }

    private class DeletionTargets
    {
        public string? UserdataDir { get; set; }
        public List<string> GameSavePaths { get; } = new();
        public List<string> GameSaveFiles { get; } = new();
        public List<string> SkippedRoots { get; } = new();
    }

}

public class AppInfo : System.ComponentModel.INotifyPropertyChanged
{
    public string AppId { get; set; } = "";
    public string AccountId { get; set; } = "";
    public string System { get; set; } = "steam";
    public int FileCount { get; set; }
    public string TotalSize { get; set; } = "0 B";
    public string ChangeNumber { get; set; } = "0";
    public string RootTokens { get; set; } = "";

    /// <summary>Game name from Steam store API. Falls back to "App {AppId}" if unavailable.</summary>
    public string DisplayName => !string.IsNullOrEmpty(Name) ? Name : S.Format("Apps_AppFallbackName", AppId);

    private string _name = "";
    public string Name
    {
        get => _name;
        set { _name = value; Notify(nameof(Name)); Notify(nameof(DisplayName)); }
    }

    /// <summary>Header image URL (292x136) from Steam CDN, or null.</summary>
    private string? _headerUrl;
    public string? HeaderUrl
    {
        get => _headerUrl;
        set { _headerUrl = value; Notify(nameof(HeaderUrl)); }
    }

    /// <summary>True if the last scan completed and returned orphans.</summary>
    private bool _hasOrphans;
    public bool HasOrphans
    {
        get => _hasOrphans;
        set { _hasOrphans = value; Notify(nameof(HasOrphans)); }
    }

    /// <summary>Localized summary shown in the expander header.</summary>
    public string OrphanSummary { get; set; } = "";

    /// <summary>Whether the orphan detail panel is expanded (data-bound so the
    /// virtualized list stays correct under container recycling).</summary>
    private bool _orphansExpanded;
    public bool OrphansExpanded
    {
        get => _orphansExpanded;
        set { _orphansExpanded = value; Notify(nameof(OrphansExpanded)); Notify(nameof(OrphansDetailVisibility)); Notify(nameof(OrphansToggleText)); }
    }

    public global::System.Windows.Visibility OrphansDetailVisibility =>
        _orphansExpanded ? global::System.Windows.Visibility.Visible : global::System.Windows.Visibility.Collapsed;

    public string OrphansToggleText =>
        S.Get(_orphansExpanded ? "Apps_CollapseOrphans" : "Apps_ReviewOrphans");

    /// <summary>
    /// Raw filenames from the last scan. Authoritative source for prune;
    /// never re-scan between display and prune (TOCTOU).
    /// </summary>
    public List<string> OrphanFiles { get; set; } = new();

    /// <summary>Sanitized projection of OrphanFiles for safe display.</summary>
    public List<string> OrphanFilesPreview { get; set; } = new();

    public event System.ComponentModel.PropertyChangedEventHandler? PropertyChanged;
    private void Notify(string n) =>
        PropertyChanged?.Invoke(this, new System.ComponentModel.PropertyChangedEventArgs(n));
}
