import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import QtQuick.Dialogs

Page {
    title: root.tr("CloudProvider_Title", "Cloud Provider")

    property var providers: [
        { value: "local", name: root.tr("CloudProvider_LocalOnly", "Local only (no cloud sync)"), desc: root.tr("CloudProvider_LocalStorageHint", "Saves are stored locally in your Steam folder. No cloud sync.") },
        { value: "folder", name: root.tr("CloudProvider_FolderMappedDrive", "Folder / Mapped Drive"), desc: root.tr("CloudProvider_SyncFolderHint", "Choose any folder - including a mapped network drive, USB drive, or NAS share.") },
        { value: "gdrive", name: root.tr("CloudProvider_GoogleDrive", "Google Drive"), desc: "Sync saves to your Google Drive account." },
        { value: "onedrive", name: root.tr("CloudProvider_OneDrive", "OneDrive"), desc: "Sync saves to your Microsoft OneDrive account." },
        { value: "r2", name: root.tr("CloudProvider_R2", "Cloudflare R2"), desc: "Sync saves to a Cloudflare R2 bucket (S3-compatible)." },
        { value: "s3", name: root.tr("CloudProvider_S3", "S3 Compatible"), desc: "Sync saves to any S3-compatible service (AWS S3, MinIO, Backblaze B2, Wasabi, self-hosted)." }
    ]

    Connections {
        target: i18n
        function onLanguageChanged() {
            if (comboReady) {
                providerCombo.currentIndex = currentProviderIndex()
            }
        }
    }

    property bool comboReady: false

    // True while a credential save + connection test is in flight (disables Save).
    property bool saving: false
    property bool gdriveVerifying: false
    property bool gdriveVerifyError: false
    property bool gdriveVerifyNetworkErr: false
    
    // Track auth state locally so bindings update when settingsChanged fires
    property bool gdriveAuth: backend ? backend.isProviderAuthenticated("gdrive") : false
    property bool onedriveAuth: backend ? backend.isProviderAuthenticated("onedrive") : false
    property bool r2Auth: backend ? backend.isProviderAuthenticated("r2") : false
    property bool s3Auth: backend ? backend.isProviderAuthenticated("s3") : false
    
    function refreshAuthState() {
        gdriveAuth = backend ? backend.isProviderAuthenticated("gdrive") : false
        onedriveAuth = backend ? backend.isProviderAuthenticated("onedrive") : false
        r2Auth = backend ? backend.isProviderAuthenticated("r2") : false
        s3Auth = backend ? backend.isProviderAuthenticated("s3") : false
    }

    // Pre-fill the R2 form from the saved credentials (non-secret fields only).
    function loadR2Form() {
        if (!backend) return
        var c = backend.getR2Credentials()
        r2AccountIdField.text = c.account_id || ""
        r2AccessKeyField.text = c.access_key_id || ""
        r2BucketField.text = c.bucket || ""
        r2KeyPrefixField.text = c.key_prefix || ""
        r2EndpointField.text = c.endpoint || ""
        // Leave the secret blank; show a hint that one is already stored.
        r2SecretField.text = ""
        r2HasSecret = c.has_secret === true
    }

    property bool r2HasSecret: false

    // Pre-fill the S3 form from the saved credentials (non-secret fields only).
    function loadS3Form() {
        if (!backend) return
        var c = backend.getS3Credentials()
        s3AccessKeyField.text = c.access_key_id || ""
        s3BucketField.text = c.bucket || ""
        s3EndpointField.text = c.endpoint || ""
        s3RegionField.text = c.region || ""
        s3KeyPrefixField.text = c.key_prefix || ""
        s3SignPayloadCheck.checked = c.sign_payload === true
        s3InsecureHttpCheck.checked = c.allow_insecure_http === true
        s3InsecureTlsCheck.checked = c.allow_insecure_tls === true
        s3CaCertField.text = c.ca_cert_path || ""
        // Leave the secret blank; show a hint that one is already stored.
        s3SecretField.text = ""
        s3HasSecret = c.has_secret === true
    }

    property bool s3HasSecret: false

    function currentProviderIndex() {
        var name = (backend && backend.providerName) ? backend.providerName : "local"
        for (var i = 0; i < providers.length; i++) {
            if (providers[i].value === name) return i
        }
        return 0
    }
    
    // Bounds-safe provider lookup
    function currentProvider() {
        var idx = providerCombo.currentIndex
        if (idx >= 0 && idx < providers.length) return providers[idx]
        return providers[0]  // fallback to local
    }

    FolderDialog {
        id: folderDialog
        title: root.tr("CloudProvider_SelectSyncFolder", "Select sync folder")
        onAccepted: {
            // Convert file:// URL to path
            var path = selectedFolder.toString()
            if (path.startsWith("file://")) {
                path = path.substring(7)
            }
            if (backend) backend.syncFolderPath = path
        }
    }

    Connections {
        target: oauth
        function onStatusMessage(msg) {
            statusText.text = msg
            authUrlBox.visible = false
        }
        function onAuthSucceeded(provider) {
            statusText.text = root.tr("OAuth_Authenticated", "Authenticated.")
            authUrlBox.visible = false
            backend.refreshStatus()
            refreshAuthState()
        }
        function onAuthFailed(provider, error) {
            statusText.text = root.trf("Android_ErrorPrefix", [error], "Error: " + error)
            authUrlBox.visible = false
        }
        function onBrowserFailed(url) {
            statusText.text = "Could not open browser. Copy the URL below and paste it in your browser:"
            authUrlField.text = url
            authUrlBox.visible = true
        }
    }
    
    Connections {
        target: backend
        function onSettingsChanged() {
            refreshAuthState()
            // Keep combo in sync with backend
            if (comboReady) {
                var expected = currentProviderIndex()
                if (providerCombo.currentIndex !== expected)
                    providerCombo.currentIndex = expected
            }
        }
        // Result of the on-save connection test for R2/S3.
        function onProviderTestFinished(provider, ok, error) {
            saving = false
            if (ok) {
                statusText.text = root.tr("CloudProvider_R2CredSaved", "Credentials saved successfully")
                backend.saveConfig()
                refreshAuthState()
                if (provider === "s3") loadS3Form()
                else if (provider === "r2") loadR2Form()
            } else {
                statusText.text = root.trf("Android_ErrorPrefix", [error], "Error: " + error)
            }
        }
        function onGdriveOAuthVerified(ok, changed, networkError, message) {
            gdriveVerifying = false
            gdriveVerifyError = !ok
            gdriveVerifyNetworkErr = networkError
            gdriveVerifyStatus.text = message
            if (ok) {
                gdriveOAuthDialog.close()
                refreshAuthState()
                if (backend && oauth) {
                    let tokenPath = backend.providerPath || backend.defaultTokenPath("gdrive")
                    oauth.startAuth("gdrive", tokenPath, backend.gdriveClientId, backend.gdriveClientSecret)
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
                text: root.tr("CloudProvider_Title", "Cloud Provider")
                font.pointSize: 16
                font.bold: true
                Layout.leftMargin: 20
            }

            Label {
                text: root.tr("CloudProvider_Description", "Configure your Steam Cloud provider. Google Drive, OneDrive, Cloudflare R2, generic S3 providers, or a Local Folder.")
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
                    width: parent.width
                    spacing: 8

                    Label {
                        text: root.tr("CloudProvider_Provider", "Provider")
                        font.bold: true
                    }

                    ComboBox {
                        id: providerCombo
                        Layout.fillWidth: true
                        model: providers.map(p => p.name)
                        Component.onCompleted: {
                            comboReady = true
                            currentIndex = currentProviderIndex()
                        }
                        onActivated: function(index) {
                            if (comboReady && index >= 0 && index < providers.length && backend) {
                                backend.providerName = providers[index].value
                            }
                        }
                    }

                    Label {
                        text: currentProvider().desc
                        opacity: 0.7
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }

            Frame {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                visible: currentProvider().value !== "local"

                ColumnLayout {
                    width: parent.width
                    spacing: 8

                    Label {
                        text: root.tr("CloudProvider_AuthenticationStatus", "Authentication Status")
                        font.bold: true
                    }
                    Label {
                        text: {
                            var provider = currentProvider()
                            if (provider.value === "folder") {
                                if (backend && backend.syncFolderPath)
                                    return root.trf("CloudProvider_FolderAccessible", [backend.syncFolderPath], "Folder accessible: " + backend.syncFolderPath)
                                return root.tr("CloudProvider_NoSyncFolder", "No sync folder specified")
                            }
                            if (provider.value === "gdrive" && gdriveAuth) return root.tr("CloudProvider_Authenticated", "Authenticated")
                            if (provider.value === "onedrive" && onedriveAuth) return root.tr("CloudProvider_Authenticated", "Authenticated")
                            if (provider.value === "r2") return r2Auth ? root.tr("CloudProvider_R2CredFound", "Credentials configured") : root.tr("CloudProvider_R2CredMissing", "Credentials not configured")
                            if (provider.value === "s3") return s3Auth ? root.tr("CloudProvider_S3CredFound", "Credentials configured") : root.tr("CloudProvider_S3CredMissing", "Credentials not configured")
                            return root.tr("CloudProvider_NoTokensLoaded", "No tokens loaded")
                        }
                        opacity: 0.7
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }
                }
            }

            Frame {
                visible: currentProvider().value === "folder"
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                ColumnLayout {
                    width: parent.width
                    spacing: 8

                    Label {
                        text: root.tr("CloudProvider_SyncFolderPath", "Sync Folder Path")
                        font.bold: true
                    }

                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 8

                        TextField {
                            id: folderPathField
                            Layout.fillWidth: true
                            placeholderText: "/path/to/sync/folder"
                            text: backend ? backend.syncFolderPath : ""
                            onEditingFinished: { if (backend) backend.syncFolderPath = text }
                        }

                        Button {
                            text: root.tr("CloudProvider_Browse", "Browse")
                            onClicked: folderDialog.open()
                        }
                    }

                    Label {
                        text: root.tr("CloudProvider_SyncFolderHint", "Choose any folder - including a mapped network drive, USB drive, or NAS share.")
                        opacity: 0.6
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                        font.pointSize: 9
                    }
                }
            }

            Frame {
                id: r2Frame
                visible: currentProvider().value === "r2"
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                // Populate the fields whenever this panel becomes visible.
                onVisibleChanged: if (visible) loadR2Form()

                ColumnLayout {
                    width: parent.width
                    spacing: 12

                    Label {
                        text: root.tr("CloudProvider_R2CredTitle", "R2 Credentials")
                        font.bold: true
                    }
                    Label {
                        text: root.tr("CloudProvider_R2CredDescription", "Enter your Cloudflare R2 API credentials. You can generate these in the Cloudflare dashboard under R2 > Manage R2 API Tokens.")
                        opacity: 0.6
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2AccountId", "Account ID"); opacity: 0.8 }
                        TextField {
                            id: r2AccountIdField
                            Layout.fillWidth: true
                            placeholderText: "e.g. 1a2b3c4d5e6f..."
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2AccessKeyId", "Access Key ID"); opacity: 0.8 }
                        TextField {
                            id: r2AccessKeyField
                            Layout.fillWidth: true
                            placeholderText: root.tr("CloudProvider_S3AccessKeyPlaceholder", "access key id")
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2SecretKey", "Secret Access Key"); opacity: 0.8 }
                        TextField {
                            id: r2SecretField
                            Layout.fillWidth: true
                            echoMode: TextInput.Password
                            placeholderText: r2HasSecret
                                ? "(unchanged - leave blank to keep existing)"
                                : "R2 secret access key"
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2Bucket", "Bucket"); opacity: 0.8 }
                        TextField {
                            id: r2BucketField
                            Layout.fillWidth: true
                            placeholderText: root.tr("CloudProvider_S3BucketPlaceholder", "bucket name")
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2KeyPrefix", "Key Prefix (optional)"); opacity: 0.8 }
                        TextField {
                            id: r2KeyPrefixField
                            Layout.fillWidth: true
                            placeholderText: "e.g. cloudredirect/"
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_R2Endpoint", "Endpoint (optional)"); opacity: 0.8 }
                        TextField {
                            id: r2EndpointField
                            Layout.fillWidth: true
                            placeholderText: root.tr("CloudProvider_R2EndpointPlaceholder", "leave blank for <account>.r2.cloudflarestorage.com")
                        }
                    }

                }
            }

            Frame {
                id: s3Frame
                visible: currentProvider().value === "s3"
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20

                // Populate the fields whenever this panel becomes visible.
                onVisibleChanged: if (visible) loadS3Form()

                ColumnLayout {
                    width: parent.width
                    spacing: 12

                    Label {
                        text: root.tr("CloudProvider_S3CredTitle", "S3 Compatible Credentials")
                        font.bold: true
                    }
                    Label {
                        text: root.tr("CloudProvider_S3CredDescription", "Add your S3 compatible provider")
                        opacity: 0.6
                        wrapMode: Text.WordWrap
                        Layout.fillWidth: true
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3Endpoint", "Endpoint"); opacity: 0.8 }
                        TextField {
                            id: s3EndpointField
                            Layout.fillWidth: true
                            placeholderText: "e.g. s3.us-east-1.amazonaws.com or minio.example.com:9000"
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3AccessKeyId", "Access Key ID"); opacity: 0.8 }
                        TextField {
                            id: s3AccessKeyField
                            Layout.fillWidth: true
                            placeholderText: root.tr("CloudProvider_S3AccessKeyPlaceholder", "access key id")
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3SecretKey", "Secret Access Key"); opacity: 0.8 }
                        TextField {
                            id: s3SecretField
                            Layout.fillWidth: true
                            echoMode: TextInput.Password
                            placeholderText: s3HasSecret
                                ? "(unchanged - leave blank to keep existing)"
                                : "secret access key"
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3Bucket", "Bucket"); opacity: 0.8 }
                        TextField {
                            id: s3BucketField
                            Layout.fillWidth: true
                            placeholderText: root.tr("CloudProvider_S3BucketPlaceholder", "bucket name")
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3Region", "Region"); opacity: 0.8 }
                        TextField {
                            id: s3RegionField
                            Layout.fillWidth: true
                            placeholderText: "e.g. us-east-1"
                        }
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3KeyPrefix", "Key Prefix (optional)"); opacity: 0.8 }
                        TextField {
                            id: s3KeyPrefixField
                            Layout.fillWidth: true
                            placeholderText: "e.g. cloudredirect/"
                        }
                    }

                    // ── Advanced: transport + signing options for self-hosted servers ──
                    Label {
                        text: root.tr("CloudProvider_R2Advanced", "Advanced")
                        font.bold: true
                        Layout.topMargin: 4
                    }

                    CheckBox {
                        id: s3SignPayloadCheck
                        text: root.tr("CloudProvider_S3SignPayload", "Sign request payloads (SHA-256 body hash)")
                    }
                    CheckBox {
                        id: s3InsecureHttpCheck
                        text: root.tr("CloudProvider_S3AllowInsecureHttp", "Allow plain HTTP endpoints (insecure)")
                    }
                    CheckBox {
                        id: s3InsecureTlsCheck
                        text: root.tr("CloudProvider_S3AllowInsecureTls", "Skip TLS certificate verification (insecure)")
                    }

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 4
                        Label { text: root.tr("CloudProvider_S3CaCertPath", "CA Certificate Path (optional)"); opacity: 0.8 }
                        TextField {
                            id: s3CaCertField
                            Layout.fillWidth: true
                            placeholderText: "e.g. /path/to/ca.pem for a self-signed server"
                        }
                    }

                }
            }

            Frame {
                visible: currentProvider().value === "gdrive"
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                padding: 12

                RowLayout {
                    anchors.fill: parent
                    spacing: 12

                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 3

                        RowLayout {
                            spacing: 8
                            Label {
                                property bool hasCustom: !!(backend && backend.gdriveClientId && backend.gdriveClientSecret)
                                text: hasCustom ? root.tr("CloudProvider_GDriveCustomTitle", "Personal OAuth Key") : root.tr("CloudProvider_DefaultSharedKey", "Default Shared Key (clasp)")
                                font.bold: true
                            }
                            Label {
                                property bool hasCustom: !!(backend && backend.gdriveClientId && backend.gdriveClientSecret)
                                text: !hasCustom ? "Rate-Limited" : (gdriveAuth ? "Active" : "Sign In Required")
                                font.pixelSize: 11
                                font.bold: true
                                color: (hasCustom && gdriveAuth) ? "#8CD15E" : "#f59e0b"
                            }
                        }

                        Label {
                            property bool hasCustom: !!(backend && backend.gdriveClientId && backend.gdriveClientSecret)
                            text: {
                                if (hasCustom) {
                                    var cid = backend.gdriveClientId
                                    var suffix = ".apps.googleusercontent.com"
                                    if (cid.endsWith(suffix) && cid.length > suffix.length + 16)
                                        return "Client ID: " + cid.slice(0, 14) + "…" + suffix
                                    return "Client ID: " + cid
                                }
                                return "A free personal Google OAuth key is recommended to avoid HTTP 403 rate limits."
                            }
                            wrapMode: Text.WordWrap
                            opacity: 0.75
                            font.pixelSize: 12
                            Layout.fillWidth: true
                        }
                    }

                    Button {
                        property bool hasCustom: !!(backend && backend.gdriveClientId && backend.gdriveClientSecret)
                        text: root.tr("CloudProvider_Configure", "Configure...")
                        onClicked: {
                            gdriveClientIdField.text = backend ? backend.gdriveClientId : ""
                            gdriveClientSecretField.text = backend ? backend.gdriveClientSecret : ""
                            gdriveVerifyStatus.text = ""
                            gdriveVerifyError = false
                            gdriveVerifyNetworkErr = false
                            gdriveVerifying = false
                            gdriveOAuthDialog.open()
                        }
                    }
                }
            }

            Button {
                visible: currentProvider().value === "gdrive"
                Layout.leftMargin: 20
                text: gdriveAuth ? root.tr("CloudProvider_SwitchAccount", "Switch Account") : root.tr("Android_SignInGoogle", "Sign in with Google")
                highlighted: !gdriveAuth
                onClicked: {
                    if (backend && oauth) {
                        let tokenPath = backend.providerPath || backend.defaultTokenPath("gdrive")
                        oauth.startAuth("gdrive", tokenPath, backend.gdriveClientId, backend.gdriveClientSecret)
                    }
                }
            }

            Button {
                visible: currentProvider().value === "onedrive"
                Layout.leftMargin: 20
                text: onedriveAuth ? root.tr("CloudProvider_SignIn", "Sign In") : root.tr("Android_SignInOneDrive", "Sign in with OneDrive")
                highlighted: !onedriveAuth
                onClicked: {
                    if (backend && oauth) {
                        let tokenPath = backend.providerPath || backend.defaultTokenPath("onedrive")
                        oauth.startAuth("onedrive", tokenPath)
                    }
                }
            }

            Label {
                id: statusText
                text: ""
                visible: text !== ""
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                opacity: 0.7
            }

            RowLayout {
                id: authUrlBox
                visible: false
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                spacing: 8

                TextField {
                    id: authUrlField
                    readOnly: true
                    selectByMouse: true
                    Layout.fillWidth: true
                    font.pointSize: 8
                }

                Button {
                    text: "Copy"
                    onClicked: {
                        authUrlField.selectAll()
                        authUrlField.copy()
                        authUrlField.deselect()
                    }
                }
            }

            Item { Layout.fillHeight: true }

            RowLayout {
                Layout.fillWidth: true
                Layout.leftMargin: 20
                Layout.rightMargin: 20
                Layout.bottomMargin: 12

                Label {
                    text: "Changes take effect on next Steam launch."
                    opacity: 0.6
                }

                Item { Layout.fillWidth: true }

                Button {
                    text: saving ? "Testing connection..." : root.tr("Android_Save", "Save")
                    highlighted: true
                    enabled: !saving
                    onClicked: {
                        if (!backend) return
                        var p = currentProvider().value

                        if (p === "s3") {
                            var okS3 = backend.saveS3Credentials(
                                s3AccessKeyField.text,
                                s3SecretField.text,
                                s3BucketField.text,
                                s3EndpointField.text,
                                s3RegionField.text,
                                s3KeyPrefixField.text,
                                s3SignPayloadCheck.checked,
                                s3InsecureHttpCheck.checked,
                                s3InsecureTlsCheck.checked,
                                s3CaCertField.text)
                            if (!okS3) {
                                statusText.text = root.tr("CloudProvider_S3FieldsRequired", "Access Key ID, Secret Access Key, Bucket, Endpoint and Region are required")
                                return
                            }
                            // Verify the endpoint actually works before committing.
                            statusText.text = "Testing connection..."
                            saving = true
                            backend.testProviderConnection("s3")
                            return
                        }

                        if (p === "r2") {
                            var okR2 = backend.saveR2Credentials(
                                r2AccountIdField.text,
                                r2AccessKeyField.text,
                                r2SecretField.text,
                                r2BucketField.text,
                                r2KeyPrefixField.text,
                                r2EndpointField.text)
                            if (!okR2) {
                                statusText.text = root.tr("CloudProvider_R2FieldsRequired", "All fields are required")
                                return
                            }
                            statusText.text = "Testing connection..."
                            saving = true
                            backend.testProviderConnection("r2")
                            return
                        }

                        // Non-credential providers just persist config.
                        backend.saveConfig()
                        statusText.text = root.tr("CloudProvider_R2CredSaved", "Credentials saved successfully")
                    }
                }
            }
        }
    }

    Dialog {
        id: gdriveOAuthDialog
        title: root.tr("CloudProvider_GDriveCustomTitle", "Google Drive — Personal OAuth Key (Recommended)")
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 60, 540)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: root.tr("CloudProvider_GDriveCustomWarning", "Warning: using the default shared key (clasp) is not advised, especially for v3 → v4 migrations or heavy transfers, as it is subject to Google HTTP 403 rate limits.")
                color: "#f59e0b"
                wrapMode: Text.WordWrap
                font.pixelSize: 12
                Layout.fillWidth: true
            }

            Label {
                text: root.tr("CloudProvider_GDriveCustomTutorial", "How to create a free personal Client ID (removes 403 limits):\n1. Open Google Cloud Console → Create project (e.g. CloudRedirect)\n2. APIs & Services → Library → enable Google Drive API\n3. OAuth consent screen → External → add your email under Test users\n4. Credentials → Create credentials → OAuth client ID → Desktop app\n5. Paste Client ID and Client Secret below and click Sign In")
                wrapMode: Text.WordWrap
                opacity: 0.8
                font.pixelSize: 11
                Layout.fillWidth: true
            }

            Button {
                text: root.tr("CloudProvider_GDriveOpenConsole", "Open Google Cloud Console")
                onClicked: Qt.openUrlExternally("https://console.cloud.google.com/apis/credentials")
            }

            TextField {
                id: gdriveClientIdField
                Layout.fillWidth: true
                enabled: !gdriveVerifying
                placeholderText: "xxxxxxxxxxxx-xxxxxxxxxxxxxxxx.apps.googleusercontent.com"
                onTextEdited: { gdriveVerifyStatus.text = ""; gdriveVerifyError = false; gdriveVerifyNetworkErr = false }
            }

            TextField {
                id: gdriveClientSecretField
                Layout.fillWidth: true
                enabled: !gdriveVerifying
                echoMode: TextInput.Password
                placeholderText: "GOCSPX-..."
                onTextEdited: { gdriveVerifyStatus.text = ""; gdriveVerifyError = false; gdriveVerifyNetworkErr = false }
            }

            Label {
                text: root.tr("GDriveOAuth_ReauthNotice", "Changing your OAuth key requires signing in to Google Drive again so your token matches the new key.")
                font.pixelSize: 11
                opacity: 0.7
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            Label {
                id: gdriveVerifyStatus
                visible: text !== ""
                wrapMode: Text.WordWrap
                font.pixelSize: 12
                color: gdriveVerifyError ? "#ff6b6b" : "#8CD15E"
                Layout.fillWidth: true
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4

                Button {
                    visible: !!(backend && backend.gdriveClientId)
                    enabled: !gdriveVerifying
                    text: root.tr("GDriveOAuth_UseDefaultKey", "Use Default Key")
                    onClicked: {
                        if (backend) backend.verifyAndSaveGDriveOAuth("", "", true)
                    }
                }

                Item { Layout.fillWidth: true }

                Button {
                    visible: gdriveVerifyNetworkErr
                    enabled: !gdriveVerifying
                    text: "Save Anyway"
                    onClicked: {
                        if (backend) backend.verifyAndSaveGDriveOAuth(gdriveClientIdField.text, gdriveClientSecretField.text, true)
                    }
                }

                Button {
                    text: root.tr("CloudProvider_Cancel", "Cancel")
                    onClicked: gdriveOAuthDialog.close()
                }

                Button {
                    text: gdriveVerifying ? "Verifying..." : "Verify & Sign In"
                    highlighted: true
                    enabled: !gdriveVerifying
                    onClicked: {
                        if (!backend) return
                        gdriveVerifying = true
                        gdriveVerifyError = false
                        gdriveVerifyNetworkErr = false
                        gdriveVerifyStatus.text = "Verifying credentials with Google..."
                        backend.verifyAndSaveGDriveOAuth(gdriveClientIdField.text, gdriveClientSecretField.text, false)
                    }
                }
            }
        }
    }

    Dialog {
        id: reloginPromptDialog
        title: root.tr("CloudProvider_SignIn", "Sign In")
        modal: true
        standardButtons: Dialog.NoButton
        anchors.centerIn: parent
        width: Math.min(parent.width - 80, 440)

        ColumnLayout {
            anchors.fill: parent
            spacing: 10

            Label {
                text: root.tr("GDriveOAuth_ReauthNotice", "Changing your OAuth key requires signing in to Google Drive again so your token matches the new key.")
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }

            RowLayout {
                Layout.fillWidth: true
                Layout.topMargin: 4
                Item { Layout.fillWidth: true }

                Button {
                    text: root.tr("ReleaseNotes_Later", "Later")
                    onClicked: {
                        statusText.text = root.tr("CloudProvider_GDriveOAuthSaved", "Google Drive OAuth keys saved. Click Sign In to authenticate with your Client ID.")
                        reloginPromptDialog.close()
                    }
                }

                Button {
                    text: root.tr("CloudProvider_SignIn", "Sign In")
                    highlighted: true
                    onClicked: {
                        reloginPromptDialog.close()
                        if (backend && oauth) {
                            let tokenPath = backend.providerPath || backend.defaultTokenPath("gdrive")
                            oauth.startAuth("gdrive", tokenPath, backend.gdriveClientId, backend.gdriveClientSecret)
                        }
                    }
                }
            }
        }
    }
}
