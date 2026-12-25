using System;
using System.Collections.Concurrent;
using System.IO;
using System.Reflection;
using System.Security.Cryptography;

namespace CloudRedirect.Services;

/// <summary>
/// Thread-safe extractor for paired embedded native binaries (executable + companion DLL).
/// Hashes ALL bundled streams together so updating either binary invalidates the cache dir.
/// </summary>
internal static class EmbeddedBinaryBundle
{
    private static readonly object _extractLock = new();
    private static readonly ConcurrentDictionary<string, string> _cache = new();

    public static string? EnsureExtracted(
        string cacheKeyPrefix,
        string exeResourceName,
        string exeFileName,
        string dllResourceName,
        string dllFileName)
    {
        string cacheKey = $"{cacheKeyPrefix}:{exeResourceName}:{dllResourceName}";
        if (_cache.TryGetValue(cacheKey, out var cachedExe) &&
            File.Exists(cachedExe) &&
            File.Exists(Path.Combine(Path.GetDirectoryName(cachedExe)!, dllFileName)))
        {
            return cachedExe;
        }

        lock (_extractLock)
        {
            if (_cache.TryGetValue(cacheKey, out cachedExe) &&
                File.Exists(cachedExe) &&
                File.Exists(Path.Combine(Path.GetDirectoryName(cachedExe)!, dllFileName)))
            {
                return cachedExe;
            }

            var assembly = Assembly.GetExecutingAssembly();
            using var exeStream = assembly.GetManifestResourceStream(exeResourceName);
            using var dllStream = assembly.GetManifestResourceStream(dllResourceName);
            if (exeStream == null || dllStream == null)
                return null;

            string hash = ComputeCombinedHash(exeStream, dllStream);
            string folderName = string.IsNullOrEmpty(cacheKeyPrefix) ? hash : $"{cacheKeyPrefix}_{hash}";
            string baseDir = Path.Combine(Path.GetTempPath(), "CloudRedirect", folderName);
            Directory.CreateDirectory(baseDir);

            string exePath = Path.Combine(baseDir, exeFileName);
            string dllPath = Path.Combine(baseDir, dllFileName);

            ExtractIfMissing(exeStream, exePath);
            ExtractIfMissing(dllStream, dllPath);

            _cache[cacheKey] = exePath;
            return exePath;
        }
    }

    private static void ExtractIfMissing(Stream stream, string destPath)
    {
        if (File.Exists(destPath)) return;
        stream.Position = 0;
        using var ms = new MemoryStream(checked((int)stream.Length));
        stream.CopyTo(ms);
        FileUtils.AtomicWriteAllBytes(destPath, ms.ToArray());
    }

    private static string ComputeCombinedHash(params Stream[] streams)
    {
        using var sha = SHA256.Create();
        var buf = new byte[65536];
        foreach (var stream in streams)
        {
            stream.Position = 0;
            int n;
            while ((n = stream.Read(buf, 0, buf.Length)) > 0)
                sha.TransformBlock(buf, 0, n, null, 0);
        }
        sha.TransformFinalBlock(Array.Empty<byte>(), 0, 0);
        return Convert.ToHexString(sha.Hash!).Substring(0, 16);
    }
}
