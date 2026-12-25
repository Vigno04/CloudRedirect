import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

Item {
    id: activityPage
    property bool paused: false

    function fmtBytes(b) {
        if (!b || b < 1024) return Math.round(b || 0) + " B"
        if (b < 1024 * 1024) return (b / 1024).toFixed(1) + " KB"
        if (b < 1024 * 1024 * 1024) return (b / (1024 * 1024)).toFixed(2) + " MB"
        return (b / (1024 * 1024 * 1024)).toFixed(2) + " GB"
    }

    property var displayedTelemetry: ({})
    property var t: displayedTelemetry
    property bool connected: !!(t && t.connected)

    function syncFromBackend() {
        if (backend) displayedTelemetry = backend.liveTelemetry
    }

    Component.onCompleted: syncFromBackend()

    onPausedChanged: {
        if (!paused) syncFromBackend()
    }

    Connections {
        target: backend
        function onLiveTelemetryChanged() {
            if (!activityPage.paused) {
                activityPage.displayedTelemetry = backend.liveTelemetry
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

            // Header
            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                spacing: 10

                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: 2

                    RowLayout {
                        spacing: 10
                        Label {
                            text: "Live Activity"
                            font.pointSize: 16
                            font.bold: true
                        }
                        Rectangle {
                            radius: 4
                            implicitHeight: badgeLbl.implicitHeight + 6
                            implicitWidth: badgeLbl.implicitWidth + 14
                            color: connected ? "#332F7A2F" : "#22888888"
                            border.width: 1
                            border.color: connected ? "#AA6A9F42" : "#66888888"

                            Label {
                                id: badgeLbl
                                anchors.centerIn: parent
                                text: connected ? ("Live • PID " + (t.pid || 0)) : "Steam / SO Not Running"
                                font.pixelSize: 11
                                font.bold: true
                                color: connected ? "#9ADC6B" : "#AAAAAA"
                            }
                        }
                    }

                    Label {
                        text: "Real-time throughput, concurrency, cache hits, and debug telemetry from cloud_redirect.so."
                        opacity: 0.72
                        font.pixelSize: 12
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }

                Button {
                    text: activityPage.paused ? "Resume" : "Pause"
                    onClicked: activityPage.paused = !activityPage.paused
                }

                Button {
                    text: root.tr("Dashboard_OpenLogFile", "Open Log")
                    onClicked: if (backend) backend.openLogFile()
                }
            }

            // KPI Grid
            GridLayout {
                columns: 4
                columnSpacing: 10
                rowSpacing: 10
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                Frame {
                    Layout.fillWidth: true
                    padding: 12
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: "Download Speed"; font.pixelSize: 11; opacity: 0.7 }
                        Label { text: fmtBytes(t.down_bps) + "/s"; font.pointSize: 14; font.bold: true; color: "#4CC2FF" }
                        Label { text: "Total: " + fmtBytes(t.bytes_downloaded); font.pixelSize: 11; opacity: 0.65 }
                    }
                }

                Frame {
                    Layout.fillWidth: true
                    padding: 12
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: "Upload Speed"; font.pixelSize: 11; opacity: 0.7 }
                        Label { text: fmtBytes(t.up_bps) + "/s"; font.pointSize: 14; font.bold: true; color: "#6ACC5B" }
                        Label { text: "Total: " + fmtBytes(t.bytes_uploaded); font.pixelSize: 11; opacity: 0.65 }
                    }
                }

                Frame {
                    Layout.fillWidth: true
                    padding: 12
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: "Concurrency"; font.pixelSize: 11; opacity: 0.7 }
                        Label { text: (t.active_requests || 0) + " active"; font.pointSize: 14; font.bold: true }
                        Label { text: (t.active_downloads || 0) + " DL • " + (t.active_uploads || 0) + " UL"; font.pixelSize: 11; opacity: 0.65 }
                    }
                }

                Frame {
                    Layout.fillWidth: true
                    padding: 12
                    ColumnLayout {
                        anchors.fill: parent
                        spacing: 2
                        Label { text: "Cache & Rate Limits"; font.pixelSize: 11; opacity: 0.7 }
                        Label { text: (t.cache_hits || 0) + " hits"; font.pointSize: 14; font.bold: true }
                        Label {
                            text: (t.cloud_fetches || 0) + " cloud • " + (t.rate_limit_hits || 0) + " 403s"
                            font.pixelSize: 11
                            color: (t.rate_limit_hits || 0) > 0 ? "#F59E0B" : palette.text
                            opacity: (t.rate_limit_hits || 0) > 0 ? 1.0 : 0.65
                        }
                    }
                }
            }

            // Active Operations
            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                padding: 14

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 8

                    RowLayout {
                        Layout.fillWidth: true
                        Label { text: "Active Operations"; font.bold: true; font.pointSize: 11; Layout.fillWidth: true }
                        Label {
                            text: connected ? ("Provider: " + (t.provider || "—") + " • 127.0.0.1:" + (t.port || 0)) : "Provider: —"
                            font.pixelSize: 11
                            opacity: 0.7
                        }
                    }

                    Label {
                        visible: !connected || !t.active_ops || t.active_ops.length === 0
                        text: connected ? "Idle — no cloud transfers in progress." : "Waiting for Steam with cloud_redirect.so loaded..."
                        opacity: 0.65
                        font.pixelSize: 12
                    }

                    Repeater {
                        model: (connected && t.active_ops) ? t.active_ops : []
                        delegate: Rectangle {
                            Layout.fillWidth: true
                            implicitHeight: opRow.implicitHeight + 12
                            radius: 6
                            color: "#1A808080"

                            RowLayout {
                                id: opRow
                                anchors.fill: parent
                                anchors.margins: 6
                                spacing: 8
                                Label { text: (modelData.op || "").toUpperCase(); font.bold: true; font.pixelSize: 11; color: "#64B5F6" }
                                Label { text: "App " + (modelData.app_id || 0); font.bold: true; font.pixelSize: 12 }
                                Label { text: modelData.target || ""; elide: Text.ElideMiddle; Layout.fillWidth: true; font.pixelSize: 12; opacity: 0.85 }
                                Label { text: ((modelData.elapsed_ms || 0) / 1000).toFixed(1) + "s"; font.pixelSize: 11; opacity: 0.65 }
                            }
                        }
                    }
                }
            }

            // Recent Debug Events
            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                padding: 14

                ColumnLayout {
                    anchors.fill: parent
                    spacing: 8

                    Label { text: "Recent Events (Debug)"; font.bold: true; font.pointSize: 11 }

                    ScrollView {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 200
                        clip: true

                        TextArea {
                            readOnly: true
                            wrapMode: TextEdit.Wrap
                            font.family: "monospace"
                            font.pixelSize: 11
                            text: {
                                if (!connected || !t.events || t.events.length === 0)
                                    return "No telemetry events recorded yet this session."
                                var lines = []
                                for (var i = t.events.length - 1; i >= 0; i--) {
                                    var ev = t.events[i]
                                    lines.push("[" + ev.time + "] [" + (ev.level || "info").toUpperCase() + "] " + ev.message)
                                }
                                return lines.join("\n")
                            }
                        }
                    }
                }
            }

            Item { height: 12 }
        }
    }
}
