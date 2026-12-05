using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services;

/// <summary>
/// Async wrapper around cloud_redirect_cli.exe for CloudRedirect v4 commands:
/// format detection, resumable v3 -> v4 migration, 1-GET catalog listing,
/// Git-style snapshots/pin/rollback, profile limbo, and Steam playtime/achievements stats.
/// </summary>
public static class V4CliService
{
    public static string DeviceId => $"win-{Environment.MachineName.ToLowerInvariant()}";
    public static string DeviceName => Environment.MachineName;

    public static string LocalV4Root =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "CloudRedirect", "v4_storage");

    public static async Task<JsonDocument?> RunCommandAsync(
        string command,
        IEnumerable<string> args,
        CancellationToken cancel = default)
    {
        string? cliPath = EmbeddedCli.EnsureExtracted();
        if (string.IsNullOrEmpty(cliPath) || !File.Exists(cliPath))
            return null;

        var psi = new ProcessStartInfo(cliPath)
        {
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
            CreateNoWindow = true
        };
        psi.ArgumentList.Add(command);
        foreach (var a in args) psi.ArgumentList.Add(a);

        using var proc = Process.Start(psi);
        if (proc == null) return null;

        string stdout = await proc.StandardOutput.ReadToEndAsync(cancel);
        await proc.WaitForExitAsync(cancel);

        if (string.IsNullOrWhiteSpace(stdout)) return null;
        try
        {
            return JsonDocument.Parse(stdout.Trim());
        }
        catch
        {
            return null;
        }
    }

    public static Task<JsonDocument?> DetectFormatAsync(string provider, CancellationToken ct = default) =>
        RunCommandAsync("v4-detect-format", new[] { provider }, ct);

    public static Task<JsonDocument?> InitV4Async(string provider, CancellationToken ct = default) =>
        RunCommandAsync("v4-init", new[] { provider, DeviceId, DeviceName, "windows" }, ct);

    public static Task<JsonDocument?> ListGamesAsync(string provider, bool forceRescan = false, CancellationToken ct = default) =>
        forceRescan
            ? RunCommandAsync("v4-list-games", new[] { provider, "rescan" }, ct)
            : RunCommandAsync("v4-list-games", new[] { provider }, ct);

    public static Task<JsonDocument?> FetchGameStateAsync(
        string provider, string system, string profile, string gameId, CancellationToken ct = default) =>
        RunCommandAsync("v4-fetch-state", new[] { provider, system, profile, gameId }, ct);

    public static Task<JsonDocument?> PullGameAsync(
        string provider, string system, string profile, string gameId, string localSaveDir, CancellationToken ct = default)
    {
        Directory.CreateDirectory(LocalV4Root);
        return RunCommandAsync("v4-pull", new[] { provider, system, profile, gameId, localSaveDir, LocalV4Root }, ct);
    }

    public static Task<JsonDocument?> PushGameAsync(
        string provider, string system, string profile, string gameId, string localSaveDir,
        string source = "desktop", string note = "", bool force = false, CancellationToken ct = default)
    {
        Directory.CreateDirectory(LocalV4Root);
        return RunCommandAsync("v4-push", new[]
        {
            provider, system, profile, gameId, localSaveDir, LocalV4Root,
            DeviceId, DeviceName, "windows", source, note, force ? "1" : "0"
        }, ct);
    }

    public static Task<JsonDocument?> RollbackGameAsync(
        string provider, string system, string profile, string gameId, ulong targetCn, string localSaveDir, CancellationToken ct = default)
    {
        Directory.CreateDirectory(LocalV4Root);
        return RunCommandAsync("v4-rollback", new[]
        {
            provider, system, profile, gameId, targetCn.ToString(), localSaveDir, LocalV4Root,
            DeviceId, DeviceName, "windows"
        }, ct);
    }

    public static Task<JsonDocument?> PinSnapshotAsync(
        string provider, string system, string profile, string gameId, ulong targetCn, bool pinned, CancellationToken ct = default) =>
        RunCommandAsync("v4-pin-snapshot", new[]
        {
            provider, system, profile, gameId, targetCn.ToString(), pinned ? "1" : "0"
        }, ct);

    public static Task<JsonDocument?> GetProfileStatsAsync(
        string provider, string system, string profile, CancellationToken ct = default) =>
        RunCommandAsync("v4-get-stats", new[] { provider, system, profile }, ct);

    public static Task<JsonDocument?> MigrateV3Async(
        string provider, string steamAccountId, string? progressFile = null, string? pauseFlagFile = null, CancellationToken ct = default)
    {
        var args = new List<string> { provider, steamAccountId, DeviceId, DeviceName, "windows" };
        if (!string.IsNullOrEmpty(progressFile))
        {
            args.Add(progressFile);
            if (!string.IsNullOrEmpty(pauseFlagFile))
                args.Add(pauseFlagFile);
        }
        return RunCommandAsync("v4-migrate-v3", args, ct);
    }

    public static Task<JsonDocument?> ListBridgeAppsAsync(CancellationToken ct = default) =>
        RunCommandAsync("v4-bridge-list-apps", Array.Empty<string>(), ct);

    public static Task<JsonDocument?> ApproveBridgeAppAsync(
        string appId, string appName = "", string allowedSystem = "*", CancellationToken ct = default) =>
        RunCommandAsync("v4-bridge-approve-app", new[] { appId, appName, allowedSystem }, ct);

    public static Task<JsonDocument?> BlockBridgeAppAsync(
        string appId, string appName = "", CancellationToken ct = default) =>
        RunCommandAsync("v4-bridge-block-app", new[] { appId, appName }, ct);

    public static Task<JsonDocument?> RevokeBridgeAppAsync(
        string appId, CancellationToken ct = default) =>
        RunCommandAsync("v4-bridge-revoke-app", new[] { appId }, ct);

    public static Task<JsonDocument?> ListPendingProfilesAsync(CancellationToken ct = default)
    {
        Directory.CreateDirectory(LocalV4Root);
        return RunCommandAsync("v4-list-pending-profiles", new[] { LocalV4Root }, ct);
    }

    public static Task<JsonDocument?> AssignPendingProfileAsync(
        string provider, string system, string localProfileId, string cloudProfileId, string displayName, CancellationToken ct = default)
    {
        Directory.CreateDirectory(LocalV4Root);
        return RunCommandAsync("v4-assign-pending-profile", new[]
        {
            provider, LocalV4Root, system, localProfileId, cloudProfileId, displayName,
            DeviceId, DeviceName, "windows"
        }, ct);
    }
}
