using System;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json;
using System.Threading.Tasks;
using CloudRedirect.Resources;

namespace CloudRedirect.Services;

/// <summary>
/// Checks GitHub for a newer release and, if found, downloads the .exe asset,
/// validates it, swaps the running executable, and relaunches.
/// </summary>
internal static class AppUpdater
{
    private const string RepoOwner = "Vigno04";
    private const string RepoName = "CloudRedirect";
    // Uses /releases (not /releases/latest) so prerelease/draft flags and tag
    // suffixes can be filtered client-side.
    private const string ReleasesApiUrl = $"https://api.github.com/repos/{RepoOwner}/{RepoName}/releases";

    private static readonly string[] PrereleaseTagSuffixes =
        { "-test", "-pre", "-rc", "-beta", "-alpha" };

    internal static bool IsPrereleaseTag(string? tagName)
    {
        if (string.IsNullOrEmpty(tagName)) return false;
        foreach (var suffix in PrereleaseTagSuffixes)
        {
            if (tagName.Contains(suffix, StringComparison.OrdinalIgnoreCase))
                return true;
        }
        return false;
    }

    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(30) };

    static AppUpdater()
    {
        Http.DefaultRequestHeaders.UserAgent.ParseAdd("CloudRedirect-AutoUpdate");
    }

    /// <summary>
    /// Result of checking for an update.
    /// </summary>
    internal sealed class CheckResult
    {
        public bool UpdateAvailable { get; init; }
        public string? TagName { get; init; }
        /// <summary>Release title/name from GitHub (e.g. "CloudRedirect v4.1 — Faster Sync").</summary>
        public string? ReleaseName { get; init; }
        public DateTimeOffset? PublishedAt { get; init; }
        public Version? LocalVersion { get; init; }
        public Version? RemoteVersion { get; init; }
        public string? DownloadUrl { get; init; }
        public string? AssetName { get; init; }
        /// <summary>Release body (markdown changelog) from GitHub.</summary>
        public string? Body { get; init; }
        /// <summary>URL to the GitHub release page.</summary>
        public string? HtmlUrl { get; init; }
        /// <summary>Expected SHA-256 hex digest of CloudRedirect.exe, if published.</summary>
        public string? ExpectedSha256 { get; init; }
    }

    /// <summary>
    /// Checks GitHub releases for a newer version. Returns null on any failure
    /// (network, parse, etc.) -- callers treat null as "no update / check failed".
    /// </summary>
    internal static async Task<CheckResult?> CheckAsync()
    {
        try
        {
            var json = await Http.GetStringAsync(ReleasesApiUrl);
            using var doc = JsonDocument.Parse(json);
            var releases = doc.RootElement;

            if (releases.GetArrayLength() == 0) return null;

            var localVersion = Assembly.GetExecutingAssembly().GetName().Version;
            if (localVersion == null) return null;

            // First non-prerelease, non-draft release with a parseable version tag.
            JsonElement root = default;
            string tagName = "";
            Version? remoteVersion = null;
            bool foundCandidate = false;
            foreach (var rel in releases.EnumerateArray())
            {
                if (rel.TryGetProperty("prerelease", out var prProp) &&
                    prProp.ValueKind == JsonValueKind.True)
                    continue;
                if (rel.TryGetProperty("draft", out var draftProp) &&
                    draftProp.ValueKind == JsonValueKind.True)
                    continue;
                var candidateTag = rel.GetProperty("tag_name").GetString() ?? "";
                if (IsPrereleaseTag(candidateTag)) continue;

                var candidateVerStr = candidateTag.TrimStart('v');
                if (!Version.TryParse(candidateVerStr, out var candidateVer)) continue;

                root = rel;
                tagName = candidateTag;
                remoteVersion = candidateVer;
                foundCandidate = true;
                break;
            }

            if (!foundCandidate || remoteVersion == null) return null;

            // Find the GUI exe asset and hash file (exact match to avoid grabbing the CLI exe)
            if (!root.TryGetProperty("assets", out var assets))
                return null;

            string? downloadUrl = null;
            string? assetName = null;
            string? sha256Url = null;
            foreach (var asset in assets.EnumerateArray())
            {
                var name = asset.GetProperty("name").GetString() ?? "";
                if (name.Equals("CloudRedirect.exe", StringComparison.OrdinalIgnoreCase))
                {
                    downloadUrl = asset.GetProperty("browser_download_url").GetString();
                    assetName = name;
                }
                else if (name.Equals("CloudRedirect.exe.sha256", StringComparison.OrdinalIgnoreCase))
                {
                    sha256Url = asset.GetProperty("browser_download_url").GetString();
                }
            }

            if (downloadUrl == null || sha256Url == null) return null;

            // Fail closed: require a valid published SHA-256 file so every downloaded
            // executable can be cryptographically verified before replacing the binary.
            string? expectedSha256 = null;
            try
            {
                var remoteHashFile = await Http.GetStringAsync(sha256Url);
                var parts = remoteHashFile.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
                if (parts.Length > 0 && parts[0].Length == 64 && IsHexString(parts[0]))
                {
                    expectedSha256 = parts[0];
                    var localExePath = Environment.ProcessPath;
                    if (!string.IsNullOrEmpty(localExePath) && File.Exists(localExePath))
                    {
                        var localHash = await Task.Run(() => ComputeFileSHA256(localExePath));
                        if (string.Equals(localHash, expectedSha256, StringComparison.OrdinalIgnoreCase))
                            return new CheckResult { UpdateAvailable = false };
                    }
                }
            }
            catch
            {
                return null;
            }

            if (string.IsNullOrEmpty(expectedSha256))
                return null;

            if (remoteVersion <= localVersion)
                return new CheckResult { UpdateAvailable = false };

            var body = root.TryGetProperty("body", out var bodyProp)
                ? bodyProp.GetString() ?? ""
                : "";
            var htmlUrl = root.TryGetProperty("html_url", out var htmlProp)
                ? htmlProp.GetString()
                : null;
            var releaseName = root.TryGetProperty("name", out var nameProp)
                ? nameProp.GetString()
                : null;
            DateTimeOffset? publishedAt = null;
            if (root.TryGetProperty("published_at", out var pubProp) &&
                pubProp.ValueKind == JsonValueKind.String &&
                DateTimeOffset.TryParse(pubProp.GetString(), out var parsedDate))
            {
                publishedAt = parsedDate;
            }

            return new CheckResult
            {
                UpdateAvailable = true,
                TagName = tagName,
                ReleaseName = releaseName,
                PublishedAt = publishedAt,
                LocalVersion = localVersion,
                RemoteVersion = remoteVersion,
                DownloadUrl = downloadUrl,
                AssetName = assetName,
                Body = body,
                HtmlUrl = htmlUrl,
                ExpectedSha256 = expectedSha256
            };
        }
        catch
        {
            return null;
        }
    }

    private static bool IsHexString(string s)
    {
        foreach (char c in s)
        {
            bool hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static string ComputeFileSHA256(string path)
    {
        using var sha = SHA256.Create();
        using var stream = File.OpenRead(path);
        var hash = sha.ComputeHash(stream);
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    // Hard caps on a downloaded update payload. Framework-dependent single-file is ~8 MB;
    // 50 MB leaves ample headroom while ensuring a hostile or corrupted response cannot
    // exhaust memory or disk before validation rejects it.
    private const long MinUpdateBytes = 1L * 1024 * 1024;
    private const long MaxUpdateBytes = 50L * 1024 * 1024;

    /// <summary>
    /// Downloads the update, validates it, swaps the running exe, and relaunches.
    /// Returns an error message on failure, or null on success (the process will exit).
    /// <paramref name="onProgress"/> receives values 0-100 for download progress, or -1 for non-download steps.
    /// When <paramref name="updateDllAfterRelaunch"/> is true, the relaunched executable is invoked
    /// with <c>--update-dll</c> so it deploys the newly bundled cloud_redirect.dll and restarts Steam.
    /// </summary>
    internal static async Task<string?> DownloadAndApplyAsync(
        string downloadUrl,
        Action<int, string>? onProgress = null,
        bool updateDllAfterRelaunch = false,
        string? expectedSha256 = null)
    {
        // Fail closed: never install an executable without a valid SHA-256 digest.
        if (string.IsNullOrWhiteSpace(expectedSha256) || expectedSha256.Trim().Length != 64 || !IsHexString(expectedSha256.Trim()))
            return S.Get("AppUpdate_ErrorSha256Mismatch");

        var currentExe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(currentExe))
            return S.Get("AppUpdate_ErrorExePath");

        // Stage next to the target executable so File.Move is an atomic same-volume rename.
        var targetDir = Path.GetDirectoryName(currentExe);
        var stagingDir = !string.IsNullOrEmpty(targetDir) && Directory.Exists(targetDir)
            ? targetDir
            : Path.GetTempPath();
        var tempPath = Path.Combine(stagingDir, $"CloudRedirect_{Guid.NewGuid():N}.tmp.exe");
        try
        {
            onProgress?.Invoke(0, S.Get("AppUpdate_Downloading"));

            using var response = await Http.GetAsync(downloadUrl, HttpCompletionOption.ResponseHeadersRead);
            response.EnsureSuccessStatusCode();

            var totalBytes = response.Content.Headers.ContentLength ?? -1;

            // Reject obviously bogus Content-Length up front so we never start writing
            // a 4 GB "update" to a temp file before discovering it.
            if (totalBytes > MaxUpdateBytes)
                return S.Format("AppUpdate_ErrorSuspiciousSize", totalBytes);

            // Stream to disk with a bounded buffer; cap running total even when the
            // server omitted or lied about Content-Length.
            using var stream = await response.Content.ReadAsStreamAsync();
            long bytesRead = 0;
            await using (var fs = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true))
            {
                var buffer = new byte[81920];
                int read;
                while ((read = await stream.ReadAsync(buffer)) > 0)
                {
                    bytesRead += read;
                    if (bytesRead > MaxUpdateBytes)
                        return S.Format("AppUpdate_ErrorSuspiciousSizeMax", MaxUpdateBytes);
                    await fs.WriteAsync(buffer.AsMemory(0, read));
                    if (totalBytes > 0)
                    {
                        var pct = (int)(bytesRead * 100 / totalBytes);
                        onProgress?.Invoke(pct, S.Format("AppUpdate_DownloadingPercent", pct));
                    }
                }
            }

            // Validate: size between 1 MB and 50 MB (framework-dependent single-file ~8 MB)
            if (bytesRead < MinUpdateBytes || bytesRead > MaxUpdateBytes)
                return S.Format("AppUpdate_ErrorSuspiciousSize", bytesRead);

            // Validate: MZ header (PE executable). Read just the first two bytes back
            // from the temp file rather than holding the whole payload in memory.
            byte[] mz = new byte[2];
            await using (var verify = new FileStream(tempPath, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                if (await verify.ReadAsync(mz.AsMemory(0, 2)) < 2 || mz[0] != (byte)'M' || mz[1] != (byte)'Z')
                    return S.Get("AppUpdate_ErrorInvalidExecutable");
            }

            // Mandatory SHA-256 verification on a background thread.
            onProgress?.Invoke(-1, S.Get("AppUpdate_VerifyingChecksum"));
            var actualHash = await Task.Run(() => ComputeFileSHA256(tempPath));
            if (!string.Equals(actualHash, expectedSha256.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch { }
                return S.Get("AppUpdate_ErrorSha256Mismatch");
            }

            onProgress?.Invoke(-1, S.Get("AppUpdate_Installing"));

            var backupPath = currentExe + ".old";

            // Swap: rename current -> .old, move downloaded -> current
            try
            {
                if (File.Exists(backupPath))
                    File.Delete(backupPath);
                File.Move(currentExe, backupPath);
                File.Move(tempPath, currentExe);
            }
            catch (Exception ex)
            {
                // Attempt rollback if the rename partially succeeded
                try
                {
                    if (!File.Exists(currentExe) && File.Exists(backupPath))
                        File.Move(backupPath, currentExe);
                }
                catch { }
                return S.Format("AppUpdate_ErrorReplaceExe", ex.Message);
            }

            // Relaunch
            onProgress?.Invoke(100, S.Get("AppUpdate_Relaunching"));
            var psi = new ProcessStartInfo(currentExe) { UseShellExecute = true };
            if (updateDllAfterRelaunch)
                psi.Arguments = "--update-dll";
            Process.Start(psi);
            Environment.Exit(0);

            return null; // unreachable, but satisfies compiler
        }
        catch (Exception ex)
        {
            return S.Format("AppUpdate_ErrorFailed", ex.Message);
        }
        finally
        {
            try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch { }
        }
    }
}
