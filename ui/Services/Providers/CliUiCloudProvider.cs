using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services.Providers;

/// <summary>Delegates to cloud_redirect_cli.exe for remote cloud providers.</summary>
internal sealed class CliUiCloudProvider : IUiCloudProvider
{
    private const int MaxDeleteBatchSize = 50;
    private readonly string _provider;
    private readonly Action<string>? _log;

    public CliUiCloudProvider(string provider, Action<string>? log)
    {
        _provider = provider;
        _log = log;
    }

    public async Task<CloudProviderClient.DeleteResult> DeleteAppDataAsync(
        string accountId, string appId, CancellationToken cancel)
    {
        var result = await RunCliAsync(new[] { "delete-remote-app", _provider, accountId, appId }, cancel);

        if (result.ExitCode != 0)
        {
            var error = TryGetError(result.Output) ?? $"CLI exited with code {result.ExitCode}";
            return new CloudProviderClient.DeleteResult(false, 0, error);
        }

        try
        {
            using var doc = JsonDocument.Parse(result.Output);
            var root = doc.RootElement;

            bool success = root.TryGetProperty("success", out var successProp) && successProp.GetBoolean();
            int deleted = root.TryGetProperty("deleted", out var deletedProp) ? deletedProp.GetInt32() : 0;
            string? error = root.TryGetProperty("error", out var errorProp) ? errorProp.GetString() : null;

            return new CloudProviderClient.DeleteResult(success, deleted, error);
        }
        catch (JsonException ex)
        {
            return new CloudProviderClient.DeleteResult(false, 0, $"Invalid CLI response: {ex.Message}");
        }
    }

    public async Task<CloudProviderClient.ListBlobsResult> ListAppBlobsAsync(
        string accountId, string appId, CancellationToken cancel)
    {
        var result = await RunCliAsync(new[] { "list-blobs", _provider, accountId, appId }, cancel);

        if (result.ExitCode != 0)
        {
            var error = TryGetError(result.Output) ?? $"CLI exited with code {result.ExitCode}";
            return new CloudProviderClient.ListBlobsResult(Array.Empty<string>(), false, error);
        }

        try
        {
            using var doc = JsonDocument.Parse(result.Output);
            var root = doc.RootElement;

            bool complete = root.TryGetProperty("complete", out var completeProp) && completeProp.GetBoolean();
            string? error = root.TryGetProperty("error", out var errorProp) ? errorProp.GetString() : null;

            var blobs = new List<string>();
            if (root.TryGetProperty("blobs", out var blobsArray) && blobsArray.ValueKind == JsonValueKind.Array)
            {
                foreach (var item in blobsArray.EnumerateArray())
                {
                    if (item.ValueKind == JsonValueKind.String)
                        blobs.Add(item.GetString()!);
                }
            }

            return new CloudProviderClient.ListBlobsResult(blobs, complete, error);
        }
        catch (JsonException ex)
        {
            return new CloudProviderClient.ListBlobsResult(Array.Empty<string>(), false, $"Invalid CLI response: {ex.Message}");
        }
    }

    public async Task<CloudProviderClient.DeleteBlobsResult> DeleteAppBlobsAsync(
        string accountId, string appId,
        IReadOnlyCollection<string> blobFilenames, CancellationToken cancel)
    {
        if (blobFilenames.Count == 0)
            return new CloudProviderClient.DeleteBlobsResult(0, 0, Array.Empty<string>(), null);

        int totalDeleted = 0;
        int totalFailed = 0;
        var allFailedNames = new List<string>();
        string? lastError = null;

        // Chunk deletes so Windows CreateProcess command-line length never overflows (~32 KB limit).
        foreach (var batch in blobFilenames.Chunk(MaxDeleteBatchSize))
        {
            var args = new List<string>(batch.Length + 4) { "delete-blobs", _provider, accountId, appId };
            args.AddRange(batch);

            var result = await RunCliAsync(args, cancel);
            if (result.ExitCode != 0)
            {
                lastError = TryGetError(result.Output) ?? $"CLI exited with code {result.ExitCode}";
                totalFailed += batch.Length;
                allFailedNames.AddRange(batch);
                continue;
            }

            try
            {
                using var doc = JsonDocument.Parse(result.Output);
                var root = doc.RootElement;

                totalDeleted += root.TryGetProperty("deleted", out var deletedProp) ? deletedProp.GetInt32() : 0;
                totalFailed += root.TryGetProperty("failed", out var failedProp) ? failedProp.GetInt32() : 0;
                if (root.TryGetProperty("error", out var errorProp) && !string.IsNullOrEmpty(errorProp.GetString()))
                    lastError = errorProp.GetString();

                if (root.TryGetProperty("failed_names", out var failedArray) && failedArray.ValueKind == JsonValueKind.Array)
                {
                    foreach (var item in failedArray.EnumerateArray())
                    {
                        if (item.ValueKind == JsonValueKind.String)
                            allFailedNames.Add(item.GetString()!);
                    }
                }
            }
            catch (JsonException ex)
            {
                lastError = $"Invalid CLI response: {ex.Message}";
                totalFailed += batch.Length;
                allFailedNames.AddRange(batch);
            }
        }

        return new CloudProviderClient.DeleteBlobsResult(totalDeleted, totalFailed, allFailedNames, lastError);
    }

    private async Task<(int ExitCode, string Output)> RunCliAsync(IReadOnlyList<string> args, CancellationToken cancel)
    {
        try
        {
            _log?.Invoke($"[CliProvider] Running: {string.Join(" ", args)}");
            var run = await CliProcessRunner.RunAsync(args, cancel).ConfigureAwait(false);

            if (!string.IsNullOrEmpty(run.Stderr))
                _log?.Invoke($"[CliProvider] stderr: {run.Stderr}");

            _log?.Invoke($"[CliProvider] Exit code: {run.ExitCode}, Output: {run.Stdout.Trim()}");

            if (run.ExitCode < 0 && string.IsNullOrWhiteSpace(run.Stdout))
                return (run.ExitCode, JsonSerializer.Serialize(new { error = run.Stderr }));

            return (run.ExitCode, run.Stdout);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            _log?.Invoke($"[CliProvider] Process error: {ex.Message}");
            return (-1, JsonSerializer.Serialize(new { error = ex.Message }));
        }
    }

    private static string? TryGetError(string json)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.TryGetProperty("error", out var errorProp))
                return errorProp.GetString();
        }
        catch { }
        return null;
    }
}
