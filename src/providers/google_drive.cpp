#include <algorithm>
#include <cctype>
#include "google_drive_provider.h"
#include "file_util.h"
#include "http_util.h"
#include "json.h"
#include "log.h"

#include <thread>
#include <chrono>
#include <filesystem>
#include <random>
#include <fstream>
#include <sstream>
#include <atomic>
#include <mutex>
#include <vector>

#ifdef _WIN32
#include <bcrypt.h>
#pragma comment(lib, "bcrypt.lib")
#endif

using HttpUtil::UrlEncode;
using HttpUtil::Iso8601ToUnix;
using HttpUtil::UnixToIso8601;
using HttpUtil::HttpResp;

namespace {
std::mutex g_gdriveSharedMtx;
std::string g_gdriveSharedAccountKey;
std::unordered_map<std::string, std::string> g_gdriveSharedFolders;
std::unordered_map<std::string, std::string> g_gdriveSharedFiles;
} // namespace

GoogleDriveProvider::GoogleDriveProvider() = default;

bool GoogleDriveProvider::Init(const std::string& configPath) {
    bool ok = CloudProviderBase::Init(configPath);
    if (ok) {
        {
            std::lock_guard<std::mutex> lk(g_gdriveSharedMtx);
            if (g_gdriveSharedAccountKey == configPath) {
                std::lock_guard<std::recursive_mutex> flk(m_folderMtx);
                m_folders = g_gdriveSharedFolders;
                m_files = g_gdriveSharedFiles;
            } else {
                g_gdriveSharedAccountKey = configPath;
                g_gdriveSharedFolders.clear();
                g_gdriveSharedFiles.clear();
            }
        }
        if (!configPath.empty()) {
            std::error_code ec;
            auto parent = FileUtil::Utf8ToPath(configPath).parent_path();
            if (!parent.empty()) {
                m_idCachePath = FileUtil::PathToUtf8(parent / "gdrive_id_cache.json");
                LoadPersistentIdCache();
            }
        }
    }
    return ok;
}

void GoogleDriveProvider::Shutdown() {
    SavePersistentIdCache();
    CloudProviderBase::Shutdown();
}

void GoogleDriveProvider::LoadPersistentIdCache() {
    if (m_idCachePath.empty()) return;
    std::ifstream f(FileUtil::Utf8ToPath(m_idCachePath), std::ios::binary);
    if (!f) return;
    std::ostringstream ss;
    ss << f.rdbuf();
    auto root = Json::Parse(ss.str());
    if (root.type != Json::Type::Object) return;

    const auto& folders = root["folders"];
    const auto& files = root["files"];
    std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    if (folders.type == Json::Type::Object) {
        for (const auto& [k, v] : folders.objVal) {
            std::string id = v.str();
            if (!k.empty() && !id.empty()) {
                m_folders.emplace(k, id);
                g_gdriveSharedFolders.emplace(k, id);
            }
        }
    }
    if (files.type == Json::Type::Object) {
        for (const auto& [k, v] : files.objVal) {
            std::string id = v.str();
            if (!k.empty() && !id.empty()) {
                m_files.emplace(k, id);
                g_gdriveSharedFiles.emplace(k, id);
            }
        }
    }
    LOG("[GDrive] Loaded persistent ID cache: %zu folders, %zu files",
        m_folders.size(), m_files.size());
}

void GoogleDriveProvider::SavePersistentIdCache() {
    if (m_idCachePath.empty() || !m_idCacheDirty.exchange(false)) return;
    Json::Value root = Json::Object();
    Json::Value folders = Json::Object();
    Json::Value files = Json::Object();
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        for (const auto& [k, v] : m_folders) {
            folders.objVal[k] = Json::String(v);
        }
        // Cap file cache entries to keep cache file lightweight
        size_t fileCount = 0;
        for (const auto& [k, v] : m_files) {
            if (++fileCount > 4000) break;
            files.objVal[k] = Json::String(v);
        }
    }
    root.objVal["folders"] = std::move(folders);
    root.objVal["files"] = std::move(files);
    std::string payload = Json::Stringify(root);
    auto target = FileUtil::Utf8ToPath(m_idCachePath);
    auto tmp = FileUtil::Utf8ToPath(m_idCachePath + ".tmp");
    std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
    if (!out) return;
    out.write(payload.data(), static_cast<std::streamsize>(payload.size()));
    out.close();
    std::error_code ec;
    std::filesystem::rename(tmp, target, ec);
    if (ec) {
        std::filesystem::copy_file(tmp, target, std::filesystem::copy_options::overwrite_existing, ec);
        std::filesystem::remove(tmp, ec);
    }
}

// clasp (Google's Apps Script CLI) fallback OAuth credentials (used only if no custom client_id is configured)
static constexpr const char* CLIENT_ID =
    "1072944905499-vm2v2i5dvn0a0d2o4ca36i1vge8cvbn0.apps.googleusercontent.com";
static constexpr const char* CLIENT_SECRET = "v6V3fKV_zWU7iw1DrpO1rknX";

std::string GoogleDriveProvider::BuildRefreshBody(const std::string& refreshToken) const {
    std::string cid;
    std::string csec;
    {
        std::lock_guard<std::mutex> lock(m_mtx);
        cid = m_tok.clientId;
        csec = m_tok.clientSecret;
    }
    if (cid.empty()) {
        cid = CLIENT_ID;
        csec = CLIENT_SECRET;
    }
    std::string body = "client_id=" + UrlEncode(cid);
    if (!csec.empty()) {
        body += "&client_secret=" + UrlEncode(csec);
    }
    body += "&refresh_token=" + UrlEncode(refreshToken) + "&grant_type=refresh_token";
    return body;
}

bool GoogleDriveProvider::IsRateLimited(int status, const std::string& body) const {
    if (status == 429 || status == 500 || status == 502 || status == 503 || status == 504) return true;
    if (status != 403) return false;
    // userRateLimitExceeded / rateLimitExceeded / sharingRateLimitExceeded / quotaExceeded
    std::string lower;
    lower.reserve(body.size());
    for (char c : body) lower.push_back((char)tolower((unsigned char)c));
    return lower.find("ratelimitexceeded") != std::string::npos ||
           lower.find("quotaexceeded") != std::string::npos;
}

std::string GoogleDriveProvider::EscapeQuery(const std::string& s) const {
    std::string out;
    for (char c : s) {
        if (c == '\'') out += "\\'";
        else if (c == '\\') out += "\\\\";
        else if (c == '\"') out += "\\\"";
        else out += c;
    }
    return out;
}

std::string GoogleDriveProvider::BuildChildCacheKey(const std::string& parentId,
                                                     const std::string& name) const {
    if (parentId.empty() || name.empty()) return {};
    return parentId + "/" + name;
}

void GoogleDriveProvider::CacheFolderChild(const std::string& parentId,
                                            const std::string& name,
                                            const std::string& id) {
    auto key = BuildChildCacheKey(parentId, name);
    if (key.empty() || id.empty()) return;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it == m_folders.end() || it->second != id) {
            m_folders[key] = id;
            m_idCacheDirty.store(true, std::memory_order_relaxed);
        }
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    g_gdriveSharedFolders[key] = id;
}

void GoogleDriveProvider::CacheFileChild(const std::string& parentId,
                                          const std::string& name,
                                          const std::string& id) {
    if (!id.empty()) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto sit = m_snaps.find(parentId);
        if (sit != m_snaps.end()) sit->second.byName[name] = {id};
    }
    auto key = BuildChildCacheKey(parentId, name);
    if (key.empty() || id.empty()) return;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_files.find(key);
        if (it == m_files.end() || it->second != id) {
            m_files[key] = id;
            m_idCacheDirty.store(true, std::memory_order_relaxed);
        }
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    g_gdriveSharedFiles[key] = id;
}

void GoogleDriveProvider::InvalidateFolderChild(const std::string& parentId,
                                                 const std::string& name) {
    auto key = BuildChildCacheKey(parentId, name);
    if (key.empty()) return;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        if (m_folders.erase(key) > 0) m_idCacheDirty.store(true, std::memory_order_relaxed);
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    g_gdriveSharedFolders.erase(key);
}

void GoogleDriveProvider::InvalidateFileChild(const std::string& parentId,
                                               const std::string& name) {
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto sit = m_snaps.find(parentId);
        if (sit != m_snaps.end()) sit->second.byName.erase(name);
    }
    auto key = BuildChildCacheKey(parentId, name);
    if (key.empty()) return;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        if (m_files.erase(key) > 0) m_idCacheDirty.store(true, std::memory_order_relaxed);
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    g_gdriveSharedFiles.erase(key);
}

void GoogleDriveProvider::InvalidateFilesInFolder(const std::string& folderId) {
    if (folderId.empty()) return;
    std::string prefix = folderId + "/";
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        for (auto it = m_files.begin(); it != m_files.end(); ) {
            if (it->first.rfind(prefix, 0) == 0) it = m_files.erase(it);
            else ++it;
        }
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    for (auto it = g_gdriveSharedFiles.begin(); it != g_gdriveSharedFiles.end(); ) {
        if (it->first.rfind(prefix, 0) == 0) it = g_gdriveSharedFiles.erase(it);
        else ++it;
    }
}

std::string GoogleDriveProvider::GetCachedFileId(const std::string& name,
                                                  const std::string& folderId) {
    auto key = BuildChildCacheKey(folderId, name);
    if (key.empty()) return {};
    std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
    auto it = m_files.find(key);
    return it == m_files.end() ? std::string() : it->second;
}

void GoogleDriveProvider::InvalidateFolderById(const std::string& folderId) {
    std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
    for (auto it = m_folders.begin(); it != m_folders.end(); ) {
        if (it->second == folderId) {
            LOG("[GDrive] Cache invalidate: %s -> %s", it->first.c_str(), it->second.c_str());
            it = m_folders.erase(it);
        } else {
            ++it;
        }
    }

    std::string prefix = folderId + "/";
    for (auto it = m_folders.begin(); it != m_folders.end(); ) {
        if (it->first.rfind(prefix, 0) == 0) {
            it = m_folders.erase(it);
        } else {
            ++it;
        }
    }

    for (auto it = m_files.begin(); it != m_files.end(); ) {
        if (it->first.rfind(prefix, 0) == 0) {
            it = m_files.erase(it);
        } else {
            ++it;
        }
    }
    std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
    for (auto it = g_gdriveSharedFolders.begin(); it != g_gdriveSharedFolders.end(); ) {
        if (it->second == folderId || it->first.rfind(prefix, 0) == 0) it = g_gdriveSharedFolders.erase(it);
        else ++it;
    }
    for (auto it = g_gdriveSharedFiles.begin(); it != g_gdriveSharedFiles.end(); ) {
        if (it->first.rfind(prefix, 0) == 0) it = g_gdriveSharedFiles.erase(it);
        else ++it;
    }
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::FindDriveFolderStatus(
    const std::string& name, const std::string& parentId, std::string* outId) {
    std::string q = "name='" + EscapeQuery(name) + "'"
                    " and mimeType='application/vnd.google-apps.folder'"
                    " and trashed=false";
    if (parentId.empty()) q += " and 'root' in parents";
    else q += " and '" + EscapeQuery(parentId) + "' in parents";

    auto r = ApiGet("/drive/v3/files?q=" + UrlEncode(q) +
                    "&fields=files(id,createdTime)&orderBy=createdTime&pageSize=10");
    if (r.status == 404 && !parentId.empty()) {
        InvalidateFolderById(parentId);
        return LookupStatus::Missing;
    }
    if (r.status != 200) return LookupStatus::Error;
    auto j = Json::Parse(r.body);
    auto& files = j["files"];
    if (files.size() == 0) {
        InvalidateFolderChild(parentId, name);
        return LookupStatus::Missing;
    }
    if (files.size() > 1) {
        LOG("[GDrive] FindDriveFolderStatus '%s' parent=%s: found %zu results (T%zu)",
            name.c_str(), parentId.c_str(), files.size(),
            std::hash<std::thread::id>{}(std::this_thread::get_id()) % 10000);
        for (size_t i = 0; i < files.size(); ++i) {
            LOG("[GDrive]   [%zu] id=%s created=%s", i,
                files[i]["id"].str().c_str(),
                files[i]["createdTime"].str().c_str());
        }
    }
    // Keep the oldest folder (first by createdTime ascending)
    std::string keepId = files[(size_t)0]["id"].str();
    // Merge duplicate folders (can appear from cross-machine eventual consistency).
    // Never delete: move children to kept folder, rename empty dup.
    for (size_t i = 1; i < files.size(); ++i) {
        std::string dupId = files[i]["id"].str();
        LOG("[GDrive] Merging duplicate folder '%s' (id=%s into %s)",
            name.c_str(), dupId.c_str(), keepId.c_str());
        MergeDuplicateFolder(keepId, dupId, name, parentId);
    }
    CacheFolderChild(parentId, name, keepId);
    if (outId) *outId = keepId;
    return LookupStatus::Exists;
}

std::string GoogleDriveProvider::FindDriveFolder(const std::string& name,
                                                  const std::string& parentId) {
    std::string id;
    return FindDriveFolderStatus(name, parentId, &id) == LookupStatus::Exists ? id : std::string();
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::LookupRootFolder(std::string* outId) {
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find("root");
        if (it != m_folders.end()) {
            if (outId) *outId = it->second;
            return LookupStatus::Exists;
        }
    }

    std::string id;
    auto status = FindDriveFolderStatus("CloudRedirect", "", &id);
    if (status == LookupStatus::Exists) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders["root"] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders["root"] = id; }
        if (outId) *outId = id;
    }
    return status;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::LookupAccountFolder(uint32_t accountId,
                                                                            std::string* outId) {
    static constexpr auto kNegativeCacheTTL = std::chrono::minutes(5);
    std::string key = "acct_" + std::to_string(accountId);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) {
            if (outId) *outId = it->second;
            return LookupStatus::Exists;
        }
        auto neg = m_missingFolders.find(key);
        if (neg != m_missingFolders.end()) {
            if (std::chrono::steady_clock::now() - neg->second < kNegativeCacheTTL)
                return LookupStatus::Missing;
            m_missingFolders.erase(neg);
        }
    }

    std::string rootId;
    auto rootStatus = LookupRootFolder(&rootId);
    if (rootStatus != LookupStatus::Exists) return rootStatus;

    std::string id;
    auto status = FindDriveFolderStatus(std::to_string(accountId), rootId, &id);
    if (status == LookupStatus::Exists) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        if (outId) *outId = id;
    } else if (status == LookupStatus::Missing) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_missingFolders[key] = std::chrono::steady_clock::now();
    }
    return status;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::LookupAppFolder(uint32_t accountId,
                                                                        uint32_t appId,
                                                                        std::string* outId) {
    static constexpr auto kNegativeCacheTTL = std::chrono::minutes(5);
    std::string key = "app_" + std::to_string(accountId) + "_" + std::to_string(appId);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) {
            if (outId) *outId = it->second;
            return LookupStatus::Exists;
        }
        auto neg = m_missingFolders.find(key);
        if (neg != m_missingFolders.end()) {
            if (std::chrono::steady_clock::now() - neg->second < kNegativeCacheTTL)
                return LookupStatus::Missing;
            m_missingFolders.erase(neg); // expired
        }
    }

    std::string accountFolder;
    auto accountStatus = LookupAccountFolder(accountId, &accountFolder);
    if (accountStatus != LookupStatus::Exists) return accountStatus;

    std::string id;
    auto status = FindDriveFolderStatus(std::to_string(appId), accountFolder, &id);
    if (status == LookupStatus::Exists) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        if (outId) *outId = id;
    } else if (status == LookupStatus::Missing) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_missingFolders[key] = std::chrono::steady_clock::now();
    }
    return status;
}

std::string GoogleDriveProvider::CreateDriveFolder(const std::string& name,
                                                    const std::string& parentId) {
    auto meta = Json::Object();
    meta.objVal["name"] = Json::String(name);
    meta.objVal["mimeType"] = Json::String("application/vnd.google-apps.folder");
    if (!parentId.empty()) {
        auto arr = Json::Array();
        arr.arrVal.push_back(Json::String(parentId));
        meta.objVal["parents"] = std::move(arr);
    }
    LOG("[GDrive] CreateFolder '%s' under parent=%s (T%zu)",
        name.c_str(), parentId.empty() ? "root" : parentId.c_str(),
        std::hash<std::thread::id>{}(std::this_thread::get_id()) % 10000);
    auto r = ApiRequest("POST", "/drive/v3/files?fields=id", Json::Stringify(meta));
    if (r.status < 200 || r.status >= 300) {
        LOG("[GDrive] CreateFolder '%s' failed: HTTP %d", name.c_str(), r.status);
        return {};
    }
    auto id = Json::Parse(r.body)["id"].str();
    LOG("[GDrive] CreateFolder '%s' -> %s (HTTP %d)", name.c_str(), id.c_str(), r.status);
    return id;
}

std::string GoogleDriveProvider::GetRootFolder() {
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find("root");
        if (it != m_folders.end()) return it->second;
    }
    std::string id;
    if (LookupRootFolder(&id) == LookupStatus::Exists) {
        if (!id.empty()) {
            std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
            m_folders["root"] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders["root"] = id; }
        }
        return id;
    }
    // Serialize folder creation to prevent duplicate folders from concurrent workers
    std::lock_guard<std::recursive_mutex> createLock(m_folderCreateMtx);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find("root");
        if (it != m_folders.end()) return it->second;
    }
    id = CreateDriveFolder("CloudRedirect", "");
    if (!id.empty()) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders["root"] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders["root"] = id; }
    }
    return id;
}

std::string GoogleDriveProvider::GetAccountFolder(uint32_t accountId) {
    std::string key = "acct_" + std::to_string(accountId);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) return it->second;
    }
    std::string id;
    if (LookupAccountFolder(accountId, &id) == LookupStatus::Exists) {
        if (!id.empty()) {
            std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
            m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        }
        return id;
    }
    // Serialize folder creation to prevent duplicate folders from concurrent workers
    std::lock_guard<std::recursive_mutex> createLock(m_folderCreateMtx);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) return it->second;
    }
    auto root = GetRootFolder();
    if (root.empty()) return {};
    std::string name = std::to_string(accountId);
    id = CreateDriveFolder(name, root);
    if (!id.empty()) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        m_missingFolders.erase(key);
    }
    return id;
}

std::string GoogleDriveProvider::GetAppFolder(uint32_t accountId, uint32_t appId) {
    std::string key = "app_" + std::to_string(accountId) + "_" + std::to_string(appId);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) return it->second;
    }
    std::string id;
    if (LookupAppFolder(accountId, appId, &id) == LookupStatus::Exists) {
        if (!id.empty()) {
            std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
            m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        }
        return id;
    }
    // Serialize folder creation to prevent duplicate folders from concurrent workers
    std::lock_guard<std::recursive_mutex> createLock(m_folderCreateMtx);
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find(key);
        if (it != m_folders.end()) return it->second;
    }
    auto acctFolder = GetAccountFolder(accountId);
    if (acctFolder.empty()) return {};
    std::string name = std::to_string(appId);
    id = CreateDriveFolder(name, acctFolder);
    if (!id.empty()) {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders[key] = id;
        { std::lock_guard<std::mutex> slk(g_gdriveSharedMtx); g_gdriveSharedFolders[key] = id; }
        m_missingFolders.erase(key);
    }
    return id;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::ResolveSubfolders(
    const std::string& parentId, const std::string& relDir, std::string* outId, bool create) {
    if (relDir.empty()) {
        if (outId) *outId = parentId;
        return LookupStatus::Exists;
    }

    // Hold the creation mutex only during CreateDriveFolder; FindDriveFolder (network
    // I/O) runs unlocked so threads can resolve existing folders concurrently.
    std::unique_lock<std::recursive_mutex> createLock(m_folderCreateMtx, std::defer_lock);

    std::string current = parentId;
    size_t start = 0;
    while (start < relDir.size()) {
        size_t slash = relDir.find('/', start);
        std::string seg = (slash != std::string::npos) ?
            relDir.substr(start, slash - start) : relDir.substr(start);
        if (!seg.empty()) {
            std::string cacheKey = BuildChildCacheKey(current, seg);

            {
                std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
                auto it = m_folders.find(cacheKey);
                if (it != m_folders.end()) {
                    current = it->second;
                    start = (slash != std::string::npos) ? slash + 1 : relDir.size();
                    continue;
                }
            }

            std::string id;
            LookupStatus findSt = FindDriveFolderStatus(seg, current, &id);
            if (findSt == LookupStatus::Error) {
                return LookupStatus::Error;
            }
            if (findSt == LookupStatus::Missing) {
                if (!create) return LookupStatus::Missing;
                if (!createLock.owns_lock()) createLock.lock();
                // Re-check cache after acquiring the creation lock.
                {
                    std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
                    auto it = m_folders.find(cacheKey);
                    if (it != m_folders.end()) {
                        current = it->second;
                        start = (slash != std::string::npos) ? slash + 1 : relDir.size();
                        continue;
                    }
                }
                id = CreateDriveFolder(seg, current);
            }
            if (id.empty()) return LookupStatus::Error;

            CacheFolderChild(current, seg, id);
            current = id;
        }
        start = (slash != std::string::npos) ? slash + 1 : relDir.size();
    }
    if (outId) *outId = current;
    return LookupStatus::Exists;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::ResolveGenericPath(
    const std::string& path,
    std::string& outParentId,
    std::string& outLeafName,
    bool create) {
    if (path.empty()) return LookupStatus::Error;
    std::string rootId;
    if (create) {
        rootId = GetRootFolder();
        if (rootId.empty()) return LookupStatus::Error;
    } else {
        auto rs = LookupRootFolder(&rootId);
        if (rs != LookupStatus::Exists) return rs;
    }

    size_t lastSlash = path.rfind('/');
    if (lastSlash == std::string::npos) {
        outParentId = rootId;
        outLeafName = path;
        return LookupStatus::Exists;
    }

    std::string dirPart = path.substr(0, lastSlash);
    outLeafName = path.substr(lastSlash + 1);
    if (outLeafName.empty()) return LookupStatus::Error;
    return ResolveSubfolders(rootId, dirPart, &outParentId, create);
}

std::vector<GoogleDriveProvider::DriveFileInfo>
GoogleDriveProvider::ListFolder(const std::string& folderId, bool* ok) {
    std::vector<DriveFileInfo> result;
    if (ok) *ok = false;

    std::string q = "'" + EscapeQuery(folderId) + "' in parents and trashed=false";
    std::string baseUrl = "/drive/v3/files?q=" + UrlEncode(q) +
        "&fields=nextPageToken,files(id,name,mimeType,modifiedTime,size)&pageSize=1000";
    std::string pageToken;
    bool firstPage = true;

    do {
        std::string url = baseUrl;
        if (!pageToken.empty())
            url += "&pageToken=" + UrlEncode(pageToken);

        auto r = ApiGet(url);
        if (r.status == 404) {
            InvalidateFolderById(folderId);
            // First-page 404 = empty listing. Mid-pagination 404 means the
            // folder vanished between pages; partial result is unsafe to
            // mark complete, so report failure.
            if (firstPage) {
                if (ok) *ok = true;
            } else {
                LOG("[GDrive] ListFolder %s: mid-pagination 404; folder removed "
                    "between pages, reporting listing failure", folderId.c_str());
                // *ok remains false
            }
            return result;
        }
        if (r.status != 200) return result;
        firstPage = false;

        auto j = Json::Parse(r.body);
        auto& files = j["files"];
        for (size_t i = 0; i < files.size(); ++i) {
            DriveFileInfo df;
            df.id = files[i]["id"].str();
            df.name = files[i]["name"].str();
            df.modifiedTime = Iso8601ToUnix(files[i]["modifiedTime"].str());
            auto sizeStr = files[i]["size"].str();
            df.size = sizeStr.empty() ? 0 : strtoll(sizeStr.c_str(), nullptr, 10);
            df.isFolder = files[i]["mimeType"].str() == "application/vnd.google-apps.folder";
            result.push_back(std::move(df));
        }

        pageToken = j["nextPageToken"].str();
    } while (!pageToken.empty());

    std::unordered_map<std::string, size_t> fileCounts;
    fileCounts.reserve(result.size());
    for (const auto& item : result) {
        if (item.isFolder) continue;
        ++fileCounts[item.name];
    }
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        InvalidateFilesInFolder(folderId);
        FolderSnap snap;
        snap.at = std::chrono::steady_clock::now();
        for (const auto& item : result)
            if (!item.isFolder) snap.byName[item.name].push_back(item.id);
        m_snaps[folderId] = std::move(snap);
        for (const auto& item : result) {
            if (item.isFolder) continue;
            if (fileCounts[item.name] != 1) continue;
            auto key = BuildChildCacheKey(folderId, item.name);
            if (!key.empty()) m_files[key] = item.id;
        }
    }

    if (ok) *ok = true;
    return result;
}

static constexpr int MAX_RECURSION_DEPTH = 32;

bool GoogleDriveProvider::ListRecursive(const std::string& folderId, const std::string& prefix,
                                          std::vector<RemoteFile>& out,
                                          bool* outComplete, int depth) {
    if (depth >= MAX_RECURSION_DEPTH) {
        LOG("[GDrive] ListRecursive: max depth %d reached at %s, stopping",
            MAX_RECURSION_DEPTH, prefix.c_str());
        // Cap reached: not an error, but mark incomplete so destructive
        // prunes are suppressed.
        if (outComplete) *outComplete = false;
        return true;
    }
    bool ok = false;
    auto items = ListFolder(folderId, &ok);
    if (!ok) return false;
    for (auto& item : items) {
        std::string path = prefix.empty() ? item.name : prefix + "/" + item.name;
        if (item.isFolder) {
            if (!ListRecursive(item.id, path, out, outComplete, depth + 1)) return false;
        } else {
            out.push_back({item.id, path, item.modifiedTime, item.size});
        }
    }
    return true;
}

std::optional<std::vector<uint8_t>>
GoogleDriveProvider::DownloadFileById(const std::string& fileId) {
    auto r = ApiGet("/drive/v3/files/" + fileId + "?alt=media");
    if (r.status != 200) {
        LOG("[GDrive] DownloadFileById: HTTP %d", r.status);
        return std::nullopt;
    }
    return std::vector<uint8_t>(r.body.begin(), r.body.end());
}

bool GoogleDriveProvider::LoadFolderTree() {
    using namespace std::chrono;
    {
        std::lock_guard<std::mutex> lk(m_treeMtx);
        if (m_treeLoaded && steady_clock::now() - m_treeLoadedAt < seconds(60)) return true;
    }
    std::unordered_map<std::string, std::pair<std::string, std::string>> tree;
    std::string baseUrl = "/drive/v3/files?q=" +
        UrlEncode("mimeType='application/vnd.google-apps.folder' and trashed=false") +
        "&fields=nextPageToken,files(id,name,parents)&pageSize=1000";
    std::string pageToken;
    int pages = 0;
    do {
        std::string url = baseUrl;
        if (!pageToken.empty()) url += "&pageToken=" + UrlEncode(pageToken);
        auto r = ApiGet(url);
        if (r.status != 200) return false;
        auto j = Json::Parse(r.body);
        auto& files = j["files"];
        for (size_t i = 0; i < files.size(); ++i) {
            std::pair<std::string, std::string> info;
            info.first = files[i]["name"].str();
            auto& parents = files[i]["parents"];
            if (parents.size() > 0) info.second = parents[(size_t)0].str();
            tree[files[i]["id"].str()] = std::move(info);
        }
        pageToken = j["nextPageToken"].str();
    } while (!pageToken.empty() && ++pages < 20);

    std::lock_guard<std::mutex> lk(m_treeMtx);
    for (auto& kv : tree) m_treeInfo[kv.first] = std::move(kv.second);
    m_treeLoaded = true;
    m_treeLoadedAt = steady_clock::now();
    return true;
}

std::vector<ICloudProvider::SearchHit>
GoogleDriveProvider::SearchByName(const std::string& filename, bool* outSupported, bool fetchContent) {
    if (outSupported) *outSupported = true;
    std::vector<SearchHit> hits;

    // Per-folder-id name resolution with a tiny local cache (account/app
    // folders repeat across hits). Returns "" on failure.
    bool treeTried = false;
    auto getFolder = [&](const std::string& id) -> std::pair<std::string, std::string> {
        if (!treeTried) {
            treeTried = true;
            LoadFolderTree();   // one bulk query instead of a GET per folder
        }
        {
            std::lock_guard<std::mutex> lk(m_treeMtx);
            auto it = m_treeInfo.find(id);
            if (it != m_treeInfo.end()) return it->second;
        }
        auto r = ApiGet("/drive/v3/files/" + id + "?fields=name,parents");
        std::pair<std::string, std::string> info;
        if (r.status == 200) {
            auto j = Json::Parse(r.body);
            info.first = j["name"].str();
            auto& parents = j["parents"];
            if (parents.size() > 0) info.second = parents[(size_t)0].str();
        }
        std::lock_guard<std::mutex> lk(m_treeMtx);
        m_treeInfo[id] = info;
        return info;
    };

    // Global search for the exact filename.
    std::string q = "name='" + EscapeQuery(filename) + "'"
                    " and mimeType!='application/vnd.google-apps.folder'"
                    " and trashed=false";
    std::string baseUrl = "/drive/v3/files?q=" + UrlEncode(q) +
        "&fields=nextPageToken,files(id,name,parents)&pageSize=1000";
    std::string pageToken;

    do {
        std::string url = baseUrl;
        if (!pageToken.empty()) url += "&pageToken=" + UrlEncode(pageToken);

        auto r = ApiGet(url);
        if (r.status != 200) {
            LOG("[GDrive] SearchByName('%s'): HTTP %d", filename.c_str(), r.status);
            if (hits.empty() && outSupported) *outSupported = (r.status == 404);
            return hits;
        }

        auto j = Json::Parse(r.body);
        auto& files = j["files"];
        for (size_t i = 0; i < files.size(); ++i) {
            std::string fileId = files[i]["id"].str();
            auto& parents = files[i]["parents"];
            if (parents.size() == 0) continue;

            // parent = appId folder, grandparent = accountId folder.
            std::string appFolderId = parents[(size_t)0].str();
            auto appInfo = getFolder(appFolderId);          // {appId, accountFolderId}
            if (appInfo.first.empty() || appInfo.second.empty()) continue;
            auto acctInfo = getFolder(appInfo.second);      // {accountId, rootFolderId}
            if (acctInfo.first.empty()) continue;

            // Only accept numeric account/app folder names (our layout).
            bool ok = !appInfo.first.empty() && !acctInfo.first.empty();
            for (char c : appInfo.first)  if (c < '0' || c > '9') { ok = false; break; }
            for (char c : acctInfo.first) if (c < '0' || c > '9') { ok = false; break; }
            if (!ok) continue;

            SearchHit hit;
            hit.path = acctInfo.first + "/" + appInfo.first + "/" + filename;
            if (fetchContent) {
                auto content = DownloadFileById(fileId);
                if (!content || content->empty()) continue;
                hit.content = std::move(*content);
            }
            hits.push_back(std::move(hit));
        }

        pageToken = j["nextPageToken"].str();
    } while (!pageToken.empty());

    LOG("[GDrive] SearchByName('%s'): %zu match(es)", filename.c_str(), hits.size());
    return hits;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::FindFileInFolderStatus(
    const std::string& name, const std::string& folderId, std::string* outId) {
    using namespace std::chrono;
    // 1) Answer from a fresh folder snapshot (one list call serves a whole burst).
    auto consultSnap = [&](LookupStatus& st) -> bool {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto sit = m_snaps.find(folderId);
        if (sit == m_snaps.end() || steady_clock::now() - sit->second.at > seconds(10)) return false;
        auto nit = sit->second.byName.find(name);
        if (nit == sit->second.byName.end() || nit->second.empty()) { st = LookupStatus::Missing; return true; }
        if (nit->second.size() == 1) {
            if (outId) *outId = nit->second[0];
            st = LookupStatus::Exists;
            return true;
        }
        return false;  // duplicates: fall through to the dedup path below
    };
    LookupStatus snapSt{};
    if (consultSnap(snapSt)) return snapSt;
    // 2) Burst detection: >=5 lookups in one folder within 5s => list it once.
    bool doList = false;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto& b = m_lookupBursts[folderId];
        auto now = steady_clock::now();
        if (b.second < 0) { /* known huge folder: never snapshot */ }
        else {
            if (now - b.first > seconds(5)) b = {now, 0};
            if (++b.second >= 5) { doList = true; b.second = 0; }
        }
    }
    if (doList) {
        bool listOk = false;
        auto listed = ListFolder(folderId, &listOk);
        if (listOk) {
            if (listed.size() > 2000) {
                std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
                m_lookupBursts[folderId].second = -1000000;
                m_snaps.erase(folderId);
            } else if (consultSnap(snapSt)) {
                return snapSt;
            }
        }
    }
    std::string q = "name='" + EscapeQuery(name) + "'"
                    " and '" + EscapeQuery(folderId) + "' in parents"
                    " and mimeType!='application/vnd.google-apps.folder'"
                    " and trashed=false";
    auto r = ApiGet("/drive/v3/files?q=" + UrlEncode(q) +
                    "&fields=files(id,createdTime,size,modifiedTime)&orderBy=modifiedTime desc&pageSize=10");
    if (r.status == 404) {
        InvalidateFolderById(folderId);
        return LookupStatus::Missing;
    }
    if (r.status != 200) return LookupStatus::Error;
    auto j = Json::Parse(r.body);
    auto& files = j["files"];
    if (files.size() == 0) {
        InvalidateFileChild(folderId, name);
        return LookupStatus::Missing;
    }
    // Keep the most recently modified file (newest data wins in cross-PC races)
    std::string keepId = files[(size_t)0]["id"].str();
    if (files.size() > 1) {
        LOG("[GDrive] Duplicate file '%s' in folder %s (%zu copies); keeping newest id=%s, deleting rest",
            name.c_str(), folderId.c_str(), files.size(), keepId.c_str());
        for (size_t i = 1; i < files.size(); ++i) {
            std::string dupId = files[i]["id"].str();
            if (!DeleteById(dupId)) {
                LOG("[GDrive] WARNING: failed to delete duplicate file %s", dupId.c_str());
            }
        }
    }
    CacheFileChild(folderId, name, keepId);
    if (outId) *outId = keepId;
    return LookupStatus::Exists;
}

GoogleDriveProvider::DuplicateFileIdsResult GoogleDriveProvider::FindDuplicateFileIdsInFolder(
    const std::string& name, const std::string& folderId) {
    DuplicateFileIdsResult result;

    std::string q = "name='" + EscapeQuery(name) + "'"
                    " and '" + EscapeQuery(folderId) + "' in parents"
                    " and mimeType!='application/vnd.google-apps.folder'"
                    " and trashed=false";
    auto r = ApiGet("/drive/v3/files?q=" + UrlEncode(q) +
                    "&fields=files(id,modifiedTime)&orderBy=modifiedTime desc&pageSize=100");
    if (r.status == 404) {
        InvalidateFolderById(folderId);
        result.ok = true;
        return result;
    }
    if (r.status != 200) return result;

    auto j = Json::Parse(r.body);
    auto& files = j["files"];
    result.ids.reserve(files.size());
    for (size_t i = 0; i < files.size(); ++i) {
        result.ids.push_back(files[i]["id"].str());
    }
    result.ok = true;
    return result;
}

std::string GoogleDriveProvider::FindFileInFolder(const std::string& name,
                                                   const std::string& folderId) {
    std::string id;
    return FindFileInFolderStatus(name, folderId, &id) == LookupStatus::Exists ? id : std::string();
}

GoogleDriveProvider::UploadStatus GoogleDriveProvider::UploadOrUpdate(
    const std::string& name, const std::string& folderId,
    const uint8_t* data, size_t len, int64_t timestamp,
    const std::string& existingId) {
    auto token = GetAccessToken();
    if (token.empty()) return UploadStatus::Error;

    // metadata JSON
    auto meta = Json::Object();
    meta.objVal["name"] = Json::String(name);
    if (timestamp > 0)
        meta.objVal["modifiedTime"] = Json::String(UnixToIso8601(timestamp));
    if (existingId.empty()) {
        auto arr = Json::Array();
        arr.arrVal.push_back(Json::String(folderId));
        meta.objVal["parents"] = std::move(arr);
    }
    std::string metaJson = Json::Stringify(meta);

    // Google Drive API limits simple/multipart upload to 5 MB.
    // Use resumable upload for larger files.
    static constexpr size_t kResumableThreshold = 5 * 1024 * 1024;
    if (len > kResumableThreshold) {
        auto status = ResumableUpload(name, folderId, data, len, metaJson, existingId);
        if (status != UploadStatus::Error) return status;
        // Resumable failed; don't fall through to multipart since it will
        // also fail for files over 5 MB.
        return UploadStatus::Error;
    }

    // multipart body with random boundary (files <= 5 MB)
    char randHex[33];
    {
        uint8_t randBytes[16];
        bool haveRand = false;
#ifdef _WIN32
        haveRand = (BCryptGenRandom(NULL, randBytes, 16, BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0);
#else
        std::ifstream urandom("/dev/urandom", std::ios::binary);
        if (urandom && urandom.read(reinterpret_cast<char*>(randBytes), 16)) {
            haveRand = true;
        }
#endif
        if (!haveRand) {
            auto seed = std::chrono::steady_clock::now().time_since_epoch().count();
            std::mt19937 rng(static_cast<unsigned>(seed ^ reinterpret_cast<uintptr_t>(&meta)));
            for (int i = 0; i < 16; i++)
                randBytes[i] = (uint8_t)(rng() & 0xFF);
        }
        for (int i = 0; i < 16; i++)
            snprintf(randHex + i * 2, 3, "%02x", randBytes[i]);
    }
    std::string boundary = std::string("cr_") + randHex;
    std::string body;
    body.reserve(metaJson.size() + len + 256);
    body += "--"; body += boundary; body += "\r\n";
    body += "Content-Type: application/json; charset=UTF-8\r\n\r\n";
    body += metaJson;
    body += "\r\n--"; body += boundary; body += "\r\n";
    body += "Content-Type: application/octet-stream\r\n\r\n";
    body.append((const char*)data, len);
    body += "\r\n--"; body += boundary; body += "--\r\n";

    std::string path;
    const char* method;
    if (existingId.empty()) {
        path = "/upload/drive/v3/files?uploadType=multipart&fields=id";
        method = "POST";
    } else {
        path = "/upload/drive/v3/files/" + existingId + "?uploadType=multipart&fields=id";
        method = "PATCH";
    }

    std::vector<std::string> uploadHdrs = {
        "Authorization: Bearer " + token,
        std::string("Content-Type: multipart/related; boundary=") + boundary};

    HttpResp r;
    static thread_local std::mt19937 rng{std::random_device{}()};
    for (int attempt = 0; attempt < 5; ++attempt) {
        if (attempt > 0) {
            int baseMs = 1000 * (1 << (attempt - 1)); // 1s, 2s, 4s, 8s
            int jitter = std::uniform_int_distribution<int>(0, baseMs / 2)(rng);
            int delayMs = baseMs + jitter;
            LOG("[GDrive] Upload backoff attempt %d, waiting %dms", attempt + 1, delayMs);
            std::this_thread::sleep_for(std::chrono::milliseconds(delayMs));
            token = GetAccessToken();
            if (token.empty()) return UploadStatus::Error;
            uploadHdrs[0] = "Authorization: Bearer " + token;
        }
        ThrottleApiCall();
        r = Request(method, "www.googleapis.com", path, body, uploadHdrs);
        bool rateLimited = IsRateLimited(r.status, r.body);
        bool timedOut = (r.status == 0);
        if (!rateLimited && !timedOut) break;
        if (rateLimited) {
            g_rateLimitHits.fetch_add(1, std::memory_order_relaxed);
            NoteRateLimit(r, attempt);
        }
        LOG("[GDrive] Upload %s (attempt %d, HTTP %d)",
            rateLimited ? "rate limited" : "timeout", attempt + 1, r.status);
    }

    if (r.status == 404 && !existingId.empty()) {
        InvalidateFileChild(folderId, name);
        return UploadStatus::MissingTarget;
    }
    if (r.status < 200 || r.status >= 300) {
        LOG("[GDrive] Upload '%s' failed: HTTP %d", name.c_str(), r.status);
        return UploadStatus::Error;
    }
    auto uploadedId = Json::Parse(r.body)["id"].str();
    if (!uploadedId.empty()) {
        CacheFileChild(folderId, name, uploadedId);
    } else if (!existingId.empty()) {
        CacheFileChild(folderId, name, existingId);
    }
    return UploadStatus::Success;
}

GoogleDriveProvider::UploadStatus GoogleDriveProvider::ResumableUpload(
    const std::string& name, const std::string& folderId,
    const uint8_t* data, size_t len, const std::string& metaJson,
    const std::string& existingId) {
    // Step 1: Initiate resumable upload session.
    // POST (create) or PATCH (update) with metadata → server returns session URI
    // in the Location header.
    auto token = GetAccessToken();
    if (token.empty()) return UploadStatus::Error;

    std::string initPath;
    const char* method;
    if (existingId.empty()) {
        initPath = "/upload/drive/v3/files?uploadType=resumable&fields=id";
        method = "POST";
    } else {
        initPath = "/upload/drive/v3/files/" + existingId + "?uploadType=resumable&fields=id";
        method = "PATCH";
    }

    std::vector<std::string> initHdrs = {
        "Authorization: Bearer " + token,
        "Content-Type: application/json; charset=UTF-8",
        "X-Upload-Content-Type: application/octet-stream",
        "X-Upload-Content-Length: " + std::to_string(len)
    };

    HttpResp initResp;
    for (int attempt = 0; attempt < 3; ++attempt) {
        if (attempt > 0) {
            std::this_thread::sleep_for(std::chrono::seconds(attempt));
            token = GetAccessToken();
            if (token.empty()) return UploadStatus::Error;
            initHdrs[0] = "Authorization: Bearer " + token;
        }
        ThrottleApiCall();
        initResp = Request(method, "www.googleapis.com", initPath, metaJson, initHdrs);
        if (!IsRateLimited(initResp.status, initResp.body)) break;
        LOG("[GDrive] Rate limited (resumable init attempt %d), backing off %ds",
            attempt + 1, attempt + 1);
    }

    if (initResp.status == 404 && !existingId.empty()) {
        InvalidateFileChild(folderId, name);
        return UploadStatus::MissingTarget;
    }
    if (initResp.status < 200 || initResp.status >= 300) {
        LOG("[GDrive] Resumable init '%s' failed: HTTP %d", name.c_str(), initResp.status);
        return UploadStatus::Error;
    }

    std::string sessionUrl = initResp.location;
    if (sessionUrl.empty() || sessionUrl.find("https://") != 0) {
        LOG("[GDrive] Resumable init '%s': missing or invalid Location header", name.c_str());
        return UploadStatus::Error;
    }

    // Step 2: Upload in chunks with Content-Range so a dropped connection or
    // transient 5xx/429 only re-sends the unconfirmed part, not the whole file.
    // After a failure we ask the session how much it already has (bytes */len).
    constexpr size_t kChunk = 8u * 1024 * 1024;          // multiple of 256 KiB
    size_t offset = 0;
    int failures = 0;
    HttpResp dataResp;
    auto parseCommitted = [](const HttpResp& r, size_t& committed) {
        auto it = r.headers.find("range");                // "bytes=0-12345"
        if (it == r.headers.end()) { committed = 0; return; }
        size_t dash = it->second.find('-');
        committed = (dash == std::string::npos) ? 0
            : (size_t)strtoull(it->second.c_str() + dash + 1, nullptr, 10) + 1;
    };
    for (;;) {
        size_t end = (std::min)(offset + kChunk, len);
        size_t n = end - offset;
        std::vector<std::string> dataHdrs = {
            "Content-Length: " + std::to_string(n),
            "Content-Type: application/octet-stream"
        };
        if (len > 0)
            dataHdrs.push_back("Content-Range: bytes " + std::to_string(offset) + "-" +
                               std::to_string(end - 1) + "/" + std::to_string(len));
        ThrottleApiCall();
        dataResp = RequestUrl("PUT", sessionUrl,
                              std::string((const char*)data + offset, n), dataHdrs);
        if (dataResp.status == 200 || dataResp.status == 201) break;
        if (dataResp.status == 308) {                      // chunk accepted, more to go
            size_t committed = 0;
            parseCommitted(dataResp, committed);
            if (committed > offset) {
                offset = (std::min)(committed, len);
                failures = 0;
            } else {
                if (++failures > 6) {
                    LOG("[GDrive] Resumable '%s': 308 made no progress at offset %zu, aborting",
                        name.c_str(), offset);
                    return UploadStatus::Error;
                }
                std::this_thread::sleep_for(std::chrono::seconds((std::min)(failures * 2, 10)));
            }
            if (offset >= len) {                           // server wants a finalize probe
                dataHdrs = {"Content-Length: 0",
                            "Content-Range: bytes */" + std::to_string(len)};
                dataResp = RequestUrl("PUT", sessionUrl, "", dataHdrs);
                if (dataResp.status == 200 || dataResp.status == 201) break;
                LOG("[GDrive] Resumable '%s': finalize probe HTTP %d", name.c_str(), dataResp.status);
                return UploadStatus::Error;
            }
            continue;
        }
        const bool rl = IsRateLimited(dataResp.status, dataResp.body);
        const bool retryable = rl || dataResp.status == 0 || dataResp.status >= 500;
        if (!retryable || ++failures > 6) break;
        LOG("[GDrive] Resumable upload '%s' retry %d at offset %zu (HTTP %d)",
            name.c_str(), failures, offset, dataResp.status);
        if (rl) NoteRateLimit(dataResp, failures);
        else std::this_thread::sleep_for(std::chrono::seconds((std::min)(failures * 2, 10)));
        // Ask the session how much it has so we resume at the right byte.
        ThrottleApiCall();
        auto probe = RequestUrl("PUT", sessionUrl, "",
            {"Content-Length: 0", "Content-Range: bytes */" + std::to_string(len)});
        if (probe.status == 200 || probe.status == 201) { dataResp = probe; break; }
        if (probe.status == 308) {
            size_t committed = 0;
            parseCommitted(probe, committed);
            offset = (std::min)(committed, len);
        }
    }

    if (dataResp.status == 404 && !existingId.empty()) {
        InvalidateFileChild(folderId, name);
        return UploadStatus::MissingTarget;
    }
    if (dataResp.status < 200 || dataResp.status >= 300) {
        LOG("[GDrive] Resumable upload '%s' failed: HTTP %d", name.c_str(), dataResp.status);
        return UploadStatus::Error;
    }
    auto uploadedId = Json::Parse(dataResp.body)["id"].str();
    if (!uploadedId.empty()) {
        CacheFileChild(folderId, name, uploadedId);
    } else if (!existingId.empty()) {
        CacheFileChild(folderId, name, existingId);
    }
    return UploadStatus::Success;
}

bool GoogleDriveProvider::MoveFileToFolder(const std::string& fileId,
                                            const std::string& oldParentId,
                                            const std::string& newParentId) {
    std::string path = "/drive/v3/files/" + fileId +
        "?addParents=" + UrlEncode(newParentId) +
        "&removeParents=" + UrlEncode(oldParentId) +
        "&fields=id";
    auto r = ApiRequest("PATCH", path, "", "application/json");
    return r.status >= 200 && r.status < 300;
}

bool GoogleDriveProvider::RenameDriveItem(const std::string& itemId, const std::string& newName) {
    auto obj = Json::Object();
    obj.objVal["name"] = Json::String(newName);
    std::string body = Json::Stringify(obj);
    auto r = ApiRequest("PATCH", "/drive/v3/files/" + itemId + "?fields=id",
                        body, "application/json");
    return r.status >= 200 && r.status < 300;
}

void GoogleDriveProvider::MergeDuplicateFolder(const std::string& keepId,
                                                const std::string& dupId,
                                                const std::string& folderName,
                                                const std::string& parentId) {
    // Move all children from the duplicate folder into the kept folder,
    // then rename the (now-empty) dup so it won't match future queries.
    // Never delete folders — a partial move must not lose files.
    bool listOk = false;
    auto children = ListFolder(dupId, &listOk);
    if (!listOk) {
        LOG("[GDrive] MergeDuplicateFolder: failed to list dup folder %s; skipping merge",
            dupId.c_str());
        return;
    }

    int moved = 0;
    for (const auto& child : children) {
        if (MoveFileToFolder(child.id, dupId, keepId)) {
            ++moved;
        } else {
            LOG("[GDrive] MergeDuplicateFolder: failed to move %s (%s) from %s to %s",
                child.name.c_str(), child.id.c_str(), dupId.c_str(), keepId.c_str());
        }
    }

    // Rename the empty dup to prevent future folder-name queries from matching it.
    char dateBuf[32];
    time_t now = time(nullptr);
    struct tm tm;
#ifdef _WIN32
    gmtime_s(&tm, &now);
#else
    gmtime_r(&now, &tm);
#endif
    strftime(dateBuf, sizeof(dateBuf), "%Y%m%d%H%M%S", &tm);
    std::string newName = folderName + "_dup_" + dateBuf;
    if (!RenameDriveItem(dupId, newName)) {
        LOG("[GDrive] MergeDuplicateFolder: rename of %s failed; folder may re-match on next lookup",
            dupId.c_str());
    }

    InvalidateFolderChild(parentId, folderName);
    LOG("[GDrive] MergeDuplicateFolder: merged %d/%zu children from %s into %s",
        moved, children.size(), dupId.c_str(), keepId.c_str());
}

bool GoogleDriveProvider::DeleteById(const std::string& fileId) {
    auto r = ApiRequest("DELETE", "/drive/v3/files/" + fileId, "", "");
    if (r.status >= 200 && r.status < 300) {
        {
            std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
            for (auto& kv : m_snaps)
                for (auto it = kv.second.byName.begin(); it != kv.second.byName.end(); ) {
                    auto& v = it->second;
                    v.erase(std::remove(v.begin(), v.end(), fileId), v.end());
                    it = v.empty() ? kv.second.byName.erase(it) : std::next(it);
                }
            for (auto it = m_files.begin(); it != m_files.end(); ) {
                if (it->second == fileId) it = m_files.erase(it);
                else ++it;
            }
        }
        {
            std::lock_guard<std::mutex> slk(g_gdriveSharedMtx);
            for (auto it = g_gdriveSharedFiles.begin(); it != g_gdriveSharedFiles.end(); ) {
                if (it->second == fileId) it = g_gdriveSharedFiles.erase(it);
                else ++it;
            }
        }
    }
    if (r.status < 200 || r.status >= 300) {
        LOG("[GDrive] DeleteById %s: HTTP %d body=%s",
            fileId.c_str(), r.status, r.body.substr(0, 200).c_str());
    }
    return r.status >= 200 && r.status < 300;
}

GoogleDriveProvider::LookupStatus GoogleDriveProvider::ResolvePath(uint32_t accountId, uint32_t appId,
                                                                    const std::string& filename,
                                                                    std::string& outParentId,
                                                                    std::string& outLeafName,
                                                                    bool create) {
    std::string appFolder;
    LookupStatus appStatus = LookupStatus::Error;
    if (create) {
        appFolder = GetAppFolder(accountId, appId);
        appStatus = appFolder.empty() ? LookupStatus::Error : LookupStatus::Exists;
    } else {
        appStatus = LookupAppFolder(accountId, appId, &appFolder);
    }
    if (appStatus != LookupStatus::Exists) return appStatus;

    size_t lastSlash = filename.rfind('/');
    std::string dirPart = (lastSlash != std::string::npos) ? filename.substr(0, lastSlash) : "";
    outLeafName = (lastSlash != std::string::npos) ? filename.substr(lastSlash + 1) : filename;
    if (dirPart.empty()) {
        outParentId = appFolder;
        return LookupStatus::Exists;
    }
    return ResolveSubfolders(appFolder, dirPart, &outParentId, create);
}

bool GoogleDriveProvider::DoDriveDelete(uint32_t accountId, uint32_t appId,
                                          const std::string& filename) {
    if (GetAccessToken().empty()) return false;

    std::string parentId, leafName;
    auto status = ResolvePath(accountId, appId, filename, parentId, leafName, /*create=*/false);
    if (status == LookupStatus::Missing) {
        LOG("[GDrive] %s not on Drive, nothing to delete", filename.c_str());
        return true;
    }
    if (status != LookupStatus::Exists) return false;

    auto duplicateLookup = FindDuplicateFileIdsInFolder(leafName, parentId);
    if (!duplicateLookup.ok) return false;
    if (duplicateLookup.ids.empty()) {
        LOG("[GDrive] %s not on Drive, nothing to delete", filename.c_str());
        return true;
    }
    bool ok = true;
    for (const auto& fileId : duplicateLookup.ids) {
        if (!DeleteById(fileId)) ok = false;
    }
    if (ok) {
        InvalidateFileChild(parentId, leafName);
        LOG("[GDrive] Deleted %s for acct %u app %u", filename.c_str(), accountId, appId);
    }
    return ok;
}

bool GoogleDriveProvider::Upload(const std::string& path,
                                  const uint8_t* data, size_t len) {
    uint32_t accountId, appId;
    std::string relFilename;
    std::string parentId, leafName;
    bool isV3Path = ParsePath(path, accountId, appId, relFilename) && !relFilename.empty();
    if (isV3Path) {
        if (ResolvePath(accountId, appId, relFilename, parentId, leafName, /*create=*/true) != LookupStatus::Exists)
            return false;
    } else {
        if (ResolveGenericPath(path, parentId, leafName, /*create=*/true) != LookupStatus::Exists) {
            LOG("[GDriveProvider] Upload: bad path '%s'", path.c_str());
            return false;
        }
    }

    auto existingId = GetCachedFileId(leafName, parentId);
    UploadStatus uploadStatus = UploadStatus::Error;

    if (!existingId.empty()) {
        // Trust cached file ID directly; UploadOrUpdate returns MissingTarget on 404
        // so we avoid an extra FindFileInFolderStatus round-trip on every update.
        uploadStatus = UploadOrUpdate(leafName, parentId, data, len, 0, existingId);
        if (uploadStatus == UploadStatus::MissingTarget) {
            InvalidateFileChild(parentId, leafName);
            auto retryStatus = isV3Path
                ? ResolvePath(accountId, appId, relFilename, parentId, leafName, /*create=*/true)
                : ResolveGenericPath(path, parentId, leafName, /*create=*/true);
            if (retryStatus != LookupStatus::Exists) {
                return false;
            }
            existingId = FindFileInFolder(leafName, parentId);
            uploadStatus = UploadOrUpdate(leafName, parentId, data, len, 0, existingId);
        }
    } else {
        existingId = FindFileInFolder(leafName, parentId);
        uploadStatus = UploadOrUpdate(leafName, parentId, data, len, 0, existingId);
    }

    bool ok = uploadStatus == UploadStatus::Success;
    if (ok)
        LOG("[GDriveProvider] Uploaded %s (%zu bytes)", path.c_str(), len);
    else
        LOG("[GDriveProvider] Upload FAILED %s", path.c_str());
    return ok;
}

bool GoogleDriveProvider::UploadBatch(const std::vector<UploadItem>& items) {
    // Drive has no batch upload API. Parallel workers mirror native (10 max, MB-capped).
    if (items.empty()) return true;

    // Per-batch throughput telemetry: wall time + rate-limit hit delta.
    auto batchStart = std::chrono::steady_clock::now();
    uint64_t rlBefore = g_rateLimitHits.load(std::memory_order_relaxed);

    static constexpr size_t kMaxParallel = 10;                 // native @nClientCloudMaxNumParallelUploads
    // Lower than native's 64MB: Drive throttles per connection, so capping in-flight
    // bytes keeps each blob above the request receive timeout on a home uplink.
    // Runtime-configurable (config.json "upload_inflight_mb"); default 24 MB.
    const uint64_t kMaxBytesInFlight =
        g_uploadInFlightCapBytes.load(std::memory_order_relaxed);

    std::atomic<size_t> next{0};
    std::atomic<bool> failed{false};
    std::atomic<size_t> dedupSkips{0};        // CAS-existing blobs skipped in-worker
    std::mutex doneMtx;
    std::vector<std::string> uploadedPaths;   // for rollback, guarded by doneMtx

    // Worker: claim items by index until exhausted or a failure is seen.
    auto worker = [&]() {
        for (;;) {
            if (failed.load(std::memory_order_relaxed)) return;
            size_t i = next.fetch_add(1, std::memory_order_relaxed);
            if (i >= items.size()) return;
            const UploadItem& item = items[i];
            // An exception escaping a std::thread entry calls std::terminate, so catch
            // here (bad_alloc is likelier with up to 10 buffers in flight).
            bool ok = false;
            try {
                // CAS dedup: skip upload if blob already exists (mirrors native EResult-29).
                if (CheckExists(item.path) == ExistsStatus::Exists) {
                    dedupSkips.fetch_add(1, std::memory_order_relaxed);
                    ok = true;  // already durable; nothing to roll back
                } else {
                    ok = Upload(item.path, item.data.data(), item.data.size());
                    if (ok) {
                        std::lock_guard<std::mutex> lk(doneMtx);
                        uploadedPaths.push_back(item.path);
                    }
                }
            } catch (const std::exception& e) {
                LOG("[GDriveProvider] UploadBatch: worker threw on '%s': %s",
                    item.path.c_str(), e.what());
            } catch (...) {
                LOG("[GDriveProvider] UploadBatch: worker threw (unknown) on '%s'",
                    item.path.c_str());
            }
            if (!ok) {
                failed.store(true, std::memory_order_relaxed);
                LOG("[GDriveProvider] UploadBatch: failed to upload '%s'", item.path.c_str());
                return;
            }
        }
    };

    // Worker count = min(kMaxParallel, items), capped further by avg size so total
    // bytes in flight stay roughly under kMaxBytesInFlight.
    uint64_t totalBytes = 0;
    for (const auto& it : items) totalBytes += it.data.size();
    size_t byCount = (std::min)(kMaxParallel, items.size());
    size_t byBytes = byCount;
    if (totalBytes > kMaxBytesInFlight && items.size() > 1) {
        // Keep concurrent bytes roughly under the cap (avg item size based).
        uint64_t avg = totalBytes / items.size();
        if (avg > 0) {
            size_t cap = (size_t)(kMaxBytesInFlight / avg);
            byBytes = (cap < 1) ? 1 : cap;
        }
    }
    size_t workerCount = (std::min)(byCount, byBytes);
    if (workerCount < 1) workerCount = 1;

    std::vector<std::thread> pool;
    pool.reserve(workerCount);

    // Plain spawn-then-join worker pool. BMainLoop responsiveness is handled by the
    // CompleteBatch handler (PumpUntil at the active-coroutine level), not here -- the
    // coroutine is inactive this deep, so a yield would corrupt it.
    for (size_t t = 0; t < workerCount; ++t) pool.emplace_back(worker);
    for (auto& th : pool) th.join();

    static constexpr uint64_t kAdaptiveMinBytes = 16ULL * 1024 * 1024;
    static constexpr uint64_t kAdaptiveMaxBytes = 64ULL * 1024 * 1024;
    static constexpr uint64_t kAdaptiveStepBytes = 8ULL * 1024 * 1024;

    if (failed.load(std::memory_order_relaxed)) {
        // Multiplicative decrease on upload failure so slower uplinks back off automatically.
        uint64_t cur = g_uploadInFlightCapBytes.load(std::memory_order_relaxed);
        uint64_t nextCap = (std::max)(kAdaptiveMinBytes, cur / 2);
        if (nextCap != cur) {
            g_uploadInFlightCapBytes.store(nextCap, std::memory_order_relaxed);
            LOG("[GDriveProvider] Adaptive in-flight cap decreased: %llu MB -> %llu MB (batch failed)",
                (unsigned long long)(cur / (1024 * 1024)), (unsigned long long)(nextCap / (1024 * 1024)));
        }
        LOG("[GDriveProvider] UploadBatch: a parallel upload failed; rolling back %zu uploaded blob(s)",
            uploadedPaths.size());
        for (const auto& path : uploadedPaths) Remove(path);
        return false;
    }
    double elapsedSec = std::chrono::duration<double>(
        std::chrono::steady_clock::now() - batchStart).count();
    uint64_t rlHits = g_rateLimitHits.load(std::memory_order_relaxed) - rlBefore;
    size_t uploadedCount = items.size() - dedupSkips.load();
    double filesPerSec = elapsedSec > 0 ? items.size() / elapsedSec : 0.0;
    double mbPerSec = elapsedSec > 0 ? (totalBytes / (1024.0 * 1024.0)) / elapsedSec : 0.0;

    // Adaptive AIMD in-flight cap: back off on rate limits, ramp up on clean fast batches.
    if (rlHits > 0) {
        uint64_t cur = g_uploadInFlightCapBytes.load(std::memory_order_relaxed);
        uint64_t nextCap = (std::max)(kAdaptiveMinBytes, cur / 2);
        if (nextCap != cur) {
            g_uploadInFlightCapBytes.store(nextCap, std::memory_order_relaxed);
            LOG("[GDriveProvider] Adaptive in-flight cap decreased: %llu MB -> %llu MB (%llu rate-limit hits)",
                (unsigned long long)(cur / (1024 * 1024)), (unsigned long long)(nextCap / (1024 * 1024)),
                (unsigned long long)rlHits);
        }
    } else if (uploadedCount >= 2 && mbPerSec >= 1.5) {
        uint64_t cur = g_uploadInFlightCapBytes.load(std::memory_order_relaxed);
        uint64_t nextCap = (std::min)(kAdaptiveMaxBytes, cur + kAdaptiveStepBytes);
        if (nextCap != cur) {
            g_uploadInFlightCapBytes.store(nextCap, std::memory_order_relaxed);
            LOG("[GDriveProvider] Adaptive in-flight cap increased: %llu MB -> %llu MB (%.2f MB/s)",
                (unsigned long long)(cur / (1024 * 1024)), (unsigned long long)(nextCap / (1024 * 1024)),
                mbPerSec);
        }
    }

    LOG("[GDriveProvider] UploadBatch: %zu file(s) (%zu uploaded, %zu CAS-skipped) "
        "with %zu parallel worker(s) in %.1fs (%.2f files/s, %.2f MB/s, %llu rate-limit hits)",
        items.size(), uploadedCount, dedupSkips.load(),
        workerCount, elapsedSec, filesPerSec, mbPerSec,
        (unsigned long long)rlHits);
    return true;
}

bool GoogleDriveProvider::Download(const std::string& path,
                                    std::vector<uint8_t>& outData) {
    uint32_t accountId, appId;
    std::string relFilename;
    std::string parentId, leafName;
    LookupStatus status = LookupStatus::Error;
    if (ParsePath(path, accountId, appId, relFilename) && !relFilename.empty()) {
        status = ResolvePath(accountId, appId, relFilename, parentId, leafName, /*create=*/false);
    } else {
        status = ResolveGenericPath(path, parentId, leafName, /*create=*/false);
    }
    if (status == LookupStatus::Missing) {
        LOG("[GDriveProvider] Download: '%s' not found on Drive", path.c_str());
        return false;
    }
    if (status != LookupStatus::Exists)
        return false;

    auto fileId = FindFileInFolder(leafName, parentId);
    if (fileId.empty()) {
        LOG("[GDriveProvider] Download: '%s' not found on Drive", path.c_str());
        return false;
    }

    auto data = DownloadFileById(fileId);
    if (!data.has_value()) {
        // Cached ID may be stale if the file was replaced or deleted externally; invalidate and retry once.
        InvalidateFileChild(parentId, leafName);
        auto freshId = FindFileInFolder(leafName, parentId);
        if (!freshId.empty() && freshId != fileId) {
            data = DownloadFileById(freshId);
        }
    }
    if (!data.has_value()) {
        LOG("[GDriveProvider] Download FAILED %s", path.c_str());
        return false;
    }

    outData = std::move(data.value());
    LOG("[GDriveProvider] Downloaded %s (%zu bytes)", path.c_str(), outData.size());
    return true;
}

bool GoogleDriveProvider::Remove(const std::string& path) {
    uint32_t accountId, appId;
    std::string relFilename;
    if (ParsePath(path, accountId, appId, relFilename) && !relFilename.empty()) {
        bool ok = DoDriveDelete(accountId, appId, relFilename);
        if (ok) LOG("[GDriveProvider] Removed %s", path.c_str());
        return ok;
    }

    std::string parentId, leafName;
    auto status = ResolveGenericPath(path, parentId, leafName, /*create=*/false);
    if (status == LookupStatus::Missing) return true;
    if (status != LookupStatus::Exists) return false;

    auto duplicateLookup = FindDuplicateFileIdsInFolder(leafName, parentId);
    if (!duplicateLookup.ok) return false;
    if (duplicateLookup.ids.empty()) return true;

    bool ok = true;
    for (const auto& fileId : duplicateLookup.ids) {
        if (!DeleteById(fileId)) ok = false;
    }
    if (ok) {
        InvalidateFileChild(parentId, leafName);
        LOG("[GDriveProvider] Removed %s", path.c_str());
    }
    return ok;
}

ICloudProvider::ExistsStatus GoogleDriveProvider::CheckExists(const std::string& path) {
    uint32_t accountId, appId;
    std::string relFilename;
    std::string parentId, leafName;
    LookupStatus status = LookupStatus::Error;
    if (ParsePath(path, accountId, appId, relFilename) && !relFilename.empty()) {
        status = ResolvePath(accountId, appId, relFilename, parentId, leafName, /*create=*/false);
    } else {
        status = ResolveGenericPath(path, parentId, leafName, /*create=*/false);
    }
    if (status == LookupStatus::Missing) return ExistsStatus::Missing;
    if (status != LookupStatus::Exists) return ExistsStatus::Error;

    auto fileStatus = FindFileInFolderStatus(leafName, parentId);
    if (fileStatus == LookupStatus::Exists) return ExistsStatus::Exists;
    if (fileStatus == LookupStatus::Missing) return ExistsStatus::Missing;
    return ExistsStatus::Error;
}

std::vector<ICloudProvider::FileInfo>
GoogleDriveProvider::List(const std::string& prefix) {
    std::vector<FileInfo> result;
    ListChecked(prefix, result);
    return result;
}

std::vector<std::string>
GoogleDriveProvider::ListSubfolders(const std::string& prefix) {
    // Support generic v4 root/subfolder listing (e.g. "", "systems/", "systems/switch/")
    uint32_t accountId, appId;
    std::string relPrefix;
    if (prefix.empty() || !ParsePath(prefix, accountId, appId, relPrefix)) {
        std::string rootId;
        if (LookupRootFolder(&rootId) != LookupStatus::Exists) return {};
        std::string targetFolderId = rootId;
        std::string dirPrefix = prefix;
        while (!dirPrefix.empty() && dirPrefix.back() == '/') dirPrefix.pop_back();
        if (!dirPrefix.empty()) {
            if (ResolveSubfolders(rootId, dirPrefix, &targetFolderId, /*create=*/false) != LookupStatus::Exists)
                return {};
        }
        bool ok = false;
        auto items = ListFolder(targetFolderId, &ok);
        if (!ok) return {};
        std::vector<std::string> folders;
        for (const auto& item : items) {
            if (item.isFolder) folders.push_back(item.name);
        }
        return folders;
    }

    // Only account-wide listing makes sense for subfolder enumeration
    if (appId != kNoAppId) {
        // For app-level prefix, fall back to default implementation
        return ICloudProvider::ListSubfolders(prefix);
    }

    std::string rootId;
    auto rootStatus = LookupRootFolder(&rootId);
    if (rootStatus != LookupStatus::Exists) return {};

    std::string accountFolder;
    auto accountStatus = LookupAccountFolder(accountId, &accountFolder);
    if (accountStatus != LookupStatus::Exists) return {};

    // List immediate children of account folder (folders only)
    bool ok = false;
    auto items = ListFolder(accountFolder, &ok);
    if (!ok) return {};

    std::vector<std::string> folders;
    for (auto& item : items) {
        if (item.isFolder) {
            folders.push_back(item.name);
        }
    }

    LOG("[GDriveProvider] ListSubfolders '%s': %zu folders", prefix.c_str(), folders.size());
    return folders;
}

bool GoogleDriveProvider::ListChecked(const std::string& prefix, std::vector<FileInfo>& result,
                                       bool* outComplete) {
    result.clear();
    if (outComplete) *outComplete = false;

    // Absent folder = complete-empty listing.
    auto returnComplete = [&]() {
        if (outComplete) *outComplete = true;
        return true;
    };

    uint32_t accountId, appId;
    std::string relPrefix;
    if (!ParsePath(prefix, accountId, appId, relPrefix)) {
        // Generic v4 folder listing (flat folder under root, e.g. "systems/switch/main/0100.../blobs/")
        std::string rootId;
        auto rootStatus = LookupRootFolder(&rootId);
        if (rootStatus == LookupStatus::Error) return false;
        if (rootStatus == LookupStatus::Missing) return returnComplete();

        std::string dirPrefix = prefix;
        while (!dirPrefix.empty() && dirPrefix.back() == '/') dirPrefix.pop_back();
        std::string targetFolderId = rootId;
        if (!dirPrefix.empty()) {
            auto fsStatus = ResolveSubfolders(rootId, dirPrefix, &targetFolderId, /*create=*/false);
            if (fsStatus == LookupStatus::Error) return false;
            if (fsStatus == LookupStatus::Missing) return returnComplete();
        }
        std::vector<RemoteFile> remoteFiles;
        bool listComplete = true;
        if (!ListRecursive(targetFolderId, dirPrefix, remoteFiles, &listComplete))
            return false;
        result.reserve(remoteFiles.size());
        for (auto& rf : remoteFiles) {
            FileInfo fi;
            fi.path = std::move(rf.relativePath);
            fi.size = static_cast<uint64_t>(rf.size);
            fi.modifiedTime = static_cast<uint64_t>(rf.modifiedTime);
            result.push_back(std::move(fi));
        }
        if (outComplete) *outComplete = listComplete;
        return true;
    }

    // Account-wide enumeration: walk the account folder and emit
    // {accountId}/<appId>/<rest> for every file under every app subfolder.
    if (appId == kNoAppId) {
        std::string rootId;
        auto rootStatus = LookupRootFolder(&rootId);
        if (rootStatus == LookupStatus::Error) return false;
        if (rootStatus == LookupStatus::Missing) return returnComplete();

        std::string accountFolder;
        auto accountStatus = LookupAccountFolder(accountId, &accountFolder);
        if (accountStatus == LookupStatus::Error) return false;
        if (accountStatus == LookupStatus::Missing) return returnComplete();

        std::vector<RemoteFile> remoteFiles;
        bool recursiveComplete = true;
        if (!ListRecursive(accountFolder, "", remoteFiles, &recursiveComplete)) {
            return false;
        }

        std::string basePrefix = std::to_string(accountId) + "/";
        result.reserve(remoteFiles.size());
        for (auto& rf : remoteFiles) {
            FileInfo fi;
            fi.path = basePrefix + rf.relativePath;
            fi.size = (uint64_t)rf.size;
            fi.modifiedTime = (uint64_t)rf.modifiedTime;
            result.push_back(std::move(fi));
        }

        LOG("[GDriveProvider] List '%s': %zu files (complete=%d)",
            prefix.c_str(), result.size(), (int)recursiveComplete);
        if (outComplete) *outComplete = recursiveComplete;
        return true;
    }

    std::string appFolder;
    {
        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        auto it = m_folders.find("app_" + std::to_string(accountId) + "_" + std::to_string(appId));
        if (it != m_folders.end()) appFolder = it->second;
    }
    if (appFolder.empty()) {
        auto appStatus = LookupAppFolder(accountId, appId, &appFolder);
        if (appStatus == LookupStatus::Error) return false;
        if (appStatus == LookupStatus::Missing) return returnComplete();

        std::lock_guard<std::recursive_mutex> lock(m_folderMtx);
        m_folders["app_" + std::to_string(accountId) + "_" + std::to_string(appId)] = appFolder;
    }

    // Resolve any sub-prefix (e.g. "blobs/") to its subfolder.
    std::string listRoot = appFolder;
    std::string pathPrefix;
    if (!relPrefix.empty()) {
        std::string dir = relPrefix;
        if (!dir.empty() && dir.back() == '/') dir.pop_back();
        std::stringstream ss(dir);
        std::string part;
        while (std::getline(ss, part, '/')) {
            if (part.empty()) continue;
            std::string nextId;
            auto status = FindDriveFolderStatus(part, listRoot, &nextId);
            if (status == LookupStatus::Error) return false;
            if (status == LookupStatus::Missing) return returnComplete();
            listRoot = std::move(nextId);
        }
        pathPrefix = relPrefix;
        if (!pathPrefix.empty() && pathPrefix.back() != '/') pathPrefix += '/';
    }

    // Local flag so the recursion can downgrade completeness independently.
    std::vector<RemoteFile> remoteFiles;
    bool recursiveComplete = true;
    if (!ListRecursive(listRoot, "", remoteFiles, &recursiveComplete)) {
        return false;
    }

    std::string basePrefix = std::to_string(accountId) + "/" + std::to_string(appId) + "/";
    if (!pathPrefix.empty()) basePrefix += pathPrefix;

    result.reserve(remoteFiles.size());
    for (auto& rf : remoteFiles) {
        FileInfo fi;
        fi.path = basePrefix + rf.relativePath;
        fi.size = (uint64_t)rf.size;
        fi.modifiedTime = (uint64_t)rf.modifiedTime;
        result.push_back(std::move(fi));
    }

    LOG("[GDriveProvider] List '%s': %zu files (complete=%d)",
        prefix.c_str(), result.size(), (int)recursiveComplete);
    if (outComplete) *outComplete = recursiveComplete;
    return true;
}
