#include "deployer.h"
#include "utils.h"
#include "posix_atomic_write.h"
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QCoreApplication>
#include <QTextStream>
#include <QProcessEnvironment>
#include <QCryptographicHash>
#include <cstring>
#include <unistd.h>

#define ELF_MAGIC 0x464C457F
#define ELFCLASS32 1
#define ELFCLASS64 2

static QString getSoVersion(const QString &path)
{
    QFile f(path);
    if (!f.open(QIODevice::ReadOnly))
        return QString();

    const QByteArray data = f.readAll();
    f.close();
    if (data.size() < 13)
        return QString();

    const char *base = data.constData();
    const char *end = base + data.size();

    auto isDigit = [](char c) { return c >= '0' && c <= '9'; };
    auto isHex = [](char c) { return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'); };

    // Match <major>.<minor>.<patch>+<7-hex>(-dirty)? or <major>.<minor>.<patch>+unknown
    for (const char *plus = base + 5; plus + 7 < end; ++plus) {
        if (*plus != '+')
            continue;

        // Parse backwards: patch, '.', minor, '.', major (each 1..4 digits)
        const char *q = plus - 1;
        int d3 = 0;
        while (q >= base && isDigit(*q) && d3 < 4) { --q; ++d3; }
        if (d3 == 0 || q < base || *q != '.') continue;
        --q;
        int d2 = 0;
        while (q >= base && isDigit(*q) && d2 < 4) { --q; ++d2; }
        if (d2 == 0 || q < base || *q != '.') continue;
        --q;
        int d1 = 0;
        while (q >= base && isDigit(*q) && d1 < 4) { --q; ++d1; }
        if (d1 == 0) continue;
        const char *start = q + 1;
        if (start > base && (isDigit(start[-1]) || start[-1] == '.'))
            continue;

        const char *after = plus + 1;
        if (after + 7 <= end && std::memcmp(after, "unknown", 7) == 0) {
            const char *finish = after + 7;
            if (finish == end || *finish == '\0' || *finish == ' ' || *finish == '\n')
                return QString::fromLatin1(start, static_cast<qsizetype>(finish - start));
        }

        int hexCount = 0;
        const char *h = after;
        while (h < end && isHex(*h) && hexCount <= 8) {
            ++hexCount;
            ++h;
        }
        if (hexCount == 7) {
            if (h + 6 <= end && std::memcmp(h, "-dirty", 6) == 0)
                h += 6;
            if (h == end || *h == '\0' || *h == ' ' || *h == '\n')
                return QString::fromLatin1(start, static_cast<qsizetype>(h - start));
        }
    }

    return QString();
}

static bool isElf32Bit(const QString &path)
{
    QFile f(path);
    if (!f.open(QIODevice::ReadOnly))
        return false;
    
    unsigned char header[5];
    if (f.read(reinterpret_cast<char*>(header), 5) != 5)
        return false;
    
    if (header[0] != 0x7F || header[1] != 'E' || header[2] != 'L' || header[3] != 'F')
        return false;
    
    return header[4] == ELFCLASS32;
}

Deployer::Deployer(QObject *parent)
    : QObject(parent)
{
    checkPrerequisites();
}

bool Deployer::slssteamInstalled() const { return m_slssteamInstalled; }
bool Deployer::headcrabInstalled() const { return m_headcrabInstalled; }
bool Deployer::alreadyDeployed() const { return m_alreadyDeployed; }
bool Deployer::updateAvailable() const { return m_updateAvailable; }
bool Deployer::slsCloudBlocked() const { return m_slsCloudBlocked; }
QString Deployer::statusMessage() const { return m_statusMessage; }
QString Deployer::bundledVersion() const { return m_bundledVersion; }
QString Deployer::deployedVersion() const { return m_deployedVersion; }

void Deployer::checkPrerequisites()
{
    QString home = realHomePath();

    QString slsDir = xdgDataHome() + "/SLSsteam";
    m_slssteamInstalled = QFile::exists(slsDir + "/SLSsteam.so");

    m_slsCloudBlocked = true;
    if (m_slssteamInstalled) {
        QStringList configPaths = {
            xdgConfigHome() + "/SLSsteam/config.yaml",
            home + "/.var/app/com.valvesoftware.Steam/.config/SLSsteam/config.yaml",
        };
        for (const auto &configPath : configPaths) {
            QFile f(configPath);
            if (!f.open(QIODevice::ReadOnly | QIODevice::Text))
                continue;
            QTextStream in(&f);
            while (!in.atEnd()) {
                QString line = in.readLine();
                QString trimmed = line.trimmed();
                if (trimmed.startsWith("DisableCloud")) {
                    int colonIdx = trimmed.indexOf(':');
                    if (colonIdx >= 0) {
                        QString value = trimmed.mid(colonIdx + 1).trimmed();
                        int commentIdx = value.indexOf('#');
                        if (commentIdx >= 0) value = value.left(commentIdx).trimmed();
                        if (value.compare("no", Qt::CaseInsensitive) == 0 ||
                            value.compare("false", Qt::CaseInsensitive) == 0 ||
                            value == "0") {
                            m_slsCloudBlocked = false;
                        }
                    }
                    break;
                }
            }
            f.close();
            break;
        }
    }

    QString crDir = crDataDir();
    m_soDeployPath = crDir + "/cloud_redirect.so";
    m_cliDeployPath = crDir + "/cloud_redirect_cli";

    QString appDir = QCoreApplication::applicationDirPath();
    QString bundledSo = QProcessEnvironment::systemEnvironment().value("CR_BUNDLED_SO");
    QString bundledCli = QProcessEnvironment::systemEnvironment().value("CR_BUNDLED_CLI");

    if (!bundledSo.isEmpty() && QFile::exists(bundledSo))
        m_soSourcePath = bundledSo;
    else if (QFile::exists(appDir + "/cloud_redirect.so"))
        m_soSourcePath = appDir + "/cloud_redirect.so";
    else if (QFile::exists("/app/share/cloud_redirect/cloud_redirect.so"))
        m_soSourcePath = "/app/share/cloud_redirect/cloud_redirect.so";
    else if (QFile::exists(xdgDataHome() + "/cloud_redirect/cloud_redirect.so"))
        m_soSourcePath = xdgDataHome() + "/cloud_redirect/cloud_redirect.so";

    if (!bundledCli.isEmpty() && QFile::exists(bundledCli))
        m_cliSourcePath = bundledCli;
    else if (QFile::exists(appDir + "/cloud_redirect_cli"))
        m_cliSourcePath = appDir + "/cloud_redirect_cli";
    else if (QFile::exists("/app/share/cloud_redirect/cloud_redirect_cli"))
        m_cliSourcePath = "/app/share/cloud_redirect/cloud_redirect_cli";
    else if (QFile::exists(xdgDataHome() + "/cloud_redirect/cloud_redirect_cli"))
        m_cliSourcePath = xdgDataHome() + "/cloud_redirect/cloud_redirect_cli";

    m_alreadyDeployed = QFile::exists(m_soDeployPath);

    m_headcrabInstalled = false;
    QString steamSh;
    QString shPath1 = home + "/.local/share/Steam/steam.sh";
    QString shPath2 = home + "/.steam/steam/steam.sh";
    QString shPath3 = home + "/.var/app/com.valvesoftware.Steam/.local/share/Steam/steam.sh";
    if (QFile::exists(shPath1))
        steamSh = shPath1;
    else if (QFile::exists(shPath2))
        steamSh = shPath2;
    else if (QFile::exists(shPath3))
        steamSh = shPath3;

    if (!steamSh.isEmpty()) {
        QFile f(steamSh);
        if (f.open(QIODevice::ReadOnly | QIODevice::Text)) {
            QString content = f.readAll();
            f.close();
            if (content.contains("LD_AUDIT") && content.contains("SLSsteam.so"))
                m_headcrabInstalled = true;
        }
    }

    m_updateAvailable = false;
    m_bundledVersion = getSoVersion(m_soSourcePath);
    m_deployedVersion = getSoVersion(m_soDeployPath);
    
    if (m_alreadyDeployed && !m_soSourcePath.isEmpty()) {
        if (!QFile::exists(m_soDeployPath)) {
            m_updateAvailable = true;
        } else if (m_bundledVersion.isEmpty() || m_deployedVersion.isEmpty()) {
            QFile srcFile(m_soSourcePath);
            QFile dstFile(m_soDeployPath);
            if (srcFile.open(QIODevice::ReadOnly) && dstFile.open(QIODevice::ReadOnly)) {
                QByteArray srcHash = QCryptographicHash::hash(srcFile.readAll(), QCryptographicHash::Sha256);
                QByteArray dstHash = QCryptographicHash::hash(dstFile.readAll(), QCryptographicHash::Sha256);
                if (srcHash != dstHash)
                    m_updateAvailable = true;
            }
        } else if (m_bundledVersion != m_deployedVersion) {
            m_updateAvailable = true;
        }
    }

    if (!m_slssteamInstalled) {
        m_statusMessage = "SLSsteam is not installed. Please install SLSsteam first.";
    } else if (!m_headcrabInstalled) {
        m_statusMessage = "h3adcr-b not installed. Did you run h3adcr-b first?";
    } else if (m_updateAvailable) {
        m_statusMessage = "Update available. A newer version is bundled with this app.";
    } else if (m_alreadyDeployed) {
        m_statusMessage = "CloudRedirect is deployed and active.";
    } else if (m_soSourcePath.isEmpty()) {
        m_statusMessage = "cloud_redirect.so not found. Installation may be corrupted.";
    } else {
        m_statusMessage = "Ready to deploy.";
    }

    emit checkCompleted();
    emit statusMessageChanged();
}

bool Deployer::deploy()
{
    if (!m_slssteamInstalled) {
        m_statusMessage = "Cannot deploy: SLSsteam is not installed.";
        emit statusMessageChanged();
        emit deployCompleted(false);
        return false;
    }

    if (!m_headcrabInstalled) {
        m_statusMessage = "Failed to deploy. Did you run h3adcr-b first?";
        emit statusMessageChanged();
        emit deployCompleted(false);
        return false;
    }

    if (m_soSourcePath.isEmpty()) {
        m_statusMessage = "Cannot deploy: cloud_redirect.so not found. Installation may be corrupted.";
        emit statusMessageChanged();
        emit deployCompleted(false);
        return false;
    }

    if (!isElf32Bit(m_soSourcePath)) {
        m_statusMessage = "Cannot deploy: bundled cloud_redirect.so is not a 32-bit ELF binary.";
        emit statusMessageChanged();
        emit deployCompleted(false);
        return false;
    }

    QString crDir = crDataDir();
    QDir().mkpath(crDir);

    if (!posixAtomicCopyFile(m_soSourcePath, m_soDeployPath, 0755)) {
        m_statusMessage = "Failed to install cloud_redirect.so to " + m_soDeployPath;
        emit statusMessageChanged();
        emit deployCompleted(false);
        return false;
    }

    if (!m_cliSourcePath.isEmpty()) {
        if (!posixAtomicCopyFile(m_cliSourcePath, m_cliDeployPath, 0755)) {
            qWarning("Failed to copy cloud_redirect_cli to %s", qPrintable(m_cliDeployPath));
        }
    }

    QString configDir = crConfigDir();
    QDir().mkpath(configDir);

    m_alreadyDeployed = true;
    m_updateAvailable = false;
    m_deployedVersion = getSoVersion(m_soDeployPath);
    m_statusMessage = "CloudRedirect deployed to " + crDir + ". Restart Steam to activate.";
    emit statusMessageChanged();
    emit checkCompleted();
    emit deployCompleted(true);
    return true;
}

bool Deployer::update()
{
    if (m_soSourcePath.isEmpty()) {
        m_statusMessage = "No bundled .so found to update from.";
        emit statusMessageChanged();
        return false;
    }

    if (!isElf32Bit(m_soSourcePath)) {
        m_statusMessage = "Cannot update: bundled cloud_redirect.so is not a 32-bit ELF binary.";
        emit statusMessageChanged();
        return false;
    }

    QString crDir = crDataDir();
    QDir().mkpath(crDir);

    if (!posixAtomicCopyFile(m_soSourcePath, m_soDeployPath, 0755)) {
        m_statusMessage = "Failed to update cloud_redirect.so";
        emit statusMessageChanged();
        return false;
    }

    if (!m_cliSourcePath.isEmpty()) {
        if (!posixAtomicCopyFile(m_cliSourcePath, m_cliDeployPath, 0755)) {
            qWarning("Failed to update cloud_redirect_cli at %s", qPrintable(m_cliDeployPath));
        }
    }

    m_alreadyDeployed = true;
    m_updateAvailable = false;
    m_deployedVersion = getSoVersion(m_soDeployPath);
    m_statusMessage = "Updated successfully. Restart Steam to use the new version.";
    emit statusMessageChanged();
    emit checkCompleted();
    return true;
}

bool Deployer::undeploy()
{
    bool ok = true;
    if (QFile::exists(m_soDeployPath) && !QFile::remove(m_soDeployPath))
        ok = false;
    if (QFile::exists(m_cliDeployPath) && !QFile::remove(m_cliDeployPath))
        ok = false;

    m_alreadyDeployed = QFile::exists(m_soDeployPath);
    m_statusMessage = ok
        ? "CloudRedirect removed. Restart Steam to deactivate."
        : "Failed to remove one or more CloudRedirect files. Check permissions and try again.";
    emit statusMessageChanged();
    emit checkCompleted();
    return ok;
}

bool Deployer::purgeAll()
{
    undeploy();

    QString configDir = crConfigDir();
    QDir configQDir(configDir);
    if (configQDir.exists()) {
        configQDir.removeRecursively();
    }

    QString dataDir = crDataDir();
    QDir dataQDir(dataDir);
    if (dataQDir.exists()) {
        dataQDir.removeRecursively();
    }

    m_statusMessage = "All CloudRedirect data has been removed.";
    emit statusMessageChanged();
    emit checkCompleted();
    return true;
}
