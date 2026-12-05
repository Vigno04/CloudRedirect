import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    id: v4Page
    title: "Cloud v4"

    property string formatKind: "loading"
    property var allGames: []
    property var filteredGames: []
    property var systemOptions: ["all"]
    property string selectedSystem: "all"
    property var v3Accounts: []
    property var selectedGame: null
    property var snapshots: []
    property var bridgeApps: []
    property string statusText: "Checking cloud v4 format..."
    property string statsSummary: "No v4 stats loaded yet."

    function activeProv() {
        return backend ? (backend.providerName || "gdrive") : "gdrive"
    }

    function applyFilter() {
        if (selectedSystem === "all") {
            filteredGames = allGames
        } else {
            var out = []
            for (var i = 0; i < allGames.length; i++) {
                if ((allGames[i].system || "").toLowerCase() === selectedSystem) out.push(allGames[i])
            }
            filteredGames = out
        }
    }

    function rebuildSystems() {
        var seen = {}
        var opts = ["all"]
        for (var i = 0; i < allGames.length; i++) {
            var s = (allGames[i].system || "").toLowerCase()
            if (s && !seen[s]) {
                seen[s] = true
                opts.push(s)
            }
        }
        systemOptions = opts
        if (opts.indexOf(selectedSystem) < 0) selectedSystem = "all"
    }

    function refreshStats(prov) {
        var seenProf = {}
        var totalMins = 0, pcMins = 0, androidMins = 0
        var anyFound = false
        for (var i = 0; i < allGames.length; i++) {
            var g = allGames[i]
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
        statsSummary = anyFound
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

    function loadSnapshots(game) {
        selectedGame = game
        snapshots = []
        if (!game || !backend) return
        try {
            var res = JSON.parse(backend.runV4Cli("v4-fetch-state", [activeProv(), game.system, game.profile, game.game_id]))
            if (res && res.state && res.state.recent_snapshots) {
                snapshots = res.state.recent_snapshots
            }
        } catch (e) {}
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
            formatKind = fmt.kind || "error"
            v3Accounts = fmt.v3_accounts || []
            statusText = prov.toUpperCase() + " • Format: " + formatKind.toUpperCase()
            if (formatKind === "v4") {
                var lg = JSON.parse(backend.runV4Cli("v4-list-games", [prov]))
                allGames = lg.games || []
                rebuildSystems()
                applyFilter()
                refreshStats(prov)
            }
        } catch (e) {
            statusText = "Error loading v4: " + e
        }
        refreshBridgeApps()
    }

    Component.onCompleted: refreshV4()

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

                ComboBox {
                    id: systemCombo
                    model: systemOptions
                    onActivated: {
                        selectedSystem = currentText
                        applyFilter()
                    }
                }

                Button {
                    text: "Refresh"
                    onClicked: refreshV4()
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
                                backend.runV4Cli("v4-migrate-v3", [activeProv(), v3Accounts[0], "linux-pc", "Linux PC", "linux"])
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
                Label {
                    text: statsSummary
                    wrapMode: Text.WordWrap
                    width: parent.width
                }
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 16
                Layout.rightMargin: 16
                spacing: 12

                Frame {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 260
                    ColumnLayout {
                        anchors.fill: parent
                        Label { text: "Games (" + filteredGames.length + ")"; font.bold: true }
                        ListView {
                            Layout.fillWidth: true
                            Layout.fillHeight: true
                            clip: true
                            model: filteredGames
                            spacing: 4
                            delegate: ItemDelegate {
                                width: ListView.view.width
                                highlighted: selectedGame && selectedGame.game_id === modelData.game_id && selectedGame.system === modelData.system
                                text: "[" + (modelData.system || "").toUpperCase() + "] " +
                                      (modelData.title || modelData.game_id) + " • CN #" + modelData.cn +
                                      " (" + (modelData.file_count || 0) + " files)"
                                onClicked: loadSnapshots(modelData)
                            }
                        }
                    }
                }

                Frame {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 260
                    ColumnLayout {
                        anchors.fill: parent
                        Label {
                            text: selectedGame ? ("Snapshots — " + (selectedGame.title || selectedGame.game_id)) : "Snapshots (select a game)"
                            font.bold: true
                        }
                        ListView {
                            id: snapList
                            Layout.fillWidth: true
                            Layout.fillHeight: true
                            clip: true
                            model: snapshots
                            spacing: 4
                            delegate: RowLayout {
                                width: ListView.view.width
                                spacing: 6
                                Label {
                                    text: "CN #" + modelData.cn + (modelData.pinned ? " ★" : "") + " • " +
                                          (modelData.device_name || "") + " (" + (modelData.platform || "") + ")"
                                    Layout.fillWidth: true
                                    elide: Text.ElideRight
                                }
                                Button {
                                    text: modelData.pinned ? "Unpin" : "Pin"
                                    onClicked: {
                                        backend.runV4Cli("v4-pin-snapshot", [
                                            activeProv(), selectedGame.system, selectedGame.profile,
                                            selectedGame.game_id, String(modelData.cn), modelData.pinned ? "0" : "1"
                                        ])
                                        loadSnapshots(selectedGame)
                                    }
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

                    ListView {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 110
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
