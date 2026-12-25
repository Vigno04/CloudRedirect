package com.cloudredirect.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cloudredirect.app.R
import com.cloudredirect.app.core.MigrationRunner
import com.cloudredirect.app.core.OAuthProviderService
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
    val formatKind: String = "checking",
    val v3Accounts: List<String> = emptyList(),
    val statusMessage: String = "",
    val isErrorBanner: Boolean = false,
    val isBusy: Boolean = false,
    val games: List<GameSummary> = emptyList(),
    val statsByApp: Map<String, AppStatsSummary> = emptyMap(),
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

    private val _uiState = MutableStateFlow(
        CloudRedirectUiState(
            activeProvider = client.activeProvider,
            wifiOnlyLargeFiles = client.wifiOnlyLargeFiles
        )
    )
    val uiState: StateFlow<CloudRedirectUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var activityJob: Job? = null
    private var activityLoadedForProvider: String? = null

    init {
        hydrateFromDiskCache(client.activeProvider)
        refreshAll()
    }

    private fun appCtx() = getApplication<Application>()

    private fun hydrateFromDiskCache(provider: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cachedGames = parseCachedGames(provider)
            val cachedStats = parseProfileStatsMap(client.loadCachedStatsJson(provider))
            val pending = AppApprovalStore.listPending(appCtx())
            val approved = AppApprovalStore.listApproved(appCtx())
            val blocked = AppApprovalStore.listBlocked(appCtx())
            _uiState.update { st ->
                if (st.activeProvider != provider) st
                else st.copy(
                    games = if (st.games.isEmpty()) cachedGames else st.games,
                    statsByApp = if (st.statsByApp.isEmpty()) cachedStats else st.statsByApp,
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked
                )
            }
        }
    }

    fun refreshLocalSecurityAndLimbo() {
        viewModelScope.launch(Dispatchers.IO) {
            val pending = AppApprovalStore.listPending(appCtx())
            val approved = AppApprovalStore.listApproved(appCtx())
            val blocked = AppApprovalStore.listBlocked(appCtx())
            val limbo = loadLimboProfiles()
            _uiState.update {
                it.copy(
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked,
                    limboProfiles = limbo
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
                onSuccess = { setStatus(it, error = false) },
                onFailure = { setStatus(appCtx().getString(R.string.android_login_error, it.message ?: ""), error = true) }
            )
            refreshAll()
        }
    }

    fun saveR2Credentials(accountId: String, accessKey: String, secret: String, bucket: String, endpoint: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveR2Credentials(accountId, accessKey, secret, bucket, endpoint)
                client.setActiveProvider("r2")
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "r2", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_r2_saved))
            refreshAll()
        }
    }

    fun saveS3Credentials(endpoint: String, region: String, bucket: String, accessKey: String, secret: String, prefix: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveS3Credentials(endpoint, region, bucket, accessKey, secret, prefix)
                client.setActiveProvider("s3")
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "s3", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_s3_saved))
            refreshAll()
        }
    }

    fun saveWebDavCredentials(url: String, username: String, password: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                oauth.saveWebDavCredentials(url, username, password)
                client.setActiveProvider("webdav")
            }
            activityLoadedForProvider = null
            _uiState.update { it.copy(activeProvider = "webdav", activityRows = emptyList()) }
            setStatus(appCtx().getString(R.string.android_web_dav_saved))
            refreshAll()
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
            refreshAll()
        }
    }

    fun startMigration(steamAccountId: String) {
        val prov = _uiState.value.activeProvider
        MigrationRunner.startMigration(appCtx(), prov, steamAccountId) {
            refreshAll()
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
                refreshAll()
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
            refreshAll()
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
            refreshAll()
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
        if (st.formatKind != "v4" || st.cloudProfiles.isEmpty()) return
        if (activityLoadedForProvider == st.activeProvider && st.activityRows.isNotEmpty()) return
        if (activityJob?.isActive == true) return

        val prov = st.activeProvider
        val profiles = st.cloudProfiles
        activityJob = viewModelScope.launch {
            val year = Calendar.getInstance().get(Calendar.YEAR)
            val actList = mutableListOf<ActivityRow>()
            for (prof in profiles) {
                val actRes = client.getActivity(prof.system, prof.profileId, year, prov)
                val sArr = actRes.optJSONObject("activity")?.optJSONArray("sessions") ?: continue
                for (i in 0 until sArr.length()) {
                    val so = sArr.optJSONObject(i) ?: continue
                    actList.add(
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
            activityLoadedForProvider = prov
            _uiState.update { cur ->
                if (cur.activeProvider == prov) cur.copy(activityRows = actList) else cur
            }
        }
    }

    fun refreshAll() {
        refreshJob?.cancel()
        val provider = _uiState.value.activeProvider
        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }

            val (pending, approved, blocked) = withContext(Dispatchers.IO) {
                Triple(
                    AppApprovalStore.listPending(appCtx()),
                    AppApprovalStore.listApproved(appCtx()),
                    AppApprovalStore.listBlocked(appCtx())
                )
            }
            val parsedLimbo = loadLimboProfiles()
            _uiState.update {
                it.copy(
                    pendingApps = pending,
                    approvedApps = approved,
                    blockedApps = blocked,
                    limboProfiles = parsedLimbo
                )
            }

            // Auth check (also verify tokens_gdrive.json matches any configured personal OAuth key)
            val authRes = client.authStatus(provider)
            val customKeyOk = withContext(Dispatchers.IO) {
                provider != "gdrive" || oauth.isGDriveTokenMatchingCustomKey()
            }
            val authed = authRes.optBoolean("authenticated", false) && customKeyOk
            if (!authed) {
                _uiState.update {
                    it.copy(
                        isAuthenticated = false,
                        formatKind = "not_logged_in",
                        games = emptyList(),
                        isBusy = false
                    )
                }
                return@launch
            }

            val fmt = client.detectFormat(provider)
            val kind = fmt.optString("kind", "error")
            if (kind == "v3" || kind == "migration_in_progress") {
                val aArr = fmt.optJSONArray("v3_accounts")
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
                        formatKind = kind,
                        v3Accounts = accounts,
                        games = v3List,
                        isBusy = false
                    )
                }
            } else if (kind == "v4") {
                val lg = client.listGames(provider)
                val gArr = lg.optJSONArray("games")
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
                withContext(Dispatchers.IO) { persistGamesCache(provider, sortedGames) }

                val regRes = client.getRegistry(provider)
                val profsObj = regRes.optJSONObject("registry")?.optJSONObject("profiles")
                val rows = mutableListOf<CloudProfileRow>()
                if (profsObj != null) {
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
                }

                val profilePairs = linkedSetOf<Pair<String, String>>()
                rows.forEach { if (it.system.isNotBlank() && it.profileId.isNotBlank()) profilePairs.add(it.system to it.profileId) }
                v4List.forEach { if (it.system.isNotBlank() && it.profile.isNotBlank()) profilePairs.add(it.system to it.profile) }
                _uiState.value.v3Accounts.firstOrNull()?.takeIf { it.isNotBlank() }?.let { profilePairs.add("steam" to it) }

                val mergedStatsJson = JSONObject()
                val mergedStatsMap = mutableMapOf<String, AppStatsSummary>()
                for ((sys, profId) in profilePairs) {
                    val stRes = client.getProfileStats(sys, profId, provider)
                    val stObj = stRes.optJSONObject("stats")
                    if (stRes.optBoolean("found", false) && stObj != null) {
                        val parsed = parseProfileStatsMap(stObj)
                        mergedStatsMap.putAll(parsed)
                        val kIt = stObj.keys()
                        while (kIt.hasNext()) {
                            val k = kIt.next()
                            mergedStatsJson.put(k, stObj.opt(k))
                        }
                    }
                }
                if (mergedStatsMap.isNotEmpty()) {
                    withContext(Dispatchers.IO) { client.saveCachedStatsJson(provider, mergedStatsJson) }
                }

                _uiState.update { st ->
                    st.copy(
                        isAuthenticated = true,
                        formatKind = kind,
                        games = sortedGames,
                        cloudProfiles = rows,
                        statsByApp = if (mergedStatsMap.isNotEmpty()) mergedStatsMap else st.statsByApp,
                        isBusy = false
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isAuthenticated = true,
                        formatKind = kind,
                        isBusy = false
                    )
                }
            }
        }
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
