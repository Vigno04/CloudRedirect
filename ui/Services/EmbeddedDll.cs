using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.RegularExpressions;
using CloudRedirect.Resources;

namespace CloudRedirect.Services;

/// <summary>
/// Provides access to the cloud_redirect.dll embedded inside this assembly.
/// All DLL deploy operations should go through this class.
/// </summary>
internal static class EmbeddedDll
{
    private const string ResourceName = "cloud_redirect.dll";
    private static string? _cachedEmbeddedHash;
    private static Version? _cachedEmbeddedVersion;
    private static bool _embeddedVersionChecked;

    private static readonly Regex WinRevRegex = new(
        @"\+win\.(\d+)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static string SkipMarkerPath =>
        Path.Combine(SteamDetector.GetConfigDir(), "dll_update_skip.json");

    /// <summary>
    /// Returns true if the embedded DLL resource exists in this assembly.
    /// </summary>
    public static bool IsAvailable()
    {
        return typeof(EmbeddedDll).Assembly
            .GetManifestResourceInfo(ResourceName) != null;
    }

    /// <summary>
    /// Returns the SHA-256 hash of the embedded DLL, or null if not embedded.
    /// Result is cached after first call.
    /// </summary>
    public static string? GetEmbeddedHash()
    {
        if (_cachedEmbeddedHash != null)
            return _cachedEmbeddedHash;

        using var stream = typeof(EmbeddedDll).Assembly
            .GetManifestResourceStream(ResourceName);
        if (stream == null)
            return null;

        _cachedEmbeddedHash = ComputeSha256(stream);
        return _cachedEmbeddedHash;
    }

    /// <summary>
    /// Returns the expected 4-part version (Major.Minor.Patch.WindowsRevision)
    /// of the bundled DLL, derived from Version.props via assembly metadata.
    /// </summary>
    public static Version? GetEmbeddedVersion()
    {
        if (_embeddedVersionChecked)
            return _cachedEmbeddedVersion;

        _embeddedVersionChecked = true;
        var asm = typeof(EmbeddedDll).Assembly;
        var v = asm.GetName().Version;
        if (v == null) return null;

        int winRev = 0;
        var infoVer = asm.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrEmpty(infoVer))
        {
            var m = WinRevRegex.Match(infoVer);
            if (m.Success && int.TryParse(m.Groups[1].Value, out var parsed))
                winRev = parsed;
        }

        _cachedEmbeddedVersion = new Version(v.Major, v.Minor, Math.Max(0, v.Build), winRev);
        return _cachedEmbeddedVersion;
    }

    /// <summary>
    /// Reads the Win32 FileVersion resource from a deployed cloud_redirect.dll,
    /// or returns null for legacy DLLs built without a VERSIONINFO resource.
    /// </summary>
    public static Version? GetDeployedVersion(string deployedPath)
    {
        try
        {
            if (!File.Exists(deployedPath)) return null;
            var fvi = FileVersionInfo.GetVersionInfo(deployedPath);
            if (fvi.FileMajorPart == 0 && fvi.FileMinorPart == 0 &&
                fvi.FileBuildPart == 0 && fvi.FilePrivatePart == 0)
            {
                return null;
            }
            return new Version(fvi.FileMajorPart, fvi.FileMinorPart, fvi.FileBuildPart, fvi.FilePrivatePart);
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// Computes the SHA-256 hash of a deployed DLL file, or null if unreadable.
    /// </summary>
    public static string? GetDeployedHash(string deployedPath)
    {
        try
        {
            if (!File.Exists(deployedPath)) return null;
            using var fs = new FileStream(deployedPath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite);
            return ComputeSha256(fs);
        }
        catch (IOException)
        {
            return null;
        }
    }

    /// <summary>
    /// Checks whether the deployed DLL is up to date relative to the embedded version.
    /// Compares SHA-256 first (fast path); if hashes differ, compares Win32 FileVersion
    /// so identical-version rebuilds or newer deployed DLLs do not spuriously prompt.
    /// Returns null if the file doesn't exist, true if up to date, false if outdated.
    /// </summary>
    public static bool? IsDeployedCurrent(string deployedPath)
    {
        if (!File.Exists(deployedPath))
            return null;

        var embeddedHash = GetEmbeddedHash();
        if (embeddedHash == null)
            return null; // no embedded DLL to compare against

        var deployedHash = GetDeployedHash(deployedPath);
        if (deployedHash == null)
            return null; // can't read, treat as unknown

        if (string.Equals(embeddedHash, deployedHash, StringComparison.OrdinalIgnoreCase))
            return true;

        var deployedVer = GetDeployedVersion(deployedPath);
        var embeddedVer = GetEmbeddedVersion();
        if (deployedVer != null && embeddedVer != null)
            return deployedVer >= embeddedVer;

        return false;
    }

    /// <summary>
    /// True if the user previously clicked Skip for this exact (deployedHash, embeddedHash) pair.
    /// Automatically expires when either the app or the deployed DLL changes.
    /// </summary>
    public static bool IsUpdateSkipped(string deployedPath)
    {
        try
        {
            if (!File.Exists(SkipMarkerPath)) return false;
            var embeddedHash = GetEmbeddedHash();
            var deployedHash = GetDeployedHash(deployedPath);
            if (embeddedHash == null || deployedHash == null) return false;

            using var doc = JsonDocument.Parse(File.ReadAllText(SkipMarkerPath));
            var root = doc.RootElement;
            var savedEmbedded = root.TryGetProperty("embedded_hash", out var ep) ? ep.GetString() : null;
            var savedDeployed = root.TryGetProperty("deployed_hash", out var dp) ? dp.GetString() : null;

            return string.Equals(savedEmbedded, embeddedHash, StringComparison.OrdinalIgnoreCase) &&
                   string.Equals(savedDeployed, deployedHash, StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// Persists a skip marker for the current (deployedHash, embeddedHash) pair.
    /// </summary>
    public static void SkipCurrentUpdate(string deployedPath)
    {
        try
        {
            var embeddedHash = GetEmbeddedHash();
            var deployedHash = GetDeployedHash(deployedPath);
            if (embeddedHash == null || deployedHash == null) return;

            Directory.CreateDirectory(SteamDetector.GetConfigDir());
            var json = JsonSerializer.Serialize(new
            {
                embedded_hash = embeddedHash,
                deployed_hash = deployedHash
            });
            FileUtils.AtomicWriteAllText(SkipMarkerPath, json);
        }
        catch { }
    }

    /// <summary>
    /// Atomically deploys the embedded cloud_redirect.dll to the given destination path.
    /// </summary>
    /// <returns>null on success, or an error message string on failure.</returns>
    public static string? DeployTo(string destPath)
    {
        byte[] payload;
        using (var stream = typeof(EmbeddedDll).Assembly
            .GetManifestResourceStream(ResourceName))
        {
            if (stream == null)
                return S.Get("EmbeddedDll_NotEmbedded");

            using var ms = new MemoryStream(checked((int)stream.Length));
            stream.CopyTo(ms);
            payload = ms.ToArray();
        }

        try
        {
            DllProtectionService.RemoveProtection(destPath);
            FileUtils.AtomicWriteAllBytes(destPath, payload);
            DllProtectionService.SyncProtection(destPath);
            RecordDeployed(payload);
            try { if (File.Exists(SkipMarkerPath)) File.Delete(SkipMarkerPath); } catch { }
            return null;
        }
        catch (IOException ex) when (ex.Message.Contains("used by another process", StringComparison.OrdinalIgnoreCase)
                                  || ex.HResult == unchecked((int)0x80070020)) // ERROR_SHARING_VIOLATION
        {
            return S.Get("EmbeddedDll_InUse");
        }
    }

    // ── Tamper detection: "we installed X, but now the file on disk is Y" ─────

    private static string DeployRecordPath =>
        Path.Combine(SteamDetector.GetConfigDir(), "dll_deployed.json");
    private static string TamperAckPath =>
        Path.Combine(SteamDetector.GetConfigDir(), "dll_tamper_ack.json");

    private static void RecordDeployed(byte[] payload)
    {
        try
        {
            Directory.CreateDirectory(SteamDetector.GetConfigDir());
            var json = JsonSerializer.Serialize(new
            {
                sha256 = Convert.ToHexString(SHA256.HashData(payload)),
                version = GetEmbeddedVersion()?.ToString() ?? ""
            });
            FileUtils.AtomicWriteAllText(DeployRecordPath, json);
            if (File.Exists(TamperAckPath)) File.Delete(TamperAckPath);
        }
        catch { }
    }

    /// <summary>Adopts the current DLL as 'what we installed' if it matches the bundled one and nothing was recorded yet.</summary>
    public static void EnsureDeployRecord(string deployedPath)
    {
        try
        {
            if (File.Exists(DeployRecordPath) || !File.Exists(deployedPath)) return;
            if (!string.Equals(GetDeployedHash(deployedPath), GetEmbeddedHash(), StringComparison.OrdinalIgnoreCase)) return;
            using var s = typeof(EmbeddedDll).Assembly.GetManifestResourceStream(ResourceName);
            if (s == null) return;
            using var ms = new MemoryStream();
            s.CopyTo(ms);
            RecordDeployed(ms.ToArray());
        }
        catch { }
    }

    public sealed record TamperInfo(string ExpectedVersion, string FoundVersion, string FoundHash);

    /// <summary>
    /// Returns details if the DLL on disk is neither what CloudRedirect last deployed
    /// nor the bundled one (i.e. another program replaced it) and the user has not
    /// acknowledged this exact file yet. Otherwise null.
    /// </summary>
    public static TamperInfo? GetTamperInfo(string deployedPath)
    {
        try
        {
            if (!File.Exists(deployedPath) || !File.Exists(DeployRecordPath)) return null;
            using var doc = JsonDocument.Parse(File.ReadAllText(DeployRecordPath));
            var expectedHash = doc.RootElement.TryGetProperty("sha256", out var h) ? h.GetString() : null;
            var expectedVer = doc.RootElement.TryGetProperty("version", out var v) ? v.GetString() : null;
            if (string.IsNullOrEmpty(expectedHash)) return null;

            var actual = GetDeployedHash(deployedPath);
            if (actual == null) return null;
            if (string.Equals(actual, expectedHash, StringComparison.OrdinalIgnoreCase)) return null;
            if (string.Equals(actual, GetEmbeddedHash(), StringComparison.OrdinalIgnoreCase)) return null;

            if (File.Exists(TamperAckPath))
            {
                using var ack = JsonDocument.Parse(File.ReadAllText(TamperAckPath));
                var acked = ack.RootElement.TryGetProperty("sha256", out var a) ? a.GetString() : null;
                if (string.Equals(acked, actual, StringComparison.OrdinalIgnoreCase)) return null;
            }

            var found = GetDeployedVersion(deployedPath)?.ToString() ?? "unknown build (no version info)";
            return new TamperInfo(string.IsNullOrEmpty(expectedVer) ? "?" : expectedVer!, found, actual);
        }
        catch { return null; }
    }

    /// <summary>Hides the tamper notice for this exact file until it changes again.</summary>
    public static void AcknowledgeTamper(string foundHash)
    {
        try
        {
            Directory.CreateDirectory(SteamDetector.GetConfigDir());
            FileUtils.AtomicWriteAllText(TamperAckPath,
                JsonSerializer.Serialize(new { sha256 = foundHash }));
        }
        catch { }
    }
    private static string ComputeSha256(Stream stream)
    {
        using var sha = SHA256.Create();
        var hash = sha.ComputeHash(stream);
        return Convert.ToHexString(hash);
    }
}
