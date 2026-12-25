using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services;

/// <summary>
/// Safe subprocess runner for cloud_redirect_cli.exe:
/// - Always uses ProcessStartInfo.ArgumentList (no shell/quote injection).
/// - Drains stdout and stderr concurrently to prevent pipe-buffer deadlocks.
/// - Kills the entire process tree on cancellation.
/// </summary>
internal static class CliProcessRunner
{
    public sealed record CliRunResult(int ExitCode, string Stdout, string Stderr);

    public static async Task<CliRunResult> RunAsync(
        IEnumerable<string> arguments,
        CancellationToken cancel = default)
    {
        string? cliPath = EmbeddedCli.EnsureExtracted();
        if (string.IsNullOrEmpty(cliPath) || !File.Exists(cliPath))
            return new CliRunResult(-1, "", "Embedded CLI executable not available");

        var psi = new ProcessStartInfo
        {
            FileName = cliPath,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true,
        };
        foreach (var arg in arguments)
            psi.ArgumentList.Add(arg);

        using var process = new Process { StartInfo = psi };
        process.Start();

        using var cancelReg = cancel.Register(() =>
        {
            try { process.Kill(entireProcessTree: true); } catch { }
        });

        try
        {
            var stdoutTask = process.StandardOutput.ReadToEndAsync(cancel);
            var stderrTask = process.StandardError.ReadToEndAsync(cancel);

            await Task.WhenAll(stdoutTask, stderrTask, process.WaitForExitAsync(cancel)).ConfigureAwait(false);
            return new CliRunResult(process.ExitCode, stdoutTask.Result, stderrTask.Result);
        }
        catch (OperationCanceledException)
        {
            try { process.Kill(entireProcessTree: true); } catch { }
            throw;
        }
    }

    public static async Task<(int ExitCode, string Stderr)> RunStreamingStdoutAsync(
        IEnumerable<string> arguments,
        Action<string> onStdoutLine,
        CancellationToken cancel = default)
    {
        string? cliPath = EmbeddedCli.EnsureExtracted();
        if (string.IsNullOrEmpty(cliPath) || !File.Exists(cliPath))
            return (-1, "Embedded CLI executable not available");

        var psi = new ProcessStartInfo
        {
            FileName = cliPath,
            UseShellExecute = false,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            CreateNoWindow = true,
        };
        foreach (var arg in arguments)
            psi.ArgumentList.Add(arg);

        using var process = new Process { StartInfo = psi };
        process.Start();

        using var cancelReg = cancel.Register(() =>
        {
            try { process.Kill(entireProcessTree: true); } catch { }
        });

        try
        {
            var stderrTask = process.StandardError.ReadToEndAsync(cancel);

            string? line;
            while ((line = await process.StandardOutput.ReadLineAsync(cancel).ConfigureAwait(false)) != null)
            {
                if (cancel.IsCancellationRequested) break;
                if (line.Length > 0)
                    onStdoutLine(line);
            }

            await process.WaitForExitAsync(cancel).ConfigureAwait(false);
            string stderr = await stderrTask.ConfigureAwait(false);
            return (process.ExitCode, stderr);
        }
        catch (OperationCanceledException)
        {
            try { process.Kill(entireProcessTree: true); } catch { }
            throw;
        }
    }
}
