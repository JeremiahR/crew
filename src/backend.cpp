#include "backend.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QStandardPaths>
#include <QUuid>

namespace {

constexpr int recentLimit = 8;

QString shellQuote(const QString &text) {
    QString quoted = text;
    quoted.replace('\'', "'\\''");
    return '\'' + quoted + '\'';
}

} // namespace

Backend::Backend(const QString &stateDirectory, const QHash<QString, QStringList> &programs, QObject *parent)
    : QObject(parent), m_programs(programs) {
    const QString directory = stateDirectory.isEmpty()
        ? QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + "/crew"
        : stateDirectory;
    m_stateFile = directory + "/sessions.json";

    // Saving waits for a quiet moment, so dragging through a rename or a
    // reorder writes the file once.
    m_saveLater.setSingleShot(true);
    m_saveLater.setInterval(200);
    connect(&m_saveLater, &QTimer::timeout, this, &Backend::save);
    load();
}

Backend::~Backend() {
    if (m_saveLater.isActive())
        save();
}

QList<QObject *> Backend::sessions() const {
    QList<QObject *> list;
    for (Session *session : m_sessions)
        list << session;
    return list;
}

void Backend::setCurrent(int index) {
    if (m_sessions.isEmpty())
        index = -1;
    else
        index = qBound(0, index, int(m_sessions.size()) - 1);
    if (index == m_current)
        return;
    m_current = index;
    emit currentChanged();
    m_saveLater.start();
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

QString Backend::create(const QString &agent, const QString &directory, const QString &name, bool skipPermissions) {
    if (agent != "claude" && agent != "agy")
        return tr("Crew runs Claude Code or Antigravity.");
    const QString path = expandPath(directory.trimmed().isEmpty() ? QStringLiteral("~") : directory);
    const QFileInfo info(path);
    if (!info.exists())
        return tr("There's no folder at %1.").arg(displayPath(path));
    if (!info.isDir())
        return tr("%1 is a file, not a folder.").arg(displayPath(path));

    Session *session = add(QUuid::createUuid().toString(QUuid::WithoutBraces), agent,
                           QDir::cleanPath(info.absoluteFilePath()), name, skipPermissions);
    remember(session->directory());
    if (m_lastAgent != agent) {
        m_lastAgent = agent;
        emit lastAgentChanged();
    }
    emit sessionsChanged();
    setCurrent(int(m_sessions.size()) - 1);
    m_saveLater.start();
    return {};
}

Session *Backend::add(const QString &id, const QString &agent, const QString &directory, const QString &name,
                      bool skipPermissions) {
    auto *session = new Session(id, agent, directory, this);
    session->setSkipPermissions(skipPermissions);
    if (!name.trimmed().isEmpty())
        session->setName(name);
    session->setCommand(commandFor(session));
    connect(session, &Session::stateChanged, this, [this, session] {
        emit runningChanged();
        if (!session->running() && m_restartPending.take(session)) {
            session->setCommand(commandFor(session));
            session->start();
        }
    });
    connect(session, &Session::nameChanged, this, [this] { m_saveLater.start(); });
    m_sessions << session;
    return session;
}

QStringList Backend::commandFor(Session *session) const {
    QStringList arguments;
    if (m_programs.contains(session->agent()))
        return m_programs.value(session->agent());

    // Claude Code and Antigravity spell it the same way.
    const QString flags = session->skipPermissions() ? QStringLiteral(" --dangerously-skip-permissions") : QString();
    QString script;
    if (session->agent() == "claude") {
        // Every Claude Code session has its own conversation id, so each one
        // picks up its own conversation when Crew starts it again, even when
        // several share a folder. The conversation only exists once something
        // has been said; until then the id starts a new one.
        script = QStringLiteral(
                     "id=%1\n"
                     "home=${CLAUDE_CONFIG_DIR:-}\n"
                     "if [ -z \"$home\" ] && command -v omarchy-agent-account-home >/dev/null 2>&1; then\n"
                     "  home=$(omarchy-agent-account-home claude 2>/dev/null)\n"
                     "fi\n"
                     "home=${home:-$HOME/.claude}\n"
                     "if ls \"$home\"/projects/*/\"$id\".jsonl >/dev/null 2>&1; then\n"
                     "  exec claude --resume \"$id\"%2\n"
                     "fi\n"
                     "exec claude --session-id \"$id\"%2\n")
                     .arg(shellQuote(session->id()), flags);
    } else {
        script = QStringLiteral("exec %1%2\n").arg(session->agent(), flags);
    }
    const QString shell = qEnvironmentVariable("SHELL", "/bin/bash");
    // A login, interactive shell reads the same profile and rc files a
    // terminal does, which is where tools like mise put the agents on PATH.
    // The script is POSIX sh, so it runs in sh when the login shell is fish.
    if (shell.endsWith("/fish"))
        return {shell, "-l", "-i", "-c", "exec sh -c " + shellQuote(script)};
    return {shell, "-l", "-i", "-c", script};
}

void Backend::close(int index) {
    Session *session = m_sessions.value(index);
    if (!session)
        return;
    session->stop();
    m_sessions.removeAt(index);
    m_restartPending.remove(session);
    // It goes once the process has had a moment to hear the hang-up; the view
    // lets go of it as soon as the list changes.
    session->setParent(nullptr);
    QTimer::singleShot(4000, session, &QObject::deleteLater);
    emit sessionsChanged();
    emit runningChanged();
    // The one after it moves up into its place; closing the last shows the
    // one before.
    m_current = m_sessions.isEmpty() ? -1 : qMin(m_current, int(m_sessions.size()) - 1);
    emit currentChanged();
    m_saveLater.start();
}

void Backend::restart(int index) {
    Session *session = m_sessions.value(index);
    if (!session)
        return;
    if (session->running()) {
        m_restartPending.insert(session, true);
        session->stop();
        return;
    }
    session->setCommand(commandFor(session));
    session->start();
}

void Backend::rename(int index, const QString &name) {
    if (Session *session = m_sessions.value(index))
        session->setName(name);
}

void Backend::move(int from, int to) {
    if (from < 0 || from >= m_sessions.size() || to < 0 || to >= m_sessions.size() || from == to)
        return;
    Session *shown = m_sessions.value(m_current);
    m_sessions.move(from, to);
    emit sessionsChanged();
    m_current = int(m_sessions.indexOf(shown));
    emit currentChanged();
    m_saveLater.start();
}

void Backend::next() {
    if (!m_sessions.isEmpty())
        setCurrent((m_current + 1) % int(m_sessions.size()));
}

void Backend::previous() {
    if (!m_sessions.isEmpty())
        setCurrent((m_current - 1 + int(m_sessions.size())) % int(m_sessions.size()));
}

void Backend::stopAll() {
    for (Session *session : m_sessions)
        session->stop();
}

QString Backend::displayPath(const QString &path) const {
    const QString home = QDir::homePath();
    if (path == home)
        return QStringLiteral("~");
    if (path.startsWith(home + '/'))
        return '~' + path.mid(home.size());
    return path;
}

QString Backend::expandPath(const QString &path) const {
    const QString trimmed = path.trimmed();
    if (trimmed == "~")
        return QDir::homePath();
    if (trimmed.startsWith("~/"))
        return QDir::homePath() + trimmed.mid(1);
    if (QDir::isRelativePath(trimmed))
        return QDir::home().absoluteFilePath(trimmed);
    return trimmed;
}

QStringList Backend::completions(const QString &partial) const {
    const QString expanded = expandPath(partial.isEmpty() ? QStringLiteral("~/") : partial);
    const bool inside = partial.isEmpty() || partial.endsWith('/');
    const QString folder = inside ? expanded : QFileInfo(expanded).path();
    const QString prefix = inside ? QString() : QFileInfo(expanded).fileName();
    QStringList found;
    const auto entries = QDir(folder).entryInfoList(QDir::Dirs | QDir::Hidden | QDir::NoDotAndDotDot, QDir::Name | QDir::IgnoreCase);
    for (const QFileInfo &entry : entries) {
        // Hidden folders only when the user has started typing one.
        if (entry.fileName().startsWith('.') && !prefix.startsWith('.'))
            continue;
        if (entry.fileName().startsWith(prefix, Qt::CaseInsensitive))
            found << displayPath(entry.absoluteFilePath()) + '/';
    }
    return found;
}

void Backend::remember(const QString &directory) {
    m_recent.removeAll(directory);
    m_recent.prepend(directory);
    while (m_recent.size() > recentLimit)
        m_recent.removeLast();
    emit recentDirectoriesChanged();
}

void Backend::load() {
    QFile file(m_stateFile);
    if (!file.open(QIODevice::ReadOnly))
        return;
    const QJsonObject state = QJsonDocument::fromJson(file.readAll()).object();
    for (const QJsonValue &value : state.value("sessions").toArray()) {
        const QJsonObject entry = value.toObject();
        const QString agent = entry.value("agent").toString();
        const QString directory = entry.value("directory").toString();
        if ((agent != "claude" && agent != "agy") || directory.isEmpty())
            continue;
        const QString id = entry.value("id").toString();
        add(id.isEmpty() ? QUuid::createUuid().toString(QUuid::WithoutBraces) : id, agent, directory,
            entry.value("name").toString(), entry.value("skipPermissions").toBool());
    }
    for (const QJsonValue &value : state.value("recent").toArray())
        if (!value.toString().isEmpty())
            m_recent << value.toString();
    m_fontSize = qBound(9, state.value("fontSize").toInt(14), 32);
    m_lastAgent = state.value("lastAgent").toString("claude") == "agy" ? "agy" : "claude";
    // A restored agent starts the first time it's shown, not all at once.
    m_current = m_sessions.isEmpty() ? -1 : qBound(0, state.value("current").toInt(0), int(m_sessions.size()) - 1);
}

void Backend::save() {
    QJsonArray sessions;
    for (Session *session : m_sessions) {
        sessions.append(QJsonObject{{"id", session->id()},
                                    {"agent", session->agent()},
                                    {"directory", session->directory()},
                                    {"name", session->name()},
                                    {"skipPermissions", session->skipPermissions()}});
    }
    const QJsonObject state{{"sessions", sessions},
                            {"current", m_current},
                            {"recent", QJsonArray::fromStringList(m_recent)},
                            {"fontSize", m_fontSize},
                            {"lastAgent", m_lastAgent}};
    QDir().mkpath(QFileInfo(m_stateFile).path());
    QSaveFile file(m_stateFile);
    file.setDirectWriteFallback(false);
    if (file.open(QIODevice::WriteOnly)) {
        file.write(QJsonDocument(state).toJson());
        file.commit();
    }
}
