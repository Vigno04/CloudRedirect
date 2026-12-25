#include "local_storage.h"
#include "autocloud_scan.h"
#include "autocloud_util.h"
#include "cloud_metadata_paths.h"
#include "file_util.h"
#include "log.h"
#include "steam_root_ids.h"

using CloudIntercept::kCNFilename;
using CloudIntercept::kLegacyCNFilename;
using CloudIntercept::kRootTokenFilename;
using CloudIntercept::kLegacyRootTokenFilename;
using CloudIntercept::kFileTokensFilename;
using CloudIntercept::kLegacyFileTokensFilename;
#ifdef _WIN32
#include <wincrypt.h>
#include <ShlObj.h>
#pragma comment(lib, "Advapi32.lib")
#pragma comment(lib, "Shell32.lib")
#else
#include <cstdlib>
#include <unistd.h>
#include <pwd.h>
#endif
#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstring>
#include <ctime>
#include <shared_mutex>
#include <sstream>
#include <stdexcept>
#include <system_error>

#ifndef _WIN32
// POSIX equivalents for Windows string comparison functions
#define _stricmp strcasecmp
#define _strnicmp strncasecmp
#define _wcsicmp wcscasecmp
#endif

namespace LocalStorage {

static std::string g_baseRoot;
static std::unordered_map<uint64_t, uint64_t> g_changeNumbers;
// Lock-graph sink. shared_mutex has no upgrade path.
static std::shared_mutex g_mutex;

using AutoCloudUtil::FileTimeToUnixSeconds;
using AutoCloudUtil::IsSafeRelativePath;
using AutoCloudUtil::UnixSecondsToFileTime;

// Lexical-only check so first writes work before the per-app blob directory exists on disk.
static std::string ValidateFilename(const std::string& appRoot, const std::string& filename) {
    if (!IsSafeRelativePath(filename)) {
        LOG("BLOCKED path traversal: filename='%s' root='%s'",
            filename.c_str(), appRoot.c_str());
        return {};
    }
    std::string fullPath = appRoot + filename;
#ifdef _WIN32
    for (auto& c : fullPath) { if (c == '/') c = '\\'; }
#endif
    return fullPath;
}

static uint64_t MakeKey(uint32_t accountId, uint32_t appId) {
    return ((uint64_t)accountId << 32) | appId;
}

static std::string GetAppPathInternal(uint32_t accountId, uint32_t appId) {
#ifdef _WIN32
    return g_baseRoot + std::to_string(accountId) + "\\" + std::to_string(appId) + "\\";
#else
    return g_baseRoot + std::to_string(accountId) + "/" + std::to_string(appId) + "/";
#endif
}

bool IsAppInstalled(const std::string& steamPath, uint32_t appId) {
    return AutoCloudScan::IsAppInstalled(steamPath, appId);
}

// Corrupt => caller quarantines. Legacy "0" reads as Absent.
enum class CNParseResult { Absent, Valid, Corrupt };

static CNParseResult ReadCNFile(const std::string& path, uint64_t& outCn) {
    outCn = 0;
    try {
        std::ifstream f(FileUtil::Utf8ToPath(path), std::ios::binary);
        if (!f) return CNParseResult::Absent;

        // uint64 decimal max = 20 digits; 64 covers any valid trailer.
        constexpr size_t kMaxCNBytes = 64;
        char buf[kMaxCNBytes + 1] = {0};
        f.read(buf, kMaxCNBytes);
        std::streamsize n = f.gcount();
        if (n <= 0) return CNParseResult::Corrupt;

        if (static_cast<size_t>(n) == kMaxCNBytes && f.peek() != EOF) {
            return CNParseResult::Corrupt;
        }

        std::string content(buf, static_cast<size_t>(n));
        // Reject torn writes like "847\0<junk>".
        for (char c : content) {
            if (c == '\0') return CNParseResult::Corrupt;
        }

        while (!content.empty() && (content.back() == '\n' || content.back() == '\r' ||
                                    content.back() == ' ' || content.back() == '\t')) {
            content.pop_back();
        }
        if (content.empty()) return CNParseResult::Corrupt;

        for (char c : content) {
            if (c < '0' || c > '9') return CNParseResult::Corrupt;
        }
        // Legacy: exact "0" treated as Absent.
        if (content == "0") return CNParseResult::Absent;

        size_t consumed = 0;
        unsigned long long v = std::stoull(content, &consumed);
        if (consumed != content.size()) return CNParseResult::Corrupt;
        outCn = static_cast<uint64_t>(v);
        return CNParseResult::Valid;
    } catch (...) {
        return CNParseResult::Corrupt;
    }
}

// Best-effort rename of a corrupt cn.dat.
static void QuarantineCorruptCNFile(const std::string& cnPath, uint32_t appId) {
    static std::atomic<uint64_t> quarantineSeq{0};
    try {
        auto now = std::chrono::system_clock::now().time_since_epoch();
        auto us = std::chrono::duration_cast<std::chrono::microseconds>(now).count();
        uint64_t seq = quarantineSeq.fetch_add(1, std::memory_order_relaxed);
        uint32_t pid = static_cast<uint32_t>(
#ifdef _WIN32
            GetCurrentProcessId()
#else
            getpid()
#endif
        );
        std::string base = cnPath + ".corrupt." + std::to_string(us) + "." +
                           std::to_string(pid) + "." + std::to_string(seq);

        // Windows rename() replaces; pick a fresh suffix.
        std::string quarantinePath = base;
        for (int dup = 1; dup < 1000; ++dup) {
            std::error_code existEc;
            if (!std::filesystem::exists(FileUtil::Utf8ToPath(quarantinePath), existEc)) break;
            quarantinePath = base + "." + std::to_string(dup);
        }

        std::error_code ec;
        std::filesystem::rename(FileUtil::Utf8ToPath(cnPath),
                                FileUtil::Utf8ToPath(quarantinePath), ec);
        if (ec) {
            LOG("ERROR GetChangeNumber: cn.dat for app %u was corrupt and could not be "
                "quarantined (%s); subsequent increments may overwrite it",
                appId, ec.message().c_str());
        } else {
            LOG("ERROR GetChangeNumber: cn.dat for app %u was corrupt; quarantined to %s",
                appId, quarantinePath.c_str());
        }
    } catch (...) {
        LOG("ERROR GetChangeNumber: cn.dat for app %u was corrupt and quarantine "
            "raised an exception; file left in place", appId);
    }
}

static void RemoveLegacyMetadataIfPresent(const std::string& legacyPath,
                                          const char* legacyName,
                                          uint32_t appId) {
    std::error_code ec;
    bool removed = std::filesystem::remove(FileUtil::Utf8ToPath(legacyPath), ec);
    if (ec && ec != std::errc::no_such_file_or_directory) {
        LOG("RemoveLegacyMetadataIfPresent: failed to remove %s for app %u: %s",
            legacyName, appId, ec.message().c_str());
    } else if (removed) {
        LOG("RemoveLegacyMetadataIfPresent: removed %s for app %u",
            legacyName, appId);
    }
}

// Caller holds g_mutex. Returns true on success.
static bool SaveChangeNumberLocked(uint32_t accountId, uint32_t appId) {
    auto key = MakeKey(accountId, appId);
    auto it = g_changeNumbers.find(key);
    if (it == g_changeNumbers.end()) return false;

    std::string appDir = GetAppPathInternal(accountId, appId);
    std::string cnPath = appDir + kCNFilename;
    if (FileUtil::AtomicWriteText(cnPath, std::to_string(it->second))) {
        LOG("SaveChangeNumber: persisted CN=%llu for app %u", it->second, appId);
        RemoveLegacyMetadataIfPresent(appDir + kLegacyCNFilename, kLegacyCNFilename, appId);
        return true;
    }
    LOG("SaveChangeNumber: failed to persist CN for app %u", appId);
    return false;
}

void Init(const std::string& baseRoot) {
    g_baseRoot = baseRoot;
#ifdef _WIN32
    if (!g_baseRoot.empty() && g_baseRoot.back() != '\\')
        g_baseRoot += '\\';
#else
    if (!g_baseRoot.empty() && g_baseRoot.back() != '/')
        g_baseRoot += '/';
#endif
    std::error_code ec;
    std::filesystem::create_directories(FileUtil::Utf8ToPath(g_baseRoot), ec);
    if (ec) {
        LOG("LocalStorage Init: create_directories failed for '%s': %s",
            g_baseRoot.c_str(), ec.message().c_str());
    }
    LOG("LocalStorage initialized at: %s", g_baseRoot.c_str());
}

void InitApp(uint32_t accountId, uint32_t appId) {
    auto appPath = GetAppPathInternal(accountId, appId);
    std::error_code ec;
    std::filesystem::create_directories(FileUtil::Utf8ToPath(appPath), ec);
    if (ec) {
        LOG("LocalStorage InitApp: create_directories failed for '%s': %s",
            appPath.c_str(), ec.message().c_str());
    }
    LOG("LocalStorage: account %u app %u path: %s", accountId, appId, appPath.c_str());
}

std::string GetAppPath(uint32_t accountId, uint32_t appId) {
    return GetAppPathInternal(accountId, appId);
}

uint64_t GetChangeNumber(uint32_t accountId, uint32_t appId) {
    {
        std::shared_lock<std::shared_mutex> rlock(g_mutex);
        auto key = MakeKey(accountId, appId);
        auto it = g_changeNumbers.find(key);
        if (it != g_changeNumbers.end()) return it->second;
    }

    std::lock_guard<std::shared_mutex> lock(g_mutex);
    auto key = MakeKey(accountId, appId);
    auto it = g_changeNumbers.find(key);
    if (it != g_changeNumbers.end()) return it->second;

    std::string appPath = GetAppPathInternal(accountId, appId);
    std::string cnPath = appPath + kCNFilename;
    std::string legacyCnPath = appPath + kLegacyCNFilename;
    uint64_t cn = 0;

    switch (ReadCNFile(cnPath, cn)) {
        case CNParseResult::Valid:
            g_changeNumbers[key] = cn;
            LOG("GetChangeNumber: loaded CN=%llu from disk for app %u", cn, appId);
            return cn;
        case CNParseResult::Corrupt:
            QuarantineCorruptCNFile(cnPath, appId);
            break;
        case CNParseResult::Absent:
            break;
    }

    switch (ReadCNFile(legacyCnPath, cn)) {
        case CNParseResult::Valid:
            g_changeNumbers[key] = cn;
            LOG("GetChangeNumber: migrating CN=%llu from legacy path for app %u", cn, appId);
            SaveChangeNumberLocked(accountId, appId);  // Write to new location
            return cn;
        case CNParseResult::Corrupt:
            QuarantineCorruptCNFile(legacyCnPath, appId);
            break;
        case CNParseResult::Absent:
            break;
    }

    // No CN file exists -- brand-new app. Native Steam (sub_138A16FB0) returns 0
    // for unknown apps. Returning 1 would make Steam think cloud is ahead of the
    // client (serverCN=1 > clientCN=0), confusing the initial sync direction.
    g_changeNumbers[key] = 0;
    return 0;
}

void SetChangeNumber(uint32_t accountId, uint32_t appId, uint64_t cn) {
    std::lock_guard<std::shared_mutex> lock(g_mutex);
    auto key = MakeKey(accountId, appId);

    // Snapshot for rollback on persist failure.
    auto prevIt = g_changeNumbers.find(key);
    bool hadPrev = prevIt != g_changeNumbers.end();
    uint64_t prevCN = hadPrev ? prevIt->second : 0;

    g_changeNumbers[key] = cn;
    if (!SaveChangeNumberLocked(accountId, appId)) {
        if (hadPrev) g_changeNumbers[key] = prevCN;
        else g_changeNumbers.erase(key);
        LOG("SetChangeNumber: persist failed for app %u, rolled back in-memory CN", appId);
        return;
    }
    LOG("SetChangeNumber: CN=%llu for app %u", cn, appId);
}

std::vector<uint8_t> SHA1(const uint8_t* data, size_t len) {
    return FileUtil::SHA1(data, len);
}

// Streaming SHA1 (UTF-8 path).
static std::vector<uint8_t> SHA1File(const std::string& path) {
    std::ifstream f(FileUtil::Utf8ToPath(path), std::ios::binary);
    if (!f) return {};

    f.seekg(0, std::ios::end);
    auto size = f.tellg();
    if (size < 0) return {};
    if (size == 0) { static const uint8_t empty = 0; return SHA1(&empty, 0); }
    f.seekg(0);
    std::vector<uint8_t> buf((size_t)size);
    if (!f.read(reinterpret_cast<char*>(buf.data()), (size_t)size)) {
        auto actual = f.gcount();
        if (actual == 0) return {};
        buf.resize(static_cast<size_t>(actual));
    }
    return SHA1(buf.data(), buf.size());
}

std::vector<FileEntry> GetFileList(uint32_t accountId, uint32_t appId) {
    std::vector<FileEntry> result;

    struct PendingFile {
        std::string relPath;
        std::string fullPath;
        uint64_t rawSize;
        uint64_t timestamp;
    };
    std::vector<PendingFile> pending;

    {
        std::shared_lock<std::shared_mutex> lock(g_mutex);
        std::string appRoot = GetAppPathInternal(accountId, appId);
        std::string appRootNorm = FileUtil::MakePathPrefix(appRoot);
        auto appRootFs = FileUtil::Utf8ToPath(appRoot);
        std::error_code ec;
        if (!std::filesystem::exists(appRootFs, ec) || ec) return result;

        // ec overload: never unwind out of the RPC hot path.
        std::filesystem::recursive_directory_iterator it(
            appRootFs,
            std::filesystem::directory_options::skip_permission_denied,
            ec);
        if (ec) {
            LOG("GetFileList: iterator init failed for '%s': %s",
                appRoot.c_str(), ec.message().c_str());
            return result;
        }
        const std::filesystem::recursive_directory_iterator end;
        while (it != end) {
            const auto& entry = *it;
            std::error_code fileEc;
            if (!entry.is_regular_file(fileEc) || fileEc) {
                it.increment(ec);
                if (ec) break;
                continue;
            }

            std::string entryUtf8 = FileUtil::PathToUtf8(entry.path());
            FileUtil::NormalizeSlashesInPlace(entryUtf8);
            std::string relPath;
            if (!FileUtil::RelativeUtf8Path(entryUtf8, appRootNorm, &relPath)) {
                relPath = FileUtil::PathToUtf8(entry.path().filename());
            }

            // Keep file inventory aligned with the shared internal-metadata list.
            if (CloudIntercept::IsReservedBlobFilename(relPath)) {
                it.increment(ec);
                if (ec) break;
                continue;
            }

            std::string fullPath = appRoot + relPath;
#ifdef _WIN32
            for (auto& c : fullPath) { if (c == '/') c = '\\'; }
#endif

            auto ftime = std::filesystem::last_write_time(entry.path(), fileEc);
            if (fileEc) {
                it.increment(ec);
                if (ec) break;
                continue;
            }
            uint64_t ts = FileTimeToUnixSeconds(ftime);

            uint64_t rawSize = 0;
            auto sz = entry.file_size(fileEc);
            if (!fileEc) rawSize = (uint64_t)sz;
            else {
                it.increment(ec);
                if (ec) break;
                continue;
            }

            PendingFile pf;
            pf.relPath = std::move(relPath);
            pf.fullPath = std::move(fullPath);
            pf.rawSize = rawSize;
            pf.timestamp = ts;
            pending.push_back(std::move(pf));

            it.increment(ec);
            if (ec) break;
        }
        if (ec) {
            LOG("GetFileList: iteration aborted for '%s': %s (kept %zu entries)",
                appRoot.c_str(), ec.message().c_str(), pending.size());
        }
    }
    for (auto& pf : pending) {
        auto sha = SHA1File(pf.fullPath);
        if (sha.empty()) {
            std::error_code existEc;
            if (std::filesystem::exists(FileUtil::Utf8ToPath(pf.fullPath), existEc) && !existEc) {
                LOG("GetFileList: SHA1 failed for existing file %s (I/O error, not deleted)",
                    pf.fullPath.c_str());
            }
            continue;
        }

        FileEntry fe;
        fe.filename = std::move(pf.relPath);
        fe.sha = sha;
        fe.timestamp = pf.timestamp;
        fe.rawSize = pf.rawSize;
        fe.deleted = false;
        fe.rootId = 0;
        result.push_back(std::move(fe));
    }

    return result;
}

std::optional<FileEntry> GetFileEntry(uint32_t accountId, uint32_t appId, const std::string& filename) {
    std::string fullPath;
    {
        std::shared_lock<std::shared_mutex> lock(g_mutex);
        std::string appRoot = GetAppPathInternal(accountId, appId);
        fullPath = ValidateFilename(appRoot, filename);
        if (fullPath.empty()) return std::nullopt;

        std::error_code statEc;
        auto fp = FileUtil::Utf8ToPath(fullPath);
        if (!std::filesystem::exists(fp, statEc) || statEc) return std::nullopt;
        if (!std::filesystem::is_regular_file(fp, statEc) || statEc) return std::nullopt;
    }

    // Phase 2 unlocked; TOCTOU between phases caught by try/catch.
    try {
        auto sha = SHA1File(fullPath);
        auto fp = FileUtil::Utf8ToPath(fullPath);
        std::error_code statEc;
        auto ftime = std::filesystem::last_write_time(fp, statEc);
        if (statEc) return std::nullopt;
        uint64_t ts = FileTimeToUnixSeconds(ftime);

        auto sz = std::filesystem::file_size(fp, statEc);
        if (statEc) return std::nullopt;

        FileEntry fe;
        fe.filename = filename;
        fe.sha = sha;
        fe.timestamp = ts;
        fe.rawSize = (uint64_t)sz;
        fe.deleted = false;
        fe.rootId = 0;
        return fe;
    } catch (const std::exception&) {
        return std::nullopt;
    }
}

std::vector<uint8_t> ReadFile(uint32_t accountId, uint32_t appId, const std::string& filename) {
    std::shared_lock<std::shared_mutex> lock(g_mutex);

    std::string appRoot = GetAppPathInternal(accountId, appId);
    std::string fullPath = ValidateFilename(appRoot, filename);
    if (fullPath.empty()) return {};

    std::ifstream f(FileUtil::Utf8ToPath(fullPath), std::ios::binary);
    if (!f) return {};
    return std::vector<uint8_t>(
        std::istreambuf_iterator<char>(f),
        std::istreambuf_iterator<char>()
    );
}

bool WriteFileNoIncrement(uint32_t accountId, uint32_t appId, const std::string& filename, const uint8_t* data, size_t len) {
    std::lock_guard<std::shared_mutex> lock(g_mutex);

    std::string appRoot = GetAppPathInternal(accountId, appId);
    std::string fullPath = ValidateFilename(appRoot, filename);
    if (fullPath.empty()) {
        LOG("WriteFileNoIncrement BLOCKED: path traversal in filename '%s'", filename.c_str());
        return false;
    }

    auto parent = FileUtil::Utf8ToPath(fullPath).parent_path();
    std::error_code dirEc;
    std::filesystem::create_directories(parent, dirEc);
    if (dirEc) {
        LOG("WriteFileNoIncrement: create_directories failed for '%s': %s",
            FileUtil::PathToUtf8(parent).c_str(), dirEc.message().c_str());
        return false;
    }

#ifdef _WIN32
    SetLastError(0);
#endif
    if (!FileUtil::AtomicWriteBinary(fullPath, data, len)) {
#ifdef _WIN32
        DWORD lastErr = GetLastError();
        LOG("WriteFileNoIncrement failed: %s (%zu bytes, GetLastError=%lu)",
            fullPath.c_str(), len, (unsigned long)lastErr);
#else
        int lastErr = errno;
        LOG("WriteFileNoIncrement failed: %s (%zu bytes, errno=%d: %s)",
            fullPath.c_str(), len, lastErr, strerror(lastErr));
#endif
        return false;
    }
    LOG("WriteFileNoIncrement: app %u %s (%zu bytes)", appId, filename.c_str(), len);
    return true;
}

bool RestoreFileIfUnchanged(uint32_t accountId, uint32_t appId,
                            const std::string& filename,
                            const std::vector<uint8_t>& expectedData,
                            const std::string& backupPath,
                            bool hadOriginal) {
    std::lock_guard<std::shared_mutex> lock(g_mutex);

    std::string appRoot = GetAppPathInternal(accountId, appId);
    std::string fullPath = ValidateFilename(appRoot, filename);
    if (fullPath.empty()) {
        LOG("RestoreFileIfUnchanged BLOCKED: path traversal in filename '%s'", filename.c_str());
        return false;
    }

    std::vector<uint8_t> currentData;
    {
        std::ifstream f(FileUtil::Utf8ToPath(fullPath), std::ios::binary);
        if (f) {
            currentData.assign(std::istreambuf_iterator<char>(f),
                               std::istreambuf_iterator<char>());
        } else if (hadOriginal) {
            LOG("RestoreFileIfUnchanged: %s missing, expected to restore original; skipping",
                filename.c_str());
            return false;
        }
    }
    if (currentData != expectedData) {
        LOG("RestoreFileIfUnchanged: %s modified concurrently; skipping rollback",
            filename.c_str());
        return false;
    }

    std::error_code ec;
    if (hadOriginal) {
        std::filesystem::copy_file(FileUtil::Utf8ToPath(backupPath),
                                   FileUtil::Utf8ToPath(fullPath),
                                   std::filesystem::copy_options::overwrite_existing, ec);
        if (ec) {
            LOG("RestoreFileIfUnchanged: copy failed for %s: %s",
                filename.c_str(), ec.message().c_str());
            return false;
        }
    } else {
        std::filesystem::remove(FileUtil::Utf8ToPath(fullPath), ec);
        if (ec) {
            LOG("RestoreFileIfUnchanged: remove failed for %s: %s",
                filename.c_str(), ec.message().c_str());
            return false;
        }
    }
    LOG("RestoreFileIfUnchanged: %s restored (hadOriginal=%d)", filename.c_str(), hadOriginal ? 1 : 0);
    return true;
}

void CleanupEmptyCacheDirs(uint32_t accountId, uint32_t appId,
                           std::vector<std::string> startDirs) {
    if (startDirs.empty()) return;

    std::lock_guard<std::shared_mutex> lock(g_mutex);
    std::string appRoot = GetAppPathInternal(accountId, appId);

    // Deepest first so cascade up to appRoot works on shared parents.
    std::sort(startDirs.begin(), startDirs.end(),
              [](const std::string& a, const std::string& b) { return a.size() > b.size(); });

    for (const auto& startDir : startDirs) {
        FileUtil::CleanupEmptyDirsUpTo(startDir, appRoot);
    }
}

bool SetFileTimestamp(uint32_t accountId, uint32_t appId, const std::string& filename, uint64_t unixSeconds) {
    if (unixSeconds == 0) return false;
    std::lock_guard<std::shared_mutex> lock(g_mutex);

    std::string appRoot = GetAppPathInternal(accountId, appId);
    std::string fullPath = ValidateFilename(appRoot, filename);
    if (fullPath.empty()) {
        LOG("SetFileTimestamp BLOCKED: path traversal in filename '%s'", filename.c_str());
        return false;
    }

    auto fileTime = UnixSecondsToFileTime(unixSeconds);

    std::error_code ec;
    std::filesystem::last_write_time(FileUtil::Utf8ToPath(fullPath), fileTime, ec);
    if (ec) {
        LOG("SetFileTimestamp: failed for %s: %s", filename.c_str(), ec.message().c_str());
        return false;
    }
    LOG("SetFileTimestamp: %s -> %llu", filename.c_str(), unixSeconds);
    return true;
}

} // namespace LocalStorage