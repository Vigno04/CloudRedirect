#pragma once
#include <QByteArray>
#include <QDir>
#include <QFileInfo>
#include <QString>
#include <QAtomicInt>
#include <cerrno>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

inline bool posixAtomicWriteFile(const QString &path, const QByteArray &data, mode_t mode = 0644)
{
    static QAtomicInt s_seq{0};
    const QString parentDir = QFileInfo(path).absolutePath();
    if (!parentDir.isEmpty())
        QDir().mkpath(parentDir);

    const QString tmpPath = QStringLiteral("%1.tmp.%2.%3")
        .arg(path)
        .arg(static_cast<qulonglong>(::getpid()))
        .arg(s_seq.fetchAndAddRelaxed(1));

    const QByteArray tmpUtf8 = tmpPath.toUtf8();
    const QByteArray dstUtf8 = path.toUtf8();

    int fd = ::open(tmpUtf8.constData(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (fd < 0)
        return false;

    if (mode == 0600)
        ::fchmod(fd, mode);

    qint64 written = 0;
    while (written < data.size()) {
        ssize_t n = ::write(fd, data.constData() + written, static_cast<size_t>(data.size() - written));
        if (n < 0) {
            if (errno == EINTR) continue;
            ::close(fd);
            ::unlink(tmpUtf8.constData());
            return false;
        }
        written += n;
    }

    ::fsync(fd);
    if (::close(fd) != 0) {
        ::unlink(tmpUtf8.constData());
        return false;
    }

    if (::rename(tmpUtf8.constData(), dstUtf8.constData()) != 0) {
        ::unlink(tmpUtf8.constData());
        return false;
    }
    return true;
}

inline bool posixAtomicCopyFile(const QString &srcPath, const QString &dstPath, mode_t mode = 0755)
{
    static QAtomicInt s_seq{0};
    const QString parentDir = QFileInfo(dstPath).absolutePath();
    if (!parentDir.isEmpty())
        QDir().mkpath(parentDir);

    const QByteArray srcUtf8 = srcPath.toUtf8();
    int inFd = ::open(srcUtf8.constData(), O_RDONLY | O_CLOEXEC);
    if (inFd < 0)
        return false;

    const QString tmpPath = QStringLiteral("%1.tmp.%2.%3")
        .arg(dstPath)
        .arg(static_cast<qulonglong>(::getpid()))
        .arg(s_seq.fetchAndAddRelaxed(1));

    const QByteArray tmpUtf8 = tmpPath.toUtf8();
    const QByteArray dstUtf8 = dstPath.toUtf8();

    int outFd = ::open(tmpUtf8.constData(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (outFd < 0) {
        ::close(inFd);
        return false;
    }

    char buf[65536];
    bool ok = true;
    while (true) {
        ssize_t n = ::read(inFd, buf, sizeof(buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        if (n == 0)
            break;
        ssize_t off = 0;
        while (off < n) {
            ssize_t w = ::write(outFd, buf + off, static_cast<size_t>(n - off));
            if (w < 0) {
                if (errno == EINTR) continue;
                ok = false;
                break;
            }
            off += w;
        }
        if (!ok)
            break;
    }

    ::close(inFd);
    if (ok) {
        ::fchmod(outFd, mode);
        ::fsync(outFd);
    }
    if (::close(outFd) != 0)
        ok = false;

    if (!ok) {
        ::unlink(tmpUtf8.constData());
        return false;
    }

    if (::rename(tmpUtf8.constData(), dstUtf8.constData()) != 0) {
        ::unlink(tmpUtf8.constData());
        return false;
    }
    return true;
}
