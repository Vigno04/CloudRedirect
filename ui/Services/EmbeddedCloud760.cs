namespace CloudRedirect.Services;

internal static class EmbeddedCloud760
{
    public static string? EnsureExtracted() =>
        EmbeddedBinaryBundle.EnsureExtracted(
            cacheKeyPrefix: "cloud760",
            exeResourceName: "cloud760_tool.exe",
            exeFileName: "cloud760_tool.exe",
            dllResourceName: "steam_api.dll",
            dllFileName: "steam_api.dll");
}
