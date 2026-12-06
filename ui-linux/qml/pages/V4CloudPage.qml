import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    id: v4Page
    title: "Cloud v4"

    signal openAppsRequested()

    property string formatKind: "loading"
    property int v4GameCount: 0
    property string v4SystemsSummary: ""
    property var v3Accounts: []
    property var bridgeApps: []
    property string statusText: "Checking cloud v4 format..."
    property string statsSummary: "No v4 stats loaded yet."

    function activeProv() {
        return backend ? (backend.providerName || "gdrive") : "gdrive"
    }

    function applyOverview(data) {
        if (!data) return
        formatKind = data.formatKind || "error"
        v3Accounts = data.v3Accounts || []
        v4GameCount = data.gameCount || 0
        v4SystemsSummary = data.systemsSummary || ""
        statusText = (data.provider || activeProv()).toUpperCase() + " • Format: " + formatKind.toUpperCase()
        statsSummary = data.statsSummary || "No v4 stats available yet."
    }

    function computeStatsSummary(prov, games) {
        var seenProf = {}
        var totalMins = 0, pcMins = 0, androidMins = 0
        var anyFound = false
        for (var i = 0; i < games.length; i++) {
            var g = games[i]
            var k = g.system + "/" + g.profile
            if (!g.system || !g.profile || seenProf[k]) continue
            seenProf[k] = true
            try {
                var st = JSON.parse(backend.runV4Cli("v4-get-stats", [prov, g.system, g.profile]))
                if (st && st.stats) {
                    for (var appKey in st.stats) {
                        var pt = st.stats[appKey] && st.stats[appKey].playtime
                        if (pt) {
                            anyFound = true
                            totalMins += (pt.minutes_forever || 0)
                            pcMins += (pt.windows || 0) + (pt.linux || 0)
                            androidMins += (pt.android || 0)
                        }
                    }
                }
            } catch (e) {}
        }
        return anyFound
            ? ("Playtime v4: " + Math.floor(totalMins / 60) + "h " + (totalMins % 60) + "m  •  PC: " +
               Math.floor(pcMins / 60) + "h " + (pcMins % 60) + "m  •  Android: " +
               Math.floor(androidMins / 60) + "h " + (androidMins % 60) + "m")
            : "No v4 stats available yet."
    }

    function refreshBridgeApps() {
        if (!backend) return
        try {
            var res = JSON.parse(backend.runV4Cli("v4-bridge-list-apps", []))
            var list = []
            function pushBucket(arr, statusLabel) {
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
    }

    function loadCachedThenRefresh() {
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
            statusText = "No cloud provider configured"
            refreshBridgeApps()
            return
        }
        try {
            var fmt = JSON.parse(backend.runV4Cli("v4-detect-format", [prov]))
            var kind = fmt.kind || "error"
            var accts = fmt.v3_accounts || []
            var gameCount = 0
            var sysSummary = ""
            var stSummary = "No v4 stats available yet."

            if (kind === "v4") {
                var lg = JSON.parse(backend.runV4Cli("v4-list-games", [prov]))
                var games = lg.games || []
                gameCount = games.length

                var seenSys = {}
                var sysNames = []
                for (var i = 0; i < games.length; i++) {
                    var s = (games[i].system || "").toLowerCase()
                    if (s && !seenSys[s]) {
                        seenSys[s] = true
                        sysNames.push(s === "steam" ? "Steam" : s === "switch" ? "Switch" : s.toUpperCase())
                    }
                }
                if (sysNames.length > 0) sysSummary = sysNames.join(", ")
                stSummary = computeStatsSummary(prov, games)
            }

            var overview = {
                provider: prov,
                formatKind: kind,
                v3Accounts: accts,
                gameCount: gameCount,
                systemsSummary: sysSummary,
                statsSummary: stSummary
            }
            backend.saveV4Cache(prov, JSON.stringify(overview))
            applyOverview(overview)
        } catch (e) {
            statusText = "Error loading v4: " + e
        }
        refreshBridgeApps()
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
                    text: "CloudRedirect v4 — " + statusText
                    font.bold: true
                    Layout.fillWidth: true
                    elide: Text.ElideRight
                }

                Button {
                    text: "Refresh"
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
                                text: "Unified Multi-System Sync"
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
                                           ". Open any game in Apps to view snapshots, pin, or roll back."
                                }
                                return "Per-game Cloud v4 snapshots, pinning, and rollback are available directly inside Apps when you open a game."
                            }
                            wrapMode: Text.WordWrap
                            opacity: 0.75
                            font.pixelSize: 12
                            Layout.fillWidth: true
                        }
                    }

                    Button {
                        text: "Open Apps & Snapshots"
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
                        text: "v3 saves detected — non-destructive migration to v4 available."
                        Layout.fillWidth: true
                        wrapMode: Text.WordWrap
                    }
                    Button {
                        text: formatKind === "migration_in_progress" ? "Resume Migration v4" : "Migrate v3 → v4"
                        highlighted: true
                        onClicked: {
                            if (v3Accounts.length > 0) {
                                var dev = backend.deviceName()
                                backend.runV4Cli("v4-migrate-v3", [activeProv(), v3Accounts[0], "linux-" + dev.toLowerCase(), dev, "linux"])
                                backend.invalidateV4Cache()
                                refreshV4()
                            }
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
                    spacing: 4
                    Label { text: "Cross-Platform Playtime"; font.bold: true }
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
                Layout.bottomMargin: 16

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 6

                    Label {
                        text: "Desktop Bridge — Connected Apps (Longshot, Emulators, Launchers)"
                        font.bold: true
                    }
                    Label {
                        text: "External apps calling v4-bridge-pre-launch / v4-bridge-post-exit appear here for approval."
                        opacity: 0.75
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                    Label {
                        visible: bridgeApps.length === 0
                        text: "No external launchers or emulators have requested access yet."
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
                                text: "[" + modelData.status + "] " + modelData.app_name + " (" + modelData.app_id + ") • " + modelData.system
                                Layout.fillWidth: true
                                elide: Text.ElideRight
                            }
                            Button {
                                text: "Approve"
                                visible: modelData.status !== "APPROVED"
                                onClicked: {
                                    backend.runV4Cli("v4-bridge-approve-app", [modelData.app_id, modelData.app_name, "*"])
                                    refreshBridgeApps()
                                }
                            }
                            Button {
                                text: "Block"
                                visible: modelData.status !== "BLOCKED"
                                onClicked: {
                                    backend.runV4Cli("v4-bridge-block-app", [modelData.app_id, modelData.app_name])
                                    refreshBridgeApps()
                                }
                            }
                            Button {
                                text: "Revoke"
                                onClicked: {
                                    backend.runV4Cli("v4-bridge-revoke-app", [modelData.app_id])
                                    refreshBridgeApps()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
