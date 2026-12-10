#include "i18n.h"
#include "utils.h"

#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocale>
#include <QStandardPaths>

I18n::I18n(QObject *parent)
    : QObject(parent)
{
    m_fallback = loadCatalog(QStringLiteral("en"));
    m_configuredLanguage = readConfiguredLanguage();
    setLanguage(m_configuredLanguage);
}

QString I18n::settingsFilePath()
{
    return crConfigDir() + QStringLiteral("/settings.json");
}

QString I18n::readConfiguredLanguage()
{
    QString path = settingsFilePath();
    if (!QFile::exists(path))
    {
        const QString fallbackPath = QStandardPaths::writableLocation(QStandardPaths::ConfigLocation)
                                     + QStringLiteral("/CloudRedirect/settings.json");
        if (QFile::exists(fallbackPath))
            path = fallbackPath;
    }

    QFile file(path);
    if (!file.open(QIODevice::ReadOnly))
        return QStringLiteral("system");

    const QJsonDocument doc = QJsonDocument::fromJson(file.readAll());
    if (!doc.isObject())
        return QStringLiteral("system");

    const QString lang = doc.object().value(QStringLiteral("language")).toString().trimmed();
    return lang.isEmpty() ? QStringLiteral("system") : lang;
}

bool I18n::writeConfiguredLanguage(const QString &lang)
{
    const QString configDir = crConfigDir();
    QDir().mkpath(configDir);

    const QString path = settingsFilePath();
    QJsonObject obj;
    QFile existing(path);
    if (existing.open(QIODevice::ReadOnly))
    {
        const QJsonDocument doc = QJsonDocument::fromJson(existing.readAll());
        existing.close();
        if (doc.isObject())
            obj = doc.object();
    }

    obj.insert(QStringLiteral("language"), lang);

    const QString tempPath = path + QStringLiteral(".tmp");
    QFile out(tempPath);
    if (!out.open(QIODevice::WriteOnly))
        return false;

    out.write(QJsonDocument(obj).toJson());
    out.close();

    if (!QFile::rename(tempPath, path))
    {
        QFile::remove(path);
        if (!QFile::rename(tempPath, path))
        {
            const bool copied = QFile::copy(tempPath, path);
            QFile::remove(tempPath);
            return copied;
        }
    }
    return true;
}

QString I18n::resolveLanguage(const QString &requested)
{
    QString code = requested.trimmed();
    if (code.isEmpty() || code.compare(QStringLiteral("system"), Qt::CaseInsensitive) == 0)
        code = QLocale::system().name(); // e.g. "it_IT", "pt_BR", "zh_CN", "es_ES"

    code.replace(QLatin1Char('_'), QLatin1Char('-'));
    const QString lower = code.toLower();

    if (lower.startsWith(QStringLiteral("es")))
        return QStringLiteral("es");
    if (lower.startsWith(QStringLiteral("it")))
        return QStringLiteral("it");
    if (lower.startsWith(QStringLiteral("pt")))
        return QStringLiteral("pt-BR");
    if (lower.startsWith(QStringLiteral("zh")))
        return QStringLiteral("zh-CN");
    return QStringLiteral("en");
}

QHash<QString, QString> I18n::loadCatalog(const QString &lang)
{
    QHash<QString, QString> map;
    QFile file(QStringLiteral(":/i18n/%1.json").arg(lang));
    if (!file.open(QIODevice::ReadOnly))
        return map;

    const QJsonDocument doc = QJsonDocument::fromJson(file.readAll());
    if (!doc.isObject())
        return map;

    const QJsonObject obj = doc.object();
    map.reserve(obj.size());
    for (auto it = obj.constBegin(); it != obj.constEnd(); ++it)
    {
        if (it.value().isString())
            map.insert(it.key(), it.value().toString());
    }
    return map;
}

void I18n::setLanguage(const QString &lang)
{
    const QString resolved = resolveLanguage(lang);
    if (resolved == m_language && !m_strings.isEmpty())
        return;

    m_language = resolved;
    m_strings = (resolved == QStringLiteral("en")) ? m_fallback : loadCatalog(resolved);
    ++m_revision;
    emit languageChanged();
}

void I18n::setConfiguredLanguage(const QString &lang)
{
    QString normalized = lang.trimmed();
    if (normalized.isEmpty())
        normalized = QStringLiteral("system");

    const bool configChanged = (normalized != m_configuredLanguage);
    m_configuredLanguage = normalized;
    writeConfiguredLanguage(normalized);

    const QString resolved = resolveLanguage(normalized);
    if (resolved != m_language || m_strings.isEmpty())
    {
        m_language = resolved;
        m_strings = (resolved == QStringLiteral("en")) ? m_fallback : loadCatalog(resolved);
        ++m_revision;
        emit languageChanged();
    }
    else if (configChanged)
    {
        emit languageChanged();
    }
}

QString I18n::t(const QString &key, const QString &fallback) const
{
    auto it = m_strings.constFind(key);
    if (it != m_strings.constEnd() && !it.value().isEmpty())
        return it.value();

    auto fb = m_fallback.constFind(key);
    if (fb != m_fallback.constEnd() && !fb.value().isEmpty())
        return fb.value();

    return fallback.isEmpty() ? key : fallback;
}

QString I18n::tf(const QString &key, const QVariantList &args, const QString &fallback) const
{
    QString result = t(key, fallback);
    for (int i = 0; i < args.size(); ++i)
    {
        result.replace(QStringLiteral("{%1}").arg(i), args.at(i).toString());
    }
    return result;
}
