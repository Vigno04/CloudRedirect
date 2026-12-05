#pragma once

#include <string>
#include <vector>

namespace CloudRedirectV4Cli {

// Dispatches any "v4-*" command for both CLI and Android JNI.
// Returns true if cmd was handled (writing JSON to outJson), false otherwise.
bool DispatchCommand(const std::string& cmd,
                     const std::vector<std::string>& args,
                     std::string& outJson);

} // namespace CloudRedirectV4Cli
