using System;
using System.IO;
using System.Text;
using System.Text.Json;

namespace CloudRedirect.Services;

// Persists app mode to settings.json + DLL pin config.
public static class ModeService
{
    public static void PersistMode(string mode, bool cloudRedirectEnabled)
    {
        byte[]? settingsBackup = AppSettingsStore.SnapshotBytes();

        AppSettingsStore.SetString("mode", mode);
        try
        {
            SetDllCloudRedirect(cloudRedirectEnabled);
        }
        catch
        {
            AppSettingsStore.RestoreBytes(settingsBackup);
            throw;
        }
    }

    // One-time consent gate; not shown again on later mode switches.
    public static bool HasAcceptedDisclaimer()
    {
        return AppSettingsStore.GetBool("disclaimer_accepted") == true;
    }

    public static void MarkDisclaimerAccepted()
    {
        AppSettingsStore.SetBool("disclaimer_accepted", true);
    }

    // Writes client_type to settings.json, preserving other keys.
    public static void SaveClientType(string clientType)
    {
        AppSettingsStore.SetString("client_type", clientType);
    }

    private static void SetDllCloudRedirect(bool enabled)
    {
        var path = SteamDetector.GetPinConfigPath();
        if (path == null) return;

        JsonElement existing = ReadObjectOrDefault(path, skipComments: true);

        using var ms = new MemoryStream();
        using (var writer = new Utf8JsonWriter(ms, new JsonWriterOptions { Indented = true }))
        {
            writer.WriteStartObject();
            writer.WriteBoolean("cloud_redirect", enabled);
            CopyExcept(existing, "cloud_redirect", writer);
            writer.WriteEndObject();
        }

        var dir = Path.GetDirectoryName(path)!;
        if (!Directory.Exists(dir))
            Directory.CreateDirectory(dir);

        FileUtils.AtomicWriteAllText(path, Encoding.UTF8.GetString(ms.ToArray()));
    }

    private static JsonElement ReadObjectOrDefault(string path, bool skipComments)
    {
        if (!File.Exists(path)) return default;
        try
        {
            var json = File.ReadAllText(path);
            var opts = skipComments
                ? new JsonDocumentOptions { CommentHandling = JsonCommentHandling.Skip }
                : default;
            using var doc = JsonDocument.Parse(json, opts);
            return doc.RootElement.Clone();
        }
        catch { return default; }
    }

    private static void CopyExcept(JsonElement obj, string skipKey, Utf8JsonWriter writer)
    {
        if (obj.ValueKind != JsonValueKind.Object) return;
        foreach (var prop in obj.EnumerateObject())
        {
            if (prop.Name == skipKey) continue;
            prop.WriteTo(writer);
        }
    }
}
