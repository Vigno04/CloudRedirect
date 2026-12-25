import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    id: v4Page
    title: root.tr("Nav_CloudV4", "Cloud v4")

    signal openAppsRequested()

    property string formatKind: "loading"
    property int v4GameCount: 0
    property string v4SystemsSummary: ""
    property var v3Accounts: []
    property var bridgeApps: []
    property var heatmapCounts: []
    property string statusText: root.tr("V4_CheckingFormat", "Checking cloud format...")
    property string statsSummary: root.tr("V4_NoStats", "No v4 stats available yet.")
    property bool refreshing: false
    property bool migrating: false

    // Async state machine trackers
    property int reqSeq: 0
    property int activeRefreshSeq: 0
    property string pendingProv: ""
    property string pendingKind: ""
    property var pendingAccounts: []
    property var pendingGames: []
    property int pendingStatsLeft: 0
    property int accumTotalMins: 0
    property int accumPcMins: 0
    property int accumAndroidMins: 0
    property bool accumStatsFound: false
    property var accumDayBuckets: []

    function activeProv() {
        return backend ? (backend.providerName || "gdrive") : "gdrive"
    }

    function emptyHeatmap() {
        var arr = []
        for (var i = 0; i < 84; i++) arr.push(0)
        return arr
    }

    function recordTimestamp(buckets, unixSec) {
        if (!unixSec || unixSec <= 0) return
        var nowSec = Math.floor(Date.now() / 1000)
        var todayDay = Math.floor(nowSec / 86400)
        var eventDay = Math.floor(unixSec / 86400)
        var diff = todayDay - eventDay
        if (diff >= 0 && diff < 84) {
            var idx = 83 - diff
            buckets[idx] = (buckets[idx] || 0) + 1
        }
    }

    function applyOverview(data) {
        if (!data) return
        formatKind = data.formatKind || "error"
        v3Accounts = data.v3Accounts || []
        v4GameCount = data.gameCount || 0
        v4SystemsSummary = data.systemsSummary || ""
        heatmapCounts = (data.heatmapCounts && data.heatmapCounts.length === 84) ? data.heatmapCounts : emptyHeatmap()
        statusText = root.trf("V4_StatusFormat", [(data.provider || activeProv()).toUpperCase(), formatKind.toUpperCase()], (data.provider || activeProv()).toUpperCase() + " • Format: " + formatKind.toUpperCase())
        statsSummary = data.statsSummary || root.tr("V4_NoStats", "No v4 stats available yet.")
    }

    function finalizeRefresh() {
        refreshing = false
        var seenSys = {}
        var sysNames = []
        for (var i = 0; i < pendingGames.length; i++) {
            var s = (pendingGames[i].system || "").toLowerCase()
            if (s && !seenSys[s]) {
                seenSys[s] = true
                sysNames.push(s === "steam" ? "Steam" : s === "switch" ? "Switch" : s.toUpperCase())
            }
        }
        var stSummary = accumStatsFound
            ? root.trf("V4_StatsSummary", [
                Math.floor(accumTotalMins / 60), accumTotalMins % 60,
                Math.floor(accumPcMins / 60), accumPcMins % 60,
                Math.floor(accumAndroidMins / 60), accumAndroidMins % 60
              ], "Total v4 playtime: " + Math.floor(accumTotalMins / 60) + "h " + (accumTotalMins % 60) + "m")
            : root.tr("V4_NoStats", "No v4 stats available yet.")

        var overview = {
            provider: pendingProv,
            formatKind: pendingKind,
            v3Accounts: pendingAccounts,
            gameCount: pendingGames.length,
            systemsSummary: sysNames.join(", "),
            statsSummary: stSummary,
            heatmapCounts: accumDayBuckets.slice()
        }
        if (backend) backend.saveV4Cache(pendingProv, JSON.stringify(overview))
        applyOverview(overview)
    }

    function refreshBridgeApps() {
        if (!backend) return
        reqSeq += 1
        backend.runV4CliAsync("v4_bridge_list:" + reqSeq, "v4-bridge-list-apps", [])
    }

    function loadCachedThenRefresh() {
        heatmapCounts = emptyHeatmap()
        if (!backend) return
        var prov = activeProv()
        if (prov && prov !== "local") {
            var cachedJson = backend.loadV4Cache(prov)
            if (cachedJson) {
                try { applyOverview(JSON.parse(cachedJson)) } catch (e) {}
            }
        }
        refreshV4()
    }

    function refreshV4() {
        if (!backend) return
        var prov = activeProv()
        if (!prov || prov === "local") {
            refreshing = false
            formatKind = "local"
            v4GameCount = 0
            v4SystemsSummary = ""
            heatmapCounts = emptyHeatmap()
            statusText = root.tr("Dashboard_NotConfigured", "Not configured")
            refreshBridgeApps()
            return
        }
        refreshing = true
        reqSeq += 1
        activeRefreshSeq = reqSeq
        pendingProv = prov
        pendingKind = "loading"
        pendingAccounts = []
        pendingGames = []
        pendingStatsLeft = 0
        accumTotalMins = 0
        accumPcMins = 0
        accumAndroidMins = 0
        accumStatsFound = false
        accumDayBuckets = emptyHeatmap()

        backend.runV4CliAsync("v4_detect:" + activeRefreshSeq, "v4-detect-format", [prov])
        refreshBridgeApps()
    }

    Connections {
        target: backend
        function onV4CliFinished(requestId, ok, stdoutJson, error) {
            var parts = requestId.split(":")
            var kind = parts[0]
            var seq = parts.length > 1 ? parseInt(parts[1], 10) : 0

            if (kind === "v4_bridge_list") {
                if (ok && stdoutJson) {
                    try {
                        var res = JSON.parse(stdoutJson)
                        var list = []
                        var pushBucket = function(arr, statusLabel) {
                            if (!arr) return
                            for (var i = 0; i < arr.length; i++) {
                                list.push({
                                    status: statusLabel,
                                    app_id: arr[i].app_id || "",
                                    app_name: arr[i].app_name || arr[i].app_id || "",
                                    system: arr[i].system || "*"
                                })
                            }
                        }
                        pushBucket(res.pending, "PENDING")
                        pushBucket(res.approved, "APPROVED")
                        pushBucket(res.blocked, "BLOCKED")
                        bridgeApps = list
                    } catch (e) {
                        bridgeApps = []
                    }
                } else {
                    bridgeApps = []
                }
                return
            }

            if (kind === "v4_bridge_action") {
                refreshBridgeApps()
                return
            }

            if (kind === "v4_migrate") {
                migrating = false
                if (backend) backend.invalidateV4Cache()
                refreshV4()
                return
            }

            if (seq !== activeRefreshSeq) return

            if (kind === "v4_detect") {
                if (!ok || !stdoutJson) {
                    refreshing = false
                    statusText = root.trf("V4_StatusError", [error || "Failed to detect format"], "v4 error: " + (error || "Failed to detect format"))
                    return
                }
                try {
                    var fmt = JSON.parse(stdoutJson)
                    pendingKind = fmt.kind || "error"
                    pendingAccounts = fmt.v3_accounts || []
                    if (pendingKind === "v4") {
                        backend.runV4CliAsync("v4_list:" + activeRefreshSeq, "v4-list-games", [pendingProv])
                    } else {
                        finalizeRefresh()
                    }
                } catch (e) {
                    refreshing = false
                    statusText = root.trf("V4_StatusError", [String(e)], "v4 error: " + e)
                }
                return
            }

            if (kind === "v4_list") {
                var games = []
                if (ok && stdoutJson) {
                    try {
                        var lg = JSON.parse(stdoutJson)
                        games = lg.games || []
                    } catch (e) {}
                }
                pendingGames = games

                var seenProf = {}
                var profPairs = []
                for (var i = 0; i < games.length; i++) {
                    var g = games[i]
                    if (g.last_synced_at) recordTimestamp(accumDayBuckets, g.last_synced_at)
                    var pk = (g.system || "") + "/" + (g.profile || "")
                    if (g.system && g.profile && !seenProf[pk]) {
                        seenProf[pk] = true
                        profPairs.push({ system: g.system, profile: g.profile })
                    }
                }

                if (profPairs.length === 0) {
                    finalizeRefresh()
                    return
                }

                pendingStatsLeft = profPairs.length
                for (var p = 0; p < profPairs.length; p++) {
                    backend.runV4CliAsync(
                        "v4_stats:" + activeRefreshSeq + ":" + p,
                        "v4-get-stats",
                        [pendingProv, profPairs[p].system, profPairs[p].profile]
                    )
                }
                return
            }

            if (kind === "v4_stats") {
                if (ok && stdoutJson) {
                    try {
                        var st = JSON.parse(stdoutJson)
                        if (st && st.stats) {
                            for (var appKey in st.stats) {
                                var pt = st.stats[appKey] && st.stats[appKey].playtime
                                if (pt) {
                                    accumStatsFound = true
                                    accumTotalMins += (pt.minutes_forever || 0)
                                    accumPcMins += (pt.windows || 0) + (pt.linux || 0)
                                    accumAndroidMins += (pt.android || 0)
                                    if (pt.last_played) recordTimestamp(accumDayBuckets, pt.last_played)
                                }
                            }
                        }
                    } catch (e) {}
                }
                pendingStatsLeft -= 1
                if (pendingStatsLeft <= 0) {
                    finalizeRefresh()
                }
            }
        }
    }

    Component.onCompleted: loadCachedThenRefresh()

    ScrollView {
        anchors.fill: parent
        contentWidth: availableWidth

        ColumnLayout {
            width: parent.width
            spacing: 12

            RowLayout {
                Layout.fillWidth: true
                Layout.margins: 16
                Layout.bottomMargin: 0
                spacing: 8

                Label {
                    text: root.tr("V4_PageHeader", "CloudRedirect v4") + " — " + statusText
                    font.bold: true
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                }

                Button {
                    text: refreshing ? "..." : root.tr("V4_Refresh", "Refresh")
                    enabled: !refreshing && !migrating
                    onClicked: refreshV4()
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16

                RowLayout {
                    anchors.fill: parent
                    spacing: 12

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4

                        RowLayout {
                            spacing: 8
                            Label {
                                text: root.tr("V4_UnifiedSyncTitle", "Unified Multi-System Sync")
                                font.bold: true
                            }
                            Label {
                                visible: formatKind !== "loading"
                                text: formatKind === "v4" ? "v4 Active"
                                    : formatKind === "migration_in_progress" ? "Migration Paused"
                                    : formatKind === "v3" ? "v3 Legacy"
                                    : formatKind.toUpperCase()
                                font.pixelSize: 11
                                font.bold: true
                                color: formatKind === "v4" ? "#8CD15E"
                                     : (formatKind === "v3" || formatKind === "migration_in_progress") ? "#f59e0b"
                                     : "#999999"
                            }
                        }

                        Label {
                            text: {
                                if (formatKind === "v4" && v4GameCount > 0) {
                                    var sysPart = v4SystemsSummary ? (" across " + v4SystemsSummary) : ""
                                    return v4GameCount + " game" + (v4GameCount === 1 ? "" : "s") +
                                           " synced in Cloud v4" + sysPart +
                                           ". " + root.tr("V4_UnifiedSyncDesc", "Per-game Cloud v4 snapshots, pinning, and rollback are now available directly inside Apps when you open a game.")
                                }
                                return root.tr("V4_UnifiedSyncDesc", "Per-game Cloud v4 snapshots, pinning, and rollback are now available directly inside Apps when you open a game.")
                            }
                            wrapMode: Text.WordWrap
                            opacity: 0.75
                            font.pixelSize: 12
                            Layout.fillWidth: true
                        }
                    }

                    Button {
                        text: root.tr("V4_OpenAppsAndSnapshots", "Open Games & Snapshots")
                        highlighted: true
                        onClicked: v4Page.openAppsRequested()
                    }
                }
            }

            Frame {
                visible: formatKind === "v3" || formatKind === "migration_in_progress"
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16

                RowLayout {
                    anchors.fill: parent
                    Label {
                        text: root.tr("V4_MigrationDesc", "Non-destructive copy of saves, playtime, and achievements into the new v4 layout.")
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                    Button {
                        text: migrating ? "..."
                            : (formatKind === "migration_in_progress"
                                ? root.tr("V4_ResumeMigration", "Resume v4 Migration")
                                : root.tr("V4_StartMigration", "Start v4 Migration"))
                        highlighted: true
                        enabled: !migrating && v3Accounts.length > 0
                        onClicked: {
                            if (v3Accounts.length > 0 && backend) {
                                migrating = true
                                var dev = backend.deviceName()
                                reqSeq += 1
                                backend.runV4CliAsync(
                                    "v4_migrate:" + reqSeq,
                                    "v4-migrate-v3",
                                    [activeProv(), v3Accounts[0], "linux-" + dev.toLowerCase(), dev, "linux"]
                                )
                            }
                        }
                    }
                }
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                spacing: 8

                Frame {
                    Layout.fillWidth: true
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: root.tr("V4_KpiGames", "Games"); font.pixelSize: 11; opacity: 0.7 }
                        Label { text: String(v4GameCount); font.pixelSize: 18; font.bold: true }
                    }
                }
                Frame {
                    Layout.fillWidth: true
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: root.tr("V4_KpiSystems", "Systems"); font.pixelSize: 11; opacity: 0.7 }
                        Label {
                            text: v4SystemsSummary ? String(v4SystemsSummary.split(",").length) : "0"
                            font.pixelSize: 18; font.bold: true
                        }
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                ColumnLayout {
                    anchors.fill: parent
                    spacing: 6
                    Label { text: root.tr("V4_PlaytimeBreakdownTitle", "Playtime by Platform"); font.bold: true }
                    Label {
                        text: statsSummary
                        wrapMode: Text.WordWrap
                        opacity: 0.8
                        Layout.fillWidth: true
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                ColumnLayout {
                    anchors.fill: parent
                    spacing: 8
                    Label { text: root.tr("V4_ActivityHeatmapTitle", "Activity (last 12 weeks)"); font.bold: true }
                    Grid {
                        columns: 12
                        rows: 7
                        spacing: 3
                        Repeater {
                            model: 84
                            delegate: Rectangle {
                                width: 13
                                height: 13
                                radius: 3
                                color: {
                                    var c = (heatmapCounts && index < heatmapCounts.length) ? (heatmapCounts[index] || 0) : 0
                                    if (c <= 0) return "#1E242B"
                                    if (c === 1) return "#0E4429"
                                    if (c === 2) return "#006D32"
                                    if (c === 3) return "#26A641"
                                    return "#39D353"
                                }
                            }
                        }
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                Layout.bottomMargin: 16

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 6

                    Label {
                        text: root.tr("V4_BridgeTitle", "Desktop Bridge — Connected Apps (Longshot, Emulators, Launchers)")
                        font.bold: true
                    }
                    Label {
                        text: root.tr("V4_BridgeDesc", "External apps calling v4-bridge-pre-launch / v4-bridge-post-exit require your approval here before accessing cloud saves.")
                        opacity: 0.75
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Label {
                        visible: bridgeApps.length === 0
                        text: root.tr("V4_NoBridgeApps", "No external launchers or emulators have requested access yet.")
                        opacity: 0.55
                        font.pixelSize: 12
                    }

                    ListView {
                        visible: bridgeApps.length > 0
                        Layout.fillWidth: true
                        Layout.preferredHeight: 140
                        clip: true
                        model: bridgeApps
                        spacing: 4
                        delegate: RowLayout {
                            width: ListView.view.width
                            spacing: 6
                            Label {
                                text: "[" + (modelData.status === "PENDING" ? root.tr("V4_StatusPending", "PENDING")
                                           : modelData.status === "APPROVED" ? root.tr("V4_StatusApproved", "APPROVED")
                                           : root.tr("V4_StatusBlocked", "BLOCKED")) + "] " + modelData.app_name + " (" + modelData.app_id + ") • " + modelData.system
                                Layout.fillWidth: true
                                elide: Text.ElideRight
                            }
                            Button {
                                text: root.tr("V4_Approve", "Approve")
                                visible: modelData.status !== "APPROVED"
                                onClicked: {
                                    reqSeq += 1
                                    backend.runV4CliAsync("v4_bridge_action:" + reqSeq, "v4-bridge-approve-app", [modelData.app_id, modelData.app_name, "*"])
                                }
                            }
                            Button {
                                text: root.tr("V4_Block", "Block")
                                visible: modelData.status !== "BLOCKED"
                                onClicked: {
                                    reqSeq += 1
                                    backend.runV4CliAsync("v4_bridge_action:" + reqSeq, "v4-bridge-block-app", [modelData.app_id, modelData.app_name])
                                }
                            }
                            Button {
                                text: root.tr("V4_Revoke", "Revoke")
                                onClicked: {
                                    reqSeq += 1
                                    backend.runV4CliAsync("v4_bridge_action:" + reqSeq, "v4-bridge-revoke-app", [modelData.app_id])
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
