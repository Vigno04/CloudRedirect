# CloudRedirect v4

Unified, multi-system cloud save synchronization and playtime tracking for **Windows**, **Linux**, and **Android**.

CloudRedirect intercepts Steam's internal cloud save RPCs and also provides a generic **v4 Bridge** for Android and Desktop launchers/emulators (GameNative, Eden, Longshot, RetroArch, etc.), syncing saves to your own cloud storage with Git-style snapshot history.

## Features

- **Unified v4 Engine (Git-style Snapshots):** Content-addressed SHA-256 blobs with `miniz` compression, atomic two-phase pulls, automatic pre-pull backups, anti-corruption guardrails, snapshot pinning, and non-destructive rollback.
- **Multi-System Layout:** `systems/<system>/<profile>/<gameId>/` supports Steam, Switch/Eden, native recompilations (e.g. Longshot), and any future emulator or launcher without modifying CloudRedirect.
- **Resumable v3 → v4 Migration:** Non-destructive migration of legacy v3 Steam saves, playtime, and achievements with pause/resume support.
- **Cross-Platform Playtime & Achievements:** Tracks PC (Windows/Linux) and Android sessions in `activity/<year>.json` and `stats.json`, plus bidirectional GSE `achievements.json` merging.
- **Standalone Android Companion App:** Jetpack Compose UI with Git timeline, playtime heatmap, profile limbo assignment, and APK-signature-verified `content://com.cloudredirect.bridge`.
- **Generic Desktop Bridge (Windows & Linux):** App-approval gate + automatic profile resolution, save sync, and session playtime tracking for third-party PC apps.
- **Steam Ecosystem Compatibility:** Works out of the box with Steam build 1791+, **LuaTools**, and **GameNative**.

## Supported Storage Providers

- **Google Drive** *(Note: using the default shared `clasp` OAuth key is not advised for v3 → v4 migrations or heavy transfers due to Google HTTP 403 rate limits. All platforms include a built-in 5-step guide to configure your own free personal Google Cloud Client ID/Secret.)*
- **OneDrive**
- **Cloudflare R2**
- **S3-Compatible Storage** (AWS S3, MinIO, Backblaze B2, Wasabi, etc.)
- **WebDAV** (Nextcloud, ownCloud, Alist, custom servers)
- **Local Folder / Mapped Drive**

## Supported Apps & Ecosystem

| App / Project | Platforms | Description |
|---|---|---|
| **[CloudRedirect](https://github.com/Vigno04/CloudRedirect)** *(this repo)* | Windows, Linux, Android | Core v4 sync engine, Steam Cloud RPC hook (`cloud_redirect.dll` / `libcloud_redirect.so`), Desktop GUI, CLI, and standalone Android companion app. |
| **[GameNative](https://github.com/Vigno04/GameNative)** | Android | Android Steam game launcher integrated with CloudRedirect v4 via `content://com.cloudredirect.bridge` (cloud saves, Android playtime tracking, and bidirectional GSE achievements). |
| **[LuaTools-Android](https://github.com/Vigno04/LuaTools-Android)** & **[LuaTools-Fixes](https://github.com/Vigno04/LuaTools-Fixes)** | Android, Windows | Companion tools and patches for the LuaTools Steam ecosystem, fully compatible with CloudRedirect. |
| **[melonDS Android](https://github.com/Vigno04/melonDS-android)** *(Emulator Proof of Concept)* | Android | Open-source Nintendo DS emulator forked as a reference PoC for CloudRedirect v4 (`system="nds"`, `.sav` sync & playtime). **Total integration diff: only 3 files (+17 lines in existing code + 1 standalone 177-line `CloudRedirectBridge.kt`).** |

---

## For Developers — Add CloudRedirect Support to Your App

Any Windows, Linux, or Android launcher, emulator, or native port (such as **Longshot**, **RetroArch**, or custom emulators) can add full multi-provider cloud saves and playtime tracking **without modifying CloudRedirect**.

On desktop, it takes just two CLI calls around game launch and exit:

```sh
# Pull latest saves & start playtime session
cloud_redirect_cli v4-bridge-pre-launch <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]

# Push updated saves & record playtime session
cloud_redirect_cli v4-bridge-post-exit  <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]
```

Users approve your app once inside CloudRedirect, and everything else (cloud provider auth, profile limbo mapping, SHA-256 deduplication, snapshot history, anti-corruption guardrails, and playtime tracking) is handled automatically.

👉 **Read the full integration tutorial (Desktop CLI + Android `ContentProvider`, JSON responses, and Rust/Python/Kotlin examples) in [`docs/INTEGRATION.md`](docs/INTEGRATION.md), or inspect the live [melonDS Android Proof of Concept](https://github.com/Vigno04/melonDS-android) (+17 lines across 2 existing files + 1 standalone bridge file).**

## Usage (Windows)

1. Download the latest release from the [Releases](https://github.com/Vigno04/CloudRedirect/releases) page.
2. Run `CloudRedirect.exe`.
3. In **Setup**, run the patches and deploy `cloud_redirect.dll`.
4. In **Cloud Provider**, select your storage provider and sign in / configure credentials.
5. In **Cloud v4**, migrate existing v3 saves (if any), browse snapshot timelines, and approve Desktop Bridge apps.

## Building from Source

### Windows
```cmd
cmake -S . -B build -G "Ninja Multi-Config"
cmake --build build --config Release --target cloud_redirect cloud_redirect_cli v4_engine_tests
ctest --test-dir build -C Release --output-on-failure
dotnet publish ui/CloudRedirect.csproj -c Release -r win-x64 --self-contained false -o dist/publish
```

### Linux
```sh
cmake -S . -B build-linux -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build-linux --target cloud_redirect cloud_redirect_cli v4_engine_tests
ctest --test-dir build-linux --output-on-failure
```

## Credits & License

- Original project by [Selectively11](https://github.com/Selectively11).
- Maintained and extended to v4 by [Davide Vignali (Vigno04)](https://github.com/Vigno04).
- Licensed under the MIT License.
