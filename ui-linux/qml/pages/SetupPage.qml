import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    title: root.tr("Settings_Title", "Settings")

    property var languageOptions: [
        { code: "system", label: root.tr("Settings_SystemDefault", "System Default") },
        { code: "en",     label: root.tr("Settings_LanguageEnglish", "English") },
        { code: "es",     label: root.tr("Settings_LanguageSpanish", "Español") },
        { code: "it",     label: root.tr("Settings_LanguageItalian", "Italiano") },
        { code: "pt-BR",  label: root.tr("Settings_LanguagePortuguese", "Português (Brasil)") },
        { code: "zh-CN",  label: root.tr("Settings_LanguageSimplifiedChinese", "简体中文") }
    ]

    function currentLanguageIndex() {
        var cfg = i18n ? i18n.configuredLanguage : "system"
        for (var i = 0; i < languageOptions.length; i++) {
            if (languageOptions[i].code.toLowerCase() === cfg.toLowerCase())
                return i
        }
        return 0
    }

    Connections {
        target: i18n
        function onLanguageChanged() {
            languageCombo.currentIndex = currentLanguageIndex()
        }
    }

    Dialog {
        id: purgeDialog
        title: "Remove All Data"
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 480)

        property int countdown: 5
        property bool canPurge: false

        Timer {
            id: purgeCountdownTimer
            interval: 1000
            repeat: true
            onTriggered: {
                purgeDialog.countdown--
                if (purgeDialog.countdown <= 0) {
                    purgeCountdownTimer.stop()
                    purgeDialog.canPurge = true
                }
            }
        }

        onOpened: {
            countdown = 5
            canPurge = false
            purgeCountdownTimer.start()
        }

        onClosed: {
            purgeCountdownTimer.stop()
        }

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: "This will permanently remove:"
                font.bold: true
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            ColumnLayout {
                spacing: 2
                Layout.leftMargin: 12

                Label { text: "• CloudRedirect from Steam (LD_AUDIT hook)"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                Label { text: "• cloud_redirect.so and CLI binary"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                Label { text: "• All configuration and settings"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                Label { text: "• OAuth tokens (Google Drive / OneDrive)"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                Label { text: "• All cached saves and cloud data"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
                Label { text: "• Logs and backups"; opacity: 0.8; wrapMode: Text.WordWrap; Layout.fillWidth: true }
            }

            Label {
                text: "This cannot be undone. You will need to re-authenticate and re-deploy to use CloudRedirect again."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                opacity: 0.7
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4

                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("CloudProvider_Cancel", "Cancel")
                    onClicked: purgeDialog.close()
                }

                Button {
                    text: purgeDialog.canPurge ? "Remove All Data" : "Remove (" + purgeDialog.countdown + ")"
                    enabled: purgeDialog.canPurge
                    onClicked: {
                        if (deployer) deployer.purgeAll()
                        purgeDialog.close()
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
                text: root.tr("Settings_Title", "Settings")
                font.pointSize: 16
                font.bold: true
                Layout.leftMargin: 20
            }

            Label {
                text: "v" + (backend ? backend.version : "")
                Layout.leftMargin: 20
                opacity: 0.7
            }

            Label {
                text: "Deploy or remove CloudRedirect."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
            }

            // Language selection
            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    width: parent.width
                    spacing: 8

                    Label {
                        text: root.tr("Settings_Language", "Language")
                        font.bold: true
                    }

                    ComboBox {
                        id: languageCombo
                        Layout.fillWidth: true
                        model: languageOptions.map(function(opt) { return opt.label })
                        Component.onCompleted: currentIndex = currentLanguageIndex()
                        onActivated: function(index) {
                            if (i18n && index >= 0 && index < languageOptions.length) {
                                i18n.setConfiguredLanguage(languageOptions[index].code)
                            }
                        }
                    }
                }
            }

            // SLSsteam status
            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    width: parent.width
                    spacing: 4

                    Label {
                        text: "SLSsteam"
                        font.bold: true
                    }
                    Label {
                        text: deployer && deployer.slssteamInstalled
                            ? root.tr("Dashboard_DllInstalled", "Installed")
                            : root.tr("Dashboard_NotFound", "Not found")
                        opacity: 0.7
                    }
                    Label {
                        visible: deployer && deployer.slssteamInstalled && deployer.slsCloudBlocked
                        text: "Cloud Saving is disabled in your SLSsteam config!"
                        color: "#e74c3c"
                    }
                    Label {
                        visible: deployer && deployer.slssteamInstalled && deployer.slsCloudBlocked
                        text: "Set DisableCloud: no in ~/.config/SLSsteam/config.yaml"
                        font.family: "monospace"
                        opacity: 0.6
                    }
                }
            }

            // CloudRedirect status
            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    width: parent.width
                    spacing: 4

                    Label {
                        text: root.tr("Settings_CloudRedirect", "CloudRedirect")
                        font.bold: true
                    }
                    Label {
                        text: {
                            if (!deployer) return root.tr("Cleanup_Unknown", "Unknown")
                            if (!deployer.alreadyDeployed) return root.tr("Dashboard_DllNotInstalled", "Not installed")
                            if (deployer.updateAvailable) return root.tr("Dashboard_UpdateAvailable", "Update Available")
                            return root.tr("Settings_UpToDate", "Up to Date")
                        }
                        opacity: 0.7
                    }
                    Label {
                        visible: deployer && deployer.updateAvailable && deployer.deployedVersion && deployer.bundledVersion
                        text: deployer ? (deployer.deployedVersion + " → " + deployer.bundledVersion) : ""
                        font.family: "monospace"
                        opacity: 0.6
                    }
                }
            }

            // Status message
            Label {
                text: deployer ? deployer.statusMessage : ""
                visible: deployer && deployer.statusMessage !== ""
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
            }

            // Action buttons
            RowLayout {
                Layout.leftMargin: 20
                spacing: 8

                Button {
                    text: (deployer && deployer.alreadyDeployed)
                        ? root.tr("Settings_ReinstallDll", "Reinstall")
                        : root.tr("Setup_Deploy", "Deploy")
                    enabled: deployer && deployer.slssteamInstalled
                    highlighted: deployer && deployer.slssteamInstalled && !deployer.alreadyDeployed
                    onClicked: {
                        if (!deployer) return
                        if (deployer.alreadyDeployed) deployer.update()
                        else deployer.deploy()
                    }
                }

                Button {
                    text: root.tr("Dashboard_UpdateNow", "Update Now")
                    visible: deployer && deployer.updateAvailable
                    highlighted: true
                    onClicked: { if (deployer) deployer.update() }
                }

                Button {
                    text: root.tr("Pin_Remove", "Remove")
                    enabled: deployer && deployer.alreadyDeployed
                    onClicked: { if (deployer) deployer.undeploy() }
                }

                Button {
                    text: "Remove All Data"
                    onClicked: purgeDialog.open()
                }

                Button {
                    text: root.tr("Apps_Refresh", "Refresh")
                    onClicked: { if (deployer) deployer.checkPrerequisites() }
                }
            }

            Item { Layout.fillHeight: true }
        }
    }
}
