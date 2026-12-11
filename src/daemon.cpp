#include "daemon.h"

#include "wire.h"

#include <QCborArray>
#include <QDir>
#include <QDirIterator>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalServer>
#include <QLocalSocket>
#include <QProcess>
#include <QSaveFile>
#include <QStandardPaths>
#include <QSysInfo>
#include <QUuid>

#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {

constexpr int recentLimit = 8;

// A window that has this much still to read gets nothing more until it has
// caught up; what changes meanwhile is sent as it stands then. On a slow link
// that skips the frames in between instead of queuing every one.
constexpr qint64 backlogLimit = 1024 * 1024;

// Lines of scrollback a window that has fallen behind may still be sent one
// by one; past this it gets the whole screen again instead.
constexpr int linesLimit = 1000;

QString shellQuote(const QString &text) {
    QString quoted = text;
    quoted.replace('\'', "'\\''");
    return '\'' + quoted + '\'';
}

QCborArray cursorOf(Terminal *terminal) {
    return {terminal->cursor().row, terminal->cursor().col, terminal->cursorVisible()};
}

} // namespace

Daemon::Daemon(const QString &stateDirectory, const QString &socketPath, const QHash<QString, QStringList> &programs,
               QObject *parent)
    : QObject(parent), m_stateFile(stateDirectory + "/sessions.json"), m_socketPath(socketPath), m_programs(programs) {
    // Saving waits for a quiet moment, so dragging through a rename or a
    // reorder writes the file once.
    m_saveLater.setSingleShot(true);
    m_saveLater.setInterval(200);
    connect(&m_saveLater, &QTimer::timeout, this, &Daemon::save);

    // What changed is sent at most once a frame.
    m_frame.setSingleShot(true);
    m_frame.setInterval(16);
    connect(&m_frame, &QTimer::timeout, this, &Daemon::flush);

    m_idle.setSingleShot(true);
    connect(&m_idle, &QTimer::timeout, this, [this] {
        bool running = false;
        for (Terminal *terminal : std::as_const(m_terminals))
            running = running || terminal->running();
        if (m_clients.isEmpty() && !running)
            emit idle();
    });

    m_codexWatch.setInterval(2000);
    connect(&m_codexWatch, &QTimer::timeout, this, &Daemon::findCodexConversations);
    load();
}

Daemon::~Daemon() {
    if (m_saveLater.isActive())
        save();
    for (Client *client : std::as_const(m_clients))
        delete client;
    m_clients.clear();
    if (m_server)
        QLocalServer::removeServer(m_socketPath);
    if (m_lockFd >= 0)
        ::close(m_lockFd);
}

bool Daemon::listen(QString *error) {
    const QString folder = QFileInfo(m_socketPath).path();
    QDir().mkpath(folder);
    ::chmod(QFile::encodeName(folder).constData(), 0700);

    // One crewd to a socket. The lock goes with the process, so a crewd that
    // crashed doesn't keep the next one out.
    m_lockFd = ::open(QFile::encodeName(m_socketPath + ".lock").constData(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (m_lockFd < 0 || ::flock(m_lockFd, LOCK_EX | LOCK_NB) != 0) {
        if (error)
            *error = QStringLiteral("another crewd is already running on %1").arg(m_socketPath);
        return false;
    }
    QLocalServer::removeServer(m_socketPath);
    m_server = new QLocalServer(this);
    m_server->setSocketOptions(QLocalServer::UserAccessOption);
    if (!m_server->listen(m_socketPath)) {
        if (error)
            *error = m_server->errorString();
        return false;
    }
    connect(m_server, &QLocalServer::newConnection, this, [this] {
        while (QLocalSocket *socket = m_server->nextPendingConnection())
            serve(socket);
    });
    return true;
}

void Daemon::setIdleExit(int ms) {
    m_idle.setInterval(ms);
    checkIdle();
}

void Daemon::serve(QIODevice *device) {
    auto *client = new Client;
    client->channel = new Channel(device, this);
    m_clients << client;
    connect(client->channel, &Channel::received, this, [this, client](const QCborMap &message) {
        if (m_clients.contains(client))
            handle(client, message);
    });
    connect(client->channel, &Channel::garbled, this, [this, client] { drop(client); });
    if (auto *socket = qobject_cast<QLocalSocket *>(device)) {
        connect(socket, &QLocalSocket::disconnected, this, [this, client] { drop(client); });
    } else {
        connect(device, &QIODevice::aboutToClose, this, [this, client] { drop(client); });
    }
    checkIdle();
}

void Daemon::drop(Client *client) {
    if (!m_clients.removeOne(client))
        return;
    if (client->viewing)
        client->viewing->removeViewer();
    QIODevice *device = client->channel->device();
    client->channel->deleteLater();
    if (qobject_cast<QLocalSocket *>(device))
        device->deleteLater();
    delete client;
    checkIdle();
}

void Daemon::checkIdle() {
    if (m_idle.interval() <= 0)
        return;
    bool running = false;
    for (Terminal *terminal : std::as_const(m_terminals))
        running = running || terminal->running();
    if (m_clients.isEmpty() && !running)
        m_idle.start();
    else
        m_idle.stop();
}

Terminal *Daemon::byId(const QString &id) const {
    for (Terminal *terminal : m_terminals)
        if (terminal->id() == id)
            return terminal;
    return nullptr;
}

void Daemon::handle(Client *client, const QCborMap &message) {
    const QString type = message.value("t").toString();
    if (type == "hello") {
        if (message.value("v").toInteger() != wire::protocolVersion) {
            client->channel->send({{"t", "incompatible"}, {"v", wire::protocolVersion}});
            return;
        }
        client->greeted = true;
        client->channel->send({{"t", "welcome"},
                               {"v", wire::protocolVersion},
                               {"host", QSysInfo::machineHostName()},
                               {"home", QDir::homePath()},
                               {"pid", qint64(::getpid())}});
        client->channel->send(list());
        return;
    }
    if (!client->greeted)
        return;

    const QCborValue request = message.value("r");
    Terminal *terminal = byId(message.value("id").toString());

    if (type == "create") {
        QCborMap problem;
        Terminal *made = create(message.value("agent").toString(), message.value("dir").toString(),
                                message.value("name").toString(), message.value("skip").toBool(), &problem);
        if (made)
            client->channel->send({{"t", "reply"}, {"r", request}, {"id", made->id()}});
        else
            client->channel->send({{"t", "reply"}, {"r", request}, {"problem", problem}});
    } else if (type == "complete") {
        client->channel->send({{"t", "reply"},
                               {"r", request},
                               {"list", QCborArray::fromStringList(completions(message.value("partial").toString()))}});
    } else if (type == "shutdown") {
        stopAll();
        emit shutdownRequested();
    } else if (!terminal) {
        return;
    } else if (type == "close") {
        close(terminal);
    } else if (type == "restart") {
        restart(terminal);
    } else if (type == "rename") {
        terminal->setName(message.value("name").toString());
    } else if (type == "move") {
        move(terminal, int(message.value("to").toInteger()));
    } else if (type == "attach") {
        // Started the first time a window shows it, at that window's size.
        terminal->attach(int(message.value("rows").toInteger()), int(message.value("cols").toInteger()));
        client->watching[terminal] = Watch();
        client->channel->send(snapshot(terminal));
    } else if (type == "detach") {
        client->watching.remove(terminal);
    } else if (type == "resize") {
        terminal->resize(int(message.value("rows").toInteger()), int(message.value("cols").toInteger()));
    } else if (type == "view") {
        if (client->viewing != terminal) {
            if (client->viewing)
                client->viewing->removeViewer();
            client->viewing = terminal;
            terminal->addViewer();
        }
    } else if (type == "unview") {
        if (client->viewing == terminal) {
            terminal->removeViewer();
            client->viewing = nullptr;
        }
    } else if (type == "input") {
        input(terminal, message);
    }
}

void Daemon::input(Terminal *terminal, const QCborMap &message) {
    if (!terminal->running())
        return;
    const auto mod = [](const QCborValue &value) { return VTermModifier(value.toInteger()); };
    if (message.contains(QStringLiteral("k"))) {
        const QCborArray k = message.value("k").toArray();
        terminal->key(VTermKey(k.at(0).toInteger()), mod(k.at(1)));
    } else if (message.contains(QStringLiteral("c"))) {
        const QCborArray c = message.value("c").toArray();
        terminal->character(uint32_t(c.at(0).toInteger()), mod(c.at(1)));
    } else if (message.contains(QStringLiteral("raw"))) {
        terminal->writeRaw(message.value("raw").toByteArray());
    } else if (message.contains(QStringLiteral("paste"))) {
        terminal->paste(message.value("paste").toString());
    } else if (message.contains(QStringLiteral("mm"))) {
        const QCborArray m = message.value("mm").toArray();
        terminal->mouseMove(int(m.at(0).toInteger()), int(m.at(1).toInteger()), mod(m.at(2)));
    } else if (message.contains(QStringLiteral("mb"))) {
        const QCborArray m = message.value("mb").toArray();
        terminal->mouseButton(int(m.at(0).toInteger()), m.at(1).toBool(), mod(m.at(2)));
    }
}

QCborMap Daemon::meta(Terminal *terminal) const {
    return {{"id", terminal->id()},
            {"agent", terminal->agent()},
            {"dir", terminal->directory()},
            {"name", terminal->name()},
            {"title", terminal->title()},
            {"skip", terminal->skipPermissions()},
            {"started", terminal->started()},
            {"running", terminal->running()},
            {"exit", terminal->exitCode()},
            {"problem", int(terminal->problem())},
            {"detail", terminal->problemDetail()},
            {"busy", terminal->busy()},
            {"attention", terminal->attention()}};
}

QCborMap Daemon::list() const {
    QCborArray sessions;
    for (Terminal *terminal : m_terminals)
        sessions.append(meta(terminal));
    return {{"t", "sessions"}, {"list", sessions}, {"recent", QCborArray::fromStringList(m_recent)}};
}

void Daemon::broadcast(const QCborMap &message) {
    for (Client *client : std::as_const(m_clients))
        if (client->greeted)
            client->channel->send(message);
}

void Daemon::broadcastList() { broadcast(list()); }

void Daemon::broadcastMeta(Terminal *terminal) {
    QCborMap message = meta(terminal);
    message.insert(QStringLiteral("t"), QStringLiteral("meta"));
    broadcast(message);
}

QCborMap Daemon::snapshot(Terminal *terminal) const {
    QCborArray scrollback, rows;
    for (int line = 0; line < terminal->scrollbackLines(); ++line) {
        const QVector<VTermScreenCell> cells = terminal->scrollbackLine(line);
        scrollback.append(wire::encodeRow(cells.constData(), int(cells.size())));
    }
    for (int row = 0; row < terminal->rows(); ++row) {
        const QVector<VTermScreenCell> cells = terminal->screenRow(row);
        rows.append(wire::encodeRow(cells.constData(), int(cells.size())));
    }
    return {{"t", "snapshot"},
            {"id", terminal->id()},
            {"size", QCborArray{terminal->rows(), terminal->cols()}},
            {"sb", scrollback},
            {"rows", rows},
            {"cur", cursorOf(terminal)},
            {"alt", terminal->altScreen()},
            {"mouse", terminal->mouseMode()}};
}

void Daemon::touch(Terminal *terminal, const std::function<void(Watch &)> &change) {
    bool any = false;
    for (Client *client : std::as_const(m_clients)) {
        auto it = client->watching.find(terminal);
        if (it == client->watching.end())
            continue;
        change(*it);
        any = true;
    }
    if (any && !m_frame.isActive())
        m_frame.start();
}

void Daemon::flush() {
    bool behind = false;
    for (Client *client : std::as_const(m_clients)) {
        for (auto it = client->watching.begin(); it != client->watching.end(); ++it) {
            Watch &watch = *it;
            if (watch.rows.isEmpty() && watch.lines.isEmpty() && !watch.cursor && !watch.size)
                continue;
            if (client->channel->backlog() > backlogLimit) {
                behind = true;
                break;
            }
            Terminal *terminal = it.key();
            // Too much scrollback went by while the window was behind: it
            // gets the whole screen again instead.
            if (watch.lines.size() == 1 && watch.lines.at(0).isString()) {
                client->channel->send(snapshot(terminal));
                watch = Watch();
                continue;
            }
            QCborMap update{{"t", "update"},
                            {"id", terminal->id()},
                            {"cur", cursorOf(terminal)},
                            {"alt", terminal->altScreen()},
                            {"mouse", terminal->mouseMode()},
                            {"sb", terminal->scrollbackLines()}};
            if (watch.size) {
                update.insert(QStringLiteral("size"), QCborArray{terminal->rows(), terminal->cols()});
                for (int row = 0; row < terminal->rows(); ++row)
                    watch.rows.insert(row);
            }
            if (!watch.lines.isEmpty())
                update.insert(QStringLiteral("lines"), watch.lines);
            if (!watch.rows.isEmpty()) {
                QList<int> sorted = watch.rows.values();
                std::sort(sorted.begin(), sorted.end());
                QCborArray rows;
                for (const int row : sorted) {
                    if (row < 0 || row >= terminal->rows())
                        continue;
                    const QVector<VTermScreenCell> cells = terminal->screenRow(row);
                    rows.append(QCborArray{row, wire::encodeRow(cells.constData(), int(cells.size()))});
                }
                update.insert(QStringLiteral("rows"), rows);
            }
            client->channel->send(update);
            watch = Watch();
        }
    }
    if (behind)
        m_frame.start(50);
    else
        m_frame.setInterval(16);
}

Terminal *Daemon::create(const QString &agent, const QString &directory, const QString &name, bool skipPermissions,
                         QCborMap *problem) {
    const auto fail = [problem](const QString &code, const QString &arg = {}) -> Terminal * {
        if (problem)
            *problem = {{"code", code}, {"arg", arg}};
        return nullptr;
    };
    if (!knownAgent(agent))
        return fail("agent");
    const QString path = expandPath(directory.trimmed().isEmpty() ? QStringLiteral("~") : directory);
    const QFileInfo info(path);
    if (!info.exists())
        return fail("missing", displayPath(path));
    if (!info.isDir())
        return fail("file", displayPath(path));

    Terminal *terminal = add(QUuid::createUuid().toString(QUuid::WithoutBraces), agent,
                             QDir::cleanPath(info.absoluteFilePath()), name, skipPermissions);
    remember(terminal->directory());
    broadcastList();
    m_saveLater.start();
    return terminal;
}

Terminal *Daemon::add(const QString &id, const QString &agent, const QString &directory, const QString &name,
                      bool skipPermissions) {
    auto *terminal = new Terminal(id, agent, directory, this);
    terminal->setSkipPermissions(skipPermissions);
    if (!name.trimmed().isEmpty())
        terminal->setName(name);
    terminal->setCommand(commandFor(terminal));
    connect(terminal, &Terminal::stateChanged, this, [this, terminal] {
        if (terminal->agent() == "codex" && terminal->conversation().isEmpty()) {
            if (terminal->running()) {
                m_codexStarted.insert(terminal, QDateTime::currentDateTimeUtc());
                m_codexWatch.start();
            } else if (m_codexStarted.contains(terminal)) {
                // Its last words may have been the first that were saved.
                findCodexConversations();
                m_codexStarted.remove(terminal);
            }
        }
        if (!terminal->running() && m_restartPending.take(terminal)) {
            terminal->setCommand(commandFor(terminal));
            terminal->start();
        }
        broadcastMeta(terminal);
        checkIdle();
    });
    connect(terminal, &Terminal::nameChanged, this, [this, terminal] {
        broadcastMeta(terminal);
        m_saveLater.start();
    });
    for (const auto signal : {&Terminal::titleChanged, &Terminal::busyChanged, &Terminal::attentionChanged})
        connect(terminal, signal, this, [this, terminal] { broadcastMeta(terminal); });

    connect(terminal, &Terminal::rowsChanged, this, [this, terminal](int from, int to) {
        touch(terminal, [from, to](Watch &watch) {
            for (int row = from; row < to; ++row)
                watch.rows.insert(row);
        });
    });
    connect(terminal, &Terminal::cursorChanged, this,
            [this, terminal] { touch(terminal, [](Watch &watch) { watch.cursor = true; }); });
    connect(terminal, &Terminal::resized, this,
            [this, terminal] { touch(terminal, [](Watch &watch) { watch.size = true; }); });
    // Scrollback goes as a list of what happened to it, in order: a line
    // pushed, -1 for the newest taken back, 0 for all of it cleared. A
    // string in place of the list means too much happened; send it all.
    const auto line = [](Watch &watch, const QCborValue &what) {
        if (watch.lines.size() == 1 && watch.lines.at(0).isString())
            return;
        if (watch.lines.size() >= linesLimit) {
            watch.lines = QCborArray{QStringLiteral("resync")};
            return;
        }
        watch.lines.append(what);
    };
    connect(terminal, &Terminal::linePushed, this, [this, terminal, line](const QVector<VTermScreenCell> &cells) {
        const QCborArray encoded = wire::encodeRow(cells.constData(), int(cells.size()));
        touch(terminal, [&](Watch &watch) { line(watch, encoded); });
    });
    connect(terminal, &Terminal::linePopped, this,
            [this, terminal, line] { touch(terminal, [&](Watch &watch) { line(watch, -1); }); });
    connect(terminal, &Terminal::scrollbackCleared, this,
            [this, terminal, line] { touch(terminal, [&](Watch &watch) { line(watch, 0); }); });
    connect(terminal, &Terminal::bell, this,
            [this, terminal] { broadcast({{"t", "bell"}, {"id", terminal->id()}}); });

    m_terminals << terminal;
    return terminal;
}

QStringList Daemon::commandFor(Terminal *terminal) const {
    if (m_programs.contains(terminal->agent()))
        return m_programs.value(terminal->agent());

    // Claude Code and Antigravity spell it the same way; Codex its own way.
    const QString flags = !terminal->skipPermissions() ? QString()
        : terminal->agent() == "codex" ? QStringLiteral(" --dangerously-bypass-approvals-and-sandbox")
                                       : QStringLiteral(" --dangerously-skip-permissions");
    QString script;
    if (terminal->agent() == "claude") {
        // Every Claude Code agent has its own conversation id, so each one
        // picks up its own conversation when crewd starts it again, even when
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
                     .arg(shellQuote(terminal->id()), flags);
    } else if (terminal->agent() == "codex" && !terminal->conversation().isEmpty()
               && codexConversationExists(terminal->conversation())) {
        script = QStringLiteral("exec codex resume %1%2\n").arg(shellQuote(terminal->conversation()), flags);
    } else {
        script = QStringLiteral("exec %1%2\n").arg(terminal->agent(), flags);
    }
    const QString shell = qEnvironmentVariable("SHELL", "/bin/bash");
    // A login, interactive shell reads the same profile and rc files a
    // terminal does, which is where tools like mise put the agents on PATH.
    // The script is POSIX sh, so it runs in sh when the login shell is fish.
    if (shell.endsWith("/fish"))
        return {shell, "-l", "-i", "-c", "exec sh -c " + shellQuote(script)};
    return {shell, "-l", "-i", "-c", script};
}

bool Daemon::knownAgent(const QString &agent) { return agent == "claude" || agent == "agy" || agent == "codex"; }

void Daemon::close(Terminal *terminal) {
    if (!m_terminals.removeOne(terminal))
        return;
    terminal->stop();
    m_restartPending.remove(terminal);
    m_codexStarted.remove(terminal);
    for (Client *client : std::as_const(m_clients)) {
        client->watching.remove(terminal);
        if (client->viewing == terminal)
            client->viewing = nullptr;
    }
    // It goes once the process has had a moment to hear the hang-up.
    terminal->disconnect(this);
    terminal->setParent(nullptr);
    QTimer::singleShot(4000, terminal, &QObject::deleteLater);
    broadcastList();
    m_saveLater.start();
    checkIdle();
}

void Daemon::restart(Terminal *terminal) {
    if (terminal->running()) {
        m_restartPending.insert(terminal, true);
        terminal->stop();
        return;
    }
    terminal->setCommand(commandFor(terminal));
    terminal->start();
}

void Daemon::move(Terminal *terminal, int to) {
    const int from = int(m_terminals.indexOf(terminal));
    to = qBound(0, to, int(m_terminals.size()) - 1);
    if (from < 0 || from == to)
        return;
    m_terminals.move(from, to);
    broadcastList();
    m_saveLater.start();
}

void Daemon::stopAll() {
    for (Terminal *terminal : std::as_const(m_terminals))
        terminal->stop();
}

QString Daemon::displayPath(const QString &path) const {
    const QString home = QDir::homePath();
    if (path == home)
        return QStringLiteral("~");
    if (path.startsWith(home + '/'))
        return '~' + path.mid(home.size());
    return path;
}

QString Daemon::expandPath(const QString &path) const {
    const QString trimmed = path.trimmed();
    if (trimmed == "~")
        return QDir::homePath();
    if (trimmed.startsWith("~/"))
        return QDir::homePath() + trimmed.mid(1);
    if (QDir::isRelativePath(trimmed))
        return QDir::home().absoluteFilePath(trimmed);
    return trimmed;
}

QStringList Daemon::completions(const QString &partial) const {
    const QString expanded = expandPath(partial.isEmpty() ? QStringLiteral("~/") : partial);
    const bool inside = partial.isEmpty() || partial.endsWith('/');
    const QString folder = inside ? expanded : QFileInfo(expanded).path();
    const QString prefix = inside ? QString() : QFileInfo(expanded).fileName();
    QStringList found;
    const auto entries =
        QDir(folder).entryInfoList(QDir::Dirs | QDir::Hidden | QDir::NoDotAndDotDot, QDir::Name | QDir::IgnoreCase);
    for (const QFileInfo &entry : entries) {
        // Hidden folders only when the user has started typing one.
        if (entry.fileName().startsWith('.') && !prefix.startsWith('.'))
            continue;
        if (entry.fileName().startsWith(prefix, Qt::CaseInsensitive))
            found << displayPath(entry.absoluteFilePath()) + '/';
    }
    return found;
}

void Daemon::remember(const QString &directory) {
    m_recent.removeAll(directory);
    m_recent.prepend(directory);
    while (m_recent.size() > recentLimit)
        m_recent.removeLast();
}

void Daemon::load() {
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
        Terminal *terminal = add(id.isEmpty() ? QUuid::createUuid().toString(QUuid::WithoutBraces) : id, agent,
                                 directory, entry.value("name").toString(), entry.value("skipPermissions").toBool());
        if (const QString conversation = entry.value("conversation").toString(); !conversation.isEmpty()) {
            terminal->setConversation(conversation);
            terminal->setCommand(commandFor(terminal));
        }
    }
    for (const QJsonValue &value : state.value("recent").toArray())
        if (!value.toString().isEmpty())
            m_recent << value.toString();
}

void Daemon::save() {
    // What the window kept here before it had a file of its own stays, so a
    // window that hasn't moved it yet still finds it.
    QJsonObject state;
    {
        QFile file(m_stateFile);
        if (file.open(QIODevice::ReadOnly))
            state = QJsonDocument::fromJson(file.readAll()).object();
    }
    QJsonArray sessions;
    for (Terminal *terminal : std::as_const(m_terminals)) {
        sessions.append(QJsonObject{{"id", terminal->id()},
                                    {"agent", terminal->agent()},
                                    {"directory", terminal->directory()},
                                    {"name", terminal->name()},
                                    {"skipPermissions", terminal->skipPermissions()},
                                    {"conversation", terminal->conversation()}});
    }
    state.insert("sessions", sessions);
    state.insert("recent", QJsonArray::fromStringList(m_recent));
    QDir().mkpath(QFileInfo(m_stateFile).path());
    QSaveFile file(m_stateFile);
    file.setDirectWriteFallback(false);
    if (file.open(QIODevice::WriteOnly)) {
        file.write(QJsonDocument(state).toJson());
        file.commit();
    }
}

// Where Codex keeps its conversations: $CODEX_HOME, else the Omarchy agent
// account's home, else ~/.codex.
QStringList Daemon::codexSessionFolders() const {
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

bool Daemon::codexConversationExists(const QString &id) const {
    for (const QString &folder : codexSessionFolders()) {
        QDirIterator files(folder, {"rollout-*" + id + ".jsonl"}, QDir::Files, QDirIterator::Subdirectories);
        if (files.hasNext())
            return true;
    }
    return false;
}

void Daemon::findCodexConversations() {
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
    struct Found {
        QDateTime began;
        QString id, directory;
    };
    QList<Found> found;
    QSet<QString> taken;
    for (Terminal *terminal : std::as_const(m_terminals))
        if (!terminal->conversation().isEmpty())
            taken.insert(terminal->conversation());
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
    QList<Terminal *> waiting;
    for (Terminal *terminal : std::as_const(m_terminals))
        if (m_codexStarted.contains(terminal))
            waiting << terminal;
    std::stable_sort(waiting.begin(), waiting.end(),
                     [this](Terminal *a, Terminal *b) { return m_codexStarted.value(a) < m_codexStarted.value(b); });
    bool changed = false;
    for (Terminal *terminal : waiting) {
        const QDateTime started = m_codexStarted.value(terminal).addSecs(-2);
        const QString directory = QFileInfo(terminal->directory()).canonicalFilePath();
        for (qsizetype i = 0; i < found.size(); ++i) {
            if (found[i].began < started || found[i].directory != directory)
                continue;
            terminal->setConversation(found[i].id);
            terminal->setCommand(commandFor(terminal));
            m_codexStarted.remove(terminal);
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
