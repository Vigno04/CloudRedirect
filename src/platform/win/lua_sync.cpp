#include "lua_sync.h"
#include "cloud_storage.h"
#include "file_util.h"
#include "json.h"
#include "log.h"
#include "miniz.h"
#include "miniz_zip.h"

#include <windows.h>

#include <chrono>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace CloudIntercept {

namespace {

constexpr uint32_t LUA_SYNC_APPID = 0;
constexpr mz_uint  kMaxZipEntries = 10000;
constexpr size_t   kMaxLuaFileBytes = 10u * 1024u * 1024u;
constexpr size_t   kMaxLuaTotalBytes = 100u * 1024u * 1024u;

std::string GetLuaSyncStatePath(const std::string& steamPath) {
    return steamPath + "config\\stplug-in\\.sync_state";
}

void WriteSyncState(const std::string& steamPath,
                    uint64_t syncTime,
                    const std::unordered_set<std::string>& files) {
    std::string path = GetLuaSyncStatePath(steamPath);
    std::error_code ec;
    std::filesystem::create_directories(FileUtil::Utf8ToPath(path).parent_path(), ec);
    // Atomic-write to avoid a half-truncated .sync_state on crash.
    std::string content;
    content += std::to_string(syncTime);
    content += '\n';
    for (auto& s : files) {
        content += s;
        content += '\n';
    }
    if (!FileUtil::AtomicWriteText(path, content)) {
        LOG("[LuaSync] Failed to write .sync_state");
    }
}

struct LuaFile {
    std::string filename;           // e.g. "1229490.lua"
    std::vector<uint8_t> content;
    uint64_t modTime = 0;           // file modification time (unix seconds)
};

// Only allow plain "name.lua" filenames (no paths, no ..)
bool IsValidLuaFilename(const std::string& name) {
    if (name.empty()) return false;
    if (name.find('/') != std::string::npos) return false;
    if (name.find('\\') != std::string::npos) return false;
    if (name.find("..") != std::string::npos) return false;
    if (name.find(':') != std::string::npos) return false;
    if (name.find('\n') != std::string::npos) return false;
    if (name.find('\r') != std::string::npos) return false;
    if (name.size() < 5) return false; // minimum: "X.lua"
    if (name.compare(name.size() - 4, 4, ".lua") != 0) return false;

    // Block Windows reserved device names (CON.lua, NUL.lua, etc.)
    std::string stem = name.substr(0, name.size() - 4);
    while (!stem.empty() && stem.back() == '.') stem.pop_back();
    if (!stem.empty()) {
        static const char* reserved[] = {
            "CON","PRN","AUX","NUL",
            "COM1","COM2","COM3","COM4","COM5","COM6","COM7","COM8","COM9",
            "LPT1","LPT2","LPT3","LPT4","LPT5","LPT6","LPT7","LPT8","LPT9"
        };
        for (auto r : reserved) {
            if (_stricmp(stem.c_str(), r) == 0) return false;
        }
    }
    return true;
}

// Reject binary content (NUL bytes in the first 8KB)
bool IsValidLuaContent(const uint8_t* data, size_t len) {
    size_t check = (len < 8192) ? len : 8192;
    return memchr(data, '\0', check) == nullptr;
}

std::vector<LuaFile> ReadLocalLuaFiles(const std::string& steamPath) {
    std::vector<LuaFile> files;
    std::string dir = steamPath + "config\\stplug-in\\";
    // Wide enumeration; ANSI would return 8.3 short names for non-Latin-1
    // filenames and rotate them into different lua records every launch.
    auto dirWide = FileUtil::Utf8ToPath(dir).wstring();
    std::wstring pattern = dirWide + L"*.lua";
    WIN32_FIND_DATAW fd;
    HANDLE hFind = FindFirstFileW(pattern.c_str(), &fd);
    if (hFind == INVALID_HANDLE_VALUE) return files;
    do {
        std::string name = FileUtil::WideToUtf8(fd.cFileName);
        if (name.empty()) continue;
        std::string path = dir + name;
        std::ifstream f(FileUtil::Utf8ToPath(path), std::ios::binary | std::ios::ate);
        if (!f.is_open()) continue;
        auto size = f.tellg();
        if (size <= 0 || size > static_cast<std::streamoff>(kMaxLuaFileBytes)) continue;
        LuaFile lf;
        lf.filename = name;
        lf.content.resize(static_cast<size_t>(size));
        f.seekg(0);
        f.read(reinterpret_cast<char*>(lf.content.data()), size);

        // Reject short reads to avoid uploading uninitialized tail bytes.
        if (f.fail() || static_cast<std::streamsize>(f.gcount()) != size) {
            LOG("[LuaSync] short read on %s (expected %lld, got %lld); skipping",
                name.c_str(), (long long)size, (long long)f.gcount());
            continue;
        }

        ULARGE_INTEGER uli;
        uli.LowPart = fd.ftLastWriteTime.dwLowDateTime;
        uli.HighPart = fd.ftLastWriteTime.dwHighDateTime;
        lf.modTime = (uli.QuadPart - 116444736000000000ULL) / 10000000ULL;
        files.push_back(std::move(lf));
    } while (FindNextFileW(hFind, &fd));
    FindClose(hFind);
    return files;
}

std::vector<uint8_t> CreateLuaZip(const std::vector<LuaFile>& files) {
    mz_zip_archive zip{};
    if (!mz_zip_writer_init_heap(&zip, 0, 0)) {
        LOG("[LuaSync] Failed to init zip writer");
        return {};
    }
    for (auto& lf : files) {
        if (!mz_zip_writer_add_mem(&zip, lf.filename.c_str(),
                lf.content.data(), lf.content.size(), MZ_DEFAULT_COMPRESSION)) {
            LOG("[LuaSync] Failed to add %s to zip", lf.filename.c_str());
            mz_zip_writer_end(&zip);
            return {};
        }
    }
    void* buf = nullptr;
    size_t bufSize = 0;
    if (!mz_zip_writer_finalize_heap_archive(&zip, &buf, &bufSize)) {
        LOG("[LuaSync] Failed to get heap archive");
        mz_zip_writer_end(&zip);
        return {};
    }
    std::vector<uint8_t> result(static_cast<uint8_t*>(buf),
                                 static_cast<uint8_t*>(buf) + bufSize);
    mz_free(buf);
    mz_zip_writer_end(&zip);
    return result;
}

void ExtractCloudLuaArchive(const std::vector<uint8_t>& archiveData,
                            std::unordered_map<std::string, std::vector<uint8_t>>& cloudFiles,
                            const char* context) {
    if (archiveData.empty()) return;
    mz_zip_archive zip{};
    if (!mz_zip_reader_init_mem(&zip, archiveData.data(), archiveData.size(), 0)) {
        LOG("[LuaSync] %s: failed to open cloud archive: %s",
            context, mz_zip_get_error_string(mz_zip_get_last_error(&zip)));
        return;
    }

    mz_uint numFiles = mz_zip_reader_get_num_files(&zip);
    if (numFiles > kMaxZipEntries) {
        LOG("[LuaSync] %s: archive has too many entries (%u), skipping", context, numFiles);
        mz_zip_reader_end(&zip);
        return;
    }

    size_t totalExtracted = 0;
    for (mz_uint i = 0; i < numFiles; i++) {
        char fname[256];
        // Probe true name size first; miniz's silent post-clamp truncation could chop "../" and slip past IsValidLuaFilename.
        mz_uint nameLenPlusNul = mz_zip_reader_get_filename(&zip, i, nullptr, 0);
        if (nameLenPlusNul == 0) {
            LOG("[LuaSync] %s: skipping zip entry %u: corrupt or missing CDH", context, i);
            continue;
        }
        if (nameLenPlusNul > sizeof(fname)) {
            LOG("[LuaSync] %s: skipping zip entry %u: overlength filename (%u bytes)",
                context, i, nameLenPlusNul);
            continue;
        }
        mz_zip_reader_get_filename(&zip, i, fname, sizeof(fname));
        if (!IsValidLuaFilename(fname)) {
            LOG("[LuaSync] %s: skipping invalid zip entry: %s", context, fname);
            continue;
        }

        // Check declared size before allocating
        mz_zip_archive_file_stat fstat{};
        if (!mz_zip_reader_file_stat(&zip, i, &fstat)) continue;
        if (fstat.m_uncomp_size > kMaxLuaFileBytes) {
            LOG("[LuaSync] %s: skipping oversized zip entry: %s (%llu bytes)",
                context, fname, (unsigned long long)fstat.m_uncomp_size);
            continue;
        }
        if (static_cast<size_t>(fstat.m_uncomp_size) > kMaxLuaTotalBytes - totalExtracted) {
            LOG("[LuaSync] %s: total extracted size exceeds %zuMB limit, stopping",
                context, kMaxLuaTotalBytes / (1024u * 1024u));
            break;
        }

        size_t uncompSize = 0;
        void* p = mz_zip_reader_extract_to_heap(&zip, i, &uncompSize, 0);
        if (p) {
            if (uncompSize <= kMaxLuaFileBytes &&
                uncompSize <= kMaxLuaTotalBytes - totalExtracted &&
                IsValidLuaContent(static_cast<uint8_t*>(p), uncompSize)) {
                totalExtracted += uncompSize;
                cloudFiles[fname] = std::vector<uint8_t>(
                    static_cast<uint8_t*>(p), static_cast<uint8_t*>(p) + uncompSize);
            } else {
                LOG("[LuaSync] %s: skipping invalid/binary/oversized zip entry: %s", context, fname);
            }
            mz_free(p);
        }
    }
    mz_zip_reader_end(&zip);
}

// Per-file manifest entry: mod time + optional deletion time
struct ManifestEntry {
    uint64_t mod = 0;
    uint64_t del = 0;   // 0 means not deleted; del > mod means deleted
    bool isDeleted() const { return del > mod; }
};

using CloudManifest = std::unordered_map<std::string, ManifestEntry>;

// Parse manifest JSON. Handles both new format ({ "f.lua": { "mod": N, "del": N } })
// and old format ({ "f.lua": N }) for migration.
CloudManifest ParseManifest(const std::vector<uint8_t>& data) {
    CloudManifest manifest;
    if (data.empty()) return manifest;
    std::string mstr(reinterpret_cast<const char*>(data.data()), data.size());
    auto parsed = Json::Parse(mstr);
    if (parsed.type != Json::Type::Object) return manifest;
    for (auto& [key, val] : parsed.objVal) {
        ManifestEntry entry;
        if (val.type == Json::Type::Number) {
            entry.mod = static_cast<uint64_t>(val.numVal);
        } else if (val.type == Json::Type::Object) {
            if (val.has("mod")) {
                auto& m = val["mod"];
                if (m.type == Json::Type::Number)
                    entry.mod = static_cast<uint64_t>(m.numVal);
                else if (m.type == Json::Type::String)
                    entry.mod = strtoull(m.strVal.c_str(), nullptr, 10);
            }
            if (val.has("del")) {
                auto& d = val["del"];
                if (d.type == Json::Type::Number)
                    entry.del = static_cast<uint64_t>(d.numVal);
                else if (d.type == Json::Type::String)
                    entry.del = strtoull(d.strVal.c_str(), nullptr, 10);
            }
        }
        manifest[key] = entry;
    }
    return manifest;
}

std::string SerializeManifest(const CloudManifest& manifest) {
    Json::Value root = Json::Object();
    for (auto& [filename, entry] : manifest) {
        Json::Value obj = Json::Object();
        obj.objVal["mod"] = Json::String(std::to_string(entry.mod));
        if (entry.del > 0)
            obj.objVal["del"] = Json::String(std::to_string(entry.del));
        root.objVal[filename] = obj;
    }
    return Json::Stringify(root);
}

uint64_t NowUnix() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::seconds>(
        std::chrono::system_clock::now().time_since_epoch()).count());
}

} // namespace

bool IsSelfUnlockingLua(const std::string& filePath, uint32_t appId) {
    std::ifstream ifs(FileUtil::Utf8ToPath(filePath));
    if (!ifs.is_open()) return false;

    // Build the two markers: "addappid(12345)" and "addappid(12345,"
    std::string markerExact = "addappid(" + std::to_string(appId) + ")";
    std::string markerArgs  = "addappid(" + std::to_string(appId) + ",";

    std::string line;
    while (std::getline(ifs, line)) {
        size_t start = 0;
        while (start < line.size() && (line[start] == ' ' || line[start] == '\t'))
            ++start;

        // Skip commented-out lines
        if (start + 1 < line.size() && line[start] == '-' && line[start + 1] == '-')
            continue;

        std::string_view sv(line.data() + start, line.size() - start);
        if (sv.starts_with(markerExact) || sv.starts_with(markerArgs))
            return true;
    }

    return false;
}

void SyncLuaFiles(const std::string& steamPath, uint32_t accountId,
                  const LuaSyncCallbacks& callbacks) {
    if (!CloudStorage::IsCloudActive()) {
        LOG("[LuaSync] Cloud not active, skipping lua sync");
        return;
    }
    if (!accountId) {
        LOG("[LuaSync] No account ID yet, skipping lua sync");
        return;
    }

    std::string luaDir = steamPath + "config\\stplug-in\\";
    uint64_t now = NowUnix();

    auto manifestData = CloudStorage::RetrieveBlob(accountId, LUA_SYNC_APPID, "LuaManifest.json");
    auto cloudManifest = ParseManifest(manifestData);

    bool hasAlive = false;
    for (auto& [f, e] : cloudManifest) { if (!e.isDeleted()) { hasAlive = true; break; } }
    std::unordered_map<std::string, std::vector<uint8_t>> cloudFiles;
    if (hasAlive) {
        auto archiveData = CloudStorage::RetrieveBlob(accountId, LUA_SYNC_APPID, "LuaArchive.zip");
        ExtractCloudLuaArchive(archiveData, cloudFiles, "SyncLuaFiles");
    }

    auto localFiles = ReadLocalLuaFiles(steamPath);
    std::unordered_map<std::string, uint64_t> localByName;
    for (auto& lf : localFiles) localByName[lf.filename] = lf.modTime;

    int extracted = 0, addedToCloud = 0;
    bool manifestChanged = false;

    // Extract cloud luas missing locally; never delete or tombstone.
    for (auto& [filename, entry] : cloudManifest) {
        if (!IsValidLuaFilename(filename)) {
            LOG("[LuaSync] Skipping invalid manifest entry: %s", filename.c_str());
            continue;
        }
        bool onDisk = localByName.count(filename) > 0;

        if (!onDisk) {
            auto it = cloudFiles.find(filename);
            if (it != cloudFiles.end()) {
                std::error_code ec;
                std::filesystem::create_directories(FileUtil::Utf8ToPath(luaDir), ec);
                std::string destPath = luaDir + filename;
                if (FileUtil::AtomicWriteBinary(destPath, it->second.data(), it->second.size())) {
                    localByName[filename] = entry.mod;
                    extracted++;
                    LOG("[LuaSync] Extracted new lua: %s (%zu bytes)", filename.c_str(), it->second.size());
                } else {
                    LOG("[LuaSync] Failed to extract lua %s", filename.c_str());
                }
            }
        }
    }

    if (extracted > 0) {
        localFiles = ReadLocalLuaFiles(steamPath);
        localByName.clear();
        for (auto& lf : localFiles) localByName[lf.filename] = lf.modTime;

        for (auto& lf : localFiles) {
            auto dot = lf.filename.rfind('.');
            if (dot != std::string::npos) {
                uint32_t appId = (uint32_t)strtoul(lf.filename.substr(0, dot).c_str(), nullptr, 10);
                if (appId) {
                    std::string luaPath = luaDir + lf.filename;
                    if (IsSelfUnlockingLua(luaPath, appId) && callbacks.addNamespaceApp)
                        callbacks.addNamespaceApp(appId);
                }
            }
        }

        if (callbacks.onNewNamespaceApps)
            callbacks.onNewNamespaceApps();
    }

    // Propagate local additions up; never remove or tombstone entries.
    for (auto& [filename, modTime] : localByName) {
        if (cloudManifest.find(filename) == cloudManifest.end()) {
            cloudManifest[filename] = { modTime, 0 };
            addedToCloud++;
            manifestChanged = true;
        }
    }

    bool needUpload = manifestChanged || extracted > 0;
    if (!needUpload && cloudManifest.empty() && !localFiles.empty()) {
        needUpload = true;
        LOG("[LuaSync] Cloud empty, seeding %zu lua files", localFiles.size());
        for (auto& lf : localFiles)
            cloudManifest[lf.filename] = { lf.modTime, 0 };
    }

    if (needUpload) {
        // Archive = union of cloud archive and local luas; local bytes win on collision.
        std::unordered_map<std::string, std::vector<uint8_t>> unionFiles = cloudFiles;
        for (auto& lf : localFiles)
            unionFiles[lf.filename] = lf.content;

        std::vector<LuaFile> archiveFiles;
        archiveFiles.reserve(unionFiles.size());
        for (auto& [filename, content] : unionFiles) {
            if (cloudManifest.count(filename) == 0) continue;
            LuaFile lf;
            lf.filename = filename;
            lf.content = content;
            lf.modTime = cloudManifest[filename].mod;
            archiveFiles.push_back(std::move(lf));
        }

        if (!archiveFiles.empty()) {
            auto zipData = CreateLuaZip(archiveFiles);
            if (!zipData.empty()) {
                CloudStorage::StoreBlob(accountId, LUA_SYNC_APPID,
                    "LuaArchive.zip", zipData.data(), zipData.size());
                LOG("[LuaSync] Uploaded archive (union): %zu files, %zu bytes zip",
                    archiveFiles.size(), zipData.size());
            }
        }

        std::string manifestStr = SerializeManifest(cloudManifest);
        CloudStorage::StoreBlob(accountId, LUA_SYNC_APPID, "LuaManifest.json",
            reinterpret_cast<const uint8_t*>(manifestStr.data()), manifestStr.size());
    }

    std::unordered_set<std::string> newFiles;
    for (auto& [filename, entry] : cloudManifest) {
        if (!entry.isDeleted()) newFiles.insert(filename);
    }
    WriteSyncState(steamPath, now, newFiles);

    LOG("[LuaSync] Sync complete: %d extracted, %d added to cloud (union, grow-only)",
        extracted, addedToCloud);
}

void UploadLuaOnShutdown(const std::string& steamPath, uint32_t accountId) {
    if (!CloudStorage::IsCloudActive()) return;
    if (!accountId) return;

    uint64_t now = NowUnix();

    auto manifestData = CloudStorage::RetrieveBlob(accountId, LUA_SYNC_APPID, "LuaManifest.json");
    auto cloudManifest = ParseManifest(manifestData);

    bool hasCloudAlive = false;
    for (auto& [f, e] : cloudManifest) { if (!e.isDeleted()) { hasCloudAlive = true; break; } }
    std::unordered_map<std::string, std::vector<uint8_t>> cloudFiles;
    if (hasCloudAlive) {
        auto archiveData = CloudStorage::RetrieveBlob(accountId, LUA_SYNC_APPID, "LuaArchive.zip");
        ExtractCloudLuaArchive(archiveData, cloudFiles, "UploadLuaOnShutdown");
    }

    auto localFiles = ReadLocalLuaFiles(steamPath);
    std::unordered_map<std::string, uint64_t> localByName;
    for (auto& lf : localFiles) localByName[lf.filename] = lf.modTime;

    bool changed = false;

    // Add new local files to the manifest; never tombstone.
    for (auto& [filename, modTime] : localByName) {
        if (cloudManifest.find(filename) == cloudManifest.end()) {
            cloudManifest[filename] = { modTime, 0 };
            changed = true;
        }
    }

    if (!changed && !cloudManifest.empty()) {
        LOG("[LuaSync] Shutdown: no changes to upload");
        std::unordered_set<std::string> newFiles;
        for (auto& [f, e] : cloudManifest) { if (!e.isDeleted()) newFiles.insert(f); }
        WriteSyncState(steamPath, now, newFiles);
        return;
    }

    // Archive = union of cloud archive and local luas.
    std::unordered_map<std::string, std::vector<uint8_t>> unionFiles = cloudFiles;
    for (auto& lf : localFiles)
        unionFiles[lf.filename] = lf.content;

    std::vector<LuaFile> archiveFiles;
    archiveFiles.reserve(unionFiles.size());
    for (auto& [filename, content] : unionFiles) {
        auto it = cloudManifest.find(filename);
        if (it == cloudManifest.end() || it->second.isDeleted()) continue;
        LuaFile lf;
        lf.filename = filename;
        lf.content = content;
        lf.modTime = it->second.mod;
        archiveFiles.push_back(std::move(lf));
    }

    if (!archiveFiles.empty()) {
        auto zipData = CreateLuaZip(archiveFiles);
        if (!zipData.empty()) {
            CloudStorage::StoreBlob(accountId, LUA_SYNC_APPID,
                "LuaArchive.zip", zipData.data(), zipData.size());
        }
    }

    std::string manifestStr = SerializeManifest(cloudManifest);
    CloudStorage::StoreBlob(accountId, LUA_SYNC_APPID, "LuaManifest.json",
        reinterpret_cast<const uint8_t*>(manifestStr.data()), manifestStr.size());

    std::unordered_set<std::string> newFiles;
    for (auto& [f, e] : cloudManifest) { if (!e.isDeleted()) newFiles.insert(f); }
    WriteSyncState(steamPath, now, newFiles);

    LOG("[LuaSync] Shutdown upload (union): %zu archived, %zu total manifest entries",
        archiveFiles.size(), cloudManifest.size());
}

} // namespace CloudIntercept
