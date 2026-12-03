#pragma once
#include "s3_provider.h"

#include <string>
#include <cctype>

inline bool IsValidR2AccountId(const std::string& id) {
    if (id.size() != 32) return false;
    for (char c : id) {
        if (!std::isxdigit(static_cast<unsigned char>(c))) return false;
        if (std::isupper(static_cast<unsigned char>(c))) return false;
    }
    return true;
}

class R2Provider : public S3Provider {
public:
    const char* Name() const override { return "Cloudflare R2"; }

protected:
    bool ParseExtraCredentials(const std::string& json) override;
    std::string DefaultEndpoint() const override;
    std::string DefaultRegion() const override { return "auto"; }
    bool ForceUnsignedPayload() const override { return true; }
    bool ProbeVersioningAtInit() const override { return false; }
    const char* LogTag() const override { return "[R2]"; }

private:
    std::string m_accountId;
};
