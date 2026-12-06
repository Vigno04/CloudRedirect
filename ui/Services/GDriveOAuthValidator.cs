using System;
using System.Collections.Generic;
using System.Net.Http;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace CloudRedirect.Services;

public enum OAuthVerifyStatus
{
    Valid,
    InvalidFormat,
    RejectedByGoogle,
    NetworkError
}

public sealed record OAuthVerifyResult(
    OAuthVerifyStatus Status,
    string Message,
    bool IsDefaultReset = false)
{
    public bool IsOk => Status == OAuthVerifyStatus.Valid;
}

/// <summary>
/// Validates Google Drive custom OAuth Client ID and Client Secret both
/// syntactically and live against Google's OAuth2 token endpoint.
/// </summary>
public static class GDriveOAuthValidator
{
    private const string GoogleTokenUrl = "https://oauth2.googleapis.com/token";

    private static readonly Regex ClientIdRegex = new(
        @"^\d+-[A-Za-z0-9_-]+\.apps\.googleusercontent\.com$",
        RegexOptions.Compiled);

    private static readonly Regex ClientSecretRegex = new(
        @"^[A-Za-z0-9_-]{10,}$",
        RegexOptions.Compiled);

    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(10) };

    public static OAuthVerifyResult ValidateFormat(string? rawClientId, string? rawClientSecret)
    {
        var cid = rawClientId?.Trim() ?? "";
        var csec = rawClientSecret?.Trim() ?? "";

        if (string.IsNullOrEmpty(cid) && string.IsNullOrEmpty(csec))
            return new OAuthVerifyResult(OAuthVerifyStatus.Valid, "Using default shared key.", IsDefaultReset: true);

        if (string.IsNullOrEmpty(cid))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "Client ID is required when a Client Secret is provided.");

        if (string.IsNullOrEmpty(csec))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "Client Secret is required when a Client ID is provided.");

        if (cid.StartsWith("GOCSPX-", StringComparison.OrdinalIgnoreCase))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "That looks like a Client Secret in the Client ID field. Client IDs end with .apps.googleusercontent.com.");

        if (!ClientIdRegex.IsMatch(cid))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "Invalid Client ID format. Expected something like 123456789012-xxxx.apps.googleusercontent.com (no spaces).");

        if (csec.EndsWith(".apps.googleusercontent.com", StringComparison.OrdinalIgnoreCase))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "That looks like a Client ID in the Client Secret field.");

        if (!ClientSecretRegex.IsMatch(csec))
            return new OAuthVerifyResult(OAuthVerifyStatus.InvalidFormat,
                "Invalid Client Secret format. Paste the exact secret from Google Cloud Console (no spaces).");

        return new OAuthVerifyResult(OAuthVerifyStatus.Valid, "Format looks valid.");
    }

    /// <summary>
    /// Validates format and verifies that Google's OAuth2 server accepts the
    /// client_id + client_secret pair. Uses a dummy authorization code so Google
    /// returns "invalid_client" for bad credentials and "invalid_grant" when the
    /// client_id and client_secret are valid and match.
    /// </summary>
    public static async Task<OAuthVerifyResult> VerifyAsync(
        string? rawClientId,
        string? rawClientSecret,
        CancellationToken cancel = default)
    {
        var formatResult = ValidateFormat(rawClientId, rawClientSecret);
        if (!formatResult.IsOk || formatResult.IsDefaultReset)
            return formatResult;

        var cid = rawClientId!.Trim();
        var csec = rawClientSecret!.Trim();

        try
        {
            using var form = new FormUrlEncodedContent(new Dictionary<string, string>
            {
                ["client_id"] = cid,
                ["client_secret"] = csec,
                ["code"] = "cloudredirect_verify_probe",
                ["redirect_uri"] = "http://127.0.0.1",
                ["grant_type"] = "authorization_code"
            });

            using var resp = await Http.PostAsync(GoogleTokenUrl, form, cancel);
            var body = await resp.Content.ReadAsStringAsync(cancel);

            string? errorCode = null;
            string? errorDesc = null;
            try
            {
                using var doc = JsonDocument.Parse(body);
                if (doc.RootElement.TryGetProperty("error", out var errProp))
                    errorCode = errProp.GetString();
                if (doc.RootElement.TryGetProperty("error_description", out var descProp))
                    errorDesc = descProp.GetString();
            }
            catch { }

            if (string.Equals(errorCode, "invalid_client", StringComparison.OrdinalIgnoreCase))
            {
                var detail = !string.IsNullOrWhiteSpace(errorDesc)
                    ? $" ({errorDesc})"
                    : "";
                return new OAuthVerifyResult(
                    OAuthVerifyStatus.RejectedByGoogle,
                    $"Google rejected these credentials: Client ID not found or Client Secret does not match{detail}.");
            }

            if (string.Equals(errorCode, "unauthorized_client", StringComparison.OrdinalIgnoreCase))
            {
                return new OAuthVerifyResult(
                    OAuthVerifyStatus.RejectedByGoogle,
                    "This OAuth client is not authorized as a Desktop app. Create an 'OAuth client ID → Desktop app' in Google Cloud Console.");
            }

            // invalid_grant / redirect_uri_mismatch / invalid_request means client authentication succeeded.
            if (string.Equals(errorCode, "invalid_grant", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(errorCode, "redirect_uri_mismatch", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(errorCode, "invalid_request", StringComparison.OrdinalIgnoreCase))
            {
                return new OAuthVerifyResult(
                    OAuthVerifyStatus.Valid,
                    "Credentials verified with Google.");
            }

            return new OAuthVerifyResult(
                OAuthVerifyStatus.NetworkError,
                $"Unexpected response from Google ({(int)resp.StatusCode}). Please try again.");
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            return new OAuthVerifyResult(
                OAuthVerifyStatus.NetworkError,
                $"Could not reach Google to verify credentials ({ex.Message}).");
        }
    }

    /// <summary>
    /// Formats a Client ID cleanly for compact status display (e.g. "1072944905...apps.googleusercontent.com").
    /// </summary>
    public static string MaskClientId(string? clientId)
    {
        if (string.IsNullOrWhiteSpace(clientId)) return "";
        var s = clientId.Trim();
        const string suffix = ".apps.googleusercontent.com";
        if (s.EndsWith(suffix, StringComparison.OrdinalIgnoreCase) && s.Length > suffix.Length + 16)
        {
            return s[..14] + "\u2026" + suffix;
        }
        return s.Length > 36 ? s[..16] + "\u2026" + s[^12..] : s;
    }
}
