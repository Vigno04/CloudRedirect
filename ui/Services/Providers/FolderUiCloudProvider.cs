using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services.Providers;

/// <summary>
/// Folder / network-drive provider. Operations run off the UI thread via Task.Run
/// against <c>{syncPath}/{accountId}/{appId}/...</c> with canonical path containment checks.
/// </summary>
internal sealed class FolderUiCloudProvider : IUiCloudProvider
{
    private readonly Action<string>? _log;
    private readonly string _syncPath;

    public FolderUiCloudProvider(Action<string>? log, string syncPath)
    {
        _log = log;
        _syncPath = syncPath;
    }

    private static bool TryResolveContained(string baseDir, out string fullPath, params string[] segments)
    {
        fullPath = "";
        try
        {
            var baseFull = Path.GetFullPath(baseDir);
            if (!baseFull.EndsWith(Path.DirectorySeparatorChar) &&
                !baseFull.EndsWith(Path.AltDirectorySeparatorChar))
            {
                baseFull += Path.DirectorySeparatorChar;
            }

            foreach (var seg in segments)
            {
                if (string.IsNullOrWhiteSpace(seg) || seg == "." || seg == ".." ||
                    seg.Contains('/') || seg.Contains('\\') || seg.Contains(':'))
                    return false;
            }

            var combined = baseDir;
            foreach (var seg in segments)
                combined = Path.Combine(combined, seg);

            var resolved = Path.GetFullPath(combined);
            if (!resolved.StartsWith(baseFull, StringComparison.OrdinalIgnoreCase))
                return false;

            fullPath = resolved;
            return true;
        }
        catch
        {
            return false;
        }
    }

    public Task<CloudProviderClient.DeleteResult> DeleteAppDataAsync(
        string accountId, string appId, CancellationToken cancel)
    {
        return Task.Run(() =>
        {
            cancel.ThrowIfCancellationRequested();
            if (!TryResolveContained(_syncPath, out var folderPath, accountId, appId))
                return new CloudProviderClient.DeleteResult(false, 0, "Invalid account/app path rejected.");

            if (!Directory.Exists(folderPath))
            {
                _log?.Invoke($"No folder provider data found at '{folderPath}'.");
                return new CloudProviderClient.DeleteResult(true, 0, null);
            }

            var files = Directory.GetFiles(folderPath, "*", SearchOption.AllDirectories);
            int count = files.Length;

            _log?.Invoke($"Deleting {count} files from folder provider...");
            Directory.Delete(folderPath, true);
            _log?.Invoke($"Deleted {count} files from folder provider.");

            return new CloudProviderClient.DeleteResult(true, count, null);
        }, cancel);
    }

    public Task<CloudProviderClient.ListBlobsResult> ListAppBlobsAsync(
        string accountId, string appId, CancellationToken cancel)
    {
        return Task.Run(() =>
        {
            cancel.ThrowIfCancellationRequested();
            if (!TryResolveContained(_syncPath, out var blobsDir, accountId, appId, "blobs"))
                return new CloudProviderClient.ListBlobsResult(Array.Empty<string>(), false, "Invalid account/app path rejected.");

            if (!Directory.Exists(blobsDir))
                return new CloudProviderClient.ListBlobsResult(Array.Empty<string>(), true, null);

            var files = Directory.GetFiles(blobsDir, "*", SearchOption.TopDirectoryOnly);
            var names = new List<string>(files.Length);
            foreach (var f in files)
            {
                var n = Path.GetFileName(f);
                if (!string.IsNullOrEmpty(n)) names.Add(n);
            }
            return new CloudProviderClient.ListBlobsResult(names, true, null);
        }, cancel);
    }

    public Task<CloudProviderClient.DeleteBlobsResult> DeleteAppBlobsAsync(
        string accountId, string appId,
        IReadOnlyCollection<string> blobFilenames, CancellationToken cancel)
    {
        return Task.Run(() =>
        {
            cancel.ThrowIfCancellationRequested();
            if (!TryResolveContained(_syncPath, out var blobsDir, accountId, appId, "blobs"))
            {
                return new CloudProviderClient.DeleteBlobsResult(
                    0, blobFilenames.Count, blobFilenames.ToList(),
                    "Invalid account/app path rejected.");
            }

            if (!Directory.Exists(blobsDir))
            {
                return new CloudProviderClient.DeleteBlobsResult(
                    0, blobFilenames.Count, blobFilenames.ToList(),
                    $"Blobs directory not found: {blobsDir}. Sync target may be offline or misconfigured.");
            }

            var blobsDirFull = Path.GetFullPath(blobsDir);
            if (!blobsDirFull.EndsWith(Path.DirectorySeparatorChar) &&
                !blobsDirFull.EndsWith(Path.AltDirectorySeparatorChar))
            {
                blobsDirFull += Path.DirectorySeparatorChar;
            }
            int deleted = 0, failed = 0;
            var failedNames = new List<string>();

            foreach (var filename in blobFilenames)
            {
                cancel.ThrowIfCancellationRequested();
                string path;
                try
                {
                    path = Path.GetFullPath(Path.Combine(blobsDir, filename));
                }
                catch
                {
                    failed++; failedNames.Add(filename); continue;
                }
                if (!path.StartsWith(blobsDirFull, StringComparison.OrdinalIgnoreCase))
                {
                    failed++; failedNames.Add(filename); continue;
                }

                try
                {
                    if (File.Exists(path)) File.Delete(path);
                    deleted++;
                }
                catch
                {
                    failed++; failedNames.Add(filename);
                }
            }

            string? err = failed > 0 ? $"{failed} of {blobFilenames.Count} file(s) could not be deleted." : null;
            return new CloudProviderClient.DeleteBlobsResult(deleted, failed, failedNames, err);
        }, cancel);
    }
}
