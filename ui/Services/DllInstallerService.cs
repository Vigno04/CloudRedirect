using System;
using System.Diagnostics;
using System.IO;
using System.Threading.Tasks;
using CloudRedirect.Resources;

namespace CloudRedirect.Services;

/// <summary>
/// Shared helper for installing, reinstalling, and uninstalling cloud_redirect.dll
/// (used by both the startup missing-DLL prompt and SettingsPage).
/// </summary>
internal static class DllInstallerService
{
    public sealed record InstallResult(bool Success, string Message, bool SteamWasRunning);

    /// <summary>
    /// Gracefully shuts down Steam (up to 15s, then force-kills) if it is currently running.
    /// Returns true if Steam was running when called.
    /// </summary>
    public static async Task<bool> EnsureSteamClosedAsync(string steamPath)
    {
        bool wasRunning = await Task.Run(() =>
        {
            var procs = Process.GetProcessesByName("steam");
            bool running = procs.Length > 0;
            foreach (var p in procs) p.Dispose();
            return running;
        });

        if (!wasRunning) return false;

        await Task.Run(() =>
        {
            var steamExe = Path.Combine(steamPath, "steam.exe");
            if (File.Exists(steamExe))
            {
                try
                {
                    Process.Start(new ProcessStartInfo
                    {
                        FileName = steamExe,
                        Arguments = "-shutdown",
                        UseShellExecute = true
                    })?.Dispose();
                }
                catch { }
            }

            for (int i = 0; i < 30; i++)
            {
                System.Threading.Thread.Sleep(500);
                var check = Process.GetProcessesByName("steam");
                bool any = check.Length > 0;
                foreach (var p in check) p.Dispose();
                if (!any) return;
            }

            foreach (var p in Process.GetProcessesByName("steam"))
            {
                try { p.Kill(); } catch { }
                finally { p.Dispose(); }
            }
        });

        return true;
    }

    public static async Task<InstallResult> InstallOrReinstallAsync(string steamPath)
    {
        if (string.IsNullOrWhiteSpace(steamPath) || !Directory.Exists(steamPath))
            return new InstallResult(false, S.Get("DllInstaller_SteamDirNotFound"), false);

        var detection = await Task.Run(() => ThirdPartyDetector.Detect(steamPath));
        if (detection.Status == ThirdPartyDetector.DetectionStatus.Blocked)
            return new InstallResult(false, S.Get("Setup_BlockedSFF"), false);

        if (!EmbeddedDll.IsAvailable())
            return new InstallResult(false, S.Get("Setup_DllNotEmbeddedMessage"), false);

        bool steamWasRunning = await EnsureSteamClosedAsync(steamPath);

        try
        {
            var destPath = Path.Combine(steamPath, "cloud_redirect.dll");
            var error = await Task.Run(() => EmbeddedDll.DeployTo(destPath));
            if (error != null)
                return new InstallResult(false, error, steamWasRunning);

            // Best-effort: enable [cloud] in opensteamtool.toml / bettersteamtools.toml if present
            try
            {
                await Task.Run(() => OpenSteamToolIntegration.EnsureCloudEnabled(steamPath));
            }
            catch { }

            return new InstallResult(true, S.Get("DllInstaller_InstalledSuccess"), steamWasRunning);
        }
        catch (Exception ex)
        {
            return new InstallResult(false, ex.Message, steamWasRunning);
        }
    }

    public static async Task<InstallResult> UninstallAsync(string steamPath)
    {
        var dllPath = Path.Combine(steamPath, "cloud_redirect.dll");
        if (!File.Exists(dllPath))
            return new InstallResult(true, S.Get("DllInstaller_AlreadyRemoved"), false);

        bool steamWasRunning = await EnsureSteamClosedAsync(steamPath);
        try
        {
            await Task.Run(() =>
            {
                DllProtectionService.RemoveProtection(dllPath);
                File.Delete(dllPath);
            });
            return new InstallResult(true, S.Get("DllInstaller_RemovedSuccess"), steamWasRunning);
        }
        catch (Exception ex)
        {
            return new InstallResult(false, ex.Message, steamWasRunning);
        }
    }

    public static void LaunchSteam(string steamPath)
    {
        try
        {
            var steamExe = Path.Combine(steamPath, "steam.exe");
            if (File.Exists(steamExe))
            {
                Process.Start(new ProcessStartInfo
                {
                    FileName = steamExe,
                    UseShellExecute = true
                })?.Dispose();
            }
        }
        catch { }
    }
}
