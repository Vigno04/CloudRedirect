#pragma once

#include <functional>
#include <string>

namespace CloudIntercept {

using AutoUpdateNotifyFn = std::function<void(int level, const char* title, const char* message)>;

// Check GitHub releases for a newer cloud_redirect.dll, verify its published SHA-256
// (fail-closed), and atomically swap it on disk (takes effect on next Steam launch).
void TryAutoUpdateDll(const AutoUpdateNotifyFn& notifyFn);

} // namespace CloudIntercept
