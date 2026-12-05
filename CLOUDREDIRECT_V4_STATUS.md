# CloudRedirect v4.0 — Stato Lavori & Roadmap

*Ultimo aggiornamento: 04/12/2026*

---

## 1. Cosa è stato completato

### A. Baseline `v3.0.2` (su branch `master`, commit `c42eef8`)
- Risolto il deadlock di `SyncFromCloudInner` in `src/common/cloud_storage.cpp` (caricamento del manifest da `state.cloudredirect` quando `cloudHadNewerCN` è vero, filtro path corrotti `HasRepeatedPrefix`, persistenza atomica manifest + CN).
- Pulizia lock duplicato in `src/providers/google_drive.cpp`.
- Test nativi CTest passati (`pending_ops_journal_tests`, `r2_provider_tests`).

### B. Core C++ v4 (su branch `v4.0` in `CloudRedirect/`)
- **Nuovo modulo `src/common/v4/`:**
  - `v4_types.h`, `v4_paths.h`, `v4_format.h/.cpp`, `v4_sync_engine.h/.cpp`, `v4_cli.h/.cpp`.
  - **Struttura cloud unificata:**
    - Root: `FORMAT_VERSION.txt`, `README.txt`, `registry.json`, `MIGRATION_IN_PROGRESS.json`.
    - Giochi: `systems/<system>/<profile>/<gameId>/` (`game.json`, `state.json`, `snapshots/000001.json`, `blobs/<sha256>[.z]` **piatti** con compressione `miniz` + verifica SHA-256).
    - Statistiche/Grafici: `systems/<system>/<profile>/activity/<anno>.json` e `stats.json`.
  - **Motore stile Git:** pull incrementale per SHA-256, push deduplicato, guardrail anti-corruzione (blocca cancellazioni >50% e file 0-byte), pin sugli snapshot, rollback non distruttivo, GC con retention policy (ultimi *N* + pinnati).
  - **Profili emulatori con Limbo:** `StagePendingProfileSave`, `ListPendingProfiles`, `AssignPendingProfile` (parcheggia i salvataggi di profili sconosciuti e li carica appena l'utente li assegna da UI).
  - **Migrazione v3 → v4 riprendibile, non distruttiva e pausabile** (`DetectCloudFormat` controlla `MIGRATION_IN_PROGRESS.json` prima di `FORMAT_VERSION.txt`, supporta `progressFile` e `pauseFlagFile`).
- **Google Drive v4:** aggiunto `ResolveGenericPath` in `src/providers/google_drive.cpp` + tagliate le chiamate ridondanti in `Upload` (-60% API calls).
- **Playtime Android:** aggiunto `DevicePlaytime::android` e `PlaytimeData::playtimeAndroid` in `src/common/stats_store.h/.cpp`.
- **CLI & JNI:** tutti i comandi `v4-*` esposti sia in `src/common/cli.cpp` sia in `src/platform/android/jni_bridge.cpp`.
- **Test & Build:**
  - Suite `tests/v4_engine_tests.cpp` creata e verificata (**CTest 3/3 passati** su Windows).
  - `libcloud_redirect_android.so` (arm64) compilata e integrata.

### C. Nuova App Standalone `CloudRedirect-Android` (`c:\Dev\Personal\Bannerhub-lua\CloudRedirect-Android`)
- Package `com.cloudredirect.app`, Jetpack Compose + Material 3 tema scuro.
- **Icona adattiva vettoriale** generata da `CloudRedirect/gemini-svg.svg`.
- **UI a 3 tab:**
  - **Giochi:** ricerca, filtri *Tutti / Steam / Switch*, lista giochi reali, **Scheda Gioco** con sotto-tab *Salvataggi* (Timeline Git con *Pin* e *Ripristina*), *Achievement*, *Playtime*.
  - **Statistiche:** KPI + **heatmap stile GitHub** (12 settimane) + ripartizione PC vs Android (caricata in modo lazy).
  - **Impostazioni:** *Cloud & Provider* (GDrive, OneDrive, R2, WebDAV), *Permessi di Sistema*, *Profili & Emulatori (Limbo)*, *Sicurezza & App Approvate*.
- **TopBar & Navigazione:** nuvoletta colorata a destra (verde/gialla/rossa) che mostra solo lo **Stato Connessione**, **Pull-to-Refresh** trascinando dall'alto.
- **Popup iniziali:** richiesta guidata per **Notifiche** (`POST_NOTIFICATIONS`), **Esclusione risparmio energetico** (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) e **Passaggio v3 → v4**.
- **Background & Zero Consumi:** `SyncKeepAliveService` + `MigrationRunner` tengono viva la migrazione/sync/OAuth con **notifica con barra `%`** e bottone **Pausa / Riprendi**, spegnendosi completamente (`stopSelf`) a operazione terminata.
- **Sicurezza bridge (`com.cloudredirect.bridge`):** `AppApprovalStore` verifica la **firma APK SHA-256** del chiamante, blocca app non approvate e invia notifica per approvazione/revoca.

---

## 2. Nota critica su Google Drive (`clasp` HTTP 403)
Attualmente Google Drive usa il Client ID OAuth pubblico condiviso di `clasp`, che subisce pesanti rate-limit `HTTP 403 rateLimitExceeded` da Google (~20s di backoff per chiamata).
- **Soluzione da fare domani:**
  1. Creare un progetto Google Cloud dedicato a **CloudRedirect** (scope `drive.file`, gratuito e senza audit a pagamento) per sostituire `clasp` come default;
  2. Aggiungere in Impostazioni l'opzione **Client ID / Secret personalizzati** (stile `rclone`);
  3. Aggiungere anche **S3 generico** nella UI Android (già supportato nel core C++).

---

## 3. Cosa manca da fare (Checklist per domani)

### 1. Rifinitura `CloudRedirect-Android`
- [x] Ricompilare `.so` + APK con i fix migrazione (percentuale 0–95% → 100% a fine effettiva, checkpoint resume, skip cartelle v3 vuote, migrazione parallela 4 worker ~4x più veloce, catalogo `registry.json` in 1 GET, migrazione Playtime + Achievement + Steam tokens).
- [x] **Playtime & Achievement (`StatsStore`):** importazione automatica di `<accountId>/0/stats.json` in `systems/steam/<accountId>/stats.json`, nuovo comando `v4-get-stats` e visualizzazione completa in *Statistiche* (ore PC/Android, totale achievement, heatmap 12 settimane) e nella Scheda Gioco (*Playtime* e *Achievement*).
- [x] **Titoli & Copertine Steam:** cache locale su disco (`SteamMetadataStore.kt`) dei nomi reali e copertine ufficiali Steam nella lista giochi e nella Scheda Gioco.
- [x] **Azioni nella Scheda Gioco:** aggiunti bottoni *Pull*, *Push*, *Export ZIP* e *Import ZIP*.
- [x] **Rete & Policy:** opzione *"File grandi solo su Wi-Fi (> 10 MB)"* (in *Impostazioni → Rete & Policy* + enforcement in `CloudRedirectBridgeProvider`) e dialog visuale di risoluzione conflitti *Locale vs Cloud*.
- [x] **Provider UI:** configurazione separata (**Cloud & Provider → Configura** per il provider attivo + **Trasferimento** per cambiare provider o riscansionare v3/v4), **S3 generico**, **Google Drive Client ID / Secret personalizzati** con scope `drive` e micro-tutorial con link a Google Cloud Console.

### 2. Aggiornamento Desktop Windows (`ui/`) e Linux (`ui-linux/`) a v4
- [x] Aggiunto servizio `ui/Services/V4CliService.cs` (wrapper completo per tutti i comandi `v4-*`) e `Backend::runV4Cli` su Linux.
- [x] Aggiunto supporto **Google Drive Client ID / Secret personalizzati** (scope `drive`) in `ui/Services/OAuthService.cs`, `ui/Pages/CloudProviderPage.xaml.cs` (Windows) e `ui-linux/src/oauthservice.h/.cpp` (Linux).
- [x] Aggiunte le viste v4 **Windows WPF** (`ui/Pages/V4CloudPage.xaml/.cs` in `MainWindow.xaml`) e **Linux QML** (`ui-linux/qml/pages/V4CloudPage.qml`) con migrazione v3 → v4 (`%` + Pausa/Riprendi), filtro sistemi, timeline snapshot (*Pin*/*Ripristina*) e statistiche PC+Android.
- [x] Aggiornata la DLL Steam Windows/Linux (`src/common/cloud_storage.cpp`) con rilevamento automatico v4, Pull/Push nativo v4 e routing di `stats.json` su `systems/steam/<accountId>/stats.json` (con fallback trasparente v3).

### 3. Integrazione `GameNative` + Achievement GSE bidirezionali
- [x] Aggiornato `LuaToolsCloudSync.java` e `AndroidManifest.xml` (`<queries>` per `com.cloudredirect.app`) da `content://com.luatools.companion.bridge` a `content://com.cloudredirect.bridge` con `system="steam"`, `profile=<accountId>`, `game_id=<appId>`.
- [x] Implementato sync bidirezionale di `GSE Saves/<appId>/achievements.json` (`.cloudredirect_gse/achievements.json` nello ZIP) con merge `BitwiseOr` ed export in `v4_sync_engine.cpp`, `v4_cli.cpp` e `CloudRedirectBridgeProvider.kt` + accumulo playtime Android in `stats.json`.
- [x] Attesa approvazione pre-launch (15s) + bottoni **Approva / Blocca** direttamente nella notifica Android + gestione *App Approvate / Bloccate* in Impostazioni.

### 4. Pulizia `LuaTools` (`LuaTools-Android`, ex `companion/`)
- [x] Rimossa tutta la parte CloudRedirect ridondante (`cloud/`, `nativecore/`, `CompanionBridgeProvider.kt`, `jniLibs/`, tab Cloud) lasciando LuaTools Android focalizzato solo su libreria/manifest/script Lua; verificata build `assembleDebug` (`BUILD SUCCESSFUL`).
- [x] Cartella rinominata da `companion/` → `LuaTools-Android/` e rimossi file/cartelle temporanei (`_device_backup/`, `HANDOFF_SUMMARY.md`).

### 5. Bridge minimale su fork `Eden` (Nintendo Switch — PC & Android)
- [ ] **Android (Eden):** all'avvio del gioco chiamare `content://com.cloudredirect.bridge` → `sync_pre_launch(system="switch", profile=localUserUuid, game_id=titleId)`; alla chiusura chiamare `sync_post_exit` zippando `nand/user/save/0000000000000000/<localUuid>/<titleId>/`.
- [ ] **PC Windows/Linux (Eden):** chiamare l'endpoint locale/CLI di CloudRedirect v4 (`v4-pull` / `v4-push`) con `system="switch"`, `localUserUuid`, `titleId`.
- [ ] Test end-to-end del flusso **Limbo + Notifica** (primo salvataggio su nuovo dispositivo → notifica → *Collega a Main* → sync istantaneo tra PC e telefono!).

### 6. Emulatori futuri (già predisposti dal layout `systems/<system>/<profile>/<gameId>/`)
- [ ] Switch 2 (`switch2`), PS2 / NetherSX2 (`ps2`), PPSSPP (`psp`), Dolphin (`gc`/`wii`), RetroArch (`retroarch`) usando lo stesso identico protocollo bridge + limbo profili.

---

## 4. Garanzie Crash-Safety & Anti-Corruzione (Zero Perdita Dati)

### Già implementato nel Core v4
- **Commit-last immutabile su Upload:** ordine rigoroso `blobs/<sha256>.z` → `snapshots/<cn>.json` → `state.json` (HEAD). Un crash o una disconnessione a metà upload lascia sempre il cloud consistente sull'ultimo `CN` valido.
- **Integrità SHA-256 + Atomic Rename:** ogni blob scaricato è verificato via SHA-256 e scritto tramite `.cr_tmp` + rename atomico.
- **Migrazione v3 → v4 non distruttiva:** i file v3 originali non vengono mai toccati durante il trasferimento.
- **Guardrail anti-corruzione + Retention GC:** blocco su cancellazioni >50% o file 0-byte, e conservazione degli ultimi *N* snapshot + tutti i pinnati.

### Rafforzamenti crash-safety (Completati)
- [x] **Pull & Rollback a due fasi (Staging → Promote atomico):** tutti i blob vengono scaricati e verificati via SHA-256 in una directory temporanea di staging prima di toccare i salvataggi locali.
- [x] **Backup locale pre-pull automatico:** prima di sovrascrivere i salvataggi locali, viene salvata una copia di emergenza in `v4_storage/backups/...` (rotazione ultimi 3).

---

## 5. Caching & Performance (Completati)
- [x] **Cache locale *stale-while-revalidate*:** lista giochi persistita su disco (`cache_games_<provider>.json`) per avvio istantaneo da disco e aggiornamento dal cloud in background.
- [x] **Sommario catalogo in `registry.json` (1 GET invece di N+1):** `Registry::games` aggiornato su `PushGame` / `MigrateV3ToV4` e usato da `ListCatalogGames` / `v4-list-games`.
- [x] **Cache persistente ID cartelle Google Drive (`gdrive_id_cache.json`):** mapping `parentId/name -> driveId` salvato su disco tra un avvio e l'altro.
