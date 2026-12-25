import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    title: root.tr("Apps_Title", "Games")

    property var appsList: []
    property var v4GamesCache: []
    property var filteredLocalApps: []
    property var filteredRemoteApps: []
    property string searchText: ""
    property string selectedSystem: "all"
    property var availableSystems: ["all", "steam"]
    property string statusText: ""
    property int v4ReqSeq: 0
    property int activeListSeq: 0

    Component.onCompleted: {
        reloadApps()
        requestV4Games()
        if (backend) backend.fetchRemoteApps()
    }

    function requestV4Games() {
        if (!backend) return
        var prov = backend.providerName || ""
        if (!prov || prov === "local" || prov === "folder") {
            v4GamesCache = []
            return
        }
        v4ReqSeq += 1
        activeListSeq = v4ReqSeq
        backend.runV4CliAsync("apps_list:" + activeListSeq, "v4-list-games", [prov])
    }

    function reloadApps() {
        var list = backend ? backend.getAppDetails() : []
        var merged = []
        var seen = {}
        var sysSet = { "steam": true }

        for (var i = 0; i < list.length; i++) {
            var item = list[i]
            item.system = item.system || "steam"
            merged.push(item)
            seen[item.system + ":" + String(item.appId)] = true
            sysSet[item.system] = true
        }

        // Merge cached multi-system Cloud v4 games asynchronously populated via v4-list-games
        for (var j = 0; j < v4GamesCache.length; j++) {
            var g = v4GamesCache[j]
            var sys = (g.system || "steam").toLowerCase()
            var gid = String(g.game_id || "")
            if (!gid) continue
            sysSet[sys] = true
            var key = sys + ":" + gid
            if (!seen[key]) {
                seen[key] = true
                merged.push({
                    appId: gid,
                    name: g.title || (sys.toUpperCase() + " " + gid),
                    system: sys,
                    profile: g.profile || "",
                    isLocal: false,
                    isRemote: true,
                    fileCount: 0,
                    totalSize: 0,
                    sizeFormatted: "0 B",
                    headerUrl: sys === "steam" && /^\d+$/.test(gid)
                        ? ("https://shared.steamstatic.com/store_item_assets/steam/apps/" + gid + "/header.jpg")
                        : ""
                })
            }
        }

        var systems = Object.keys(sysSet).sort(function(a, b) {
            if (a === "steam") return -1
            if (b === "steam") return 1
            return a.localeCompare(b)
        })
        availableSystems = ["all"].concat(systems)
        appsList = merged
        updateFilteredLists()
    }

    function compareAppIds(a, b) {
        var sa = String(a.appId)
        var sb = String(b.appId)
        var aNum = /^\d+$/.test(sa)
        var bNum = /^\d+$/.test(sb)
        if (aNum && bNum) return Number(sa) - Number(sb)
        if (aNum) return -1
        if (bNum) return 1
        return sa.localeCompare(sb)
    }

    function updateFilteredLists() {
        var localCount = 0
        var remoteCount = 0
        var localResult = []
        var remoteResult = []
        var needle = searchText.toLowerCase()

        for (var i = 0; i < appsList.length; i++) {
            var app = appsList[i]
            var appSys = (app.system || "steam").toLowerCase()
            var sysMatch = (selectedSystem === "all") || (appSys === selectedSystem)
            var matches = sysMatch && (
                          (needle === "") ||
                          String(app.appId).toLowerCase().indexOf(needle) >= 0 ||
                          app.name.toLowerCase().indexOf(needle) >= 0 ||
                          appSys.indexOf(needle) >= 0)

            if (app.isLocal) {
                localCount++
                if (matches) localResult.push(app)
            }
            if (app.isRemote && !app.isLocal) {
                remoteCount++
                if (matches) remoteResult.push(app)
            }
        }

        localResult.sort(compareAppIds)
        remoteResult.sort(compareAppIds)

        filteredLocalApps = localResult
        filteredRemoteApps = remoteResult
        statusText = localCount + " local, " + remoteCount + " remote"
    }

    onSearchTextChanged: updateFilteredLists()

    function formatProviderName(name) {
        if (backend) return backend.providerLabel(name)
        return name
    }

    Connections {
        target: backend
        function onAppNamesResolved() {
            reloadApps()
        }
        function onAppsChanged() {
            reloadApps()
        }
        function onRemoteAppsFetched() {
            reloadApps()
        }
        function onSettingsChanged() {
            requestV4Games()
        }
        function onV4CliFinished(requestId, ok, stdoutJson, error) {
            if (requestId === "apps_list:" + activeListSeq) {
                if (ok && stdoutJson) {
                    try {
                        var lg = JSON.parse(stdoutJson)
                        v4GamesCache = (lg && lg.games) ? lg.games : []
                        reloadApps()
                    } catch (e) {}
                }
                return
            }
            gameSnapshotsDialog.handleV4Reply(requestId, ok, stdoutJson, error)
        }
    }

    Dialog {
        id: rollbackConfirmDialog
        property var targetApp: null
        property var targetSnap: null
        title: root.tr("V4_Rollback", "Restore Snapshot")
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 440)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: "Create a new rollback snapshot restoring '" +
                      (rollbackConfirmDialog.targetApp ? rollbackConfirmDialog.targetApp.name : "") +
                      "' to CN #" + (rollbackConfirmDialog.targetSnap ? rollbackConfirmDialog.targetSnap.cn : "") + "?"
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Label {
                text: "Your current history is preserved non-destructively."
                wrapMode: Text.WordWrap
                opacity: 0.75
                Layout.fillWidth: true
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4
                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("CloudProvider_Cancel", "Cancel")
                    onClicked: rollbackConfirmDialog.close()
                }

                Button {
                    text: root.tr("V4_Rollback", "Restore Snapshot")
                    highlighted: true
                    enabled: !gameSnapshotsDialog.actionBusy
                    onClicked: {
                        if (backend && rollbackConfirmDialog.targetApp && rollbackConfirmDialog.targetSnap) {
                            var app = rollbackConfirmDialog.targetApp
                            var snap = rollbackConfirmDialog.targetSnap
                            var v4Root = backend.localV4Root()
                            var dev = backend.deviceName()
                            gameSnapshotsDialog.actionBusy = true
                            v4ReqSeq += 1
                            var reqId = "dlg_rollback:" + gameSnapshotsDialog.dialogSeq + ":" + v4ReqSeq
                            backend.runV4CliAsync(reqId, "v4-rollback", [
                                backend.providerName || "gdrive",
                                gameSnapshotsDialog.resolvedSystem,
                                gameSnapshotsDialog.resolvedProfile,
                                String(app.appId),
                                String(snap.cn),
                                v4Root + "/rollback_tmp/" + String(app.appId),
                                v4Root,
                                "linux-" + dev.toLowerCase(),
                                dev,
                                "linux"
                            ])
                        }
                        rollbackConfirmDialog.close()
                    }
                }
            }
        }
    }

    Dialog {
        id: gameSnapshotsDialog
        property var targetApp: null
        property var snapshots: []
        property var achievements: []
        property int activeTab: 0
        property int totalMins: 0
        property int winMins: 0
        property int linMins: 0
        property int andMins: 0
        property double lastPlayedUnix: 0
        property string resolvedSystem: "steam"
        property string resolvedProfile: ""
        property string infoMsg: ""
        property int dialogSeq: 0
        property bool loadingV4: false
        property bool actionBusy: false
        title: targetApp ? targetApp.name : root.tr("GameDetails_Title", "Game Details")
        modal: true
        standardButtons: Dialog.Close
        anchors.centerIn: parent
        width: Math.min(parent.width - 60, 620)
        height: Math.min(parent.height - 60, 500)

        function openForApp(app) {
            targetApp = app
            activeTab = 0
            snapshots = []
            achievements = []
            totalMins = 0; winMins = 0; linMins = 0; andMins = 0; lastPlayedUnix = 0
            infoMsg = ""
            actionBusy = false
            open()
            reloadSnapshots()
        }

        function formatTimestamp(ts) {
            if (!ts || ts <= 0) return ""
            var d = new Date(ts * 1000)
            function pad(n) { return n < 10 ? ("0" + n) : String(n) }
            return pad(d.getDate()) + "/" + pad(d.getMonth() + 1) + "/" +
                   String(d.getFullYear()).slice(-2) + " " +
                   pad(d.getHours()) + ":" + pad(d.getMinutes())
        }

        function formatMinutes(m) {
            if (!m || m <= 0) return root.tr("GameDetails_NoPlaytime", "No playtime recorded")
            if (m < 60) return m + "m"
            return Math.floor(m / 60) + "h " + (m % 60) + "m"
        }

        function startStateAndStatsFetch(prov, seq) {
            backend.runV4CliAsync("dlg_state:" + seq, "v4-fetch-state",
                [prov, resolvedSystem, resolvedProfile, String(targetApp.appId)])
            backend.runV4CliAsync("dlg_stats:" + seq, "v4-get-stats",
                [prov, resolvedSystem, resolvedProfile])
        }

        function reloadSnapshots() {
            snapshots = []
            achievements = []
            totalMins = 0; winMins = 0; linMins = 0; andMins = 0; lastPlayedUnix = 0
            infoMsg = ""
            if (!backend || !targetApp) return
            var prov = backend.providerName || "gdrive"
            if (prov === "local" || prov === "folder") {
                infoMsg = root.tr("GameDetails_SnapshotsRequireCloud", "Cloud v4 snapshots require a cloud provider (Google Drive, OneDrive, R2, or S3).")
                loadingV4 = false
                return
            }

            dialogSeq += 1
            var seq = dialogSeq
            loadingV4 = true
            resolvedSystem = (targetApp.system || "steam").toLowerCase()
            resolvedProfile = targetApp.profile || backend.accountId || ""

            // Check cached v4 games first to avoid an extra list round-trip when known.
            for (var i = 0; i < v4GamesCache.length; i++) {
                var cg = v4GamesCache[i]
                if (String(cg.game_id) === String(targetApp.appId) &&
                    (!targetApp.system || (cg.system || "steam").toLowerCase() === resolvedSystem)) {
                    if (cg.system) resolvedSystem = cg.system.toLowerCase()
                    if (cg.profile) resolvedProfile = cg.profile
                    startStateAndStatsFetch(prov, seq)
                    return
                }
            }

            backend.runV4CliAsync("dlg_resolve:" + seq, "v4-list-games", [prov])
        }

        function handleV4Reply(requestId, ok, stdoutJson, error) {
            var parts = requestId.split(":")
            if (parts.length < 2) return
            var kind = parts[0]
            var seq = parseInt(parts[1], 10)
            if (seq !== dialogSeq || !targetApp) return

            if (kind === "dlg_resolve") {
                if (ok && stdoutJson) {
                    try {
                        var lg = JSON.parse(stdoutJson)
                        if (lg && lg.games) {
                            v4GamesCache = lg.games
                            for (var i = 0; i < lg.games.length; i++) {
                                var g = lg.games[i]
                                if (String(g.game_id) === String(targetApp.appId) &&
                                    (!targetApp.system || (g.system || "steam").toLowerCase() === resolvedSystem)) {
                                    if (g.system) resolvedSystem = g.system.toLowerCase()
                                    if (g.profile) resolvedProfile = g.profile
                                    break
                                }
                            }
                        }
                    } catch (e) {}
                }
                startStateAndStatsFetch(backend ? (backend.providerName || "gdrive") : "gdrive", seq)
                return
            }

            if (kind === "dlg_state") {
                loadingV4 = false
                try {
                    var res = stdoutJson ? JSON.parse(stdoutJson) : null
                    if (res && res.error) {
                        infoMsg = root.trf("GameDetails_V4Error", [res.error], "Cloud v4 error: " + res.error)
                    } else if (res && res.state && res.state.recent_snapshots && res.state.recent_snapshots.length > 0) {
                        snapshots = res.state.recent_snapshots
                    } else if (!ok && error) {
                        infoMsg = root.trf("GameDetails_LoadSnapshotsFailed", [error], "Failed to load snapshots: " + error)
                    } else {
                        infoMsg = root.tr("GameDetails_NoSnapshots", "No Cloud v4 snapshots found for this game yet.\nSnapshots appear automatically after syncing on Cloud v4.")
                    }
                } catch (e) {
                    infoMsg = root.trf("GameDetails_LoadSnapshotsFailed", [String(e)], "Failed to load snapshots: " + e)
                }
                return
            }

            if (kind === "dlg_stats") {
                if (!ok || !stdoutJson) return
                try {
                    var st = JSON.parse(stdoutJson)
                    var gObj = st && st.stats ? st.stats[String(targetApp.appId)] : null
                    if (gObj) {
                        if (gObj.playtime) {
                            totalMins = gObj.playtime.minutes_forever || 0
                            winMins = gObj.playtime.windows || 0
                            linMins = gObj.playtime.linux || 0
                            andMins = gObj.playtime.android || 0
                            lastPlayedUnix = gObj.playtime.last_played || 0
                        }
                        var achList = []
                        if (gObj.achievements && !Array.isArray(gObj.achievements)) {
                            for (var k in gObj.achievements) {
                                var entry = gObj.achievements[k]
                                achList.push({
                                    name: k,
                                    unlocked: !!entry.earned,
                                    ts: entry.earned_time || 0
                                })
                            }
                        } else if (Array.isArray(gObj.achievements)) {
                            for (var j = 0; j < gObj.achievements.length; j++) {
                                var bucket = gObj.achievements[j]
                                var bits = bucket.bits || 0
                                var times = bucket.unlock_times || []
                                var names = bucket.names || []
                                for (var bit = 0; bit < 32; bit++) {
                                    var unlocked = (bits & (1 << bit)) !== 0
                                    var ts = times[bit] || 0
                                    if (!unlocked && ts === 0) continue
                                    achList.push({
                                        name: names[bit] || ("Achievement #" + (bucket.stat_id || 0) + ":" + bit),
                                        unlocked: unlocked,
                                        ts: ts
                                    })
                                }
                            }
                        }
                        achList.sort(function(a, b) {
                            if (b.unlocked !== a.unlocked) return b.unlocked ? 1 : -1
                            return (b.ts || 0) - (a.ts || 0)
                        })
                        achievements = achList
                    }
                } catch (e) {}
                return
            }

            if (kind === "dlg_pin" || kind === "dlg_rollback") {
                actionBusy = false
                if (kind === "dlg_rollback" && backend)
                    backend.invalidateV4Cache()
                reloadSnapshots()
            }
        }

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            RowLayout {
                Layout.fillWidth: true
                spacing: 12

                Image {
                    source: gameSnapshotsDialog.targetApp ? (gameSnapshotsDialog.targetApp.headerUrl || "") : ""
                    Layout.preferredWidth: 118
                    Layout.preferredHeight: 55
                    fillMode: Image.PreserveAspectCrop
                    asynchronous: true
                    visible: source !== ""
                }

                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 2
                    Label {
                        text: gameSnapshotsDialog.targetApp ? (gameSnapshotsDialog.targetApp.name || "") : ""
                        font.bold: true
                        font.pixelSize: 16
                        elide: Text.ElideRight
                        Layout.fillWidth: true
                    }
                    Label {
                        text: gameSnapshotsDialog.targetApp
                            ? ("App " + gameSnapshotsDialog.targetApp.appId + "  •  " + (backend ? (backend.providerName || "gdrive").toUpperCase() : ""))
                            : ""
                        opacity: 0.7
                        font.pixelSize: 12
                    }
                }

                Button {
                    text: root.tr("Apps_Refresh", "Refresh")
                    onClicked: gameSnapshotsDialog.reloadSnapshots()
                }
            }

            // Tab switcher: Playtime | Achievements | Snapshots
            RowLayout {
                Layout.fillWidth: true
                spacing: 8
                Button {
                    text: root.tr("GameDetails_TabPlaytime", "Playtime")
                    highlighted: gameSnapshotsDialog.activeTab === 0
                    onClicked: gameSnapshotsDialog.activeTab = 0
                }
                Button {
                    text: gameSnapshotsDialog.achievements.length > 0
                        ? (root.tr("GameDetails_TabAchievements", "Achievements") + " (" + gameSnapshotsDialog.achievements.length + ")")
                        : root.tr("GameDetails_TabAchievements", "Achievements")
                    highlighted: gameSnapshotsDialog.activeTab === 1
                    onClicked: gameSnapshotsDialog.activeTab = 1
                }
                Button {
                    text: gameSnapshotsDialog.snapshots.length > 0
                        ? root.trf("GameDetails_TabSnapshotsCount", [gameSnapshotsDialog.snapshots.length], "Snapshots (" + gameSnapshotsDialog.snapshots.length + ")")
                        : root.tr("GameDetails_TabSnapshots", "Snapshots")
                    highlighted: gameSnapshotsDialog.activeTab === 2
                    onClicked: gameSnapshotsDialog.activeTab = 2
                }
            }

            // 1. Playtime tab
            ColumnLayout {
                visible: gameSnapshotsDialog.activeTab === 0
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: 10

                Frame {
                    Layout.fillWidth: true
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 4
                        Label { text: root.tr("GameDetails_TotalPlaytime", "Total Playtime"); opacity: 0.7; font.pixelSize: 12 }
                        Label { text: gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.totalMins); font.bold: true; font.pixelSize: 18 }
                        Label {
                            visible: gameSnapshotsDialog.lastPlayedUnix > 0
                            text: root.tr("GameDetails_LastPlayed", "Last Played") + ": " + gameSnapshotsDialog.formatTimestamp(gameSnapshotsDialog.lastPlayedUnix)
                            opacity: 0.75
                            font.pixelSize: 12
                        }
                        Label {
                            visible: gameSnapshotsDialog.winMins > 0 || gameSnapshotsDialog.linMins > 0 || gameSnapshotsDialog.andMins > 0
                            text: root.trf("GameDetails_PlatformWindows", [gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.winMins)], "Windows: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.winMins)) +
                                  "  •  " + root.trf("GameDetails_PlatformLinux", [gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.linMins)], "Linux: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.linMins)) +
                                  "  •  " + root.trf("GameDetails_PlatformAndroid", [gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.andMins)], "Android: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.andMins))
                            opacity: 0.75
                            font.pixelSize: 12
                            wrapMode: Text.WordWrap
                            Layout.fillWidth: true
                        }
                    }
                }

                Frame {
                    Layout.fillWidth: true
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 4
                        Label { text: root.tr("GameDetails_LocalSaveStorage", "Local Save Storage"); font.bold: true }
                        Label {
                            text: gameSnapshotsDialog.targetApp
                                ? (root.trf("Backup_FileCountFormat", [gameSnapshotsDialog.targetApp.fileCount], gameSnapshotsDialog.targetApp.fileCount + " file(s)") + "  •  " + gameSnapshotsDialog.targetApp.sizeFormatted)
                                : ""
                            opacity: 0.75
                        }
                    }
                }

                Item { Layout.fillHeight: true }
            }

            // 2. Achievements tab
            ColumnLayout {
                visible: gameSnapshotsDialog.activeTab === 1
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: 8

                Label {
                    visible: gameSnapshotsDialog.achievements.length === 0
                    text: root.tr("GameDetails_NoAchievements", "No achievement data synced for this game yet.")
                    opacity: 0.7
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                }

                ListView {
                    visible: gameSnapshotsDialog.achievements.length > 0
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    model: gameSnapshotsDialog.achievements
                    spacing: 4
                    delegate: Frame {
                        width: ListView.view.width
                        padding: 8
                        RowLayout {
                            anchors.fill: parent
                            spacing: 8
                            Label {
                                text: modelData.unlocked ? "✓" : "○"
                                color: modelData.unlocked ? "#6ACC5B" : "#888888"
                                font.bold: true
                            }
                            Label {
                                text: modelData.name || ""
                                Layout.fillWidth: true
                                elide: Text.ElideRight
                            }
                            Label {
                                text: modelData.ts > 0 ? gameSnapshotsDialog.formatTimestamp(modelData.ts) : (modelData.unlocked ? root.tr("GameDetails_Unlocked", "Unlocked") : root.tr("GameDetails_Locked", "Locked"))
                                opacity: 0.7
                                font.pixelSize: 12
                            }
                        }
                    }
                }
            }

            // 3. Snapshots tab
            ColumnLayout {
                visible: gameSnapshotsDialog.activeTab === 2
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: 8

                Label {
                    visible: gameSnapshotsDialog.infoMsg !== ""
                    text: gameSnapshotsDialog.infoMsg
                    wrapMode: Text.WordWrap
                    opacity: 0.75
                    Layout.fillWidth: true
                }

                ListView {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    clip: true
                    visible: gameSnapshotsDialog.snapshots.length > 0
                    model: gameSnapshotsDialog.snapshots
                    spacing: 6
                    delegate: Frame {
                        width: ListView.view.width
                        padding: 8
                        RowLayout {
                            anchors.fill: parent
                            spacing: 8
                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 2
                                Label {
                                    text: root.trf(
                                              (modelData.file_count || 0) === 1 ? "GameDetails_SnapshotHeaderSingular" : "GameDetails_SnapshotHeaderPlural",
                                              [modelData.cn, modelData.file_count || 0],
                                              "CN #" + modelData.cn + "  •  " + (modelData.file_count || 0) + " file" + ((modelData.file_count || 0) === 1 ? "" : "s")
                                          ) + (modelData.pinned ? (" ★ " + root.tr("GameDetails_Pinned", "Pinned")) : "")
                                    font.bold: true
                                }
                                Label {
                                    text: (modelData.device_name || root.tr("GameDetails_UnknownDevice", "Unknown device")) +
                                          (modelData.platform ? " (" + modelData.platform + ")" : "") +
                                          (modelData.ts ? "  •  " + gameSnapshotsDialog.formatTimestamp(modelData.ts) : "") +
                                          (modelData.note ? " — " + modelData.note : "")
                                    opacity: 0.75
                                    font.pixelSize: 12
                                    elide: Text.ElideRight
                                    Layout.fillWidth: true
                                }
                            }
                            Button {
                                text: modelData.pinned ? root.tr("Android_Unpin", "Unpin") : root.tr("Android_Pin", "Pin")
                                enabled: !gameSnapshotsDialog.actionBusy
                                onClicked: {
                                    if (!backend || !gameSnapshotsDialog.targetApp) return
                                    gameSnapshotsDialog.actionBusy = true
                                    v4ReqSeq += 1
                                    var reqId = "dlg_pin:" + gameSnapshotsDialog.dialogSeq + ":" + v4ReqSeq
                                    backend.runV4CliAsync(reqId, "v4-pin-snapshot", [
                                        backend.providerName || "gdrive",
                                        gameSnapshotsDialog.resolvedSystem,
                                        gameSnapshotsDialog.resolvedProfile,
                                        String(gameSnapshotsDialog.targetApp.appId),
                                        String(modelData.cn),
                                        modelData.pinned ? "0" : "1"
                                    ])
                                }
                            }
                            Button {
                                text: root.tr("V4_Rollback", "Restore Snapshot")
                                enabled: !gameSnapshotsDialog.actionBusy
                                onClicked: {
                                    rollbackConfirmDialog.targetApp = gameSnapshotsDialog.targetApp
                                    rollbackConfirmDialog.targetSnap = modelData
                                    rollbackConfirmDialog.open()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    Dialog {
        id: deleteDialog
        title: root.tr("Apps_DeleteAllSavesTitle", "Delete All Saves")
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 480)

        property var targetApp: null
        property int countdown: 5
        property bool canDelete: false

        Timer {
            id: countdownTimer
            interval: 1000
            repeat: true
            onTriggered: {
                deleteDialog.countdown--
                if (deleteDialog.countdown <= 0) {
                    countdownTimer.stop()
                    deleteDialog.canDelete = true
                }
            }
        }

        onOpened: {
            countdown = 5
            canDelete = false
            countdownTimer.start()
        }

        onClosed: {
            countdownTimer.stop()
        }

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: "Delete all saves for '" + (deleteDialog.targetApp ? deleteDialog.targetApp.name : "") + "' (" + (deleteDialog.targetApp ? deleteDialog.targetApp.appId : "") + ")"
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Label {
                text: "This will permanently delete:"
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            ColumnLayout {
                spacing: 2
                Layout.leftMargin: 12

                Label {
                    text: "• " + (deleteDialog.targetApp ? deleteDialog.targetApp.fileCount : "") + " file(s) (" + (deleteDialog.targetApp ? deleteDialog.targetApp.sizeFormatted : "") + ") from local CloudRedirect storage"
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                    opacity: 0.8
                }

                Label {
                    text: "• Steam userdata directory for this app"
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                    opacity: 0.8
                }
            }

            Label {
                text: {
                    var provider = backend ? backend.providerName : "local"
                    if (provider === "gdrive" || provider === "onedrive" || provider === "r2" || provider === "s3")
                        return "The cloud copy in " + formatProviderName(provider) + " will also be deleted."
                    return ""
                }
                visible: text !== ""
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                opacity: 0.7
            }

            Label {
                text: "The data will be re-downloaded from the cloud on next game launch. A backup will be created before deletion."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                opacity: 0.7
            }

            Label {
                text: "This cannot be undone."
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4

                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("CloudProvider_Cancel", "Cancel")
                    onClicked: deleteDialog.close()
                }

                Button {
                    text: deleteDialog.canDelete ? root.tr("Apps_DeleteAllSavesTitle", "Delete All Saves") : "Delete (" + deleteDialog.countdown + ")"
                    enabled: deleteDialog.canDelete
                    onClicked: {
                        if (backend && deleteDialog.targetApp) {
                            backend.deleteAppData(deleteDialog.targetApp.appId)
                        }
                        deleteDialog.close()
                    }
                }
            }
        }
    }

    // Orphan results dialog
    Dialog {
        id: orphanDialog
        title: "Orphan Scan Results"
        modal: true
        standardButtons: Dialog.Ok
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 480)

        property var results: []

        ColumnLayout {
            anchors.fill: parent
            spacing: 8

            Label {
                text: orphanDialog.results.length === 0
                      ? "No orphan blobs found. Storage is clean."
                      : orphanDialog.results.length + " app(s) with orphan blobs:"
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Repeater {
                model: orphanDialog.results

                Frame {
                    Layout.fillWidth: true

                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2

                        Label {
                            text: modelData.name + " (" + modelData.appId + ")"
                            font.bold: true
                        }
                        Label {
                            text: modelData.orphanCount + " orphan file(s), " + modelData.orphanSizeFormatted
                            opacity: 0.7
                        }
                    }
                }
            }
        }
    }

    ScrollView {
        anchors.fill: parent
        contentWidth: availableWidth

        ColumnLayout {
            width: parent.width
            spacing: 12

            Item { height: 8 }

            Label {
                text: root.tr("Apps_Title", "Games")
                font.pointSize: 16
                font.bold: true
                Layout.leftMargin: 20
            }

            Label {
                text: root.tr("Apps_Description", "Cloud save data for your injected apps.")
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                spacing: 8

                Flow {
                    Layout.fillWidth: true
                    spacing: 6
                    Repeater {
                        model: availableSystems
                        delegate: Button {
                            text: modelData === "all" ? root.tr("Games_AllSystems", "All") : modelData.toUpperCase()
                            highlighted: selectedSystem === modelData
                            onClicked: {
                                selectedSystem = modelData
                                updateFilteredLists()
                            }
                        }
                    }
                }

                TextField {
                    id: searchField
                    placeholderText: root.tr("Search_Placeholder", "Search by name or App ID...")
                    Layout.fillWidth: true
                    onTextChanged: searchText = text
                }

                Button {
                    text: root.tr("Apps_ScanForOrphans", "Scan Cloud for Orphans")
                    onClicked: {
                        var results = backend ? backend.scanOrphans() : []
                        orphanDialog.results = results
                        orphanDialog.open()
                    }
                }

                Button {
                    text: root.tr("Apps_Refresh", "Refresh")
                    onClicked: {
                        if (backend) {
                            backend.refreshStatus()
                            backend.fetchRemoteApps()
                        }
                        requestV4Games()
                        reloadApps()
                    }
                }
            }

            // Local Saves section
            Label {
                text: "Local Saves"
                font.pointSize: 13
                font.bold: true
                Layout.leftMargin: 20
                Layout.topMargin: 8
            }

            Repeater {
                model: filteredLocalApps

                Frame {
                    Layout.fillWidth: true
                    Layout.leftMargin: 20
                    Layout.rightMargin: 20

                    RowLayout {
                        width: parent.width
                        spacing: 12

                        Image {
                            source: modelData.headerUrl
                            Layout.preferredWidth: 120
                            Layout.preferredHeight: 56
                            fillMode: Image.PreserveAspectFit
                            asynchronous: true

                            Rectangle {
                                anchors.fill: parent
                                color: Qt.rgba(0.5, 0.5, 0.5, 0.15)
                                visible: parent.status !== Image.Ready
                                radius: 2

                                Label {
                                    anchors.centerIn: parent
                                    text: String(modelData.appId)
                                    opacity: 0.4
                                    font.pointSize: 9
                                }
                            }
                        }

                        ColumnLayout {
                            Layout.fillWidth: true
                            Layout.maximumWidth: 450
                            spacing: 4
                            Label {
                                text: modelData.name
                                font.bold: true
                                elide: Text.ElideRight
                                Layout.fillWidth: true
                            }
                            Label {
                                text: "ID: " + modelData.appId + "  •  " + root.trf("Backup_FileCountFormat", [modelData.fileCount], modelData.fileCount + " file(s)") + "  •  " + modelData.sizeFormatted + (modelData.saveRoot ? "  •  " + modelData.saveRoot : "")
                                opacity: 0.7
                            }
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: gameSnapshotsDialog.openForApp(modelData)
                            }
                        }

                        Item { Layout.fillWidth: true }

                        Button {
                            icon.name: "edit-delete"
                            text: "Delete"
                            display: AbstractButton.TextBesideIcon
                            onClicked: {
                                deleteDialog.targetApp = modelData
                                deleteDialog.open()
                            }
                        }
                    }
                }
            }

            Label {
                Layout.alignment: Qt.AlignHCenter
                visible: filteredLocalApps.length === 0 && searchText === ""
                text: "No local saves found."
                opacity: 0.5
            }

            Label {
                text: "Remote Saves"
                font.pointSize: 13
                font.bold: true
                Layout.leftMargin: 20
                Layout.topMargin: 8
                visible: filteredRemoteApps.length > 0
            }

            Label {
                text: "Apps with save data in cloud storage that are not downloaded locally."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
                visible: filteredRemoteApps.length > 0
            }

            Repeater {
                model: filteredRemoteApps

                Frame {
                    Layout.fillWidth: true
                    Layout.leftMargin: 20
                    Layout.rightMargin: 20

                    RowLayout {
                        width: parent.width
                        spacing: 12

                        Image {
                            source: modelData.headerUrl
                            Layout.preferredWidth: 120
                            Layout.preferredHeight: 56
                            fillMode: Image.PreserveAspectFit
                            asynchronous: true

                            Rectangle {
                                anchors.fill: parent
                                color: Qt.rgba(0.5, 0.5, 0.5, 0.15)
                                visible: parent.status !== Image.Ready
                                radius: 2

                                Label {
                                    anchors.centerIn: parent
                                    text: String(modelData.appId)
                                    opacity: 0.4
                                    font.pointSize: 9
                                }
                            }
                        }

                        ColumnLayout {
                            Layout.fillWidth: true
                            Layout.maximumWidth: 450
                            spacing: 4
                            Label {
                                text: modelData.name
                                font.bold: true
                                elide: Text.ElideRight
                                Layout.fillWidth: true
                            }
                            Label {
                                text: "ID: " + modelData.appId + "  •  Account: " + (backend ? backend.accountName : "Unknown")
                                opacity: 0.7
                            }
                            Label {
                                text: "Not downloaded locally  •  Will download on next game launch"
                                opacity: 0.5
                            }
                            MouseArea {
                                anchors.fill: parent
                                cursorShape: Qt.PointingHandCursor
                                onClicked: gameSnapshotsDialog.openForApp(modelData)
                            }
                        }

                        Item { Layout.fillWidth: true }
                    }
                }
            }

            Label {
                Layout.alignment: Qt.AlignHCenter
                visible: filteredRemoteApps.length === 0 && searchText === ""
                text: "No remote-only saves found."
                opacity: 0.5
            }

            Label {
                Layout.alignment: Qt.AlignHCenter
                Layout.topMargin: 40
                visible: appsList.length === 0
                text: "No apps found.\n\nInstall games via SLSsteam to see them here."
                horizontalAlignment: Text.AlignHCenter
                opacity: 0.5
            }

            Label {
                Layout.alignment: Qt.AlignHCenter
                Layout.topMargin: 40
                visible: appsList.length > 0 && filteredLocalApps.length === 0 && filteredRemoteApps.length === 0 && searchText !== ""
                text: "No apps match \"" + searchText + "\""
                horizontalAlignment: Text.AlignHCenter
                opacity: 0.5
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                Label {
                    text: statusText
                    opacity: 0.6
                }
                Item { Layout.fillWidth: true }
            }

            Item { Layout.fillHeight: true }
        }
    }
}
