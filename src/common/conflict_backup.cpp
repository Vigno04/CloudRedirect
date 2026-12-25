#include "conflict_backup.h"
#include "file_util.h"
#include "log.h"
#include "common.h"

#include <chrono>
#include <filesystem>

namespace CloudStorage {

std::string CreateLocalConflictCopy(const std::string& localRoot,
                                    uint32_t accountId, uint32_t appId,
                                    const std::string& filename,
                                    const std::string& localPath) {
#ifdef _WIN32
    std::string conflictsRoot = localRoot + "conflicts\\";
    std::string appConflictRoot = conflictsRoot + std::to_string(accountId) + "\\" +
        std::to_string(appId) + "\\";
#else
    std::string conflictsRoot = localRoot + "conflicts/";
    std::string appConflictRoot = conflictsRoot + std::to_string(accountId) + "/" +
        std::to_string(appId) + "/";
#endif
    auto stamp = std::chrono::duration_cast<std::chrono::microseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
    std::string conflictPath = appConflictRoot + filename + "." + std::to_string(stamp) + ".local";
#ifdef _WIN32
    for (auto& c : conflictPath) { if (c == '/') c = '\\'; }
#endif
    std::error_code ec;
    std::filesystem::create_directories(FileUtil::Utf8ToPath(appConflictRoot), ec);
    if (ec) return {};
    if (!FileUtil::IsPathWithin(appConflictRoot, conflictPath)) return {};

    std::filesystem::create_directories(FileUtil::Utf8ToPath(conflictPath).parent_path(), ec);
    if (ec) return {};
    std::filesystem::copy_file(FileUtil::Utf8ToPath(localPath), FileUtil::Utf8ToPath(conflictPath),
        std::filesystem::copy_options::none, ec);
    if (!ec) {
        LOG("[CloudStorage] Preserved local conflict copy for app %u file %s at %s",
            appId, filename.c_str(), conflictPath.c_str());
        return conflictPath;
    }
    LOG("[CloudStorage] Failed to preserve local conflict copy for app %u file %s: %s",
        appId, filename.c_str(), ec.message().c_str());
    return {};
}

bool PreserveLocalConflictCopy(const std::string& localRoot,
                               uint32_t accountId, uint32_t appId,
                               const std::string& filename,
                               const std::string& localPath) {
    return !CreateLocalConflictCopy(localRoot, accountId, appId, filename, localPath).empty();
}

void PruneStaleConflictCopies(const std::string& localRoot) {
    if (localRoot.empty()) return;
    std::string conflictsRoot = localRoot + "conflicts" + kPathSepStr;
    int removed = 0;

    try {
        std::error_code ec;
        auto conflictsRootPath = FileUtil::Utf8ToPath(conflictsRoot);
        if (!std::filesystem::exists(conflictsRootPath, ec) || ec) return;

        constexpr auto kRetention = std::chrono::hours(24 * 30);
        auto now = std::filesystem::file_time_type::clock::now();

        std::filesystem::recursive_directory_iterator it(
            conflictsRootPath, std::filesystem::directory_options::skip_permission_denied, ec);
        std::filesystem::recursive_directory_iterator end;
        if (ec) {
            LOG("[CloudStorage] PruneStaleConflictCopies: cannot open conflicts root: %s",
                ec.message().c_str());
            return;
        }
        while (it != end) {
            std::error_code entryEc;
            const auto& entry = *it;
            bool isFile = entry.is_regular_file(entryEc);
            if (!entryEc && isFile) {
                auto mtime = std::filesystem::last_write_time(entry.path(), entryEc);
                if (!entryEc && now - mtime >= kRetention) {
                    std::filesystem::remove(entry.path(), entryEc);
                    if (!entryEc) ++removed;
                }
            }
            std::error_code stepEc;
            it.increment(stepEc);
            if (stepEc) {
                LOG("[CloudStorage] PruneStaleConflictCopies: stopping early after iterator "
                    "error: %s (%d file(s) removed this run)", stepEc.message().c_str(), removed);
                break;
            }
        }
    } catch (const std::exception& ex) {
        LOG("[CloudStorage] PruneStaleConflictCopies: aborted on exception: %s", ex.what());
    } catch (...) {
        LOG("[CloudStorage] PruneStaleConflictCopies: aborted on unknown exception");
    }

    if (removed > 0) {
        LOG("[CloudStorage] PruneStaleConflictCopies: removed %d stale conflict copy file(s) from %s",
            removed, conflictsRoot.c_str());
    }
}

} // namespace CloudStorage
