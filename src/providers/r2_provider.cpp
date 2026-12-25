#include "r2_provider.h"
#include "json.h"
#include "log.h"

bool R2Provider::ParseExtraCredentials(const std::string& json) {
    Json::Value root = Json::Parse(json);
    if (root.type != Json::Type::Object) return true;
    const auto& v = root["account_id"];
    m_accountId = (v.type == Json::Type::String) ? v.str() : std::string();
    return true;
}

std::string R2Provider::DefaultEndpoint() const {
    if (m_accountId.empty()) {
        LOG("[R2] account_id missing from credentials; set it to your 32-character "
            "Cloudflare account ID, or set \"endpoint\" for a custom host");
        return {};
    }
    if (!IsValidR2AccountId(m_accountId)) {
        LOG("[R2] account_id is not a 32-character hex Cloudflare account ID "
            "(got %zu chars); check you did not paste an API token or access key",
            m_accountId.size());
        return {};
    }
    return m_accountId + ".r2.cloudflarestorage.com";
}
