#pragma once
#include <QObject>
#include <QString>
#include <QStringList>
#include <QUrl>
#include <QVariantList>
#include <QVariantMap>
#include <QNetworkAccessManager>
#include <QSet>
#include <functional>

class QProcess;

class Backend : public QObject
{
    Q_OBJECT

    Q_PROPERTY(int managedAppCount READ managedAppCount NOTIFY appsChanged)
    Q_PROPERTY(int remoteOnlyAppCount READ remoteOnlyAppCount NOTIFY appsChanged)
    Q_PROPERTY(QString steamPath READ steamPath NOTIFY statusChanged)
    Q_PROPERTY(QString storagePath READ storagePath NOTIFY statusChanged)
    Q_PROPERTY(bool deployed READ isDeployed NOTIFY statusChanged)
    Q_PROPERTY(QString providerName READ providerName WRITE setProviderName NOTIFY settingsChanged)
    Q_PROPERTY(QString providerPath READ providerPath WRITE setProviderPath NOTIFY settingsChanged)
    Q_PROPERTY(QString syncFolderPath READ syncFolderPath WRITE setSyncFolderPath NOTIFY settingsChanged)
    Q_PROPERTY(bool providerAuthenticated READ providerAuthenticated NOTIFY settingsChanged)
    Q_PROPERTY(bool notificationsEnabled READ notificationsEnabled WRITE setNotificationsEnabled NOTIFY settingsChanged)
    Q_PROPERTY(bool statsSyncEnabled READ statsSyncEnabled WRITE setStatsSyncEnabled NOTIFY settingsChanged)
    Q_PROPERTY(bool syncAchievements READ syncAchievements WRITE setSyncAchievements NOTIFY settingsChanged)
    Q_PROPERTY(bool syncPlaytime READ syncPlaytime WRITE setSyncPlaytime NOTIFY settingsChanged)
    Q_PROPERTY(QString accountId READ accountId NOTIFY statusChanged)
    Q_PROPERTY(QString accountName READ accountName NOTIFY statusChanged)
    Q_PROPERTY(QString version READ version CONSTANT)
    Q_PROPERTY(QVariantMap pendingUpdateInfo READ pendingUpdateInfo NOTIFY flatpakUpdateAvailable)
    Q_PROPERTY(QString gdriveClientId READ gdriveClientId NOTIFY settingsChanged)
    Q_PROPERTY(QString gdriveClientSecret READ gdriveClientSecret NOTIFY settingsChanged)
    Q_PROPERTY(QVariantMap liveTelemetry READ liveTelemetry NOTIFY liveTelemetryChanged)

public:
    explicit Backend(QObject *parent = nullptr);

    int managedAppCount() const;
    int remoteOnlyAppCount() const;
    QString steamPath() const;
    QString storagePath() const;
    bool isDeployed() const;
    QString accountId() const;
    QString accountName() const;
    QString version() const;
    QVariantMap pendingUpdateInfo() const { return m_pendingUpdateInfo; }
    QString gdriveClientId() const { return m_gdriveClientId; }
    QString gdriveClientSecret() const { return m_gdriveClientSecret; }
    QVariantMap liveTelemetry() const { return m_liveTelemetry; }
    Q_INVOKABLE void pollLiveTelemetry();

    QString providerName() const;
    void setProviderName(const QString &name);
    QString providerPath() const;
    void setProviderPath(const QString &path);
    QString syncFolderPath() const;
    void setSyncFolderPath(const QString &path);
    bool providerAuthenticated() const;
    bool notificationsEnabled() const;
    void setNotificationsEnabled(bool enabled);
    bool statsSyncEnabled() const;
    void setStatsSyncEnabled(bool enabled);
    bool syncAchievements() const;
    void setSyncAchievements(bool enabled);
    bool syncPlaytime() const;
    void setSyncPlaytime(bool enabled);

    Q_INVOKABLE QVariantList getAppDetails();
    Q_INVOKABLE void deleteAppData(uint appId);
    Q_INVOKABLE void resolveAppNames();
    Q_INVOKABLE void refreshStatus();
    Q_INVOKABLE void saveConfig();
    Q_INVOKABLE QString defaultTokenPath(const QString &provider) const;
    Q_INVOKABLE void openLogFile();
    Q_INVOKABLE void openConfigFolder();
    Q_INVOKABLE QString formatSize(qint64 bytes) const;
    Q_INVOKABLE QVariantList scanOrphans();
    Q_INVOKABLE void fetchRemoteApps();
    Q_INVOKABLE QVariantList listBackups();
    Q_INVOKABLE QString restoreBackup(const QString &backupPath);
    Q_INVOKABLE void deleteBackup(const QString &backupPath);
    Q_INVOKABLE QString getAppName(uint appId) const;
    Q_INVOKABLE QString getAppHeaderUrl(uint appId) const;
    Q_INVOKABLE bool isProviderAuthenticated(const QString &provider) const;

    Q_INVOKABLE QString r2CredentialPath() const;
    Q_INVOKABLE QVariantMap getR2Credentials() const;
    Q_INVOKABLE bool saveR2Credentials(const QString &accountId,
                                       const QString &accessKeyId,
                                       const QString &secretAccessKey,
                                       const QString &bucket,
                                       const QString &keyPrefix,
                                       const QString &endpoint);

    Q_INVOKABLE QString s3CredentialPath() const;
    Q_INVOKABLE QVariantMap getS3Credentials() const;
    Q_INVOKABLE bool saveS3Credentials(const QString &accessKeyId,
                                       const QString &secretAccessKey,
                                       const QString &bucket,
                                       const QString &endpoint,
                                       const QString &region,
                                       const QString &keyPrefix,
                                       bool signPayload,
                                       bool allowInsecureHttp,
                                       bool allowInsecureTls,
                                       const QString &caCertPath);
    Q_INVOKABLE void checkAutoUpdatesPrompt();
    Q_INVOKABLE void enableAutoUpdates();
    Q_INVOKABLE void dismissAutoUpdatePrompt();
    Q_INVOKABLE void checkForFlatpakUpdate();
    Q_INVOKABLE void applyFlatpakUpdate();
    Q_INVOKABLE void openUrl(const QString &url);
    Q_INVOKABLE void verifyAndSaveGDriveOAuth(const QString &clientId,
                                              const QString &clientSecret,
                                              bool skipNetworkCheck = false);

    // The provider currently active in config.json (empty if none/local).
    Q_INVOKABLE QString activeProvider() const;
    // Human-readable label for a provider key ("gdrive" -> "Google Drive").
    Q_INVOKABLE QString providerLabel(const QString &provider) const;
    // Pre-flight check that <provider>'s credential file exists and is non-empty.
    Q_INVOKABLE QVariantMap checkProviderCredentials(const QString &provider) const;
    // Scans a provider's cloud storage via `cli scan-all`.
    Q_INVOKABLE void scanProvider(const QString &provider);
    // Verifies a provider can reach its bucket. Emits providerTestFinished.
    Q_INVOKABLE void testProviderConnection(const QString &provider);
    // Runs `cli migrate <src> <dst>`, streaming NDJSON progress.
    Q_INVOKABLE void startMigration(const QString &src, const QString &dst);
    // Cancels an in-flight scan or migration.
    Q_INVOKABLE void cancelMigration();
    // Executes a CloudRedirect v4 CLI command synchronously (prefer runV4CliAsync from QML).
    Q_INVOKABLE QString runV4Cli(const QString &command, const QStringList &args = QStringList());
    // Executes a CloudRedirect v4 CLI command asynchronously without blocking the UI thread.
    Q_INVOKABLE void runV4CliAsync(const QString &requestId, const QString &command,
                                   const QStringList &args = QStringList());
    Q_INVOKABLE QString loadV4Cache(const QString &provider) const;
    Q_INVOKABLE void saveV4Cache(const QString &provider, const QString &json);
    Q_INVOKABLE void invalidateV4Cache();
    Q_INVOKABLE QString localV4Root() const;
    Q_INVOKABLE QString deviceName() const;

signals:
    void statusChanged();
    void appsChanged();
    void settingsChanged();
    void appNamesResolved();
    void remoteAppsFetched();
    void autoUpdatesPromptReady(bool shouldOffer);
    void flatpakUpdateAvailable();
    void flatpakUpdateCompleted(bool success);
    void gdriveOAuthVerified(bool ok, bool changed, bool networkError, const QString &message);
    void v4CliFinished(const QString &requestId, bool ok, const QString &stdoutJson, const QString &error);

    void migrationScanStarted();
    void migrationScanFinished(const QVariantList &apps, const QString &error);
    // Pre-enumeration phase; numeric fields are -1 when unknown.
    void migrationStatus(const QString &message, int done, int total, int found);
    void migrationStarted(int total);
    void migrationProgress(int done, int total, const QString &file, qint64 totalBytes);
    // Terminal; result carries the migrated/skipped/failed tallies and status.
    void migrationFinished(const QVariantMap &result);

    void providerTestFinished(const QString &provider, bool ok, const QString &error);
    void liveTelemetryChanged();

private:
    QString resolveTokenPath(const QString &provider) const;
    QString cliExecutablePath() const;
    void cliLaunch(const QString &cliPath, const QStringList &cliArgs,
                   QString &program, QStringList &args) const;
    bool switchActiveProvider(const QString &provider);
    void handleMigrationLine(const QByteArray &line);
    void loadConfig();
    void refreshProviderAuthFlag();
    void detectSteamPath();
    void scanStorageForApps();
    QString getAccountId() const;
    QString readAccessToken() const;
    void mergeRemoteAppIds(const QSet<uint32_t> &remoteIds);
    void fetchGoogleDriveApps(const QString &token);
    void fetchGoogleDriveAppsPage(const QString &accountFolderId, const QString &token,
                                  const QString &pageToken, const QSet<uint32_t> &accum);
    void fetchOneDriveApps(const QString &token);
    void fetchOneDriveAppsPage(const QUrl &url, const QString &token, const QSet<uint32_t> &accum);
    void fetchCliRemoteApps(const QString &provider);
    void deleteCloudAppData(uint appId);
    void deleteGoogleDriveAppData(uint appId, const QString &token);
    void deleteOneDriveAppData(uint appId, const QString &token);
    void listAndDeleteOneDriveFiles(const QString &folderId, const QString &token, uint appId);
    void listAndDeleteOneDrivePage(const QUrl &url, const QString &token, uint appId);
    void deleteOneDriveItem(const QString &itemId, const QString &token, uint appId);
    void runFlatpakHostAsync(const QStringList &args, int timeoutMs,
                             std::function<void(int exitCode, const QByteArray &stdoutData, const QByteArray &stderrData)> onDone);

    QNetworkAccessManager *m_nam = nullptr;
    QString m_steamPath;
    QString m_storagePath;
    QString m_accountId;
    QString m_accountName;
    bool m_deployed = false;

    QString m_providerName = "local";
    QString m_providerPath;
    QString m_syncFolderPath;
    bool m_providerAuthenticated = false;
    bool m_notificationsEnabled = true;
    // Stats sync -- master switch for playtime sync (achievement schema is
    // handled by SLSsteam, not by CR).
    bool m_statsSyncEnabled = true;
    bool m_syncAchievements = false;
    bool m_syncPlaytime = false;

    struct AppInfo {
        uint32_t appId;
        QString name;
        QString headerUrl;
        QString saveRoot;  // e.g., %WinAppDataLocalLow%
        int fileCount = 0;
        qint64 totalSize = 0;
        bool isLocal = true;   // exists in local storage
        bool isRemote = false; // exists in cloud storage
    };
    QList<AppInfo> m_apps;
    QSet<uint32_t> m_remoteAppIds;  // app IDs found in cloud
    QMap<uint32_t, QString> m_nameCache;
    QMap<uint32_t, QString> m_headerCache;
    mutable QSet<uint32_t> m_inFlightImages;

    QProcess *m_scanProc = nullptr;       // in-flight `scan-all`
    QProcess *m_migrateProc = nullptr;    // in-flight `migrate`
    QProcess *m_testProc = nullptr;       // in-flight connection test
    QByteArray m_migrateBuf;              // partial NDJSON line buffer
    QString m_migrateSrc;
    QString m_migrateDst;
    bool m_migrateCancelled = false;
    // Accumulated result across the stream.
    int m_migMigrated = 0;
    int m_migSkipped = 0;
    int m_migFailed = 0;
    int m_migDone = 0;      // CLI's authoritative processed-file counter
    int m_migTotal = 0;
    qint64 m_migTotalBytes = 0;
    bool m_migCompleted = false;
    QString m_migError;
    QString m_migLastError;
    QVariantMap m_pendingUpdateInfo;
    QString m_gdriveClientId;
    QString m_gdriveClientSecret;
    QVariantMap m_liveTelemetry;
    bool m_telemetryPolling = false;
    bool m_hasPrevTelemetry = false;
    qint64 m_prevTelemetryMs = 0;
    quint64 m_prevBytesDown = 0;
    quint64 m_prevBytesUp = 0;
};
