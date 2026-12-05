#pragma once

#include "v4_types.h"

#include <cstdint>
#include <string>
#include <vector>

namespace CloudRedirectV4 {
namespace Format {

// SHA-256 hex (64 lowercase hex chars)
std::string Sha256Bytes(const uint8_t* data, size_t len);
std::string Sha256Bytes(const std::vector<uint8_t>& data);

// Compression using bundled miniz (zlib stream).
// Returns true and writes compressed bytes into outCompressed if compressed size
// is strictly smaller than raw size (and raw size >= 64 bytes).
bool TryCompressBlob(const std::vector<uint8_t>& raw, std::vector<uint8_t>& outCompressed);
bool DecompressBlob(const std::vector<uint8_t>& compressed,
                    uint64_t expectedRawSize,
                    std::vector<uint8_t>& outRaw);

// JSON serialization / deserialization
std::string SerializeGameState(const V4GameState& state);
bool DeserializeGameState(const std::string& json, V4GameState& out);

std::string SerializeSnapshot(const Snapshot& snap);
bool DeserializeSnapshot(const std::string& json, Snapshot& out);

std::string SerializeRegistry(const Registry& reg);
bool DeserializeRegistry(const std::string& json, Registry& out);

std::string SerializeProfileInfo(const ProfileInfo& prof);
bool DeserializeProfileInfo(const std::string& json, ProfileInfo& out);

std::string SerializeGameMeta(const GameKey& key, const std::string& title, uint64_t updatedAt);

std::string SerializeActivitySessions(const std::vector<ActivitySession>& sessions);
bool DeserializeActivitySessions(const std::string& json, std::vector<ActivitySession>& out);

std::string SerializeMigrationState(const MigrationState& mig);
bool DeserializeMigrationState(const std::string& json, MigrationState& out);

// README.txt content written to CloudRedirect/README.txt on v4 init.
std::string BuildCloudReadmeText();

} // namespace Format
} // namespace CloudRedirectV4
