# CloudRedirect v3.0.2 — Verification Handoff

## Release identity

- **New version:** `3.0.2`
- **Intended tag:** `v3.0.2`
- **Status:** Prepared in the working tree; **not tagged, published, or uploaded**.
- `Version.props` sets `<ReleaseVersion>3.0.2</ReleaseVersion>`. The release workflow example and dispatch defaults use `v3.0.2`.

This is a verification handoff, not evidence that a public release has been created.

## Plan and goals

1. Recover safely from interrupted/failed uploads and protect unpublished local data.
2. Make Cloudflare R2 account-ID configuration errors clearer.
3. Avoid retrying TLS/certificate failures while preserving retries for transient errors.
4. Add Italian selection and WPF resources with key/placeholder parity.
5. Set release defaults to v3.0.2 and add focused native regression tests.

## What changed

### Interrupted-upload recovery

- Persist upload-in-progress/pending state through interrupted or unsuccessful publish attempts.
- Retain the marker through normal launch recovery; clear it when pending operations are explicitly ignored or a batch completes successfully.
- Add a changelist recovery guard that returns a safe delta in the relevant interrupted-upload case, protecting unpublished local state from stale cloud contents.
- Add journal tests for active/pending markers, launch recovery, ignored pending operations, successful batch completion, and failed publish retention.

Relevant files: `src/common/pending_ops_journal.cpp`, `src/common/pending_ops_journal.h`, `src/common/rpc_handlers.cpp`, `tests/pending_ops_journal_tests.cpp`.

### R2 validation

- Require a derived Cloudflare R2 account ID to be exactly 32 lowercase hexadecimal characters before creating the default endpoint.
- Log actionable diagnostics for missing/invalid IDs, including that an API token/access key is not the account ID.
- Add tests for a valid ID and representative invalid values.

Relevant files: `src/providers/r2_provider.cpp`, `src/providers/r2_provider.h`, `tests/r2_provider_tests.cpp`.

**Coverage limitation:** the test exercises the shared ID validator, not endpoint parsing or `DefaultEndpoint()` end-to-end. Please consider adding/reviewing tests for default and custom endpoint behavior.

### TLS retry behavior

- Add a `tlsFailure` field to the shared HTTP response type.
- Classify TLS/certificate failures in Windows and Linux transports; stop S3-compatible retries when the failure is classified as TLS.
- Android uses the Linux HTTP utility header and its native target built with the new response field. The Android transport does not add the Windows/Linux TLS-specific classification.

Relevant files include `src/platform/linux/http_transport_linux.cpp`, `src/platform/linux/http_util.h`, `src/platform/win/http_transport_win.cpp`, `src/platform/win/http_util.h`, and `src/providers/s3_provider.cpp`.

### Italian WPF localization

- Add Italian to the Settings language selector and add `ui/Resources/Strings.it.resx`.
- English/Italian resources have **575 keys each**, with **zero missing keys, extra keys, or placeholder mismatches**.

Relevant files: `ui/Pages/SettingsPage.xaml.cs`, `ui/Resources/Strings.resx`, `ui/Resources/Strings.it.resx`.

**Review limitation:** translations were checked for resource parity but still need a fluent Italian speaker's quality review in context.

### Release/test integration

- Set the shared version and workflow defaults/examples to 3.0.2 / `v3.0.2`.
- Register the focused native tests in CMake and adjust `.gitignore` so their source files remain trackable.

## Validation performed

Passed in the development environment:

- Windows native DLL build (`cloud_redirect`).
- Windows CLI build (`cloud_redirect_cli`).
- Android arm64 native shared-library build (`cloud_redirect_android`).
- Focused CTest run from `build-v302`: `pending_ops_journal_tests` and `r2_provider_tests` — **2/2 passed**.
- `git diff --check`.
- Italian resource XML parsing and key/placeholder parity (575 keys; no differences).
- Source metadata scan: no remaining `3.0.1` or `v3.0.1` version literals.

Build output is local under `build-v302` and `build-android-arm64`; no release package was published.

## Remaining verifier actions

- [ ] Review the complete source diff, especially upload recovery and platform TLS classification/retries.
- [ ] Exercise R2 default endpoint construction and custom endpoint parsing, or request tests for those cases.
- [ ] Have an Italian speaker review the WPF text in context.
- [ ] Build/publish WPF with the .NET 8 SDK. This was **not run locally**: the environment had the .NET runtime but not the SDK. The release workflow installs the SDK in CI.
- [ ] Run any broader project tests/platform builds required by the release checklist.
- [ ] After approval, create/publish `v3.0.2` through the normal release process.

## Working-tree note

Changes are local and uncommitted/untagged. The working tree includes project modifications from the work leading to this release; inspect the complete diff rather than assuming this handoff lists every changed file.

## Suggested review starting points

- Upload journal/recovery: `src/common/pending_ops_journal.cpp`, `src/common/rpc_handlers.cpp`, `tests/pending_ops_journal_tests.cpp`
- R2 validation: `src/providers/r2_provider.h`, `src/providers/r2_provider.cpp`, `tests/r2_provider_tests.cpp`
- TLS/retry path: `src/platform/linux/`, `src/platform/win/`, `src/providers/s3_provider.cpp`
- Version/localization: `Version.props`, `.github/workflows/build-release.yml`, `ui/Pages/SettingsPage.xaml.cs`, `ui/Resources/Strings.it.resx`
- Build/test setup: `CMakeLists.txt`, `.gitignore`

---

Prepared for independent verification. This summary does not replace source review or release approval.
