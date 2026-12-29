#include "v4_format.h"
#include "v4_paths.h"

#include "../json.h"
#include "miniz.h"
#include "../sha256_hmac.h"

#include <algorithm>
#include <cctype>
#include <cstring>
#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#else
#include <unistd.h>
#endif

namespace CloudRedirectV4 {

DeviceInfo GetLocalDesktopDevice() {
    std::string host = "desktop";
#ifdef _WIN32
    char buf[256] = {};
    DWORD sz = sizeof(buf);
    if (GetComputerNameA(buf, &sz) && sz > 0) host.assign(buf, sz);
    const std::string plat = "windows";
    const std::string prefix = "win-";
#else
    char buf[256] = {};
    if (gethostname(buf, sizeof(buf) - 1) == 0 && buf[0] != '\0') host = buf;
    const std::string plat = "linux";
    const std::string prefix = "linux-";
#endif
    std::string lower = host;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    return DeviceInfo{prefix + lower, host, plat, 0};
}

namespace Paths {

bool HasRepeatedPrefix(const std::string& rel) {
    std::vector<std::string> segs;
    std::string cur;
    for (char c : rel) {
        if (c == '/' || c == '\\') {
            if (!cur.empty()) segs.push_back(cur);
            cur.clear();
        } else {
            cur.push_back(c);
        }
    }
    if (!cur.empty()) segs.push_back(cur);
    size_t n = segs.size();
    for (size_t m = 3; m <= n / 2; ++m) {
        for (size_t k = m; k + m <= n; ++k) {
            bool match = true;
            for (size_t i = 0; i < m; ++i) {
                if (segs[i] != segs[k + i]) { match = false; break; }
            }
            if (match) return true;
        }
    }
    return false;
}

bool IsSafeRelativePath(const std::string& rel) {
    if (rel.empty()) return false;
    if (rel[0] == '/' || rel[0] == '\\') return false;
    std::string cur;
    for (size_t i = 0; i <= rel.size(); ++i) {
        char c = (i < rel.size()) ? rel[i] : '/';
        if (c == '/' || c == '\\') {
            if (cur == ".." || cur == ".") return false;
            cur.clear();
        } else {
            if (static_cast<unsigned char>(c) < 0x20 || c == ':') return false;
            cur.push_back(c);
        }
    }
    if (HasRepeatedPrefix(rel)) return false;
    return true;
}

} // namespace Paths

namespace Format {

static Json::Value MakeBool(bool b) {
    Json::Value v;
    v.type = Json::Type::Bool;
    v.boolVal = b;
    return v;
}

static Json::Value BlobEntryToJson(const BlobFileEntry& f) {
    Json::Value o = Json::Object();
    o.objVal["sha256"] = Json::String(f.sha256);
    if (!f.sha1.empty()) o.objVal["sha1"] = Json::String(f.sha1);
    o.objVal["size"] = Json::Number(static_cast<double>(f.size));
    o.objVal["stored_size"] = Json::Number(static_cast<double>(f.storedSize));
    o.objVal["compressed"] = MakeBool(f.compressed);
    o.objVal["ts"] = Json::Number(static_cast<double>(f.timestamp));
    return o;
}

static bool BlobEntryFromJson(const Json::Value& o, BlobFileEntry& out) {
    if (o.type != Json::Type::Object) return false;
    out.sha256 = o["sha256"].str();
    if (out.sha256.empty()) return false;
    out.sha1 = o.has("sha1") ? o["sha1"].str() : "";
    out.size = static_cast<uint64_t>(o["size"].integer());
    out.storedSize = static_cast<uint64_t>(o["stored_size"].integer());
    out.compressed = o["compressed"].boolean();
    out.timestamp = static_cast<uint64_t>(o["ts"].integer());
    return true;
}

static Json::Value SummaryToJson(const SnapshotSummary& s) {
    Json::Value o = Json::Object();
    o.objVal["cn"] = Json::Number(static_cast<double>(s.cn));
    o.objVal["parent_cn"] = Json::Number(static_cast<double>(s.parentCn));
    o.objVal["ts"] = Json::Number(static_cast<double>(s.timestamp));
    o.objVal["device_id"] = Json::String(s.deviceId);
    o.objVal["device_name"] = Json::String(s.deviceName);
    o.objVal["platform"] = Json::String(s.platform);
    o.objVal["source"] = Json::String(s.source);
    o.objVal["pinned"] = MakeBool(s.pinned);
    if (!s.note.empty()) o.objVal["note"] = Json::String(s.note);
    o.objVal["file_count"] = Json::Number(static_cast<double>(s.fileCount));
    o.objVal["total_bytes"] = Json::Number(static_cast<double>(s.totalBytes));
    return o;
}

static bool SummaryFromJson(const Json::Value& o, SnapshotSummary& out) {
    if (o.type != Json::Type::Object) return false;
    out.cn = static_cast<uint64_t>(o["cn"].integer());
    out.parentCn = static_cast<uint64_t>(o["parent_cn"].integer());
    out.timestamp = static_cast<uint64_t>(o["ts"].integer());
    out.deviceId = o["device_id"].str();
    out.deviceName = o["device_name"].str();
    out.platform = o["platform"].str();
    out.source = o["source"].str();
    out.pinned = o["pinned"].boolean();
    out.note = o["note"].str();
    out.fileCount = static_cast<uint32_t>(o["file_count"].integer());
    out.totalBytes = static_cast<uint64_t>(o["total_bytes"].integer());
    return out.cn > 0;
}

std::string Sha256Bytes(const uint8_t* data, size_t len) {
    auto d = crypto::Sha256(data, len);
    return crypto::ToHex(d.data(), d.size());
}

std::string Sha256Bytes(const std::vector<uint8_t>& data) {
    return Sha256Bytes(data.empty() ? nullptr : data.data(), data.size());
}

bool TryCompressBlob(const std::vector<uint8_t>& raw, std::vector<uint8_t>& outCompressed) {
    outCompressed.clear();
    if (raw.size() < 64 || raw.size() > 0x7FFFFFFFu) return false;
    mz_ulong bound = mz_compressBound(static_cast<mz_ulong>(raw.size()));
    std::vector<uint8_t> buf(bound);
    mz_ulong destLen = bound;
    int rc = mz_compress2(buf.data(), &destLen, raw.data(),
                          static_cast<mz_ulong>(raw.size()), MZ_DEFAULT_COMPRESSION);
    if (rc != MZ_OK || destLen >= raw.size()) return false;
    buf.resize(static_cast<size_t>(destLen));
    outCompressed = std::move(buf);
    return true;
}

bool DecompressBlob(const std::vector<uint8_t>& compressed,
                    uint64_t expectedRawSize,
                    std::vector<uint8_t>& outRaw) {
    outRaw.clear();
    if (compressed.empty() || compressed.size() > 0x7FFFFFFFu) return false;
    // Cap allocation to 256 MB as a safety bound against malformed inputs.
    static constexpr uint64_t kMaxBlobSize = 256ULL * 1024ULL * 1024ULL;
    if (expectedRawSize > kMaxBlobSize) return false;

    size_t targetSize = expectedRawSize > 0 ? static_cast<size_t>(expectedRawSize)
                                            : std::max<size_t>(compressed.size() * 4, 4096);
    for (int attempt = 0; attempt < 16; ++attempt) {
        if (targetSize > kMaxBlobSize) targetSize = static_cast<size_t>(kMaxBlobSize);
        outRaw.resize(targetSize);
        mz_ulong destLen = static_cast<mz_ulong>(targetSize);
        int rc = mz_uncompress(outRaw.data(), &destLen,
                               compressed.data(), static_cast<mz_ulong>(compressed.size()));
        if (rc == MZ_OK) {
            outRaw.resize(static_cast<size_t>(destLen));
            return true;
        }
        if (rc == MZ_BUF_ERROR && expectedRawSize == 0 && targetSize < kMaxBlobSize) {
            targetSize = (targetSize > kMaxBlobSize / 2)
                ? static_cast<size_t>(kMaxBlobSize)
                : targetSize * 2;
            continue;
        }
        return false;
    }
    return false;
}

std::string SerializeGameState(const V4GameState& state) {
    Json::Value root = Json::Object();
    root.objVal["schema_version"] = Json::Number(state.schemaVersion);
    root.objVal["cn"] = Json::Number(static_cast<double>(state.cn));
    root.objVal["parent_cn"] = Json::Number(static_cast<double>(state.parentCn));
    root.objVal["updated_at"] = Json::Number(static_cast<double>(state.updatedAt));
    root.objVal["device_id"] = Json::String(state.deviceId);
    root.objVal["device_name"] = Json::String(state.deviceName);
    root.objVal["platform"] = Json::String(state.platform);
    root.objVal["source"] = Json::String(state.source);
    if (!state.title.empty()) root.objVal["title"] = Json::String(state.title);

    if (!state.rootTokens.empty()) {
        Json::Value rt = Json::Array();
        for (const auto& t : state.rootTokens) rt.arrVal.push_back(Json::String(t));
        root.objVal["root_tokens"] = std::move(rt);
    }
    if (!state.fileTokens.empty()) {
        Json::Value ft = Json::Object();
        for (const auto& [k, v] : state.fileTokens) ft.objVal[k] = Json::String(v);
        root.objVal["file_tokens"] = std::move(ft);
    }

    Json::Value files = Json::Object();
    for (const auto& [path, entry] : state.files) {
        files.objVal[path] = BlobEntryToJson(entry);
    }
    root.objVal["files"] = std::move(files);

    Json::Value snaps = Json::Array();
    for (const auto& s : state.recentSnapshots) {
        snaps.arrVal.push_back(SummaryToJson(s));
    }
    root.objVal["recent_snapshots"] = std::move(snaps);

    return Json::Stringify(root);
}

bool DeserializeGameState(const std::string& json, V4GameState& out) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;
    out = V4GameState{};
    out.schemaVersion = static_cast<int>(root["schema_version"].integer());
    if (out.schemaVersion == 0) out.schemaVersion = kCurrentFormatVersion;
    out.cn = static_cast<uint64_t>(root["cn"].integer());
    out.parentCn = static_cast<uint64_t>(root["parent_cn"].integer());
    out.updatedAt = static_cast<uint64_t>(root["updated_at"].integer());
    out.deviceId = root["device_id"].str();
    out.deviceName = root["device_name"].str();
    out.platform = root["platform"].str();
    out.source = root["source"].str();
    out.title = root["title"].str();

    const auto& rt = root["root_tokens"];
    if (rt.type == Json::Type::Array) {
        for (const auto& v : rt.arrVal) {
            if (!v.str().empty()) out.rootTokens.push_back(v.str());
        }
    }
    const auto& ft = root["file_tokens"];
    if (ft.type == Json::Type::Object) {
        for (const auto& [k, v] : ft.objVal) {
            out.fileTokens[k] = v.str();
        }
    }

    const auto& files = root["files"];
    if (files.type == Json::Type::Object) {
        for (const auto& [path, val] : files.objVal) {
            BlobFileEntry e;
            if (BlobEntryFromJson(val, e)) out.files[path] = std::move(e);
        }
    }

    const auto& snaps = root["recent_snapshots"];
    if (snaps.type == Json::Type::Array) {
        for (const auto& sv : snaps.arrVal) {
            SnapshotSummary s;
            if (SummaryFromJson(sv, s)) out.recentSnapshots.push_back(std::move(s));
        }
    }
    return true;
}

std::string SerializeSnapshot(const Snapshot& snap) {
    Json::Value root = Json::Object();
    root.objVal["cn"] = Json::Number(static_cast<double>(snap.cn));
    root.objVal["parent_cn"] = Json::Number(static_cast<double>(snap.parentCn));
    root.objVal["ts"] = Json::Number(static_cast<double>(snap.timestamp));
    root.objVal["device_id"] = Json::String(snap.deviceId);
    root.objVal["device_name"] = Json::String(snap.deviceName);
    root.objVal["platform"] = Json::String(snap.platform);
    root.objVal["source"] = Json::String(snap.source);
    root.objVal["pinned"] = MakeBool(snap.pinned);
    if (!snap.note.empty()) root.objVal["note"] = Json::String(snap.note);

    Json::Value files = Json::Object();
    for (const auto& [path, entry] : snap.files) {
        files.objVal[path] = BlobEntryToJson(entry);
    }
    root.objVal["files"] = std::move(files);
    return Json::Stringify(root);
}

bool DeserializeSnapshot(const std::string& json, Snapshot& out) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;
    out = Snapshot{};
    out.cn = static_cast<uint64_t>(root["cn"].integer());
    out.parentCn = static_cast<uint64_t>(root["parent_cn"].integer());
    out.timestamp = static_cast<uint64_t>(root["ts"].integer());
    out.deviceId = root["device_id"].str();
    out.deviceName = root["device_name"].str();
    out.platform = root["platform"].str();
    out.source = root["source"].str();
    out.pinned = root["pinned"].boolean();
    out.note = root["note"].str();

    const auto& files = root["files"];
    if (files.type == Json::Type::Object) {
        for (const auto& [path, val] : files.objVal) {
            BlobFileEntry e;
            if (BlobEntryFromJson(val, e)) out.files[path] = std::move(e);
        }
    }
    return out.cn > 0;
}

std::string SerializeRegistry(const Registry& reg) {
    Json::Value root = Json::Object();
    root.objVal["format_version"] = Json::Number(reg.formatVersion);
    root.objVal["updated_at"] = Json::Number(static_cast<double>(reg.updatedAt));

    Json::Value devs = Json::Object();
    for (const auto& [id, d] : reg.devices) {
        Json::Value o = Json::Object();
        o.objVal["device_id"] = Json::String(d.deviceId);
        o.objVal["device_name"] = Json::String(d.deviceName);
        o.objVal["platform"] = Json::String(d.platform);
        o.objVal["last_seen"] = Json::Number(static_cast<double>(d.lastSeen));
        devs.objVal[id] = std::move(o);
    }
    root.objVal["devices"] = std::move(devs);

    Json::Value profs = Json::Object();
    for (const auto& [key, p] : reg.profiles) {
        Json::Value o = Json::Object();
        o.objVal["system"] = Json::String(p.system);
        o.objVal["profile_id"] = Json::String(p.profileId);
        o.objVal["display_name"] = Json::String(p.displayName);
        Json::Value m = Json::Object();
        for (const auto& [devId, localId] : p.deviceLocalIds) {
            m.objVal[devId] = Json::String(localId);
        }
        o.objVal["device_local_ids"] = std::move(m);
        profs.objVal[key] = std::move(o);
    }
    root.objVal["profiles"] = std::move(profs);

    Json::Value games = Json::Object();
    for (const auto& [key, g] : reg.games) {
        Json::Value o = Json::Object();
        o.objVal["system"] = Json::String(g.system);
        o.objVal["profile"] = Json::String(g.profile);
        o.objVal["game_id"] = Json::String(g.gameId);
        if (!g.title.empty()) o.objVal["title"] = Json::String(g.title);
        o.objVal["cn"] = Json::Number(static_cast<double>(g.cn));
        o.objVal["updated_at"] = Json::Number(static_cast<double>(g.updatedAt));
        o.objVal["device_name"] = Json::String(g.deviceName);
        o.objVal["platform"] = Json::String(g.platform);
        o.objVal["file_count"] = Json::Number(static_cast<double>(g.fileCount));
        games.objVal[key] = std::move(o);
    }
    root.objVal["games"] = std::move(games);
    return Json::Stringify(root);
}

bool DeserializeRegistry(const std::string& json, Registry& out) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;
    out = Registry{};
    out.formatVersion = static_cast<int>(root["format_version"].integer());
    if (out.formatVersion == 0) out.formatVersion = kCurrentFormatVersion;
    out.updatedAt = static_cast<uint64_t>(root["updated_at"].integer());

    const auto& devs = root["devices"];
    if (devs.type == Json::Type::Object) {
        for (const auto& [id, dv] : devs.objVal) {
            if (dv.type != Json::Type::Object) continue;
            DeviceInfo d;
            d.deviceId = dv["device_id"].str().empty() ? id : dv["device_id"].str();
            d.deviceName = dv["device_name"].str();
            d.platform = dv["platform"].str();
            d.lastSeen = static_cast<uint64_t>(dv["last_seen"].integer());
            out.devices[d.deviceId] = std::move(d);
        }
    }

    const auto& profs = root["profiles"];
    if (profs.type == Json::Type::Object) {
        for (const auto& [key, pv] : profs.objVal) {
            if (pv.type != Json::Type::Object) continue;
            ProfileInfo p;
            p.system = pv["system"].str();
            p.profileId = pv["profile_id"].str();
            p.displayName = pv["display_name"].str();
            const auto& m = pv["device_local_ids"];
            if (m.type == Json::Type::Object) {
                for (const auto& [devId, locVal] : m.objVal) {
                    p.deviceLocalIds[devId] = locVal.str();
                }
            }
            if (!p.system.empty() && !p.profileId.empty()) {
                out.profiles[p.system + "/" + p.profileId] = std::move(p);
            }
        }
    }

    const auto& games = root["games"];
    if (games.type == Json::Type::Object) {
        for (const auto& [key, gv] : games.objVal) {
            if (gv.type != Json::Type::Object) continue;
            GameCatalogEntry g;
            g.system = gv["system"].str();
            g.profile = gv["profile"].str();
            g.gameId = gv["game_id"].str();
            g.title = gv["title"].str();
            g.cn = static_cast<uint64_t>(gv["cn"].integer());
            g.updatedAt = static_cast<uint64_t>(gv["updated_at"].integer());
            g.deviceName = gv["device_name"].str();
            g.platform = gv["platform"].str();
            g.fileCount = static_cast<uint32_t>(gv["file_count"].integer());
            if (!g.system.empty() && !g.profile.empty() && !g.gameId.empty()) {
                out.games[g.system + "/" + g.profile + "/" + g.gameId] = std::move(g);
            }
        }
    }
    return true;
}

std::string SerializeProfileInfo(const ProfileInfo& prof) {
    Json::Value o = Json::Object();
    o.objVal["system"] = Json::String(prof.system);
    o.objVal["profile_id"] = Json::String(prof.profileId);
    o.objVal["display_name"] = Json::String(prof.displayName);
    Json::Value m = Json::Object();
    for (const auto& [devId, localId] : prof.deviceLocalIds) {
        m.objVal[devId] = Json::String(localId);
    }
    o.objVal["device_local_ids"] = std::move(m);
    return Json::Stringify(o);
}

bool DeserializeProfileInfo(const std::string& json, ProfileInfo& out) {
    Json::Value pv = Json::Parse(json);
    if (pv.type != Json::Type::Object) return false;
    out = ProfileInfo{};
    out.system = pv["system"].str();
    out.profileId = pv["profile_id"].str();
    out.displayName = pv["display_name"].str();
    const auto& m = pv["device_local_ids"];
    if (m.type == Json::Type::Object) {
        for (const auto& [devId, locVal] : m.objVal) {
            out.deviceLocalIds[devId] = locVal.str();
        }
    }
    return !out.system.empty() && !out.profileId.empty();
}

std::string SerializeGameMeta(const GameKey& key, const std::string& title, uint64_t updatedAt) {
    Json::Value o = Json::Object();
    o.objVal["system"] = Json::String(key.system);
    o.objVal["profile"] = Json::String(key.profile);
    o.objVal["game_id"] = Json::String(key.gameId);
    if (!title.empty()) o.objVal["title"] = Json::String(title);
    o.objVal["updated_at"] = Json::Number(static_cast<double>(updatedAt));
    return Json::Stringify(o);
}

std::string SerializeActivitySessions(const std::vector<ActivitySession>& sessions) {
    Json::Value root = Json::Object();
    root.objVal["schema_version"] = Json::Number(1);
    Json::Value arr = Json::Array();
    for (const auto& s : sessions) {
        Json::Value o = Json::Object();
        o.objVal["game"] = Json::String(s.gameId);
        o.objVal["start"] = Json::Number(static_cast<double>(s.startTs));
        o.objVal["end"] = Json::Number(static_cast<double>(s.endTs));
        o.objVal["device"] = Json::String(s.deviceId);
        o.objVal["platform"] = Json::String(s.platform);
        if (!s.source.empty()) o.objVal["source"] = Json::String(s.source);
        arr.arrVal.push_back(std::move(o));
    }
    root.objVal["sessions"] = std::move(arr);
    return Json::Stringify(root);
}

bool DeserializeActivitySessions(const std::string& json, std::vector<ActivitySession>& out) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;
    out.clear();
    const auto& arr = root["sessions"];
    if (arr.type != Json::Type::Array) return true;
    for (const auto& sv : arr.arrVal) {
        if (sv.type != Json::Type::Object) continue;
        ActivitySession s;
        s.gameId = sv["game"].str();
        s.startTs = static_cast<uint64_t>(sv["start"].integer());
        s.endTs = static_cast<uint64_t>(sv["end"].integer());
        s.deviceId = sv["device"].str();
        s.platform = sv["platform"].str();
        s.source = sv["source"].str();
        if (!s.gameId.empty() && s.endTs >= s.startTs) {
            out.push_back(std::move(s));
        }
    }
    return true;
}

std::string SerializeMigrationState(const MigrationState& mig) {
    Json::Value root = Json::Object();
    root.objVal["steam_account_id"] = Json::Number(static_cast<double>(mig.steamAccountId));
    root.objVal["started_at"] = Json::Number(static_cast<double>(mig.startedAt));
    auto toArr = [](const std::vector<std::string>& v) {
        Json::Value a = Json::Array();
        for (const auto& s : v) a.arrVal.push_back(Json::String(s));
        return a;
    };
    root.objVal["pending_app_ids"] = toArr(mig.pendingAppIds);
    root.objVal["completed_app_ids"] = toArr(mig.completedAppIds);
    root.objVal["failed_app_ids"] = toArr(mig.failedAppIds);
    return Json::Stringify(root);
}

bool DeserializeMigrationState(const std::string& json, MigrationState& out) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return false;
    out = MigrationState{};
    out.steamAccountId = static_cast<uint32_t>(root["steam_account_id"].integer());
    out.startedAt = static_cast<uint64_t>(root["started_at"].integer());
    auto fromArr = [](const Json::Value& a, std::vector<std::string>& dst) {
        if (a.type != Json::Type::Array) return;
        for (const auto& v : a.arrVal) {
            if (!v.str().empty()) dst.push_back(v.str());
        }
    };
    fromArr(root["pending_app_ids"], out.pendingAppIds);
    fromArr(root["completed_app_ids"], out.completedAppIds);
    fromArr(root["failed_app_ids"], out.failedAppIds);
    return true;
}

std::string BuildCloudReadmeText() {
    return
        "CloudRedirect v4 Storage\n"
        "========================\n"
        "This folder is managed by CloudRedirect v4+.\n"
        "Do NOT manually delete or rename FORMAT_VERSION.txt, registry.json, or blobs/.\n"
        "\n"
        "Layout:\n"
        "  systems/<system>/<profile>/<game_id>/\n"
        "    state.json       - Current HEAD manifest and recent snapshot timeline\n"
        "    snapshots/*.json - Immutable save history (Git-style snapshots)\n"
        "    blobs/<sha256>   - Deduplicated save content (flat CAS, optional .z compression)\n";
}

} // namespace Format
} // namespace CloudRedirectV4
