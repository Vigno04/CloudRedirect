using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services;

public sealed record ActiveOpSnapshot(string Op, uint AppId, string Target, long ElapsedMs);
public sealed record TelemetryEventSnapshot(string Time, string Level, string Message);

public sealed record TelemetrySnapshot(
    bool Connected,
    int Pid,
    int Port,
    string Provider,
    long UptimeMs,
    int ActiveRequests,
    int ActiveDownloads,
    int ActiveUploads,
    ulong BytesDownloaded,
    ulong BytesUploaded,
    ulong CacheHits,
    ulong CloudFetches,
    ulong RateLimitHits,
    ulong RetriesExhausted,
    double DownloadBytesPerSec,
    double UploadBytesPerSec,
    List<ActiveOpSnapshot> ActiveOps,
    List<TelemetryEventSnapshot> Events);

public sealed class LiveTelemetryService
{
    /// <summary>Shared process-wide telemetry poller so MainWindow and ActivityPage share one speed baseline.</summary>
    public static LiveTelemetryService Shared { get; } = new();

    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromMilliseconds(1500) };

    public event Action<TelemetrySnapshot>? SnapshotUpdated;
    public TelemetrySnapshot? LastSnapshot { get; private set; }

    private ulong _prevBytesDown;
    private ulong _prevBytesUp;
    private long _prevSampleMs;
    private bool _hasPrev;
    private readonly SemaphoreSlim _pollGate = new(1, 1);

    public void ResetSpeedBaseline()
    {
        _hasPrev = false;
        _prevBytesDown = 0;
        _prevBytesUp = 0;
        _prevSampleMs = 0;
    }

    public async Task<TelemetrySnapshot> PollAsync(CancellationToken ct = default)
    {
        await _pollGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            var snap = await PollCoreAsync(ct).ConfigureAwait(false);
            LastSnapshot = snap;
            SnapshotUpdated?.Invoke(snap);
            return snap;
        }
        finally
        {
            _pollGate.Release();
        }
    }

    private async Task<TelemetrySnapshot> PollCoreAsync(CancellationToken ct)
    {
        var runtime = ReadRuntimeInfo();
        if (runtime == null)
        {
            ResetSpeedBaseline();
            return Disconnected();
        }

        try
        {
            using var resp = await Http.GetAsync($"http://127.0.0.1:{runtime.Value.Port}/telemetry", ct);
            if (!resp.IsSuccessStatusCode)
            {
                ResetSpeedBaseline();
                return Disconnected();
            }

            var json = await resp.Content.ReadAsStringAsync(ct);
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;

            string provider = root.TryGetProperty("provider", out var p) ? p.GetString() ?? "Unknown" : "Unknown";
            long uptimeMs = GetLong(root, "uptime_ms");
            int activeReq = (int)GetLong(root, "active_requests");
            int activeDl = (int)GetLong(root, "active_downloads");
            int activeUl = (int)GetLong(root, "active_uploads");
            ulong bytesDown = GetULong(root, "bytes_downloaded");
            ulong bytesUp = GetULong(root, "bytes_uploaded");
            ulong cacheHits = GetULong(root, "cache_hits");
            ulong cloudFetches = GetULong(root, "cloud_fetches");
            ulong rateLimits = GetULong(root, "rate_limit_hits");
            ulong retriesExhausted = GetULong(root, "retries_exhausted");

            var ops = new List<ActiveOpSnapshot>();
            if (root.TryGetProperty("active_ops", out var opsEl) && opsEl.ValueKind == JsonValueKind.Array)
            {
                foreach (var o in opsEl.EnumerateArray())
                {
                    ops.Add(new ActiveOpSnapshot(
                        o.TryGetProperty("op", out var op) ? op.GetString() ?? "" : "",
                        (uint)GetLong(o, "app_id"),
                        o.TryGetProperty("target", out var tgt) ? tgt.GetString() ?? "" : "",
                        GetLong(o, "elapsed_ms")));
                }
            }

            var events = new List<TelemetryEventSnapshot>();
            if (root.TryGetProperty("events", out var evEl) && evEl.ValueKind == JsonValueKind.Array)
            {
                foreach (var e in evEl.EnumerateArray())
                {
                    events.Add(new TelemetryEventSnapshot(
                        e.TryGetProperty("time", out var t) ? t.GetString() ?? "" : "",
                        e.TryGetProperty("level", out var lv) ? lv.GetString() ?? "info" : "info",
                        e.TryGetProperty("message", out var msg) ? msg.GetString() ?? "" : ""));
                }
            }

            long nowMs = Environment.TickCount64;
            double downBps = 0;
            double upBps = 0;
            if (_hasPrev && nowMs > _prevSampleMs)
            {
                double dtSec = (nowMs - _prevSampleMs) / 1000.0;
                if (bytesDown >= _prevBytesDown) downBps = (bytesDown - _prevBytesDown) / dtSec;
                if (bytesUp >= _prevBytesUp) upBps = (bytesUp - _prevBytesUp) / dtSec;
            }
            _prevBytesDown = bytesDown;
            _prevBytesUp = bytesUp;
            _prevSampleMs = nowMs;
            _hasPrev = true;

            return new TelemetrySnapshot(
                Connected: true,
                Pid: runtime.Value.Pid,
                Port: runtime.Value.Port,
                Provider: provider,
                UptimeMs: uptimeMs,
                ActiveRequests: activeReq,
                ActiveDownloads: activeDl,
                ActiveUploads: activeUl,
                BytesDownloaded: bytesDown,
                BytesUploaded: bytesUp,
                CacheHits: cacheHits,
                CloudFetches: cloudFetches,
                RateLimitHits: rateLimits,
                RetriesExhausted: retriesExhausted,
                DownloadBytesPerSec: downBps,
                UploadBytesPerSec: upBps,
                ActiveOps: ops,
                Events: events);
        }
        catch
        {
            ResetSpeedBaseline();
            return Disconnected();
        }
    }

    private static (int Pid, int Port)? ReadRuntimeInfo()
    {
        try
        {
            string path = Path.Combine(SteamDetector.GetConfigDir(), "runtime.json");
            if (!File.Exists(path)) return null;
            using var doc = JsonDocument.Parse(File.ReadAllText(path));
            int pid = (int)GetLong(doc.RootElement, "pid");
            int port = (int)GetLong(doc.RootElement, "port");
            if (port <= 0 || port > 65535) return null;
            if (pid > 0)
            {
                try { using var proc = Process.GetProcessById(pid); }
                catch { return null; }
            }
            return (pid, port);
        }
        catch
        {
            return null;
        }
    }

    private static long GetLong(JsonElement el, string name)
    {
        if (!el.TryGetProperty(name, out var prop)) return 0;
        if (prop.ValueKind == JsonValueKind.Number)
            return (long)prop.GetDouble();
        return 0;
    }

    private static ulong GetULong(JsonElement el, string name)
    {
        if (!el.TryGetProperty(name, out var prop)) return 0;
        if (prop.ValueKind == JsonValueKind.Number)
        {
            double d = prop.GetDouble();
            return d > 0 ? (ulong)d : 0;
        }
        return 0;
    }

    private static TelemetrySnapshot Disconnected() => new(
        Connected: false, Pid: 0, Port: 0, Provider: "—", UptimeMs: 0,
        ActiveRequests: 0, ActiveDownloads: 0, ActiveUploads: 0,
        BytesDownloaded: 0, BytesUploaded: 0, CacheHits: 0, CloudFetches: 0,
        RateLimitHits: 0, RetriesExhausted: 0,
        DownloadBytesPerSec: 0, UploadBytesPerSec: 0,
        ActiveOps: new List<ActiveOpSnapshot>(),
        Events: new List<TelemetryEventSnapshot>());

    public static string FormatBytes(double bytes)
    {
        if (bytes < 1024) return $"{bytes:0} B";
        if (bytes < 1024 * 1024) return $"{bytes / 1024.0:0.0} KB";
        if (bytes < 1024.0 * 1024.0 * 1024.0) return $"{bytes / (1024.0 * 1024.0):0.00} MB";
        return $"{bytes / (1024.0 * 1024.0 * 1024.0):0.00} GB";
    }
}
