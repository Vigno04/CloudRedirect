using System;
using System.Collections.Generic;
using System.IO;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace CloudRedirect.Services;

/// <summary>
/// Protects the deployed cloud_redirect.dll from being overwritten, deleted, or
/// renamed (e.g. to cloud_redirect.dll.old) by external tools such as LuaTools.
/// Uses an NTFS Deny Write+Delete ACL for Everyone while keeping ReadAndExecute
/// allowed so Steam can still load the DLL. CloudRedirect removes the ACL before
/// its own deploy/uninstall operations and re-applies it afterward.
/// </summary>
internal static class DllProtectionService
{
    private const string SettingKey = "protect_dll_overwrite";
    private const FileSystemRights BlockedRights = FileSystemRights.Write | FileSystemRights.Delete;

    private static string SettingsPath =>
        Path.Combine(SteamDetector.GetConfigDir(), "settings.json");

    /// <summary>
    /// Returns true if DLL overwrite protection is enabled (defaults to true).
    /// </summary>
    public static bool IsEnabled()
    {
        try
        {
            if (!File.Exists(SettingsPath))
                return true;

            using var doc = JsonDocument.Parse(File.ReadAllText(SettingsPath));
            if (doc.RootElement.TryGetProperty(SettingKey, out var prop) &&
                (prop.ValueKind == JsonValueKind.True || prop.ValueKind == JsonValueKind.False))
            {
                return prop.GetBoolean();
            }
        }
        catch { }

        return true;
    }

    /// <summary>
    /// Persists the DLL overwrite protection preference in settings.json.
    /// </summary>
    public static void SetEnabled(bool enabled)
    {
        try
        {
            Directory.CreateDirectory(SteamDetector.GetConfigDir());
            JsonObject root;
            if (File.Exists(SettingsPath))
            {
                try
                {
                    root = JsonNode.Parse(File.ReadAllText(SettingsPath))?.AsObject() ?? new JsonObject();
                }
                catch
                {
                    root = new JsonObject();
                }
            }
            else
            {
                root = new JsonObject();
            }

            root[SettingKey] = enabled;
            var json = root.ToJsonString(new JsonSerializerOptions { WriteIndented = true });
            FileUtils.AtomicWriteAllText(SettingsPath, json);
        }
        catch { }
    }

    /// <summary>
    /// Applies or removes protection on <paramref name="dllPath"/> based on the current setting.
    /// </summary>
    public static void SyncProtection(string dllPath)
    {
        if (IsEnabled())
            ApplyProtection(dllPath);
        else
            RemoveProtection(dllPath);
    }

    /// <summary>
    /// Locks <paramref name="dllPath"/> against writes, deletes, and renames by external processes.
    /// </summary>
    public static void ApplyProtection(string dllPath)
    {
        try
        {
            if (!File.Exists(dllPath))
                return;

            var fi = new FileInfo(dllPath);
            var security = fi.GetAccessControl();
            var everyone = new SecurityIdentifier(WellKnownSidType.WorldSid, null);
            var denyRule = new FileSystemAccessRule(everyone, BlockedRights, AccessControlType.Deny);
            security.AddAccessRule(denyRule);
            fi.SetAccessControl(security);

            var attrs = File.GetAttributes(dllPath);
            if ((attrs & FileAttributes.ReadOnly) == 0)
                File.SetAttributes(dllPath, attrs | FileAttributes.ReadOnly);
        }
        catch
        {
            // Best-effort (e.g. non-NTFS volume or restricted permissions)
        }
    }

    /// <summary>
    /// Removes the overwrite/delete/rename lock from <paramref name="dllPath"/> so
    /// CloudRedirect (or the user) can update or remove the file.
    /// </summary>
    public static void RemoveProtection(string dllPath)
    {
        try
        {
            if (!File.Exists(dllPath))
                return;

            var fi = new FileInfo(dllPath);
            var security = fi.GetAccessControl();
            var everyone = new SecurityIdentifier(WellKnownSidType.WorldSid, null);
            var denyRule = new FileSystemAccessRule(everyone, BlockedRights, AccessControlType.Deny);
            security.RemoveAccessRule(denyRule);
            fi.SetAccessControl(security);

            var attrs = File.GetAttributes(dllPath);
            if ((attrs & FileAttributes.ReadOnly) != 0)
                File.SetAttributes(dllPath, attrs & ~FileAttributes.ReadOnly);
        }
        catch
        {
            // Best-effort
        }
    }
}
