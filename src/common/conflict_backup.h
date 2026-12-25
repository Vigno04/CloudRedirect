#pragma once
#include <cstdint>
#include <string>

namespace CloudStorage {

std::string CreateLocalConflictCopy(const std::string& localRoot,
                                    uint32_t accountId, uint32_t appId,
                                    const std::string& filename,
                                    const std::string& localPath);

bool PreserveLocalConflictCopy(const std::string& localRoot,
                               uint32_t accountId, uint32_t appId,
                               const std::string& filename,
                               const std::string& localPath);

void PruneStaleConflictCopies(const std::string& localRoot);

} // namespace CloudStorage
