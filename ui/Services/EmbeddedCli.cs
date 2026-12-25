namespace CloudRedirect.Services;

internal static class EmbeddedCli
{
    public static string? EnsureExtracted() =>
        EmbeddedBinaryBundle.EnsureExtracted(
            cacheKeyPrefix: "",
            exeResourceName: "cloud_redirect_cli.exe",
            exeFileName: "cloud_redirect_cli.exe",
            dllResourceName: "cloud_redirect.dll",
            dllFileName: "cloud_redirect.dll");
}
