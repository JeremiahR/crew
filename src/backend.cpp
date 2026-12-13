#include "backend.h"

#include <QClipboard>
#include <QCoreApplication>
#include <QGuiApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRegularExpression>
#include <QSaveFile>
#include <QStandardPaths>

#include "wire.h"

namespace {

bool knownAgent(const QString &agent) { return agent == "claude" || agent == "agy" || agent == "codex"; }

// crewd beside the window when it's run from where it was built or
// installed, else whichever is on the PATH.
QString crewdProgram() {
    const QString beside = QCoreApplication::applicationDirPath() + "/crewd";
    return QFileInfo(beside).isExecutable() ? beside : QStringLiteral("crewd");
}

} // namespace

Backend::Backend(const QString &stateDirectory, const QString &localSocket, QObject *parent) : QObject(parent) {
    const QString directory = stateDirectory.isEmpty()
        ? QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + "/crew"
        : stateDirectory;
    m_stateFile = directory + "/window.json";
    // Before crewd, the window kept everything in the file crewd now keeps
    // its agents in.
    m_legacyFile = directory + "/sessions.json";

    m_saveLater.setSingleShot(true);
    m_saveLater.setInterval(200);
    connect(&m_saveLater, &QTimer::timeout, this, &Backend::save);

    addHostObject(localSocket.isEmpty() ? new Host("local", {crewdProgram(), "--stdio"}, {}, this)
                                        : Host::overSocket("local", localSocket, this));
    const QStringList remotes = [&] {
        QFile file(m_stateFile);
        QStringList keys;
        if (file.open(QIODevice::ReadOnly))
            for (const QJsonValue &value : QJsonDocument::fromJson(file.readAll()).object().value("hosts").toArray())
                keys << value.toString();
        return keys;
    }();
    for (const QString &key : remotes)
        if (!key.isEmpty() && !hostByKey(key))
            addHostObject(new Host(key, sshCommand(key), ssh(key), this));
    load();
    for (Host *host : std::as_const(m_hosts))
        host->start();
    // Another computer's agents as last seen, until it's reached and says
    // what it runs now.
    for (Host *host : std::as_const(m_hosts))
        if (!host->isLocal())
            host->seed(QCborArray::fromJsonArray(m_seen.value(host->key()).toArray()));
}

Backend::~Backend() {
    if (m_saveLater.isActive())
        save();
}

QStringList Backend::ssh(const QString &destination) {
    // Tests stand in for ssh.
    return {qEnvironmentVariable("CREW_SSH", "ssh"),
            "-T",
            "-o", "BatchMode=yes",
            "-o", "ServerAliveInterval=15",
            "-o", "ServerAliveCountMax=3",
            "--",
            destination};
}

QStringList Backend::sshCommand(const QString &destination) {
    return ssh(destination) << remoteCommand();
}

QString Backend::remoteCommand() {
    // crewd is found where the person's own login shell ($SHELL, as a
    // terminal there would be) puts it on PATH, and in ~/.local/bin, where
    // Crew installs it. The login shell is asked only for PATH, and only as
    // a hint: a profile that fails, as one written for bash fails in dash,
    // or prints things, mustn't keep the computer out of reach. The agents
    // get their environment from crewd, which starts each in a login shell.
    // This runs in sh whatever the login shell is, fish included.
    return QStringLiteral(
        "sh -c 'p=$(\"${SHELL:-sh}\" -lc env </dev/null 2>/dev/null | sed -n \"s/^PATH=//p\" | tail -n 1); "
        "[ -n \"$p\" ] && PATH=$p; PATH=\"$HOME/.local/bin:$PATH\"; export PATH; exec crewd --stdio'");
}

Host *Backend::addHostObject(Host *host) {
    m_hosts << host;
    connect(host, &Host::sessionsChanged, this, &Backend::rebuild);
    connect(host, &Host::sessionChanged, this, &Backend::runningChanged);
    connect(host, &Host::sessionBlocked, this, &Backend::blocked);
    return host;
}

Host *Backend::hostByKey(const QString &key) const {
    for (Host *host : m_hosts)
        if (host->key() == key)
            return host;
    return nullptr;
}

QObject *Backend::host(const QString &key) const { return hostByKey(key); }

QList<QObject *> Backend::hosts() const {
    QList<QObject *> list;
    for (Host *host : m_hosts)
        list << host;
    return list;
}

QList<QObject *> Backend::sessions() const {
    QList<QObject *> list;
    for (Session *session : m_sessions)
        list << session;
    return list;
}

void Backend::rebuild() {
    QList<Session *> sessions;
    for (Host *host : std::as_const(m_hosts))
        sessions << host->sessions();
    const int was = m_current;
    m_sessions = sessions;
    m_saveLater.start();
    emit sessionsChanged();
    emit runningChanged();

    // What was shown stays shown, wherever it is now. When it's gone, the
    // one after it moves up into its place, or the one before when it was
    // the last.
    int index = m_shown ? int(m_sessions.indexOf(m_shown.data())) : -1;
    if (index < 0 && !m_pendingId.isEmpty()) {
        if (Host *host = hostByKey(m_pendingHost); host && host->session(m_pendingId)) {
            index = int(m_sessions.indexOf(host->session(m_pendingId)));
            m_pendingId.clear();
        }
    }
    if (index < 0 && m_pendingIndex >= 0 && hostByKey("local")->sessionCount() > 0) {
        index = qMin(m_pendingIndex, int(m_sessions.size()) - 1);
        m_pendingIndex = -1;
    }
    if (index < 0 && !m_sessions.isEmpty())
        index = qBound(0, was, int(m_sessions.size()) - 1);
    m_current = index;
    m_shown = m_sessions.value(index);
    emit currentChanged();
}

void Backend::setCurrent(int index) {
    if (m_sessions.isEmpty())
        index = -1;
    else
        index = qBound(0, index, int(m_sessions.size()) - 1);
    if (index == m_current)
        return;
    m_current = index;
    m_shown = m_sessions.value(index);
    m_pendingId.clear();
    m_pendingIndex = -1;
    emit currentChanged();
    m_saveLater.start();
}

void Backend::select(Session *session) {
    setCurrent(int(m_sessions.indexOf(session)));
}

QObject *Backend::currentSession() const { return m_sessions.value(m_current); }

int Backend::runningCount() const {
    int count = 0;
    for (Session *session : m_sessions)
        count += session->running() ? 1 : 0;
    return count;
}

void Backend::setFontSize(int size) {
    size = qBound(9, size, 32);
    if (size == m_fontSize)
        return;
    m_fontSize = size;
    emit fontSizeChanged();
    m_saveLater.start();
}

void Backend::create(const QString &hostKey, const QString &agent, const QString &directory, const QString &name,
                     bool skipPermissions) {
    Host *host = hostByKey(hostKey);
    if (!knownAgent(agent)) {
        emit created(tr("Crew runs Claude Code, Antigravity or Codex."));
        return;
    }
    if (!host || !host->connected()) {
        emit created(host && !host->error().isEmpty() ? host->error()
                                                      : tr("Can't reach %1 just now.").arg(host ? host->name() : hostKey));
        return;
    }
    QPointer<Host> guard(host);
    host->request({{"t", "create"}, {"agent", agent}, {"dir", directory}, {"name", name}, {"skip", skipPermissions}},
                  [this, guard, agent, hostKey](const QCborMap &reply) {
                      if (reply.value("lost").toBool()) {
                          emit created(tr("Lost the connection to %1.").arg(guard ? guard->name() : hostKey));
                          return;
                      }
                      if (reply.contains(QStringLiteral("problem"))) {
                          const QCborMap problem = reply.value("problem").toMap();
                          const QString code = problem.value("code").toString(), arg = problem.value("arg").toString();
                          emit created(code == "missing" ? tr("There's no folder at %1.").arg(arg)
                                       : code == "file"  ? tr("%1 is a file, not a folder.").arg(arg)
                                                         : tr("Crew runs Claude Code, Antigravity or Codex."));
                          return;
                      }
                      if (m_lastAgent != agent) {
                          m_lastAgent = agent;
                          emit lastAgentChanged();
                      }
                      if (m_lastHost != hostKey) {
                          m_lastHost = hostKey;
                          emit lastHostChanged();
                      }
                      m_saveLater.start();
                      // The list with it in has already arrived.
                      if (Session *session = guard ? guard->session(reply.value("id").toString()) : nullptr)
                          select(session);
                      else {
                          m_pendingHost = hostKey;
                          m_pendingId = reply.value("id").toString();
                      }
                      emit created({});
                  });
}

void Backend::complete(const QString &hostKey, const QString &partial) {
    Host *host = hostByKey(hostKey);
    if (!host)
        return;
    host->request({{"t", "complete"}, {"partial", partial}}, [this, hostKey, partial](const QCborMap &reply) {
        QStringList folders;
        for (const QCborValue &value : reply.value("list").toArray())
            folders << value.toString();
        emit completed(hostKey, partial, folders);
    });
}

void Backend::close(int index) {
    if (Session *session = m_sessions.value(index); session && session->host())
        session->host()->send({{"t", "close"}, {"id", session->id()}});
}

void Backend::restart(int index) {
    if (Session *session = m_sessions.value(index); session && session->host())
        session->host()->send({{"t", "restart"}, {"id", session->id()}});
}

void Backend::rename(int index, const QString &name) {
    Session *session = m_sessions.value(index);
    if (session && session->host() && !name.trimmed().isEmpty())
        session->host()->send({{"t", "rename"}, {"id", session->id()}, {"name", name.trimmed()}});
}

void Backend::move(int from, int to) {
    Session *session = m_sessions.value(from);
    if (!session || !session->host() || to < 0 || to >= m_sessions.size() || from == to)
        return;
    // As far as the first or last of its own computer's agents.
    const QList<Session *> own = session->host()->sessions();
    const int first = int(m_sessions.indexOf(own.first()));
    const int local = qBound(0, to - first, int(own.size()) - 1);
    if (own.value(local) == session)
        return;
    session->host()->send({{"t", "move"}, {"id", session->id()}, {"to", local}});
}

void Backend::copy(const QString &text) {
    if (auto *clipboard = QGuiApplication::clipboard())
        clipboard->setText(text);
}

void Backend::next() {
    if (!m_sessions.isEmpty())
        setCurrent((m_current + 1) % int(m_sessions.size()));
}

void Backend::previous() {
    if (!m_sessions.isEmpty())
        setCurrent((m_current - 1 + int(m_sessions.size())) % int(m_sessions.size()));
}

QString Backend::addHost(const QString &destination) {
    const QString key = destination.trimmed();
    if (key.isEmpty())
        return tr("Type how ssh reaches it: an alias from ~/.ssh/config, or user@host.");
    if (key.contains(QRegularExpression("\\s")) || key.startsWith('-') || key == "local")
        return tr("That isn't something ssh can reach.");
    if (hostByKey(key))
        return tr("%1 is already on the list.").arg(key);
    // Just added, so crewd goes in there by itself if it isn't there yet.
    Host *host = addHostObject(new Host(key, sshCommand(key), ssh(key), this));
    host->setInstallWhenMissing(true);
    host->start();
    emit hostsChanged();
    m_saveLater.start();
    return {};
}

void Backend::removeHost(const QString &key) {
    Host *host = hostByKey(key);
    if (!host || host->isLocal())
        return;
    m_hosts.removeOne(host);
    if (m_lastHost == key) {
        m_lastHost = QStringLiteral("local");
        emit lastHostChanged();
    }
    emit hostsChanged();
    rebuild();
    host->deleteLater();
    m_saveLater.start();
}

void Backend::load() {
    QFile file(m_stateFile);
    QJsonObject state;
    if (file.open(QIODevice::ReadOnly)) {
        state = QJsonDocument::fromJson(file.readAll()).object();
    } else {
        // The first run since the window kept it all in one file.
        QFile legacy(m_legacyFile);
        if (legacy.open(QIODevice::ReadOnly)) {
            const QJsonObject old = QJsonDocument::fromJson(legacy.readAll()).object();
            state = old;
            m_pendingIndex = old.value("current").toInt(-1);
            m_saveLater.start();
        }
    }
    m_fontSize = qBound(9, state.value("fontSize").toInt(14), 32);
    m_seen = state.value("seen").toObject();
    m_lastAgent = state.value("lastAgent").toString("claude");
    if (!knownAgent(m_lastAgent))
        m_lastAgent = QStringLiteral("claude");
    m_lastHost = state.value("lastHost").toString("local");
    if (!hostByKey(m_lastHost))
        m_lastHost = QStringLiteral("local");
    const QJsonObject current = state.value("current").toObject();
    m_pendingHost = current.value("host").toString();
    m_pendingId = current.value("id").toString();
}

void Backend::save() {
    QJsonArray remotes;
    QJsonObject seen;
    for (Host *host : std::as_const(m_hosts)) {
        if (host->isLocal())
            continue;
        remotes.append(host->key());
        // What's known of its agents: what it said last, or what was
        // remembered when it hasn't said this time.
        if (host->connected() || !host->seen().isEmpty())
            seen.insert(host->key(), host->seen().toJsonArray());
        else if (m_seen.contains(host->key()))
            seen.insert(host->key(), m_seen.value(host->key()));
    }
    QJsonObject state{{"fontSize", m_fontSize}, {"lastAgent", m_lastAgent}, {"lastHost", m_lastHost},
                      {"hosts", remotes}, {"seen", seen}};
    if (Session *shown = m_sessions.value(m_current); shown && shown->host())
        state.insert("current", QJsonObject{{"host", shown->host()->key()}, {"id", shown->id()}});
    QDir().mkpath(QFileInfo(m_stateFile).path());
    QSaveFile file(m_stateFile);
    file.setDirectWriteFallback(false);
    if (file.open(QIODevice::WriteOnly)) {
        file.write(QJsonDocument(state).toJson());
        file.commit();
    }
}
