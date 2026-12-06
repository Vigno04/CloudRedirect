import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    title: "Apps"

    property var appsList: []
    property var filteredLocalApps: []
    property var filteredRemoteApps: []
    property string searchText: ""
    property string statusText: ""

    Component.onCompleted: {
        reloadApps()
        if (backend) backend.fetchRemoteApps()
    }

    function reloadApps() {
        appsList = backend ? backend.getAppDetails() : []
        updateFilteredLists()
    }

    function updateFilteredLists() {
        var localCount = 0
        var remoteCount = 0
        var localResult = []
        var remoteResult = []
        var needle = searchText.toLowerCase()

        for (var i = 0; i < appsList.length; i++) {
            var app = appsList[i]
            var matches = (needle === "") ||
                          String(app.appId).indexOf(needle) >= 0 ||
                          app.name.toLowerCase().indexOf(needle) >= 0

            if (app.isLocal) {
                localCount++
                if (matches) localResult.push(app)
            }
            if (app.isRemote && !app.isLocal) {
                remoteCount++
                if (matches) remoteResult.push(app)
            }
        }

        localResult.sort(function(a, b) { return a.appId - b.appId })
        remoteResult.sort(function(a, b) { return a.appId - b.appId })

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
    }

    Dialog {
        id: rollbackConfirmDialog
        property var targetApp: null
        property var targetSnap: null
        title: "Rollback snapshot"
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
                    text: "Cancel"
                    onClicked: rollbackConfirmDialog.close()
                }

                Button {
                    text: "Rollback"
                    highlighted: true
                    onClicked: {
                        if (backend && rollbackConfirmDialog.targetApp && rollbackConfirmDialog.targetSnap) {
                            var app = rollbackConfirmDialog.targetApp
                            var snap = rollbackConfirmDialog.targetSnap
                            var v4Root = backend.localV4Root()
                            var dev = backend.deviceName()
                            backend.runV4Cli("v4-rollback", [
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
                            backend.invalidateV4Cache()
                        }
                        rollbackConfirmDialog.close()
                        gameSnapshotsDialog.reloadSnapshots()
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
        title: targetApp ? targetApp.name : "Game Details"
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
            if (!m || m <= 0) return "No playtime recorded"
            if (m < 60) return m + "m"
            return Math.floor(m / 60) + "h " + (m % 60) + "m"
        }

        function reloadSnapshots() {
            snapshots = []
            achievements = []
            totalMins = 0; winMins = 0; linMins = 0; andMins = 0; lastPlayedUnix = 0
            infoMsg = ""
            if (!backend || !targetApp) return
            var prov = backend.providerName || "gdrive"
            if (prov === "local" || prov === "folder") {
                infoMsg = "Cloud v4 snapshots require a cloud provider (Google Drive, OneDrive, R2, or S3)."
                return
            }

            // Resolve exact (system, profile) from v4-list-games if available
            resolvedSystem = "steam"
            resolvedProfile = backend.accountId || ""
            try {
                var lg = JSON.parse(backend.runV4Cli("v4-list-games", [prov]))
                if (lg && lg.games) {
                    for (var i = 0; i < lg.games.length; i++) {
                        if (String(lg.games[i].game_id) === String(targetApp.appId)) {
                            if (lg.games[i].system) resolvedSystem = lg.games[i].system
                            if (lg.games[i].profile) resolvedProfile = lg.games[i].profile
                            break
                        }
                    }
                }
            } catch (e) {}

            // Load Snapshots
            try {
                var res = JSON.parse(backend.runV4Cli("v4-fetch-state", [prov, resolvedSystem, resolvedProfile, String(targetApp.appId)]))
                if (res && res.error) {
                    infoMsg = "Cloud v4 error: " + res.error
                } else if (res && res.state && res.state.recent_snapshots && res.state.recent_snapshots.length > 0) {
                    snapshots = res.state.recent_snapshots
                } else {
                    infoMsg = "No Cloud v4 snapshots found for this game yet.\nSnapshots appear automatically after syncing on Cloud v4."
                }
            } catch (e) {
                infoMsg = "Failed to load snapshots: " + e
            }

            // Load Playtime & Achievements from Cloud v4 stats
            try {
                var st = JSON.parse(backend.runV4Cli("v4-get-stats", [prov, resolvedSystem, resolvedProfile]))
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
                    text: "Refresh"
                    onClicked: gameSnapshotsDialog.reloadSnapshots()
                }
            }

            // Tab switcher: Playtime | Achievements | Snapshots
            RowLayout {
                Layout.fillWidth: true
                spacing: 8
                Button {
                    text: "Playtime"
                    highlighted: gameSnapshotsDialog.activeTab === 0
                    onClicked: gameSnapshotsDialog.activeTab = 0
                }
                Button {
                    text: gameSnapshotsDialog.achievements.length > 0
                        ? ("Achievements (" + gameSnapshotsDialog.achievements.length + ")")
                        : "Achievements"
                    highlighted: gameSnapshotsDialog.activeTab === 1
                    onClicked: gameSnapshotsDialog.activeTab = 1
                }
                Button {
                    text: gameSnapshotsDialog.snapshots.length > 0
                        ? ("Snapshots (" + gameSnapshotsDialog.snapshots.length + ")")
                        : "Snapshots"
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
                        Label { text: "Total Playtime"; opacity: 0.7; font.pixelSize: 12 }
                        Label { text: gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.totalMins); font.bold: true; font.pixelSize: 18 }
                        Label {
                            visible: gameSnapshotsDialog.lastPlayedUnix > 0
                            text: "Last played: " + gameSnapshotsDialog.formatTimestamp(gameSnapshotsDialog.lastPlayedUnix)
                            opacity: 0.75
                            font.pixelSize: 12
                        }
                        Label {
                            visible: gameSnapshotsDialog.winMins > 0 || gameSnapshotsDialog.linMins > 0 || gameSnapshotsDialog.andMins > 0
                            text: "Windows: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.winMins) +
                                  "  •  Linux: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.linMins) +
                                  "  •  Android: " + gameSnapshotsDialog.formatMinutes(gameSnapshotsDialog.andMins)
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
                        Label { text: "Local Save Storage"; font.bold: true }
                        Label {
                            text: gameSnapshotsDialog.targetApp
                                ? (gameSnapshotsDialog.targetApp.fileCount + " file(s)  •  " + gameSnapshotsDialog.targetApp.sizeFormatted)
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
                    text: "No achievement data synced for this game yet."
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
                                text: modelData.ts > 0 ? gameSnapshotsDialog.formatTimestamp(modelData.ts) : (modelData.unlocked ? "Unlocked" : "Locked")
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
                                    text: "CN #" + modelData.cn + (modelData.pinned ? " ★ Pinned" : "") +
                                          "  •  " + (modelData.file_count || 0) + " file" + ((modelData.file_count || 0) === 1 ? "" : "s")
                                    font.bold: true
                                }
                                Label {
                                    text: (modelData.device_name || "Unknown") +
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
                                text: modelData.pinned ? "Unpin" : "Pin"
                                onClicked: {
                                    if (!backend || !gameSnapshotsDialog.targetApp) return
                                    backend.runV4Cli("v4-pin-snapshot", [
                                        backend.providerName || "gdrive",
                                        gameSnapshotsDialog.resolvedSystem,
                                        gameSnapshotsDialog.resolvedProfile,
                                        String(gameSnapshotsDialog.targetApp.appId),
                                        String(modelData.cn),
                                        modelData.pinned ? "0" : "1"
                                    ])
                                    gameSnapshotsDialog.reloadSnapshots()
                                }
                            }
                            Button {
                                text: "Rollback"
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
        title: "Delete App Data"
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
                    if (provider === "gdrive" || provider === "onedrive" || provider === "r2")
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
                    text: "Cancel"
                    onClicked: deleteDialog.close()
                }

                Button {
                    text: deleteDialog.canDelete ? "Delete All Saves" : "Delete (" + deleteDialog.countdown + ")"
                    enabled: deleteDialog.canDelete
                    onClicked: {
                        if (backend && deleteDialog.targetApp) {
                            backend.deleteAppData(deleteDialog.targetApp.appId)
                        }
                        deleteDialog.close()
                        reloadApps()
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
                text: "Apps"
                font.pointSize: 16
                font.bold: true
                Layout.leftMargin: 20
            }

            Label {
                text: "Cloud saves managed by CloudRedirect. Search by name or App ID."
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

                TextField {
                    id: searchField
                    placeholderText: "Search by name or App ID..."
                    Layout.fillWidth: true
                    onTextChanged: searchText = text
                }

                Button {
                    text: "Scan Orphans"
                    onClicked: {
                        var results = backend ? backend.scanOrphans() : []
                        orphanDialog.results = results
                        orphanDialog.open()
                    }
                }

                Button {
                    text: "Refresh"
                    onClicked: {
                        if (backend) {
                            backend.refreshStatus()
                            backend.fetchRemoteApps()
                        }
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
                                text: "ID: " + modelData.appId + "  •  " + modelData.fileCount + " file(s)  •  " + modelData.sizeFormatted + (modelData.saveRoot ? "  •  " + modelData.saveRoot : "")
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
