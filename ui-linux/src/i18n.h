#pragma once

#include <QHash>
#include <QObject>
#include <QString>
#include <QVariantList>

class I18n : public QObject
{
    Q_OBJECT
    Q_PROPERTY(QString language READ language WRITE setLanguage NOTIFY languageChanged)
    Q_PROPERTY(int revision READ revision NOTIFY languageChanged)

public:
    explicit I18n(QObject *parent = nullptr);

    QString language() const { return m_language; }
    int revision() const { return m_revision; }

    void setLanguage(const QString &lang);

    Q_INVOKABLE QString t(const QString &key, const QString &fallback = QString()) const;
    Q_INVOKABLE QString tf(const QString &key, const QVariantList &args, const QString &fallback = QString()) const;

signals:
    void languageChanged();

private:
    static QString resolveLanguage(const QString &requested);
    static QString readConfiguredLanguage();
    static QHash<QString, QString> loadCatalog(const QString &lang);

    QString m_language;
    int m_revision = 0;
    QHash<QString, QString> m_fallback; // en.json
    QHash<QString, QString> m_strings;  // active language
};
