#include "host.h"

#include "session.h"
#include "wire.h"

#include <QCborArray>
#include <QDir>
#include <QLocalSocket>
#include <QProcess>

namespace {

// Tries again after half a second, then less often, up to every half minute.
constexpr int retryLongest = 30 * 1000;

} // namespace

Host::Host(const QString &key, const QStringList &command, QObject *parent)
    : QObject(parent), m_key(key), m_command(command) {
    m_retry.setSingleShot(true);
    connect(&m_retry, &QTimer::timeout, this, &Host::connectTo);
}

Host *Host::overSocket(const QString &key, const QString &socketPath, QObject *parent) {
    auto *host = new Host(key, {}, parent);
    host->m_socketPath = socketPath;
    return host;
}

Host::~Host() {
    // The relay goes once its stdin closes; ssh with it.
    if (m_process) {
        m_process->disconnect(this);
        m_process->closeWriteChannel();
        if (!m_process->waitForFinished(500))
            m_process->kill();
        m_process->waitForFinished(500);
    }
}

void Host::start() { connectTo(); }

void Host::retry() {
    m_retryDelay = 500;
    m_incompatible = false;
    m_retry.stop();
    connectTo();
}

QString Host::name() const {
    if (!isLocal())
        return m_key;
    return m_hostName.isEmpty() ? tr("This computer") : m_hostName;
}

QStringList Host::recentDirectories() const {
    QStringList shown;
    for (const QString &path : m_recent)
        shown << displayPath(path);
    return shown;
}

Session *Host::session(const QString &id) const {
    for (Session *session : m_sessions)
        if (session->id() == id)
            return session;
    return nullptr;
}

QString Host::displayPath(const QString &path) const {
    const QString home = m_home.isEmpty() && isLocal() ? QDir::homePath() : m_home;
    if (home.isEmpty())
        return path;
    if (path == home)
        return QStringLiteral("~");
    if (path.startsWith(home + '/'))
        return '~' + path.mid(home.size());
    return path;
}

void Host::setStatus(const QString &status, const QString &error) {
    if (status == m_status && error == m_error)
        return;
    const bool was = connected();
    m_status = status;
    m_error = error;
    emit stateChanged();
    if (was != connected())
        for (Session *session : std::as_const(m_sessions))
            session->setReachable(connected());
}

void Host::connectTo() {
    if (m_process || m_socket)
        return;
    setStatus(QStringLiteral("connecting"), m_error);
    m_stderr.clear();
    if (!m_socketPath.isEmpty()) {
        m_socket = new QLocalSocket(this);
        connect(m_socket, &QLocalSocket::connected, this, [this] { attachDevice(m_socket); });
        connect(m_socket, &QLocalSocket::disconnected, this, [this] { lost({}); });
        connect(m_socket, &QLocalSocket::errorOccurred, this, [this] {
            if (m_socket && m_socket->state() != QLocalSocket::ConnectedState)
                lost(m_socket->errorString());
        });
        m_socket->connectToServer(m_socketPath);
        return;
    }
    m_process = new QProcess(this);
    m_process->setReadChannel(QProcess::StandardOutput);
    connect(m_process, &QProcess::readyReadStandardError, this, [this] {
        m_stderr += QString::fromLocal8Bit(m_process->readAllStandardError());
        if (m_stderr.size() > 4096)
            m_stderr = m_stderr.right(4096);
    });
    connect(m_process, &QProcess::started, this, [this] { attachDevice(m_process); });
    connect(m_process, &QProcess::errorOccurred, this, [this](QProcess::ProcessError error) {
        if (error == QProcess::FailedToStart)
            lost(tr("Couldn't run %1.").arg(m_command.value(0)));
    });
    connect(m_process, &QProcess::finished, this, [this] { lost({}); });
    m_process->start(m_command.value(0), m_command.mid(1));
}

void Host::attachDevice(QIODevice *device) {
    m_channel = new Channel(device, this);
    connect(m_channel, &Channel::received, this, &Host::received);
    connect(m_channel, &Channel::garbled, this, [this] {
        lost(isLocal() ? tr("crewd answered with something Crew can't read.")
                       : tr("Something on %1 answered in crewd's place. Is the shell printing a greeting?").arg(m_key));
    });
    m_channel->send({{"t", "hello"}, {"v", wire::protocolVersion}});
}

void Host::lost(const QString &why) {
    if (!m_process && !m_socket)
        return;
    QString reason = why;
    if (reason.isEmpty()) {
        // What ssh or the shell said, as the last thing it said.
        QStringList said = m_stderr.split('\n', Qt::SkipEmptyParts);
        while (!said.isEmpty() && said.last().trimmed().isEmpty())
            said.removeLast();
        const QString last = said.isEmpty() ? QString() : said.last().trimmed();
        if (last.contains("crewd") && (last.contains("not found") || last.contains("No such file")))
            reason = tr("crewd isn't installed on %1.").arg(name());
        else if (!last.isEmpty())
            reason = last;
        else
            reason = isLocal() ? tr("crewd stopped.") : tr("The connection dropped.");
    }
    if (m_incompatible)
        reason = m_error;

    if (m_channel) {
        m_channel->disconnect(this);
        m_channel->deleteLater();
        m_channel = nullptr;
    }
    if (m_process) {
        m_process->disconnect(this);
        m_process->kill();
        m_process->deleteLater();
        m_process = nullptr;
    }
    if (m_socket) {
        m_socket->disconnect(this);
        m_socket->abort();
        m_socket->deleteLater();
        m_socket = nullptr;
    }
    const auto requests = std::exchange(m_requests, {});
    for (const auto &reply : requests)
        reply({{"lost", true}});
    setStatus(QStringLiteral("offline"), reason);

    if (!m_incompatible) {
        m_retry.start(m_retryDelay);
        m_retryDelay = qMin(retryLongest, m_retryDelay * 2);
    }
}

void Host::send(const QCborMap &message) {
    if (m_channel && connected())
        m_channel->send(message);
}

void Host::request(QCborMap message, const std::function<void(const QCborMap &)> &reply) {
    if (!m_channel || !connected()) {
        reply({{"lost", true}});
        return;
    }
    const qint64 id = m_nextRequest++;
    message.insert(QStringLiteral("r"), id);
    m_requests.insert(id, reply);
    m_channel->send(message);
}

void Host::received(const QCborMap &message) {
    const QString type = message.value("t").toString();
    if (type == "welcome") {
        m_hostName = message.value("host").toString();
        m_home = message.value("home").toString();
        m_retryDelay = 500;
        emit nameChanged();
        setStatus(QStringLiteral("connected"));
        for (Session *session : std::as_const(m_sessions))
            session->reattach();
    } else if (type == "incompatible") {
        m_incompatible = true;
        m_error = tr("crewd on %1 is a different version from this window. Update Crew there, and run crewd --stop "
                     "to restart it.")
                      .arg(name());
        lost(m_error);
    } else if (type == "sessions") {
        QList<Session *> sessions;
        QList<Session *> fresh;
        for (const QCborValue &value : message.value("list").toArray()) {
            const QCborMap meta = value.toMap();
            const QString id = meta.value("id").toString();
            Session *session = this->session(id);
            if (!session) {
                session = new Session(this, id, this);
                connect(session, &Session::stateChanged, this, [this, session] { emit sessionChanged(session); });
                fresh << session;
            }
            session->apply(meta);
            sessions << session;
        }
        QList<Session *> gone;
        for (Session *session : std::as_const(m_sessions))
            if (!sessions.contains(session))
                gone << session;
        m_sessions = sessions;
        QStringList recent;
        for (const QCborValue &value : message.value("recent").toArray())
            recent << value.toString();
        if (recent != m_recent) {
            m_recent = recent;
            emit recentDirectoriesChanged();
        }
        emit sessionsChanged();
        // Gone once the window has let go of them.
        for (Session *session : gone)
            session->deleteLater();
    } else if (type == "meta") {
        if (Session *session = this->session(message.value("id").toString()))
            session->apply(message);
    } else if (type == "snapshot") {
        if (Session *session = this->session(message.value("id").toString()))
            session->applySnapshot(message);
    } else if (type == "update") {
        if (Session *session = this->session(message.value("id").toString()))
            session->applyUpdate(message);
    } else if (type == "bell") {
        if (Session *session = this->session(message.value("id").toString()))
            session->ring();
    } else if (type == "reply") {
        if (const auto reply = m_requests.take(message.value("r").toInteger()))
            reply(message);
    }
}
