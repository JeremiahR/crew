#include "backend.h"

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QDirIterator>
#include <QProcess>
#include <QSet>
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
    m_codexWatch.setInterval(2000);
    connect(&m_codexWatch, &QTimer::timeout, this, &Backend::findCodexConversations);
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
    if (!knownAgent(agent))
        return tr("Crew runs Claude Code, Antigravity or Codex.");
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
        if (session->agent() == "codex" && session->conversation().isEmpty()) {
            if (session->running()) {
                m_codexStarted.insert(session, QDateTime::currentDateTimeUtc());
                m_codexWatch.start();
            } else if (m_codexStarted.contains(session)) {
                // Its last words may have been the first that were saved.
                findCodexConversations();
                m_codexStarted.remove(session);
            }
        }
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

    // Claude Code and Antigravity spell it the same way; Codex its own way.
    const QString flags = !session->skipPermissions() ? QString()
        : session->agent() == "codex" ? QStringLiteral(" --dangerously-bypass-approvals-and-sandbox")
                                      : QStringLiteral(" --dangerously-skip-permissions");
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
    } else if (session->agent() == "codex" && !session->conversation().isEmpty()
               && codexConversationExists(session->conversation())) {
        script = QStringLiteral("exec codex resume %1%2\n").arg(shellQuote(session->conversation()), flags);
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
    m_codexStarted.remove(session);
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
        if (!knownAgent(agent) || directory.isEmpty())
            continue;
        const QString id = entry.value("id").toString();
        Session *session = add(id.isEmpty() ? QUuid::createUuid().toString(QUuid::WithoutBraces) : id, agent,
                               directory, entry.value("name").toString(), entry.value("skipPermissions").toBool());
        if (const QString conversation = entry.value("conversation").toString(); !conversation.isEmpty()) {
            session->setConversation(conversation);
            session->setCommand(commandFor(session));
        }
    }
    for (const QJsonValue &value : state.value("recent").toArray())
        if (!value.toString().isEmpty())
            m_recent << value.toString();
    m_fontSize = qBound(9, state.value("fontSize").toInt(14), 32);
    m_lastAgent = state.value("lastAgent").toString("claude");
    if (!knownAgent(m_lastAgent))
        m_lastAgent = QStringLiteral("claude");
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
                                    {"skipPermissions", session->skipPermissions()},
                                    {"conversation", session->conversation()}});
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

bool Backend::knownAgent(const QString &agent) {
    return agent == "claude" || agent == "agy" || agent == "codex";
}

// Where Codex keeps its conversations: $CODEX_HOME, else the Omarchy agent
// account's home, else ~/.codex.
QStringList Backend::codexSessionFolders() const {
    if (!m_codexFolders.isEmpty())
        return m_codexFolders;
    QString home = qEnvironmentVariable("CODEX_HOME");
    if (home.isEmpty() && !QStandardPaths::findExecutable("omarchy-agent-account-home").isEmpty()) {
        QProcess lookup;
        lookup.start("omarchy-agent-account-home", {"codex"});
        if (lookup.waitForFinished(2000) && lookup.exitCode() == 0)
            home = QString::fromLocal8Bit(lookup.readAllStandardOutput()).trimmed();
    }
    if (home.isEmpty())
        home = QDir::homePath() + "/.codex";
    m_codexFolders = {home + "/sessions", home + "/archived_sessions"};
    return m_codexFolders;
}

bool Backend::codexConversationExists(const QString &id) const {
    for (const QString &folder : codexSessionFolders()) {
        QDirIterator files(folder, {"rollout-*" + id + ".jsonl"}, QDir::Files, QDirIterator::Subdirectories);
        if (files.hasNext())
            return true;
    }
    return false;
}

void Backend::findCodexConversations() {
    if (m_codexStarted.isEmpty()) {
        m_codexWatch.stop();
        return;
    }
    QDateTime earliest = QDateTime::currentDateTimeUtc();
    for (const QDateTime &started : std::as_const(m_codexStarted))
        earliest = qMin(earliest, started);
    // A little slack for clocks that read files and clocks that write them.
    earliest = earliest.addSecs(-2);

    // Every conversation that began since the earliest waiting agent did,
    // oldest first, with the folder it began in.
    struct Found { QDateTime began; QString id, directory; };
    QList<Found> found;
    QSet<QString> taken;
    for (Session *session : std::as_const(m_sessions))
        if (!session->conversation().isEmpty())
            taken.insert(session->conversation());
    const QString folder = codexSessionFolders().first();
    // Sessions are filed by date, so only the days since then are read.
    for (QDate day = earliest.date().addDays(-1); day <= QDate::currentDate().addDays(1); day = day.addDays(1)) {
        QDir dated(folder + day.toString("/yyyy/MM/dd"));
        for (const QFileInfo &info : dated.entryInfoList({"rollout-*.jsonl"}, QDir::Files)) {
            if (info.lastModified().toUTC() < earliest)
                continue;
            QFile file(info.filePath());
            if (!file.open(QIODevice::ReadOnly))
                continue;
            const QJsonObject line = QJsonDocument::fromJson(file.readLine()).object();
            const QJsonObject meta = line.value("payload").toObject();
            const QString id = meta.value("id").toString();
            const QDateTime began = QDateTime::fromString(meta.value("timestamp").toString(), Qt::ISODateWithMs);
            if (line.value("type").toString() != "session_meta" || id.isEmpty() || taken.contains(id)
                || !began.isValid() || began < earliest)
                continue;
            found << Found{began, id, QFileInfo(meta.value("cwd").toString()).canonicalFilePath()};
        }
    }
    std::sort(found.begin(), found.end(), [](const Found &a, const Found &b) { return a.began < b.began; });

    // Agents claim them in the order they started; two that started in the
    // same millisecond, in the order they're listed.
    QList<Session *> waiting;
    for (Session *session : std::as_const(m_sessions))
        if (m_codexStarted.contains(session))
            waiting << session;
    std::stable_sort(waiting.begin(), waiting.end(),
                     [this](Session *a, Session *b) { return m_codexStarted.value(a) < m_codexStarted.value(b); });
    bool changed = false;
    for (Session *session : waiting) {
        const QDateTime started = m_codexStarted.value(session).addSecs(-2);
        const QString directory = QFileInfo(session->directory()).canonicalFilePath();
        for (qsizetype i = 0; i < found.size(); ++i) {
            if (found[i].began < started || found[i].directory != directory)
                continue;
            session->setConversation(found[i].id);
            session->setCommand(commandFor(session));
            m_codexStarted.remove(session);
            found.removeAt(i);
            changed = true;
            break;
        }
    }
    if (changed)
        m_saveLater.start();
    if (m_codexStarted.isEmpty())
        m_codexWatch.stop();
}
