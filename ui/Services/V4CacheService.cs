using System;
using System.Collections.Generic;
using System.IO;
using System.Text.Json;

namespace CloudRedirect.Services;

public sealed class V4CachedGame
{
    public string System { get; set; } = "";
    public string Profile { get; set; } = "";
    public string GameId { get; set; } = "";
    public string Title { get; set; } = "";
    public ulong Cn { get; set; }
    public int FileCount { get; set; }
    public string DeviceName { get; set; } = "";
    public long LastSyncedAt { get; set; }
}

public sealed class V4OverviewCache
{
    public string Provider { get; set; } = "";
    public string FormatKind { get; set; } = "";
    public string V3AccountId { get; set; } = "";
    public long TotalMinutes { get; set; }
    public long PcMinutes { get; set; }
    public long AndroidMinutes { get; set; }
    public bool HasStats { get; set; }
    public DateTime UpdatedUtc { get; set; }
    public List<V4CachedGame> Games { get; set; } = new();
    public Dictionary<string, int> ActivityDayCounts { get; set; } = new();
}

/// <summary>
/// Lightweight disk + memory cache for Cloud v4 overview metadata (format, games catalog,
/// playtime summary) so V4CloudPage and AppsPage load instantly without blocking on CLI/cloud calls.
/// </summary>
public static class V4CacheService
{
    private static readonly string CachePath = Path.Combine(
        SteamDetector.GetConfigDir(), "v4_cache.json");

    private static V4OverviewCache? _mem;

    public static V4OverviewCache? Load(string provider)
    {
        if (_mem != null && string.Equals(_mem.Provider, provider, StringComparison.OrdinalIgnoreCase))
            return _mem;

        try
        {
            if (!File.Exists(CachePath)) return null;
            var cached = JsonSerializer.Deserialize<V4OverviewCache>(File.ReadAllText(CachePath));
            if (cached != null && string.Equals(cached.Provider, provider, StringComparison.OrdinalIgnoreCase))
            {
                _mem = cached;
                return cached;
            }
        }
        catch { }
        return null;
    }

    public static void Save(V4OverviewCache cache)
    {
        cache.UpdatedUtc = DateTime.UtcNow;
        _mem = cache;
        try
        {
            Directory.CreateDirectory(SteamDetector.GetConfigDir());
            var json = JsonSerializer.Serialize(cache, new JsonSerializerOptions { WriteIndented = true });
            FileUtils.AtomicWriteAllText(CachePath, json);
        }
        catch { }
    }

    public static void Invalidate()
    {
        _mem = null;
        try
        {
            if (File.Exists(CachePath)) File.Delete(CachePath);
        }
        catch { }
    }
}
