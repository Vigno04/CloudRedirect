using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;

namespace CloudRedirect.Services;

public enum UpdateKind
{
    Major,
    Minor,
    Patch
}

public enum ReleaseSectionTier
{
    Breaking,
    Primary,
    Secondary,
    Technical
}

public sealed class ReleaseSection
{
    public required string Heading { get; init; }
    public required string Markdown { get; init; }
    public required ReleaseSectionTier Tier { get; init; }
    public int ItemCount { get; init; }
    public bool ExpandedByDefault { get; init; }
}

public sealed class ParsedReleaseNotes
{
    public required string VersionTag { get; init; }
    public string? InstalledVersion { get; init; }
    public UpdateKind UpdateKind { get; init; }
    public string? Title { get; init; }
    public string? SummaryLine { get; init; }
    public DateTimeOffset? PublishedAt { get; init; }
    public string? HtmlUrl { get; init; }
    public string IntroMarkdown { get; init; } = "";
    public IReadOnlyList<ReleaseSection> Sections { get; init; } = Array.Empty<ReleaseSection>();

    public bool HasNotes => !string.IsNullOrWhiteSpace(IntroMarkdown) || Sections.Count > 0;

    public string UpdateKindLabel => UpdateKind switch
    {
        UpdateKind.Major => "Major Update",
        UpdateKind.Minor => "Minor Update",
        _ => "Patch Update"
    };
}

/// <summary>
/// Parses GitHub release metadata and Markdown body according to the
/// CloudRedirect Release Notes Standard (docs/RELEASE_NOTES_STANDARD.md).
/// </summary>
public static class ReleaseNotesParser
{
    private static readonly Regex TypeOverrideRegex = new(
        @"<!--\s*(?:release-)?type\s*:\s*(major|minor|patch)\s*-->",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex HtmlCommentRegex = new(
        @"<!--[\s\S]*?-->",
        RegexOptions.Compiled);

    private static readonly Regex SectionHeadingRegex = new(
        @"^(#{2,3})\s+(.+?)\s*#*$",
        RegexOptions.Compiled);

    private static readonly Regex TopHeadingRegex = new(
        @"^#{1,2}\s+(.+?)\s*#*$",
        RegexOptions.Compiled);

    private static readonly Regex ListItemRegex = new(
        @"^(?:[-*+]|\d+\.)\s+",
        RegexOptions.Compiled);

    private static readonly Regex ReleasePrefixRegex = new(
        @"^(?:CloudRedirect\s+)?v?\d+(?:\.\d+)+(?:-[A-Za-z0-9.]+)?(?:\s*[\u2014\u2013\-:|]\s*|\s*$)",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex VersionSuffixRegex = new(
        @"\s+in\s+v?\d+(?:\.\d+)*(?:-[A-Za-z0-9.]+)?\s*$",
        RegexOptions.IgnoreCase | RegexOptions.Compiled);

    private static readonly Regex MarkdownLinkRegex = new(
        @"\[([^\]]+)\]\([^)]+\)",
        RegexOptions.Compiled);

    private static readonly Regex InlineFormattingRegex = new(
        @"[*_~`]+",
        RegexOptions.Compiled);

    public static ParsedReleaseNotes Parse(
        string? tagName,
        string? releaseName,
        string? body,
        Version? localVersion,
        Version? remoteVersion,
        DateTimeOffset? publishedAt = null,
        string? htmlUrl = null)
    {
        var versionTag = (tagName ?? "").Trim().TrimStart('v', 'V');
        if (string.IsNullOrEmpty(versionTag))
            versionTag = remoteVersion != null ? FormatVersion(remoteVersion) : "unknown";

        var installedStr = localVersion != null ? FormatVersion(localVersion) : null;

        var rawBody = (body ?? "").Replace("\r\n", "\n").Replace('\r', '\n');

        // 1. Determine UpdateKind (optional HTML comment override -> SemVer diff)
        var updateKind = DetectUpdateKind(rawBody, localVersion, remoteVersion);

        // 2. Strip HTML comments outside fenced code blocks
        var cleanedBody = StripHtmlComments(rawBody);

        // 3. Extract clean release title from GitHub release name
        string? title = CleanReleaseTitle(releaseName);

        // 4. Split lines and optionally promote leading # / ## heading to Title
        var lines = cleanedBody.Split('\n').ToList();
        int firstNonEmptyIdx = lines.FindIndex(l => !string.IsNullOrWhiteSpace(l));
        if (firstNonEmptyIdx >= 0)
        {
            var topMatch = TopHeadingRegex.Match(lines[firstNonEmptyIdx].Trim());
            if (topMatch.Success)
            {
                var headingText = topMatch.Groups[1].Value.Trim();
                // Only treat as release title if it isn't a recognized section heading
                if (!IsKnownSectionHeading(headingText))
                {
                    var extracted = CleanReleaseTitle(headingText);
                    if (string.IsNullOrEmpty(title) && !string.IsNullOrEmpty(extracted))
                        title = extracted;

                    // Remove duplicate top-level release title heading from body
                    lines.RemoveAt(firstNonEmptyIdx);
                }
            }
        }

        // 5. Split into intro + sections on ## / ### headings (ignoring fenced code blocks)
        var introLines = new List<string>();
        var rawSections = new List<(string Heading, List<string> Lines)>();
        List<string>? currentSectionLines = null;
        bool inCodeFence = false;

        foreach (var line in lines)
        {
            var trimmed = line.Trim();
            if (trimmed.StartsWith("```", StringComparison.Ordinal))
            {
                inCodeFence = !inCodeFence;
            }
            else if (!inCodeFence)
            {
                var match = SectionHeadingRegex.Match(trimmed);
                if (match.Success)
                {
                    var heading = match.Groups[2].Value.Trim();
                    currentSectionLines = new List<string>();
                    rawSections.Add((heading, currentSectionLines));
                    continue;
                }
            }

            if (currentSectionLines == null)
                introLines.Add(line);
            else
                currentSectionLines.Add(line);
        }

        var introMarkdown = TrimBlankLines(introLines);

        // 6. Classify sections and compute item counts
        var classified = new List<(string Heading, string Markdown, ReleaseSectionTier Tier, int ItemCount)>();
        foreach (var (heading, secLines) in rawSections)
        {
            var md = TrimBlankLines(secLines);
            if (string.IsNullOrWhiteSpace(md)) continue;

            var tier = ClassifyHeading(heading);
            var itemCount = CountTopLevelListItems(md);
            classified.Add((heading, md, tier, itemCount));
        }

        // 7. Adaptive disclosure: promote Secondary sections if no Primary/intro exists
        //    or if the entire non-technical changelog is short (<= 5 items).
        bool hasPrimaryOrIntro =
            !string.IsNullOrWhiteSpace(introMarkdown) ||
            classified.Any(s => s.Tier == ReleaseSectionTier.Primary);

        int nonTechItems = classified
            .Where(s => s.Tier != ReleaseSectionTier.Technical)
            .Sum(s => s.ItemCount);

        bool promoteSecondary = !hasPrimaryOrIntro || (nonTechItems > 0 && nonTechItems <= 5);

        // Order: Breaking -> Primary -> Secondary -> Technical (preserving relative order within each tier)
        var orderedSections = classified
            .Select((s, idx) => (Section: s, Index: idx))
            .OrderBy(x => (int)x.Section.Tier)
            .ThenBy(x => x.Index)
            .Select(x => new ReleaseSection
            {
                Heading = x.Section.Heading,
                Markdown = x.Section.Markdown,
                Tier = x.Section.Tier,
                ItemCount = x.Section.ItemCount,
                ExpandedByDefault = x.Section.Tier switch
                {
                    ReleaseSectionTier.Breaking => true,
                    ReleaseSectionTier.Primary => true,
                    ReleaseSectionTier.Technical => false,
                    _ => promoteSecondary
                }
            })
            .ToList();

        // 8. Build a concise single-line summary for the compact banner
        string? summaryLine = BuildSummaryLine(introMarkdown, orderedSections);

        return new ParsedReleaseNotes
        {
            VersionTag = versionTag,
            InstalledVersion = installedStr,
            UpdateKind = updateKind,
            Title = title,
            SummaryLine = summaryLine,
            PublishedAt = publishedAt,
            HtmlUrl = htmlUrl,
            IntroMarkdown = introMarkdown,
            Sections = orderedSections
        };
    }

    private static UpdateKind DetectUpdateKind(string rawBody, Version? localVersion, Version? remoteVersion)
    {
        var overrideMatch = TypeOverrideRegex.Match(rawBody);
        if (overrideMatch.Success)
        {
            return overrideMatch.Groups[1].Value.ToLowerInvariant() switch
            {
                "major" => UpdateKind.Major,
                "minor" => UpdateKind.Minor,
                _ => UpdateKind.Patch
            };
        }

        if (localVersion != null && remoteVersion != null)
        {
            if (remoteVersion.Major > localVersion.Major)
                return UpdateKind.Major;
            if (remoteVersion.Major == localVersion.Major && remoteVersion.Minor > localVersion.Minor)
                return UpdateKind.Minor;
            return UpdateKind.Patch;
        }

        return UpdateKind.Minor;
    }

    private static string StripHtmlComments(string text)
    {
        if (!text.Contains("<!--", StringComparison.Ordinal))
            return text;

        var sb = new StringBuilder(text.Length);
        var lines = text.Split('\n');
        bool inCodeFence = false;
        var outsideBuffer = new StringBuilder();

        void FlushOutside()
        {
            if (outsideBuffer.Length == 0) return;
            sb.Append(HtmlCommentRegex.Replace(outsideBuffer.ToString(), ""));
            outsideBuffer.Clear();
        }

        for (int i = 0; i < lines.Length; i++)
        {
            var line = lines[i];
            if (line.TrimStart().StartsWith("```", StringComparison.Ordinal))
            {
                if (!inCodeFence)
                {
                    FlushOutside();
                    inCodeFence = true;
                    sb.Append(line);
                    if (i < lines.Length - 1) sb.Append('\n');
                }
                else
                {
                    inCodeFence = false;
                    sb.Append(line);
                    if (i < lines.Length - 1) sb.Append('\n');
                }
                continue;
            }

            if (inCodeFence)
            {
                sb.Append(line);
                if (i < lines.Length - 1) sb.Append('\n');
            }
            else
            {
                outsideBuffer.Append(line);
                if (i < lines.Length - 1) outsideBuffer.Append('\n');
            }
        }

        FlushOutside();
        return sb.ToString();
    }

    private static string? CleanReleaseTitle(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var s = raw.Trim();
        s = ReleasePrefixRegex.Replace(s, "").Trim();
        s = s.TrimStart('\u2014', '\u2013', '-', ':', '|', ' ').Trim();
        if (string.IsNullOrWhiteSpace(s)) return null;
        if (s.Equals("CloudRedirect", StringComparison.OrdinalIgnoreCase)) return null;
        return s;
    }

    private static string NormalizeHeadingKey(string heading)
    {
        // Strip leading non-letter/non-digit characters (e.g. emojis), trailing colons, and "in vX.Y" suffixes
        var s = heading.Trim().TrimEnd(':').Trim();
        int i = 0;
        while (i < s.Length && !char.IsLetterOrDigit(s[i])) i++;
        s = s[i..].Trim();
        s = VersionSuffixRegex.Replace(s, "").Trim();
        return s.ToLowerInvariant();
    }

    private static bool IsKnownSectionHeading(string heading)
    {
        var key = NormalizeHeadingKey(heading);
        return IsBreakingKey(key) || IsPrimaryKey(key) || IsSecondaryKey(key) || IsTechnicalKey(key);
    }

    private static ReleaseSectionTier ClassifyHeading(string heading)
    {
        var key = NormalizeHeadingKey(heading);
        if (IsBreakingKey(key)) return ReleaseSectionTier.Breaking;
        if (IsPrimaryKey(key)) return ReleaseSectionTier.Primary;
        if (IsTechnicalKey(key)) return ReleaseSectionTier.Technical;
        return ReleaseSectionTier.Secondary;
    }

    private static bool IsBreakingKey(string key) => key is
        "breaking changes" or "breaking" or "important" or "important notes" or
        "migration" or "migration notes" or "deprecations" or "deprecated" or "known issues";

    private static bool IsPrimaryKey(string key) => key is
        "highlights" or "what's new" or "whats new" or "major features" or
        "new features" or "features" or "added" or "new" or "overview" or "summary";

    private static bool IsSecondaryKey(string key) => key is
        "improvements" or "improved" or "changed" or "changes" or "enhancements" or
        "performance" or "other changes" or "bug fixes" or "bugfixes" or "fixed" or
        "fixes" or "security" or "removed" or "polish";

    private static bool IsTechnicalKey(string key) => key is
        "included files" or "files" or "downloads" or "assets" or "checksums" or
        "sha256" or "full changelog" or "technical details" or "technical" or
        "internal" or "build" or "ci" or "dependencies";

    private static int CountTopLevelListItems(string markdown)
    {
        int count = 0;
        bool inCodeFence = false;
        foreach (var rawLine in markdown.Split('\n'))
        {
            var trimmed = rawLine.TrimStart();
            if (trimmed.StartsWith("```", StringComparison.Ordinal))
            {
                inCodeFence = !inCodeFence;
                continue;
            }
            if (inCodeFence) continue;

            // Top-level bullets have < 2 leading spaces
            int indent = rawLine.Length - trimmed.Length;
            if (indent < 2 && ListItemRegex.IsMatch(trimmed))
                count++;
        }
        return count;
    }

    private static string TrimBlankLines(List<string> lines)
    {
        int start = 0;
        while (start < lines.Count && string.IsNullOrWhiteSpace(lines[start])) start++;
        int end = lines.Count - 1;
        while (end >= start && string.IsNullOrWhiteSpace(lines[end])) end--;
        if (start > end) return "";
        return string.Join('\n', lines.Skip(start).Take(end - start + 1));
    }

    private static string? BuildSummaryLine(string introMarkdown, List<ReleaseSection> sections)
    {
        string? candidate = ExtractFirstPlainLine(introMarkdown);
        if (string.IsNullOrEmpty(candidate))
        {
            var firstNonTech = sections.FirstOrDefault(s => s.Tier != ReleaseSectionTier.Technical);
            if (firstNonTech != null)
                candidate = ExtractFirstPlainLine(firstNonTech.Markdown);
        }

        if (string.IsNullOrEmpty(candidate)) return null;
        if (candidate.Length > 140)
            candidate = candidate[..137].TrimEnd() + "...";
        return candidate;
    }

    private static string? ExtractFirstPlainLine(string markdown)
    {
        if (string.IsNullOrWhiteSpace(markdown)) return null;
        foreach (var raw in markdown.Split('\n'))
        {
            var line = raw.Trim();
            if (string.IsNullOrEmpty(line)) continue;
            if (line.StartsWith("```", StringComparison.Ordinal)) continue;
            if (line.StartsWith("---", StringComparison.Ordinal)) continue;
            if (line.StartsWith('#')) continue;

            line = line.TrimStart('>').Trim();
            line = ListItemRegex.Replace(line, "");
            line = MarkdownLinkRegex.Replace(line, "$1");
            line = InlineFormattingRegex.Replace(line, "").Trim();
            if (!string.IsNullOrEmpty(line))
                return line;
        }
        return null;
    }

    private static string FormatVersion(Version v)
    {
        if (v.Revision > 0)
            return $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}.{v.Revision}";
        return $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}";
    }
}
