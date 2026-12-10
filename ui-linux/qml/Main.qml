import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import "pages"

ApplicationWindow {
    id: root
    width: 720
    height: 620
    minimumWidth: 600
    minimumHeight: 500
    title: root.tr("MainWindow_Title", "CloudRedirect")
    visible: true

    function tr(key, fallback) {
        void i18n.revision
        return i18n.t(key, fallback !== undefined ? fallback : "")
    }

    function trf(key, args, fallback) {
        void i18n.revision
        return i18n.tf(key, args, fallback !== undefined ? fallback : "")
    }

    property bool missingHookPrompted: false

    // Offer a popup to install cloud_redirect.so if missing on load
    Connections {
        target: deployer
        function onCheckCompleted() {
            if (!missingHookPrompted && deployer && deployer.slssteamInstalled && !deployer.alreadyDeployed) {
                missingHookPrompted = true
                installHookDialog.open()
            }
        }
    }

    // Auto-update prompt on first launch + missing hook popup
    Component.onCompleted: {
        if (!missingHookPrompted && deployer && deployer.slssteamInstalled && !deployer.alreadyDeployed) {
            missingHookPrompted = true
            installHookDialog.open()
        }
        if (backend && backend.shouldOfferAutoUpdates()) {
            autoUpdateDialog.open()
        } else if (backend) {
            backend.checkForFlatpakUpdate()
        }
    }

    Dialog {
        id: installHookDialog
        title: "CloudRedirect Not Installed"
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 440)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: "cloud_redirect.so was not found in your Steam setup."
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Label {
                text: "Would you like to install CloudRedirect now?"
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                opacity: 0.75
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4
                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("ReleaseNotes_Later", "Later")
                    onClicked: installHookDialog.close()
                }

                Button {
                    text: root.tr("Settings_InstallDll", "Install Now")
                    highlighted: true
                    onClicked: {
                        installHookDialog.close()
                        if (deployer) deployer.deploy()
                    }
                }
            }
        }
    }

    Connections {
        target: backend
        function onFlatpakUpdateAvailable() {
            updateAvailableDialog.open()
        }
        function onFlatpakUpdateCompleted(success) {
            if (success) {
                restartDialog.open()
            }
        }
    }

    Dialog {
        id: updateAvailableDialog
        property var info: backend ? backend.pendingUpdateInfo : ({})
        title: info && info.version
            ? root.trf("Settings_UpdateAvailableFormat", ["v" + info.version], "Update Available: v" + info.version)
            : root.tr("Dashboard_UpdateAvailable", "Update Available")
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 60, 560)
        height: Math.min(parent.height - 60, 500)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            // Header: badge + version transition + optional release title
            RowLayout {
                Layout.fillWidth: true
                spacing: 8

                Rectangle {
                    visible: !!(updateAvailableDialog.info && updateAvailableDialog.info.updateKindLabel)
                    radius: 4
                    implicitHeight: badgeLabel.implicitHeight + 6
                    implicitWidth: badgeLabel.implicitWidth + 14
                    color: {
                        var k = updateAvailableDialog.info ? updateAvailableDialog.info.updateKind : ""
                        if (k === "major") return "#333898FF"
                        if (k === "minor") return "#332F7A2F"
                        return "#28808080"
                    }
                    border.width: 1
                    border.color: {
                        var k = updateAvailableDialog.info ? updateAvailableDialog.info.updateKind : ""
                        if (k === "major") return "#AA4CC2FF"
                        if (k === "minor") return "#AA6A9F42"
                        return "#66999999"
                    }

                    Label {
                        id: badgeLabel
                        anchors.centerIn: parent
                        text: updateAvailableDialog.info ? (updateAvailableDialog.info.updateKindLabel || "") : ""
                        font.pixelSize: 11
                        font.bold: true
                    }
                }

                Label {
                    text: {
                        var i = updateAvailableDialog.info
                        if (!i || !i.version) return "A new version of CloudRedirect is available."
                        return i.installedVersion ? ("v" + i.installedVersion + " → v" + i.version) : ("v" + i.version)
                    }
                    font.bold: true
                    Layout.fillWidth: true
                }
            }

            Label {
                visible: !!(updateAvailableDialog.info && updateAvailableDialog.info.title)
                text: updateAvailableDialog.info ? (updateAvailableDialog.info.title || "") : ""
                font.pixelSize: 17
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            // Scrollable rendered Markdown release notes with adaptive collapsible sections
            ScrollView {
                Layout.fillWidth: true
                Layout.fillHeight: true
                clip: true
                ScrollBar.horizontal.policy: ScrollBar.AlwaysOff

                ColumnLayout {
                    width: updateAvailableDialog.availableWidth - 12
                    spacing: 10

                    Label {
                        visible: !!(updateAvailableDialog.info && updateAvailableDialog.info.introMarkdown)
                        text: updateAvailableDialog.info ? (updateAvailableDialog.info.introMarkdown || "") : ""
                        textFormat: Text.MarkdownText
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                        onLinkActivated: (link) => { if (backend) backend.openUrl(link) }
                    }

                    Repeater {
                        model: (updateAvailableDialog.info && updateAvailableDialog.info.sections) ? updateAvailableDialog.info.sections : []

                        delegate: Rectangle {
                            id: sectionBox
                            property bool isExpanded: !!modelData.expanded
                            property bool isBreaking: modelData.tier === "breaking"
                            Layout.fillWidth: true
                            implicitHeight: sectionCol.implicitHeight + 16
                            radius: 6
                            color: isBreaking ? "#22FFB900" : "#14808080"
                            border.width: 1
                            border.color: isBreaking ? "#88FFB900" : "#33808080"

                            ColumnLayout {
                                id: sectionCol
                                anchors.left: parent.left
                                anchors.right: parent.right
                                anchors.top: parent.top
                                anchors.margins: 8
                                spacing: 6

                                RowLayout {
                                    Layout.fillWidth: true
                                    spacing: 6

                                    Label {
                                        text: sectionBox.isExpanded ? "▾" : "▸"
                                        font.pixelSize: 12
                                        opacity: 0.75
                                    }

                                    Label {
                                        text: modelData.heading || ""
                                        font.bold: true
                                        font.pixelSize: 13
                                        Layout.fillWidth: true
                                    }

                                    Label {
                                        visible: (modelData.itemCount || 0) > 0
                                        text: "(" + modelData.itemCount + ")"
                                        font.pixelSize: 11
                                        opacity: 0.65
                                    }

                                    MouseArea {
                                        anchors.fill: parent
                                        cursorShape: Qt.PointingHandCursor
                                        onClicked: sectionBox.isExpanded = !sectionBox.isExpanded
                                    }
                                }

                                Label {
                                    visible: sectionBox.isExpanded
                                    text: modelData.markdown || ""
                                    textFormat: Text.MarkdownText
                                    wrapMode: Text.WordWrap
                                    Layout.fillWidth: true
                                    onLinkActivated: (link) => { if (backend) backend.openUrl(link) }
                                }
                            }
                        }
                    }

                    Label {
                        visible: {
                            var i = updateAvailableDialog.info
                            var hasIntro = !!(i && i.introMarkdown)
                            var hasSecs = !!(i && i.sections && i.sections.length > 0)
                            return !hasIntro && !hasSecs
                        }
                        text: "Update now to get the latest features and fixes."
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                        opacity: 0.7
                    }
                }
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4

                Button {
                    visible: !!(updateAvailableDialog.info && updateAvailableDialog.info.htmlUrl)
                    text: root.tr("ReleaseNotes_ViewOnGitHub", "View on GitHub")
                    flat: true
                    onClicked: {
                        if (backend && updateAvailableDialog.info.htmlUrl)
                            backend.openUrl(updateAvailableDialog.info.htmlUrl)
                    }
                }

                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("ReleaseNotes_Later", "Later")
                    onClicked: updateAvailableDialog.close()
                }

                Button {
                    text: root.tr("AppUpdate_UpdateNow", "Update Now")
                    highlighted: true
                    onClicked: {
                        if (backend) backend.applyFlatpakUpdate()
                        updateAvailableDialog.close()
                    }
                }
            }
        }
    }

    Dialog {
        id: restartDialog
        title: "Restart Required"
        modal: true
        standardButtons: Dialog.Ok
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 440)

        Label {
            text: "CloudRedirect has been updated. Please restart the application to use the new version."
            wrapMode: Text.WordWrap
            width: parent.width
        }
    }

    Dialog {
        id: autoUpdateDialog
        title: "Enable Automatic Updates"
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 440)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: "Would you like to receive automatic updates?"
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Label {
                text: "CloudRedirect can add its update repository so new versions are installed automatically via Flatpak. You can remove it later from Settings."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                opacity: 0.7
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4

                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("Android_NotNow", "Not Now")
                    onClicked: {
                        if (backend) backend.dismissAutoUpdatePrompt()
                        autoUpdateDialog.close()
                    }
                }

                Button {
                    text: "Enable Updates"
                    highlighted: true
                    onClicked: {
                        if (backend) backend.enableAutoUpdates()
                        autoUpdateDialog.close()
                    }
                }
            }
        }
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 0

        TabBar {
            id: tabBar
            Layout.fillWidth: true

            // Size each tab to its label so wider labels aren't truncated.
            TabButton { text: root.tr("Nav_Dashboard", "Dashboard");           width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_Apps", "Games");                    width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_Backups", "Backups");               width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_CloudProvider", "Cloud Provider");  width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_Settings", "Settings");             width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_Migration", "Migration");           width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
            TabButton { text: root.tr("Nav_CloudV4", "Cloud v4");              width: Math.max(implicitWidth, contentItem.implicitWidth + 24) }
        }

        StackLayout {
            Layout.fillWidth: true
            Layout.fillHeight: true
            currentIndex: tabBar.currentIndex

            DashboardPage {}
            AppsPage {}
            BackupsPage {}
            CloudProviderPage {}
            SetupPage {}
            MigrationPage {}
            V4CloudPage {
                onOpenAppsRequested: tabBar.currentIndex = 1
            }
        }
    }
}
