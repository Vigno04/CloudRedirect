#pragma once

#include <cstdint>
#include <functional>
#include <string>

namespace CloudIntercept {

struct LuaSyncCallbacks {
    std::function<void(uint32_t)> addNamespaceApp;
    std::function<void()>         onNewNamespaceApps;
};

// Self-unlocking lua: contains addappid(<own appId>), i.e. base game is lua-unlocked.
// DLC-only luas do not and are excluded.
bool IsSelfUnlockingLua(const std::string& filePath, uint32_t appId);

// Grow-only union sync of stplug-in/*.lua via account-scope LuaArchive.zip + LuaManifest.json.
void SyncLuaFiles(const std::string& steamPath, uint32_t accountId,
                  const LuaSyncCallbacks& callbacks);

// Shutdown upload: propagate local lua additions only (never tombstone).
void UploadLuaOnShutdown(const std::string& steamPath, uint32_t accountId);

} // namespace CloudIntercept
