<div align="center">

# CloudRedirect v4

**Unified, multi-system cloud save synchronization & playtime tracking for Windows, Linux, and Android.**

[![Version](https://img.shields.io/badge/version-4.0.0-blue.svg)](https://github.com/Vigno04/CloudRedirect/releases)
[![Platforms](https://img.shields.io/badge/platforms-Windows%20%7C%20Linux%20%7C%20Android-22c55e.svg)](#quick-start)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

[Features](#features) • [Ecosystem](#supported-apps--ecosystem) • [Storage Providers](#supported-storage-providers) • [For Developers](#for-developers--add-cloudredirect-to-your-app) • [Quick Start](#quick-start) • [Building](#building-from-source)

</div>

---

CloudRedirect intercepts Steam's internal cloud save RPCs (`cloud_redirect.dll` / `cloud_redirect.so`) and provides a **generic v4 Bridge** for Android and Desktop launchers, emulators, and native game ports—syncing saves to **your own cloud storage** with Git-style snapshot history, cross-platform playtime tracking, and zero vendor lock-in.

## Features

- **Unified v4 Engine (Git-Style Snapshots):** Content-addressed SHA-256 blobs with `miniz` compression, atomic two-phase pulls, automatic pre-pull local backups, anti-corruption guardrails, snapshot pinning, and non-destructive rollback.
- **Multi-System Layout:** Stores saves under `systems/<system>/<profile>/<gameId>/`, supporting Steam, Nintendo DS, Switch/Switch 2, PS2, PSP, native ports (e.g. Longshot), and custom systems without modifying CloudRedirect.
- **Resumable v3 → v4 Migration:** Non-destructive migration of legacy v3 Steam saves, playtime, and achievements with pause/resume support (original v3 files remain untouched).
- **Cross-Platform Playtime & Achievements:** Tracks PC (Windows/Linux) and Android sessions in `activity/<year>.json` and `stats.json` (with a 12-week GitHub-style heatmap on Android), plus bidirectional GSE `achievements.json` merging.
- **Standalone Android Companion App:** Jetpack Compose UI with system icons, Git snapshot timeline, profile management & Limbo assignment, and APK-signature-verified `content://com.cloudredirect.bridge`.
- **Generic Desktop Bridge (Windows & Linux):** Two-command CLI bridge (`v4-bridge-pre-launch` / `v4-bridge-post-exit`) with user app-approval, profile Limbo, and automatic session playtime tracking.
- **Steam Ecosystem Compatibility:** Works out of the box with Steam build 1791+, **LuaTools**, and **GameNative**.

## Supported Apps & Ecosystem

All ecosystem repositories are organized under the **[CloudRedirect GitHub Project](https://github.com/users/Vigno04/projects/1)**:

| App / Project | Platforms | Description |
|---|---|---|
| **[CloudRedirect](https://github.com/Vigno04/CloudRedirect)** *(this repo)* | Windows, Linux, Android | Core v4 sync engine, Steam Cloud RPC hook (`cloud_redirect.dll` / `cloud_redirect.so`), Windows/Linux GUI, CLI, and standalone Android companion app. |
| **[GameNative](https://github.com/Vigno04/GameNative)** | Android | Android Steam game launcher integrated with CloudRedirect v4 via `content://com.cloudredirect.bridge` (cloud saves, Android playtime tracking, and bidirectional GSE achievements). |
| **[LuaTools-Android](https://github.com/Vigno04/LuaTools-Android)** & **[LuaTools-Fixes](https://github.com/Vigno04/LuaTools-Fixes)** | Android, Windows | Companion tools and patches for the LuaTools Steam ecosystem, fully compatible with CloudRedirect v4. |
| **[melonDS Android](https://github.com/Vigno04/melonDS-android)** *(Emulator Proof of Concept)* | Android | Open-source Nintendo DS emulator forked as a reference PoC for CloudRedirect v4 (`system="nds"`, `.sav` sync & playtime). **Total integration diff: only 3 files (+17 lines in existing code + 1 standalone 177-line `CloudRedirectBridge.kt`).** |

## Supported Storage Providers

| Provider | Notes |
|---|---|
| **Google Drive** | Uses `clasp` OAuth by default. **Not advised for v3 → v4 migrations or heavy transfers** due to Google HTTP 403 rate limits—all platforms include a built-in 5-step guide to configure your own free personal Google Cloud Client ID/Secret. |
| **OneDrive** | OAuth2 PKCE login on Windows, Linux, and Android. |
| **Cloudflare R2** | S3-compatible object storage with custom endpoint & prefix support. |
| **S3-Compatible** | AWS S3, MinIO, Backblaze B2, Wasabi, DigitalOcean Spaces, etc. |
| **WebDAV** | Nextcloud, ownCloud, Alist, and custom WebDAV servers. |
| **Local Folder / Mapped Drive** | Sync directly to a local directory, NAS, or Syncthing/network share. |

## For Developers — Add CloudRedirect to Your App

Any Windows, Linux, or Android launcher, emulator, or native port (such as **Longshot**, **melonDS**, **RetroArch**, etc.) can add full multi-provider cloud saves and playtime tracking **without modifying CloudRedirect**.

On desktop, it takes just two CLI calls around game launch and exit:

```sh
# 1) Pull latest saves & start playtime session
cloud_redirect_cli v4-bridge-pre-launch <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]

# 2) Push updated saves & record playtime session
cloud_redirect_cli v4-bridge-post-exit  <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]
```

Users approve your app **once** inside CloudRedirect, and everything else—provider auth, profile Limbo mapping, SHA-256 deduplication, snapshot history, anti-corruption guardrails, and playtime tracking—is handled automatically.

👉 **Read the full integration tutorial (Desktop CLI + Android `ContentProvider`, standardized system IDs, JSON schemas, and Rust/Python/Kotlin examples) in [`docs/INTEGRATION.md`](docs/INTEGRATION.md), or inspect the [melonDS Android Proof of Concept](https://github.com/Vigno04/melonDS-android).**

## Quick Start

### Windows
1. Download `CloudRedirect.exe` from the [Releases](https://github.com/Vigno04/CloudRedirect/releases) page.
2. Open **Setup**, run the patches, and deploy `cloud_redirect.dll`.
3. Open **Cloud Provider**, pick your storage provider, and sign in / configure credentials.
4. Open **Cloud v4** to migrate existing v3 saves (if any), browse snapshot timelines, or approve Desktop Bridge apps.

### Linux
1. Download `cloud_redirect_linux.tar.gz` from [Releases](https://github.com/Vigno04/CloudRedirect/releases) (or build `cloud-redirect-ui` from `ui-linux/`).
2. Configure your storage provider in **Cloud Provider** and deploy `cloud_redirect.so`.
3. Use the **Cloud v4** tab to manage v3 → v4 migration, snapshots, and Desktop Bridge approvals.

### Android
1. Install `CloudRedirect-Android.apk` from [Releases](https://github.com/Vigno04/CloudRedirect/releases).
2. Grant Notifications & Battery Optimization exclusion when prompted (so background sync and approval prompts work reliably).
3. Configure your storage provider in **Impostazioni → Cloud & Provider**.
4. Launch games from **GameNative** or **melonDS Android**—tap **Approva** on the first-launch notification and link your profile in **Limbo** if prompted.

## Building from Source

### Windows
```cmd
cmake -S . -B build -G "Visual Studio 17 2022" -A x64
cmake --build build --config Release --target cloud_redirect cloud_redirect_cli v4_engine_tests
ctest --test-dir build -C Release --output-on-failure
dotnet publish ui/CloudRedirect.csproj -c Release -r win-x64 --self-contained false -o dist/publish
```

### Linux
```sh
cmake -S . -B build-linux -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build-linux --parallel
ctest --test-dir build-linux --output-on-failure
```

### Android
```sh
cmake -S . -B build-android-arm64 -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DCMAKE_BUILD_TYPE=Release
cmake --build build-android-arm64 --target cloud_redirect_android --parallel
cp build-android-arm64/libcloud_redirect_android.so android/app/src/main/jniLibs/arm64-v8a/
cd android && ./gradlew assembleDebug --no-daemon
```

## Support

If you'd like to help cover dev tools, testing hardware, and electricity bills :(, voluntary one-time tips are always appreciated *(no perks attached)*:

[![Sponsor on GitHub](https://img.shields.io/badge/Sponsor-GitHub%20Sponsors-0f172a?style=flat-square&logo=githubsponsors&logoColor=ea4aaa&labelColor=1e293b)](https://github.com/sponsors/Vigno04)
[![Support on Ko-fi](https://img.shields.io/badge/Support-Ko--fi-0f172a?style=flat-square&logo=ko-fi&logoColor=ffffff&labelColor=1e293b)](https://ko-fi.com/vigno04)

## Credits & License

- Original project by [Selectively11](https://github.com/Selectively11).
- Maintained and extended to v4 by [Davide Vignali (Vigno04)](https://github.com/Vigno04).
- Licensed under the [MIT License](LICENSE).
