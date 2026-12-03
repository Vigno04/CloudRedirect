#include "r2_provider.h"

#include <cstdio>

static int g_failures = 0;

#define CHECK(cond)                                                        \
    do {                                                                   \
        if (!(cond)) {                                                     \
            std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);    \
            ++g_failures;                                                  \
        }                                                                  \
    } while (0)

// Test subclass to expose protected DefaultEndpoint() and ParseExtraCredentials().
class TestR2Provider : public R2Provider {
public:
    using R2Provider::R2Provider;
    std::string Endpoint() const { return DefaultEndpoint(); }
    bool Parse(const std::string& json) { return ParseExtraCredentials(json); }
};

int main() {
    CHECK(IsValidR2AccountId("0123456789abcdef0123456789abcdef"));
    CHECK(!IsValidR2AccountId(""));
    CHECK(!IsValidR2AccountId("abcd"));
    CHECK(!IsValidR2AccountId("0123456789ABCDEF0123456789ABCDEF"));
    CHECK(!IsValidR2AccountId("api-token-not-an-account-id"));

    // DefaultEndpoint: valid account ID produces the expected host.
    {
        TestR2Provider p;
        CHECK(p.Parse("{\"account_id\":\"0123456789abcdef0123456789abcdef\"}"));
        CHECK(p.Endpoint() == "0123456789abcdef0123456789abcdef.r2.cloudflarestorage.com");
    }

    // DefaultEndpoint: empty account ID returns empty string.
    {
        TestR2Provider p;
        CHECK(p.Parse("{}"));
        CHECK(p.Endpoint().empty());
    }

    // DefaultEndpoint: invalid account ID (wrong length) returns empty string.
    {
        TestR2Provider p;
        CHECK(p.Parse("{\"account_id\":\"tooshort\"}"));
        CHECK(p.Endpoint().empty());
    }

    // DefaultEndpoint: invalid account ID (uppercase) returns empty string.
    {
        TestR2Provider p;
        CHECK(p.Parse("{\"account_id\":\"0123456789ABCDEF0123456789ABCDEF\"}"));
        CHECK(p.Endpoint().empty());
    }

    // DefaultEndpoint: invalid account ID (non-hex) returns empty string.
    {
        TestR2Provider p;
        CHECK(p.Parse("{\"account_id\":\"zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz\"}"));
        CHECK(p.Endpoint().empty());
    }

    if (g_failures == 0) {
        std::printf("r2_provider_tests: all tests passed\n");
        return 0;
    }
    std::printf("r2_provider_tests: %d failure(s)\n", g_failures);
    return 1;
}
