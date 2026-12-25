#include "cloud_provider.h"
#include "cloud_storage.h"
#include "local_disk_provider.h"
#include "google_drive_provider.h"
#include "onedrive_provider.h"
#include "s3_provider.h"
#include "r2_provider.h"
#include "webdav_provider.h"
#include "json.h"
#include "log.h"

#include <cctype>
#include <memory>
#include <string>

std::unique_ptr<ICloudProvider> CreateCloudProvider(const std::string& name) {
    std::string lower = name;
    for (auto& c : lower) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));

    if (lower == "local" || lower == "folder") {
        return std::make_unique<LocalDiskProvider>();
    }
    if (lower == "r2") {
        return std::make_unique<R2Provider>();
    }
    if (lower == "s3") {
        return std::make_unique<S3Provider>();
    }
    if (lower == "webdav" || lower == "dav") {
        return std::make_unique<WebDavProvider>();
    }
    auto wireAuthCallback = [](std::unique_ptr<CloudProviderBase> p)
        -> std::unique_ptr<ICloudProvider> {
        p->SetAuthFailureCallback(&CloudStorage::NotifyAuthFailure);
        return p;
    };
    if (lower == "gdrive") {
        return wireAuthCallback(std::make_unique<GoogleDriveProvider>());
    }
    if (lower == "onedrive") {
        return wireAuthCallback(std::make_unique<OneDriveProvider>());
    }
    LOG("[CloudStorage] CreateCloudProvider: unknown provider '%s'", name.c_str());
    return nullptr;
}

std::string ResolveProviderTokenPath(const std::string& configDir,
                                     const std::string& configJson,
                                     const std::string& provider) {
    std::string p = provider;
    for (auto& c : p) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));

    if (!configJson.empty()) {
        Json::Value root = Json::Parse(configJson);
        if (root.type == Json::Type::Object) {
            const Json::Value& paths = root["token_paths"];
            if (root.has("token_paths") && paths.type == Json::Type::Object) {
                for (const std::string& key : {provider, p}) {
                    if (paths.has(key) && paths[key].type == Json::Type::String &&
                        !paths[key].str().empty())
                        return paths[key].str();
                }
            }
            std::string active = root["provider"].str();
            for (auto& c : active) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
            if (root.has("provider") && active == p &&
                root.has("token_path") && root["token_path"].type == Json::Type::String &&
                !root["token_path"].str().empty()) {
                return root["token_path"].str();
            }
        }
    }

    if (p == "r2")       return configDir + "r2_credentials.json";
    if (p == "s3")       return configDir + "s3_credentials.json";
    if (p == "webdav" || p == "dav")
        return configDir + "webdav_credentials.json";
#ifdef _WIN32
    if (p == "gdrive")   return configDir + "google_tokens.json";
    if (p == "onedrive") return configDir + "onedrive_tokens.json";
#endif
    return configDir + "tokens_" + p + ".json";
}
