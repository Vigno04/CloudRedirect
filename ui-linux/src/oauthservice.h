#pragma once
#include <QObject>
#include <QPointer>
#include <QString>
#include <QTcpServer>

class QNetworkReply;

// OAuth2 auth code flow with PKCE.

class OAuthService : public QObject
{
    Q_OBJECT

public:
    explicit OAuthService(QObject *parent = nullptr);
    ~OAuthService();

    Q_INVOKABLE void startAuth(const QString &provider, const QString &tokenPath,
                               const QString &customClientId = QString(),
                               const QString &customClientSecret = QString());
    Q_INVOKABLE void cancel();

signals:
    void authSucceeded(const QString &provider);
    void authFailed(const QString &provider, const QString &error);
    void statusMessage(const QString &msg);
    void browserFailed(const QString &url);

private slots:
    void onNewConnection();

private:
    QString generateRandomString(int length);
    QString computeCodeChallenge(const QString &verifier);
    void exchangeCodeForTokens(const QString &code, int sessionId, int retryCount = 0);

    QTcpServer *m_server = nullptr;
    QPointer<QNetworkReply> m_activeReply;
    int m_authSessionId = 0;
    QString m_provider;
    QString m_tokenPath;
    QString m_state;
    QString m_codeVerifier;
    QString m_redirectUri;
    QString m_customClientId;
    QString m_customClientSecret;
    int m_port = 0;
};
