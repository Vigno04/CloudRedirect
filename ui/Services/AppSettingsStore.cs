using System;
using System.IO;
using System.Text;
using System.Text.Json;

namespace CloudRedirect.Services;

/// <summary>
/// Thread-safe, atomic read-modify-write store for %AppData%/CloudRedirect/settings.json.
/// Unifies writes previously duplicated across SettingsPage, ModeService, and DllProtectionService.
/// </summary>
internal static class AppSettingsStore
{
    private static readonly object _lock = new();

    public static string SettingsPath =>
        Path.Combine(SteamDetector.GetConfigDir(), "settings.json");

    public static string? GetString(string key)
    {
        lock (_lock)
        {
            var root = ReadObjectLocked();
            if (root.ValueKind == JsonValueKind.Object &&
                root.TryGetProperty(key, out var prop) &&
                prop.ValueKind == JsonValueKind.String)
            {
                return prop.GetString();
            }
            return null;
        }
    }

    public static bool? GetBool(string key)
    {
        lock (_lock)
        {
            var root = ReadObjectLocked();
            if (root.ValueKind == JsonValueKind.Object &&
                root.TryGetProperty(key, out var prop) &&
                (prop.ValueKind == JsonValueKind.True || prop.ValueKind == JsonValueKind.False))
            {
                return prop.GetBoolean();
            }
            return null;
        }
    }

    public static byte[]? SnapshotBytes()
    {
        lock (_lock)
        {
            try
            {
                return File.Exists(SettingsPath) ? File.ReadAllBytes(SettingsPath) : null;
            }
            catch
            {
                return null;
            }
        }
    }

    public static void RestoreBytes(byte[]? backup)
    {
        lock (_lock)
        {
            try
            {
                if (backup != null)
                    FileUtils.AtomicWriteAllBytes(SettingsPath, backup);
                else if (File.Exists(SettingsPath))
                    File.Delete(SettingsPath);
            }
            catch { }
        }
    }

    public static void SetString(string key, string value)
    {
        Update(key, w => w.WriteString(key, value));
    }

    public static void SetBool(string key, bool value)
    {
        Update(key, w => w.WriteBoolean(key, value));
    }

    private static void Update(string replaceKey, Action<Utf8JsonWriter> writeKey)
    {
        lock (_lock)
        {
            var path = SettingsPath;
            var dir = Path.GetDirectoryName(path)!;
            if (!Directory.Exists(dir))
                Directory.CreateDirectory(dir);

            var existing = ReadObjectLocked();

            using var ms = new MemoryStream();
            using (var writer = new Utf8JsonWriter(ms, new JsonWriterOptions { Indented = true }))
            {
                writer.WriteStartObject();
                writeKey(writer);

                if (existing.ValueKind == JsonValueKind.Object)
                {
                    foreach (var prop in existing.EnumerateObject())
                    {
                        if (prop.Name == replaceKey) continue;
                        prop.WriteTo(writer);
                    }
                }

                writer.WriteEndObject();
            }

            FileUtils.AtomicWriteAllText(path, Encoding.UTF8.GetString(ms.ToArray()));
        }
    }

    private static JsonElement ReadObjectLocked()
    {
        if (!File.Exists(SettingsPath)) return default;
        try
        {
            var json = File.ReadAllText(SettingsPath);
            using var doc = JsonDocument.Parse(json);
            return doc.RootElement.Clone();
        }
        catch
        {
            return default;
        }
    }
}
