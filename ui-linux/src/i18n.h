#pragma once

#include <QHash>
#include <QObject>
#include <QString>
#include <QVariantList>

class I18n : public QObject
{
    Q_OBJECT
    Q_PROPERTY(QString language READ language WRITE setLanguage NOTIFY languageChanged)
    Q_PROPERTY(QString configuredLanguage READ configuredLanguage WRITE setConfiguredLanguage NOTIFY languageChanged)
    Q_PROPERTY(int revision READ revision NOTIFY languageChanged)

public:
    explicit I18n(QObject *parent = nullptr);

    QString language() const { return m_language; }
    QString configuredLanguage() const { return m_configuredLanguage; }
    int revision() const { return m_revision; }

    Q_INVOKABLE void setLanguage(const QString &lang);
    Q_INVOKABLE void setConfiguredLanguage(const QString &lang);

    Q_INVOKABLE QString t(const QString &key, const QString &fallback = QString()) const;
    Q_INVOKABLE QString tf(const QString &key, const QVariantList &args, const QString &fallback = QString()) const;

signals:
    void languageChanged();

private:
    static QString settingsFilePath();
    static QString resolveLanguage(const QString &requested);
    static QString readConfiguredLanguage();
    static bool writeConfiguredLanguage(const QString &lang);
    static QHash<QString, QString> loadCatalog(const QString &lang);

    QString m_configuredLanguage;
    QString m_language;
    int m_revision = 0;
    QHash<QString, QString> m_fallback; // en.json
    QHash<QString, QString> m_strings;  // active language
};
