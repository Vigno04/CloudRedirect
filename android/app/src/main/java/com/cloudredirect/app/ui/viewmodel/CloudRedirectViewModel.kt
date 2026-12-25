package com.cloudredirect.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cloudredirect.app.R
import com.cloudredirect.app.core.MigrationRunner
import com.cloudredirect.app.core.OAuthProviderService
import com.cloudredirect.app.core.PendingUploadItem
import com.cloudredirect.app.core.PendingUploadManager
import com.cloudredirect.app.core.PendingUploadStore
import com.cloudredirect.app.core.SyncNotificationManager
import com.cloudredirect.app.core.V4CloudClient
import com.cloudredirect.app.security.AppApprovalStore
import com.cloudredirect.app.security.ApprovedApp
import com.cloudredirect.app.security.BlockedApp
import com.cloudredirect.app.security.PendingAppRequest
import com.cloudredirect.app.ui.model.ActivityRow
import com.cloudredirect.app.ui.model.AppStatsSummary
import com.cloudredirect.app.ui.model.CloudProfileRow
import com.cloudredirect.app.ui.model.GameSummary
import com.cloudredirect.app.ui.model.PendingLimboProfile
import com.cloudredirect.app.ui.model.parseProfileStatsMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

data class CloudRedirectUiState(
    val activeProvider: String = "gdrive",
    val isAuthenticated: Boolean = false,
    val authExpired: Boolean = false,
    val authError: String = "",
    val connectionError: String = "",
    val formatKind: String = "checking",
    val v3Accounts: List<String> = emptyList(),
    val statusMessage: String = "",
    val isErrorBanner: Boolean = false,
    val isBusy: Boolean = false,
    val isSyncing: Boolean = false,
    val isFlushingPending: Boolean = false,
    val games: List<GameSummary> = emptyList(),
    val statsByApp: Map<String, AppStatsSummary> = emptyMap(),
    val pendingUploads: List<PendingUploadItem> = emptyList(),
    val pendingApps: List<PendingAppRequest> = emptyList(),
    val approvedApps: List<ApprovedApp> = emptyList(),
    val blockedApps: List<BlockedApp> = emptyList(),
    val limboProfiles: List<PendingLimboProfile> = emptyList(),
    val cloudProfiles: List<CloudProfileRow> = emptyList(),
    val activityRows: List<ActivityRow> = emptyList(),
    val wifiOnlyLargeFiles: Boolean = false
)

class CloudRedirectViewModel(application: Application) : AndroidViewModel(application) {

    val client = V4CloudClient(application)
    val oauth = OAuthProviderService(application)

    private val _uiState = MutableStateFlow(buildInitialUiState())
    val uiState: StateFlow<CloudRedirectUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var activityJob: Job? = null
    private var flushJob: Job? = null
    private var activityLoadedForProvider: String? = null

    init {
        hydrateFromDiskCache(client.activeProvider)
        refreshAll(userInitiated = false)
    }

    private fun appCtx() = getApplication<Application>()

    private fun buildInitialUiState(): CloudRedirectUiState {
        val prov = client.activeProvider
        val lastAuth = client.lastKnownAuthenticated(prov)
        val lastFormat = client.lastKnownFormatKind(prov)
        val authExp = client.isAuthExpiredFlag(prov)
        val authErr = client.lastAuthError(prov)
        return CloudRedirectUiState(
            activeProvider = prov,
            isAuthenticated = lastAuth && !authExp,
            authExpired = authExp,
            authError = authErr,
            formatKind = if (lastFormat.isNotBlank()) lastFormat else if (authExp) "auth_expired" else "checking",
            wifiOnlyLargeFiles = client.wifiOnlyLargeFiles
        )
    }

    private fun hydrateFromDiskCache(provider: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cachedGames = parseCachedGames(provider)
            val cachedProfiles = parseProfilesFromRegistry(client.loadCachedRegistryJson(provider))
            val cachedStats = parseProfileStatsMap(client.loadCachedStatsJson(provider))
            val pending = AppApprovalStore.listPending(appCtx())
            val approved = AppApprovalStore.listApproved(appCtx())
            val blocked = AppApprovalStore.listBlocked(appCtx())
            val queued = PendingUploadStore.listAll(appCtx())
            val limbo = loadLimboProfiles()
            _uiState.update { st ->
                if (st.activeProvider != provider) st
                else st.copy(
                    games = if (st.games.isEmpty()) cachedGames else st.games,
                    cloudProfiles = if (st.cloudProfiles.isEmpty()) cachedProfiles else st.cloudProfiles,
                    statsByApp = if (st.statsByApp.isEmpty()) cachedStats else st.statsByApp,
                    pendingUploads = queued,
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked,
                    limboProfiles = limbo
                )
            }
        }
    }

    fun refreshLocalSecurityAndLimbo() {
        viewModelScope.launch(Dispatchers.IO) {
            val prov = _uiState.value.activeProvider
            val pending = AppApprovalStore.listPending(appCtx())
            val approved = AppApprovalStore.listApproved(appCtx())
            val blocked = AppApprovalStore.listBlocked(appCtx())
            val limbo = loadLimboProfiles()
            val queued = PendingUploadStore.listAll(appCtx())
            val authExp = client.isAuthExpiredFlag(prov)
            val authErr = client.lastAuthError(prov)
            _uiState.update { st ->
                st.copy(
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked,
                    limboProfiles = limbo,
                    pendingUploads = queued,
                    authExpired = if (authExp) true else st.authExpired,
                    authError = if (authExp && authErr.isNotBlank()) authErr else st.authError,
                    isAuthenticated = if (authExp) false else st.isAuthenticated
                )
            }
        }
    }

    fun setStatus(msg: String, error: Boolean = false) {
        _uiState.update { it.copy(statusMessage = msg, isErrorBanner = error) }
    }

    fun clearStatus() {
        _uiState.update { it.copy(statusMessage = "", isErrorBanner = false) }
    }

    fun setWifiOnlyLargeFiles(enabled: Boolean) {
        client.wifiOnlyLargeFiles = enabled
        _uiState.update { it.copy(wifiOnlyLargeFiles = enabled) }
    }

    fun selectGDrive(customClientId: String, customClientSecret: String) {
        oauth.saveCustomGDriveOAuth(customClientId, customClientSecret)
        switchAndAuthorizeOAuth("gdrive", appCtx().getString(R.string.android_opening_gdrive_login))
    }

    fun selectOAuth(provider: String) {
        switchAndAuthorizeOAuth(
            provider,
            appCtx().getString(R.string.android_opening_provider_login, provider.uppercase())
        )
    }

    fun reauthenticateOAuthActiveProvider() {
        val prov = _uiState.value.activeProvider.lowercase()
        if (prov == "gdrive" || prov == "onedrive") {
            switchAndAuthorizeOAuth(
                prov,
                if (prov == "gdrive") appCtx().getString(R.string.android_opening_gdrive_login)
                else appCtx().getString(R.string.android_opening_provider_login, prov.uppercase())
            )
        }
    }

    private fun switchAndAuthorizeOAuth(provider: String, statusText: String) {
        client.setActiveProvider(provider)
        activityLoadedForProvider = null
        _uiState.update {
            it.copy(
                activeProvider = provider,
                isBusy = true,
                statusMessage = statusText,
                isErrorBanner = false,
                activityRows = emptyList()
            )
        }
        viewModelScope.launch {
            val res = oauth.authorizeOAuth(provider)
            res.fold(
                onSuccess = {
                    client.clearAuthExpired(provider)
                    SyncNotificationManager.cancelAuthExpired(appCtx())
                    _uiState.update { st -> st.copy(authExpired = false, authError = "", connectionError = "") }
                    setStatus(it, error = false)
                },
                onFailure = {
                    setStatus(appCtx().getString(R.string.android_login_error, it.message ?: ""), error = true)
                }
            )
            refreshAll(userInitiated = true)
        }
    }

    fun saveR2Credentials(accountId: String, accessKey: String, secret: String, bucket: String, endpoint: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveR2Credentials(accountId, accessKey, secret, bucket, endpoint)
                client.setActiveProvider("r2")
                client.clearAuthExpired("r2")
                SyncNotificationManager.cancelAuthExpired(appCtx())
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "r2", authExpired = false, authError = "", connectionError = "", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_r2_saved))
            refreshAll(userInitiated = true)
        }
    }

    fun saveS3Credentials(endpoint: String, region: String, bucket: String, accessKey: String, secret: String, prefix: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveS3Credentials(endpoint, region, bucket, accessKey, secret, prefix)
                client.setActiveProvider("s3")
                client.clearAuthExpired("s3")
                SyncNotificationManager.cancelAuthExpired(appCtx())
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "s3", authExpired = false, authError = "", connectionError = "", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_s3_saved))
            refreshAll(userInitiated = true)
        }
    }

    fun saveWebDavCredentials(url: String, username: String, password: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveWebDavCredentials(url, username, password)
                client.setActiveProvider("webdav")
                client.clearAuthExpired("webdav")
                SyncNotificationManager.cancelAuthExpired(appCtx())
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "webdav", authExpired = false, authError = "", connectionError = "", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_web_dav_saved))
            refreshAll(userInitiated = true)
        }
    }

    fun retryPendingUploads(notifyOnRecovery: Boolean = false) {
        if (flushJob?.isActive == true) return
        flushJob = viewModelScope.launch {
            _uiState.update { it.copy(isFlushingPending = true) }
            val summary = PendingUploadManager.flushAll(appCtx(), client, notifyOnRecovery = notifyOnRecovery)
            val remainingList = withContext(Dispatchers.IO) { PendingUploadStore.listAll(appCtx()) }
            _uiState.update { st ->
                st.copy(
                    isFlushingPending = false,
                    pendingUploads = remainingList,
                    authExpired = if (summary.authExpired) true else st.authExpired,
                    authError = if (summary.authExpired) summary.authError else st.authError,
                    isAuthenticated = if (summary.authExpired) false else st.isAuthenticated
                )
            }
            when {
                summary.uploaded > 0 && summary.remaining == 0 -> {
                    setStatus(appCtx().getString(R.string.android_pending_uploaded_all, summary.uploaded.toString()), error = false)
                    refreshAll(userInitiated = false)
                }
                summary.uploaded > 0 -> {
                    setStatus(
                        appCtx().getString(
                            R.string.android_pending_uploaded_partial,
                            summary.uploaded.toString(),
                            summary.remaining.toString()
                        ),
                        error = false
                    )
                    refreshAll(userInitiated = false)
                }
                summary.authExpired -> {
                    setStatus(appCtx().getString(R.string.android_auth_expired_banner_desc, _uiState.value.activeProvider.uppercase()), error = true)
                }
                summary.conflictCount > 0 -> {
                    // Conflict dialog will automatically open for user choice
                }
                summary.lastError.isNotBlank() -> {
                    setStatus(appCtx().getString(R.string.android_push_error, summary.lastError), error = true)
                }
            }
        }
    }

    fun resolveConflictKeepLocal(item: PendingUploadItem) = forcePushPendingUpload(item)

    fun resolveConflictKeepCloud(item: PendingUploadItem) {
        viewModelScope.launch(Dispatchers.IO) {
            PendingUploadStore.remove(appCtx(), item)
            SyncNotificationManager.cancelGameSyncError(appCtx(), item.system, item.gameId)
            val remaining = PendingUploadStore.listAll(appCtx())
            if (remaining.isEmpty()) PendingUploadManager.cancelScheduledRetry(appCtx())
            _uiState.update { it.copy(pendingUploads = remaining) }
            setStatus(appCtx().getString(R.string.android_conflict_kept_cloud), error = false)
        }
    }

    fun forcePushPendingUpload(item: PendingUploadItem) {
        if (flushJob?.isActive == true) return
        flushJob = viewModelScope.launch {
            _uiState.update { it.copy(isFlushingPending = true) }
            val summary = PendingUploadManager.flushSingleItem(appCtx(), client, item, forceBypassGuardrails = true)
            val remainingList = withContext(Dispatchers.IO) { PendingUploadStore.listAll(appCtx()) }
            _uiState.update { st ->
                st.copy(
                    isFlushingPending = false,
                    pendingUploads = remainingList,
                    authExpired = if (summary.authExpired) true else st.authExpired,
                    authError = if (summary.authExpired) summary.authError else st.authError,
                    isAuthenticated = if (summary.authExpired) false else st.isAuthenticated
                )
            }
            if (summary.uploaded > 0) {
                setStatus(appCtx().getString(R.string.android_pending_uploaded_all, "1"), error = false)
                refreshAll(userInitiated = false)
            } else if (summary.lastError.isNotBlank()) {
                setStatus(appCtx().getString(R.string.android_push_error, summary.lastError), error = true)
            }
        }
    }

    fun discardPendingUpload(item: PendingUploadItem) {
        viewModelScope.launch(Dispatchers.IO) {
            PendingUploadStore.remove(appCtx(), item)
            SyncNotificationManager.cancelGameSyncError(appCtx(), item.system, item.gameId)
            val remaining = PendingUploadStore.listAll(appCtx())
            if (remaining.isEmpty()) PendingUploadManager.cancelScheduledRetry(appCtx())
            _uiState.update { it.copy(pendingUploads = remaining) }
        }
    }

    fun initV4() {
        val prov = _uiState.value.activeProvider
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val r = client.initV4(prov)
            val ok = r.optBoolean("success", false)
            setStatus(
                if (ok) appCtx().getString(R.string.android_cloud_v4_initialized)
                else appCtx().getString(R.string.android_error_prefix, r.optString("error")),
                error = !ok
            )
            refreshAll(userInitiated = true)
        }
    }

    fun startMigration(steamAccountId: String) {
        val prov = _uiState.value.activeProvider
        MigrationRunner.startMigration(appCtx(), prov, steamAccountId) {
            refreshAll(userInitiated = false)
        }
    }

    fun importMissingV3OrRescan() {
        val st = _uiState.value
        val steamAcct = st.v3Accounts.firstOrNull()
            ?: st.cloudProfiles.firstOrNull { it.system == "steam" }?.profileId
            ?: st.games.firstOrNull { it.system == "steam" }?.profile
            ?: ""
        if (steamAcct.isNotBlank()) {
            startMigration(steamAcct)
        } else {
            viewModelScope.launch {
                _uiState.update { it.copy(isBusy = true) }
                client.listGames(st.activeProvider, forceRescan = true)
                refreshAll(userInitiated = true)
            }
        }
    }

    fun assignLimboProfile(limbo: PendingLimboProfile, cloudProf: String, displayName: String) {
        val prov = _uiState.value.activeProvider
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val res = client.assignPendingProfile(
                system = limbo.system,
                localProfileId = limbo.localProfileId,
                cloudProfileId = cloudProf,
                displayName = displayName,
                provider = prov
            )
            val ok = res.optBoolean("success", false)
            if (ok) {
                AppApprovalStore.notifyProfileAssigned(limbo.system, limbo.localProfileId)
            }
            setStatus(
                if (ok) appCtx().getString(R.string.android_profile_linked, res.optInt("flushed_games").toString())
                else appCtx().getString(R.string.android_error_prefix, res.optString("error")),
                error = !ok
            )
            refreshAll(userInitiated = true)
        }
    }

    fun renameProfile(prof: CloudProfileRow, newName: String) {
        val prov = _uiState.value.activeProvider
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val res = client.renameProfile(prof.system, prof.profileId, newName, prov)
            val ok = res.optBoolean("success", false)
            setStatus(
                if (ok) appCtx().getString(R.string.android_profile_renamed, newName)
                else appCtx().getString(R.string.android_rename_error, res.optString("error")),
                error = !ok
            )
            refreshAll(userInitiated = true)
        }
    }

    fun approveApp(req: PendingAppRequest) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.approveApp(appCtx(), req, setOf("*"))
            refreshLocalSecurityAndLimbo()
        }
    }

    fun rejectApp(req: PendingAppRequest) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.blockApp(appCtx(), req.packageName, req.appLabel, req.certSha256)
            refreshLocalSecurityAndLimbo()
        }
    }

    fun revokeApp(app: ApprovedApp) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.revokeApproved(appCtx(), app.packageName)
            refreshLocalSecurityAndLimbo()
        }
    }

    fun blockApprovedApp(app: ApprovedApp) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.blockApp(appCtx(), app.packageName, app.appLabel, app.certSha256)
            refreshLocalSecurityAndLimbo()
        }
    }

    fun unblockApp(blocked: BlockedApp) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.unblockApp(appCtx(), blocked.packageName)
            refreshLocalSecurityAndLimbo()
        }
    }

    fun approveBlockedApp(blocked: BlockedApp) {
        viewModelScope.launch(Dispatchers.IO) {
            AppApprovalStore.approveApp(
                appCtx(),
                PendingAppRequest(blocked.packageName, blocked.appLabel, blocked.certSha256, "*", System.currentTimeMillis() / 1000L),
                setOf("*")
            )
            refreshLocalSecurityAndLimbo()
        }
    }

    fun ensureActivityLoaded() {
        val st = _uiState.value
        if (st.formatKind != "v4" || st.cloudProfiles.isEmpty() || st.authExpired) return
        if (activityLoadedForProvider == st.activeProvider && st.activityRows.isNotEmpty()) return
        if (activityJob?.isActive == true) return

        val prov = st.activeProvider
        val profiles = st.cloudProfiles
        activityJob = viewModelScope.launch {
            val year = Calendar.getInstance().get(Calendar.YEAR)
            val actList = coroutineScope {
                profiles.map { prof ->
                    async {
                        val actRes = client.getActivity(prof.system, prof.profileId, year, prov)
                        val rows = mutableListOf<ActivityRow>()
                        val sArr = actRes.optJSONObject("activity")?.optJSONArray("sessions")
                        if (sArr != null) {
                            for (i in 0 until sArr.length()) {
                                val so = sArr.optJSONObject(i) ?: continue
                                rows.add(
                                    ActivityRow(
                                        gameId = so.optString("game"),
                                        startTs = so.optLong("start"),
                                        endTs = so.optLong("end"),
                                        platform = so.optString("platform"),
                                        source = so.optString("source")
                                    )
                                )
                            }
                        }
                        rows
                    }
                }.awaitAll().flatten()
            }
            activityLoadedForProvider = prov
            _uiState.update { cur ->
                if (cur.activeProvider == prov) cur.copy(activityRows = actList) else cur
            }
        }
    }

    fun refreshAll(userInitiated: Boolean = true) {
        refreshJob?.cancel()
        val provider = _uiState.value.activeProvider
        refreshJob = viewModelScope.launch {
            val hasCachedContent = _uiState.value.games.isNotEmpty() || client.lastKnownAuthenticated(provider)
            _uiState.update {
                it.copy(
                    isBusy = userInitiated || !hasCachedContent,
                    isSyncing = !userInitiated && hasCachedContent
                )
            }

            val (pending, approved, blocked, queued) = withContext(Dispatchers.IO) {
                Quad(
                    AppApprovalStore.listPending(appCtx()),
                    AppApprovalStore.listApproved(appCtx()),
                    AppApprovalStore.listBlocked(appCtx()),
                    PendingUploadStore.listAll(appCtx())
                )
            }
            val parsedLimbo = loadLimboProfiles()
            _uiState.update {
                it.copy(
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked,
                    pendingUploads = queued,
                    limboProfiles = parsedLimbo
                )
            }

            // Local token presence check (fast, 0 network)
            val authRes = client.authStatus(provider)
            val customKeyOk = withContext(Dispatchers.IO) {
                provider != "gdrive" || oauth.isGDriveTokenMatchingCustomKey()
            }
            val hasLocalCreds = authRes.optBoolean("authenticated", false) && customKeyOk
            if (!hasLocalCreds) {
                val hadPriorSession = client.lastKnownAuthenticated(provider) || _uiState.value.games.isNotEmpty()
                client.saveConnectionSnapshot(provider, authenticated = false, formatKind = "not_logged_in")
                _uiState.update { st ->
                    st.copy(
                        isAuthenticated = false,
                        authExpired = hadPriorSession,
                        authError = if (!customKeyOk) appCtx().getString(R.string.android_custom_oauth_mismatch) else "",
                        connectionError = "",
                        formatKind = "not_logged_in",
                        // Keep cached games visible if the user previously had saves on this provider
                        games = if (hadPriorSession) st.games else emptyList(),
                        isBusy = false,
                        isSyncing = false
                    )
                }
                return@launch
            }

            // Offline fast-path: keep cached games/profiles visible and show a clear offline banner
            if (!client.isNetworkConnected()) {
                _uiState.update { st ->
                    st.copy(
                        connectionError = appCtx().getString(R.string.android_offline_error),
                        isBusy = false,
                        isSyncing = false
                    )
                }
                return@launch
            }

            // Single-session bootstrap: detects format + loads registry & games in ONE provider lifecycle!
            val boot = client.bootstrap(provider)
            val bootAuthExpired = client.isAuthExpiredResult(boot)
            if (bootAuthExpired) {
                val errDetail = boot.optString("auth_error").ifBlank { boot.optString("error", "Session expired") }
                client.markAuthExpired(errDetail, provider)
                SyncNotificationManager.notifyAuthExpired(appCtx(), provider, errDetail, queued.size, force = false)
                _uiState.update { st ->
                    st.copy(
                        isAuthenticated = false,
                        authExpired = true,
                        authError = errDetail,
                        connectionError = "",
                        formatKind = if (st.formatKind == "checking") "auth_expired" else st.formatKind,
                        // NEVER wipe cached games or pending local saves when auth expires!
                        isBusy = false,
                        isSyncing = false
                    )
                }
                return@launch
            }

            val kind = boot.optString("kind", "error")
            if (kind == "error") {
                val errDetail = boot.optString("error").ifBlank { appCtx().getString(R.string.android_cloud_unreachable) }
                _uiState.update { st ->
                    st.copy(
                        connectionError = errDetail,
                        isBusy = false,
                        isSyncing = false
                    )
                }
                return@launch
            }

            // Connection & auth verified!
            client.saveConnectionSnapshot(provider, authenticated = true, formatKind = kind)
            SyncNotificationManager.cancelAuthExpired(appCtx())

            if (kind == "v3" || kind == "migration_in_progress") {
                val aArr = boot.optJSONArray("v3_accounts")
                val accounts = mutableListOf<String>()
                if (aArr != null) for (i in 0 until aArr.length()) accounts.add(aArr.optString(i))

                val disc = client.discoverV3Games(provider)
                val gArr = disc.optJSONArray("games")
                val v3List = mutableListOf<GameSummary>()
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val o = gArr.optJSONObject(i) ?: continue
                        val appId = o.optString("app_id")
                        val acct = o.optString("account_id")
                        v3List.add(
                            GameSummary(
                                system = "steam",
                                profile = acct,
                                gameId = appId,
                                title = appCtx().getString(R.string.android_steam_app_title, appId),
                                cn = 0L,
                                updatedAt = 0L,
                                deviceName = appCtx().getString(R.string.android_cloud_v3_label),
                                platform = "windows",
                                fileCount = 0,
                                isV3 = true
                            )
                        )
                    }
                }
                if (v3List.isNotEmpty()) {
                    withContext(Dispatchers.IO) { persistGamesCache(provider, v3List) }
                }
                _uiState.update {
                    it.copy(
                        isAuthenticated = true,
                        authExpired = false,
                        authError = "",
                        connectionError = "",
                        formatKind = kind,
                        v3Accounts = accounts,
                        games = v3List,
                        isBusy = false,
                        isSyncing = false
                    )
                }
            } else if (kind == "v4") {
                val gArr = boot.optJSONArray("games")
                val v4List = mutableListOf<GameSummary>()
                if (gArr != null) {
                    for (i in 0 until gArr.length()) {
                        val o = gArr.optJSONObject(i) ?: continue
                        val gid = o.optString("game_id")
                        val sys = o.optString("system")
                        val title = o.optString("title").ifBlank {
                            if (sys == "steam") appCtx().getString(R.string.android_steam_app_title, gid)
                            else "${sys.replaceFirstChar { it.uppercase() }} $gid"
                        }
                        v4List.add(
                            GameSummary(
                                system = sys,
                                profile = o.optString("profile"),
                                gameId = gid,
                                title = title,
                                cn = o.optLong("cn", 0L),
                                updatedAt = o.optLong("updated_at", 0L),
                                deviceName = o.optString("device_name"),
                                platform = o.optString("platform"),
                                fileCount = o.optInt("file_count", 0)
                            )
                        )
                    }
                }
                val sortedGames = v4List.sortedByDescending { it.updatedAt }
                val regObj = boot.optJSONObject("registry")
                val rows = parseProfilesFromRegistry(regObj)

                withContext(Dispatchers.IO) {
                    persistGamesCache(provider, sortedGames)
                    if (regObj != null) client.saveCachedRegistryJson(provider, regObj)
                }

                // Publish games & profiles IMMEDIATELY so the UI finishes loading without waiting for stats!
                _uiState.update { st ->
                    st.copy(
                        isAuthenticated = true,
                        authExpired = false,
                        authError = "",
                        connectionError = "",
                        formatKind = kind,
                        games = sortedGames,
                        cloudProfiles = rows,
                        isBusy = false,
                        isSyncing = false
                    )
                }

                // Auto-flush / confront any locally queued saves now that we have a confirmed healthy v4 connection
                if (queued.any { !it.needsUserResolution }) {
                    retryPendingUploads(notifyOnRecovery = false)
                }

                // Fetch per-profile stats in parallel in the background
                val profilePairs = linkedSetOf<Pair<String, String>>()
                rows.forEach { if (it.system.isNotBlank() && it.profileId.isNotBlank()) profilePairs.add(it.system to it.profileId) }
                v4List.forEach { if (it.system.isNotBlank() && it.profile.isNotBlank()) profilePairs.add(it.system to it.profile) }
                _uiState.value.v3Accounts.firstOrNull()?.takeIf { it.isNotBlank() }?.let { profilePairs.add("steam" to it) }

                if (profilePairs.isNotEmpty()) {
                    val statResults = coroutineScope {
                        profilePairs.map { (sys, profId) ->
                            async { client.getProfileStats(sys, profId, provider) }
                        }.awaitAll()
                    }
                    val mergedStatsJson = JSONObject()
                    val mergedStatsMap = mutableMapOf<String, AppStatsSummary>()
                    for (stRes in statResults) {
                        val stObj = stRes.optJSONObject("stats")
                        if (stRes.optBoolean("found", false) && stObj != null) {
                            mergedStatsMap.putAll(parseProfileStatsMap(stObj))
                            val kIt = stObj.keys()
                            while (kIt.hasNext()) {
                                val k = kIt.next()
                                mergedStatsJson.put(k, stObj.opt(k))
                            }
                        }
                    }
                    if (mergedStatsMap.isNotEmpty()) {
                        withContext(Dispatchers.IO) { client.saveCachedStatsJson(provider, mergedStatsJson) }
                        _uiState.update { st ->
                            if (st.activeProvider == provider) st.copy(statsByApp = mergedStatsMap) else st
                        }
                    }
                }
            } else {
                _uiState.update {
                    it.copy(
                        isAuthenticated = true,
                        authExpired = false,
                        authError = "",
                        connectionError = "",
                        formatKind = kind,
                        isBusy = false,
                        isSyncing = false
                    )
                }
            }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun parseProfilesFromRegistry(regObj: JSONObject?): List<CloudProfileRow> {
        val profsObj = regObj?.optJSONObject("profiles") ?: return emptyList()
        val rows = mutableListOf<CloudProfileRow>()
        val keys = profsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val po = profsObj.optJSONObject(k) ?: continue
            val dm = mutableMapOf<String, String>()
            val dObj = po.optJSONObject("device_local_ids")
            if (dObj != null) {
                val dk = dObj.keys()
                while (dk.hasNext()) {
                    val dKey = dk.next()
                    dm[dKey] = dObj.optString(dKey)
                }
            }
            rows.add(
                CloudProfileRow(
                    system = po.optString("system"),
                    profileId = po.optString("profile_id"),
                    displayName = po.optString("display_name"),
                    mappedDevices = dm
                )
            )
        }
        return rows
    }

    private suspend fun loadLimboProfiles(): List<PendingLimboProfile> {
        val limboJson = client.listPendingProfiles()
        val lArr = limboJson.optJSONArray("pending")
        val parsedLimbo = mutableListOf<PendingLimboProfile>()
        if (lArr != null) {
            for (i in 0 until lArr.length()) {
                val o = lArr.optJSONObject(i) ?: continue
                val gArr = o.optJSONArray("game_ids")
                val gIds = mutableListOf<String>()
                if (gArr != null) for (j in 0 until gArr.length()) gIds.add(gArr.optString(j))
                parsedLimbo.add(PendingLimboProfile(o.optString("system"), o.optString("local_profile_id"), gIds))
            }
        }
        return parsedLimbo
    }

    private fun parseCachedGames(prov: String): List<GameSummary> {
        val arr = client.loadCachedGamesJson(prov) ?: return emptyList()
        val out = mutableListOf<GameSummary>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                GameSummary(
                    system = o.optString("system"),
                    profile = o.optString("profile"),
                    gameId = o.optString("game_id"),
                    title = o.optString("title"),
                    cn = o.optLong("cn", 0L),
                    updatedAt = o.optLong("updated_at", 0L),
                    deviceName = o.optString("device_name"),
                    platform = o.optString("platform"),
                    fileCount = o.optInt("file_count", 0),
                    isV3 = o.optBoolean("is_v3", false)
                )
            )
        }
        return out
    }

    private fun persistGamesCache(prov: String, list: List<GameSummary>) {
        val arr = JSONArray()
        for (g in list) {
            arr.put(
                JSONObject().apply {
                    put("system", g.system)
                    put("profile", g.profile)
                    put("game_id", g.gameId)
                    put("title", g.title)
                    put("cn", g.cn)
                    put("updated_at", g.updatedAt)
                    put("device_name", g.deviceName)
                    put("platform", g.platform)
                    put("file_count", g.fileCount)
                    put("is_v3", g.isV3)
                }
            )
        }
        client.saveCachedGamesJson(prov, arr)
    }
}
