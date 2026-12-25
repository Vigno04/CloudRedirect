# Integrating Your App with CloudRedirect v4

CloudRedirect v4 provides a **generic, zero-touch bridge** on **Windows**, **Linux**, and **Android**.  
Your launcher, emulator, or native game port does **not** need any cloud provider SDKs, OAuth flows, conflict logic, or playtime timers—just two hook calls around game launch and exit:

1. **Pre-Launch:** Pulls the latest cloud saves into your save folder and starts a playtime session.
2. **Post-Exit:** Pushes updated saves as a deduplicated Git-style snapshot and records the playtime session into `activity/<year>.json` and `stats.json`.

Users approve your app **once** inside CloudRedirect; after that, cloud saves and playtime tracking work automatically across all their configured providers (Google Drive, OneDrive, Cloudflare R2, S3, WebDAV, or local folder).

---

## Choosing `system`, `profile`, and `game_id`

CloudRedirect stores every game under `systems/<system>/<profile>/<gameId>/`:

| Parameter | Purpose | Examples |
|---|---|---|
| `app_id` | Stable reverse-DNS identifier for your app (used for user approval & snapshot `source`). | `dev.magicbean.longshot`, `org.eden_emu.eden`, `com.example.mylauncher` |
| `app_name` | Human-readable name shown to the user in the approval prompt. | `"Longshot Launcher"`, `"Eden"` |
| `system` | Lowercase canonical system ID. **Use a standardized console ID** from the table below whenever your saves are format-compatible with that platform (e.g. `switch2` for Longshot so users can move freely between native builds and emulators), or pick a custom slug for your own standalone game/engine. | `steam`, `switch`, `switch2`, `psp`, `ps2`, `android`, `my-indie-game` |
| `local_profile` | Your app's local user/profile ID (UUID, slot name, or `"default"`). CloudRedirect maps each device's local profile to a cloud profile automatically via **Profile Limbo**. | `0000000000000001`, `user-main`, `default` |
| `game_id` | Stable game identifier (Title ID, AppID, serial, or slug). | `0400486024DEC000`, `2893570`, `SLUS-20062` |
| `game_title` *(optional)* | Human-readable game name displayed in CloudRedirect's UI. | `"The Legend of Zelda: Ocarina of Time"` |

> **Tip (Mod-isolated saves):** If your app supports per-mod or per-randomizer-seed save folders, pass that specific folder as `save_dir` and append the mod/seed name to `local_profile` or `game_id` so modded saves never overwrite vanilla saves.

### Standard System IDs (Cross-App Compatibility)

CloudRedirect accepts **any** lowercase alphanumeric/hyphen `system` string (nothing is hardcoded or blocked), so standalone PC/Android games can define their own namespace.  
However, **emulators, native recompilations, and multi-app launchers SHOULD use these canonical IDs** so saves remain 100% portable between apps (for example, playing natively in **Longshot** on PC/Steam Deck and continuing in an emulator on another device):

| Category | Canonical `system` ID | Display Name | Recommended `game_id` |
|---|---|---|---|
| **PC Storefronts** | `steam`, `gog`, `epic`, `pc` | Steam, GOG, Epic, PC | Store AppID or game slug |
| **Mobile** | `android`, `ios` | Android, iOS | Package / bundle ID (e.g. `com.studio.game`) |
| **Nintendo** | `switch2`, `switch`, `wiiu`, `wii`, `gc`, `n64`, `snes`, `nes`, `3ds`, `nds`, `gba`, `gbc`, `gb` | Switch 2, Switch, Wii U, Wii, GameCube, N64, SNES, NES, 3DS, DS, GBA, GBC, GB | 16-hex Title ID (`0400...` / `0100...`), GameID, or ROM serial |
| **PlayStation** | `ps3`, `ps2`, `ps1`, `psp`, `psvita` | PS3, PS2, PS1, PSP, PS Vita | Disc / Title Serial (e.g. `ULUS10041`, `SLUS-20062`) |
| **Sega / Xbox** | `dreamcast`, `saturn`, `genesis`, `xbox`, `xbox360` | Dreamcast, Saturn, Genesis, Xbox, Xbox 360 | Serial or Title ID |
| **Custom / Indie** | `<your-slug>` (e.g. `celeste-mod`, `my-engine`) | Any custom name | Any stable game ID |

---

## 1. Desktop Integration (Windows & Linux)

On Windows and Linux, invoke `cloud_redirect_cli` (`cloud_redirect_cli.exe` on Windows, `cloud_redirect_cli` on Linux) before launching the game and after the game exits.

### Commands

```sh
# 1) Before launching the game (pulls saves & starts playtime timer)
cloud_redirect_cli v4-bridge-pre-launch <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]

# 2) After the game closes (pushes saves & records playtime)
cloud_redirect_cli v4-bridge-post-exit  <app_id> <app_name> <system> <local_profile> <game_id> <save_dir> [game_title]
```

> **Important:** Always call `v4-bridge-pre-launch` **before** the game opens its save files, and `v4-bridge-post-exit` **after** the game process has fully exited and flushed its saves.

### JSON Responses

Both commands print a single JSON object to `stdout`:

#### `v4-bridge-pre-launch`
```json
{
  "success": true,
  "approval_required": false,
  "blocked": false,
  "profile_unmapped": false,
  "had_newer": true,
  "cloud_cn": 12,
  "downloaded_blobs": 3,
  "skipped_unchanged": 1,
  "cloud_profile": "main"
}
```

#### `v4-bridge-post-exit`
```json
{
  "success": true,
  "approval_required": false,
  "blocked": false,
  "staged_in_limbo": false,
  "guardrail_triggered": false,
  "new_cn": 13,
  "uploaded_blobs": 1,
  "reused_blobs": 3,
  "session_seconds": 2740,
  "cloud_profile": "main"
}
```

### Handling Special States

| Flag in JSON | Meaning | Recommended action in your app |
|---|---|---|
| `approval_required: true` | First time your app called CloudRedirect; it is now listed as **Pending** in **CloudRedirect → Cloud v4 → Desktop Bridge**. | Show a non-blocking toast/notice ("Approve this app in CloudRedirect to enable cloud saves") and continue launching normally. |
| `blocked: true` | The user explicitly blocked your app in CloudRedirect. | Skip cloud sync silently and launch normally. |
| `profile_unmapped: true` | First launch for this `local_profile` on this PC; no cloud profile linked yet. | Continue launching normally. On exit, CloudRedirect will park the save in **Limbo** until the user assigns it to a cloud profile. |
| `staged_in_limbo: true` | Save was safely parked locally in Limbo and will upload as soon as the user maps the profile in CloudRedirect. | Show an optional info notice ("Assign your profile in CloudRedirect to finish syncing"). |
| `guardrail_triggered: true` | Anti-corruption guardrail blocked an upload (e.g. >50% of save files deleted or 0-byte file). | Warn the user; they can inspect/force-push from CloudRedirect if intentional. |

### Minimal Rust Example (Desktop Launcher)

```rust
use std::process::Command;

fn run_cloudredirect_bridge(
    phase: &str, // "v4-bridge-pre-launch" or "v4-bridge-post-exit"
    save_dir: &str,
    local_profile: &str,
    game_id: &str,
    game_title: &str,
) -> Option<String> {
    let cli = if cfg!(windows) { "cloud_redirect_cli.exe" } else { "cloud_redirect_cli" };
    let output = Command::new(cli)
        .args([
            phase,
            "dev.magicbean.longshot",
            "Longshot Launcher",
            "switch2", // Canonical console ID for cross-sync between native port & emulators
            local_profile,
            game_id,
            save_dir,
            game_title,
        ])
        .output()
        .ok()?;
    String::from_utf8(output.stdout).ok()
}
```

### Minimal Python Example

```python
import json, shutil, subprocess

def cloudredirect_bridge(phase, save_dir, local_profile, game_id, game_title=""):
    cli = shutil.which("cloud_redirect_cli")
    if not cli:
        return None  # CloudRedirect not installed
    args = [cli, phase, "com.example.myemu", "My Emulator", "ps2", local_profile, game_id, save_dir]
    if game_title:
        args.append(game_title)
    res = subprocess.run(args, capture_output=True, text=True)
    return json.loads(res.stdout) if res.stdout.strip() else None
```

---

## 2. Android Integration (`content://com.cloudredirect.bridge`)

On Android, third-party apps communicate with the standalone **CloudRedirect** app (`com.cloudredirect.app`) through its `ContentProvider` bridge. Caller identity is automatically verified by **APK signing certificate SHA-256**—users receive a notification with **Approve / Block** buttons on the first call (with a 15-second pre-launch wait so sync can proceed immediately once approved).

### Step 1: Add `<queries>` to `AndroidManifest.xml`

```xml
<queries>
    <package android:name="com.cloudredirect.app" />
</queries>
```

### Step 2: Pre-Launch Pull (`sync_pre_launch`)

> **Important (Android Threading):** Always invoke `contentResolver.call(...)`, `openInputStream(...)`, and `openOutputStream(...)` on a **background thread** (e.g. `Dispatchers.IO`). Calls perform network I/O and may wait for initial user approval, so calling from the main/UI thread will trigger ANRs or `NetworkOnMainThreadException`.

```kotlin
val uri = Uri.parse("content://com.cloudredirect.bridge")
val extras = Bundle().apply {
    putString("system", "switch")
    putString("profile", localProfileUuid)
    putString("game_id", titleId)
}
val res = context.contentResolver.call(uri, "sync_pre_launch", titleId, extras)
if (res?.getBoolean("ok", false) == true && res.getBoolean("has_files", false)) {
    val zipUri = Uri.parse(res.getString("zip_uri"))
    context.contentResolver.openInputStream(zipUri)?.use { input ->
        // Unzip entries into your game's local save directory
    }
}
```

Handle bridge result flags the same way as the Desktop CLI:
- `ok == false` with `approval_required == true`: prompt the user to approve your app in CloudRedirect and continue launching.
- `ok == false` with `blocked == true`: skip cloud sync silently.
- `profile_unmapped == true` / `staged_in_limbo == true`: local saves were parked safely until the user maps the profile in Limbo.

### Step 3: Post-Exit Push (`sync_post_exit`)

> **Ordering Note:** Ensure your app has already been approved (typically via `sync_pre_launch` or `ping`) before calling `openOutputStream(...)`, as `openFile()` rejects unapproved or blocked callers.

1. Write a ZIP of the game's save directory to `content://com.cloudredirect.bridge/cloud_in/<system>/<game_id>`:
   ```kotlin
   val inUri = Uri.parse("content://com.cloudredirect.bridge/cloud_in/$system/$titleId")
   context.contentResolver.openOutputStream(inUri, "wt")?.use { out ->
       // Zip local save directory into `out`
   }
   ```
2. Trigger the push & automatic playtime recording:
   ```kotlin
   val pushRes = context.contentResolver.call(uri, "sync_post_exit", titleId, extras)
   ```

### Health Check (`ping`)

Before syncing, you can check whether CloudRedirect is installed and supports v4:
```kotlin
val ping = context.contentResolver.call(uri, "ping", null, null)
val available = ping?.getBoolean("ok", false) == true && ping.getInt("bridge_version", 0) >= 4
```

---

## Testing Your Integration Locally

1. Open **CloudRedirect** and configure any provider (even **Local Folder** works great for offline testing).
2. Run your pre-launch hook once — confirm it returns `approval_required: true` and appears under **Cloud v4 → Desktop Bridge** (or Android **Settings → Security & Approved Apps**).
3. Click **Approve** in CloudRedirect.
4. Run pre-launch → modify a save file → run post-exit, and verify:
   - A new snapshot (`CN #1`, `CN #2`, ...) appears in CloudRedirect's timeline.
   - Playtime appears in the Stats view after a session of ≥ 1 minute.
