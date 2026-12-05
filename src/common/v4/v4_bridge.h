#pragma once

#include "v4_types.h"
#include "../cloud_provider.h"

#include <cstdint>
#include <string>
#include <vector>

namespace CloudRedirectV4 {

struct BridgeAppRecord {
    std::string appId;
    std::string appName;
    std::string system; // "*" or specific system id
    uint64_t timestamp = 0;
};

struct BridgeAppLists {
    std::vector<BridgeAppRecord> approved;
    std::vector<BridgeAppRecord> pending;
    std::vector<BridgeAppRecord> blocked;
};

struct BridgeRequest {
    std::string appId;        // Stable caller id, e.g. "dev.magicbean.longshot"
    std::string appName;      // Human-readable name, e.g. "Longshot Launcher"
    std::string system;       // e.g. "switch", "longshot", "ps2", "retroarch"
    std::string localProfile; // Local profile/user id (mapped via registry/limbo)
    std::string gameId;       // Game/title id, e.g. "0400486024DEC000"
    std::string saveDir;      // Local save folder to pull into / push from
    std::string gameTitle;    // Optional human-readable title
    DeviceInfo device;
};

struct BridgePreLaunchResult {
    bool ok = false;
    bool approvalRequired = false;
    bool blocked = false;
    bool profileUnmapped = false;
    bool hadNewer = false;
    uint64_t cloudCn = 0;
    int downloadedBlobs = 0;
    int skippedUnchanged = 0;
    std::string cloudProfile;
    std::string error;
};

struct BridgePostExitResult {
    bool ok = false;
    bool approvalRequired = false;
    bool blocked = false;
    bool stagedInLimbo = false;
    bool guardrailTriggered = false;
    uint64_t newCn = 0;
    int uploadedBlobs = 0;
    int reusedBlobs = 0;
    uint64_t sessionSeconds = 0;
    std::string cloudProfile;
    std::string error;
};

// Generic Desktop Bridge (Windows & Linux) mirroring Android's CloudRedirectBridgeProvider.
// Third-party apps (Longshot, Eden PC, RetroArch, etc.) only call PreLaunch / PostExit;
// CloudRedirect handles app approval, profile limbo, save sync, and playtime tracking.
class DesktopBridge {
public:
    static BridgeAppLists ListApps(const std::string& configDir);
    static bool IsAppApproved(const std::string& configDir, const std::string& appId, const std::string& system);
    static bool IsAppBlocked(const std::string& configDir, const std::string& appId);
    static bool RecordPendingApp(const std::string& configDir, const std::string& appId,
                                 const std::string& appName, const std::string& system);
    static bool ApproveApp(const std::string& configDir, const std::string& appId,
                           const std::string& appName, const std::string& allowedSystem = "*");
    static bool BlockApp(const std::string& configDir, const std::string& appId,
                         const std::string& appName = "");
    static bool RevokeApp(const std::string& configDir, const std::string& appId);

    static BridgePreLaunchResult PreLaunch(ICloudProvider* prov,
                                           const std::string& configDir,
                                           const std::string& localV4Root,
                                           const BridgeRequest& req);

    static BridgePostExitResult PostExit(ICloudProvider* prov,
                                         const std::string& configDir,
                                         const std::string& localV4Root,
                                         const BridgeRequest& req);
};

} // namespace CloudRedirectV4
