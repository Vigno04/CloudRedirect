import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Page {
    title: root.tr("Dashboard_Title", "Dashboard")
    
    // Track auth state locally so bindings update
    property bool providerAuth: backend ? backend.providerAuthenticated : false

    function formatProviderName(name) {
        if (backend) return backend.providerLabel(name)
        return name
    }
    
    function refreshState() {
        providerAuth = backend ? backend.providerAuthenticated : false
    }

    Component.onCompleted: {
        console.log("DashboardPage.onCompleted - calling fetchRemoteApps")
        // Fetch remote apps when dashboard loads
        if (backend) backend.fetchRemoteApps()
    }
    
    Connections {
        target: backend
        function onSettingsChanged() {
            refreshState()
        }
        function onStatusChanged() {
            refreshState()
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
                text: root.tr("Dashboard_Title", "Dashboard")
                font.pointSize: 16
                font.bold: true
                Layout.leftMargin: 20
            }

            Label {
                text: "CloudRedirect v" + (backend ? backend.version : "")
                Layout.leftMargin: 20
                opacity: 0.7
            }

            Label {
                text: "Welcome!"
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 4

                    Label {
                        text: root.tr("Dashboard_CloudProvider", "Cloud Provider")
                        font.bold: true
                    }
                    Label {
                        text: {
                            if (!backend || !backend.providerName || backend.providerName === "local")
                                return root.tr("Dashboard_NotConfigured", "Not configured")
                            if (providerAuth)
                                return root.trf("Dashboard_Authenticated", [formatProviderName(backend.providerName)], formatProviderName(backend.providerName) + " - Authenticated")
                            return root.trf("Dashboard_AuthStatus", [formatProviderName(backend.providerName), root.tr("Android_StatusDisconnected", "Not connected")], formatProviderName(backend.providerName) + " - Not authenticated")
                        }
                        opacity: 0.7
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 4

                    Label {
                        text: root.tr("Dashboard_AppsSyncing", "Apps Syncing")
                        font.bold: true
                    }
                    Label {
                        text: {
                            var local = backend ? backend.managedAppCount : 0
                            var remoteOnly = backend ? backend.remoteOnlyAppCount : 0
                            if (remoteOnly > 0)
                                return local + " local, " + remoteOnly + " remote only"
                            return root.trf("Dashboard_AppCountFormat", [local], local + " app(s) with cloud data")
                        }
                        opacity: 0.7
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 4

                    Label {
                        text: root.tr("MainWindow_Title", "CloudRedirect")
                        font.bold: true
                    }
                    Label {
                        text: (backend && backend.deployed)
                            ? root.tr("Dashboard_DllInstalled", "Installed")
                            : root.tr("Dashboard_DllNotInstalled", "Not installed")
                        opacity: 0.7
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                RowLayout {
                    anchors.fill: parent
                    spacing: 8

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 2

                        Label {
                            text: "Launch Notifications"
                            font.bold: true
                        }
                        Label {
                            text: "Show a desktop notification when CloudRedirect loads"
                            opacity: 0.7
                            wrapMode: Text.WordWrap
                            Layout.fillWidth: true
                        }
                    }

                    Switch {
                        checked: backend ? backend.notificationsEnabled : true
                        onToggled: { if (backend) backend.notificationsEnabled = checked }
                    }
                }
            }

            RowLayout {
                Layout.leftMargin: 20
                spacing: 8

                Button {
                    text: root.tr("Dashboard_OpenLogFile", "Open Log File")
                    onClicked: { if (backend) backend.openLogFile() }
                }

                Button {
                    text: "Open Config Folder"
                    onClicked: { if (backend) backend.openConfigFolder() }
                }
            }

            Item { Layout.fillHeight: true }
        }
    }
}
