#pragma once

#include <QCborArray>
#include <QCborMap>
#include <QDateTime>
#include <QHash>
#include <QObject>
#include <QPointer>
#include <QSet>
#include <QStringList>
#include <QTimer>

#include <functional>

#include "terminal.h"

class Channel;
class QLocalServer;

// crewd: the agents' terminals, kept running whether or not a window is open,
// and the list of them it remembers between runs. Windows connect to it, on
// this computer or over ssh, see the agents, and watch the ones they show.
class Daemon : public QObject {
    Q_OBJECT

public:
    // Tests give a temp state folder and socket, and a fake program in place
    // of each agent; normally each agent runs in the user's login shell, so
    // it finds the same PATH a terminal would.
    Daemon(const QString &stateDirectory, const QString &socketPath, const QHash<QString, QStringList> &programs = {},
           QObject *parent = nullptr);
    ~Daemon() override;

    // Listens on the socket. False, with what's wrong, when it can't, or when
    // another crewd already does.
    bool listen(QString *error = nullptr);
    QString socketPath() const { return m_socketPath; }

    // Quit by itself once nothing is running and no window has been
    // connected for this long; 0, the default, never does.
    void setIdleExit(int ms);

    // Serves a window that's already connected some other way: the tests,
    // and the window's own crewd when it's run without one (look mode).
    void serve(QIODevice *device);

    QList<Terminal *> terminals() const { return m_terminals; }
    Terminal *terminal(int index) const { return m_terminals.value(index); }
    QStringList recentDirectories() const { return m_recent; }

    // Starts an agent in a folder. Returns the new agent, or null with what's
    // wrong in `problem` ({code, arg}).
    Terminal *create(const QString &agent, const QString &directory, const QString &name, bool skipPermissions,
                     QCborMap *problem = nullptr);
    void close(Terminal *terminal);
    void restart(Terminal *terminal);
    void move(Terminal *terminal, int to);
    void stopAll();

    QStringList commandFor(Terminal *terminal) const;
    static bool knownAgent(const QString &agent);
    // Codex picks its own conversation id once something has been said.
    // crewd finds it in Codex's session files: the first one that starts in
    // the agent's folder after the agent did, and that no other agent has.
    // It runs every couple of seconds while a Codex agent has none yet.
    void findCodexConversations();

    // Paths as the user writes them: ~ for home, this computer's home.
    QString displayPath(const QString &path) const;
    QString expandPath(const QString &path) const;
    // The folders a partly typed path could go on to, for Tab in the dialog.
    QStringList completions(const QString &partial) const;

signals:
    // Nothing is running and no window is connected: time to go.
    void idle();
    // A window asked crewd to stop its agents and quit.
    void shutdownRequested();

private:
    // What one window hasn't yet seen of one terminal it watches.
    struct Watch {
        QSet<int> rows;
        QCborArray lines;
        bool cursor = false;
        bool size = false;
    };
    struct Client {
        Channel *channel = nullptr;
        bool greeted = false;
        QHash<Terminal *, Watch> watching;
        QPointer<Terminal> viewing;
    };

    Terminal *add(const QString &id, const QString &agent, const QString &directory, const QString &name,
                  bool skipPermissions);
    Terminal *byId(const QString &id) const;
    void handle(Client *client, const QCborMap &message);
    void drop(Client *client);
    void input(Terminal *terminal, const QCborMap &message);

    QCborMap meta(Terminal *terminal) const;
    QCborMap list() const;
    void broadcast(const QCborMap &message);
    void broadcastList();
    void broadcastMeta(Terminal *terminal);
    QCborMap snapshot(Terminal *terminal) const;
    // Marks what changed for every window watching the terminal, and sends
    // it at the next frame.
    void touch(Terminal *terminal, const std::function<void(Watch &)> &change);
    void flush();
    void checkIdle();

    void load();
    void save();
    void remember(const QString &directory);
    QStringList codexSessionFolders() const;
    bool codexConversationExists(const QString &id) const;

    QString m_stateFile;
    QString m_socketPath;
    QHash<QString, QStringList> m_programs;
    QLocalServer *m_server = nullptr;
    int m_lockFd = -1;
    QList<Client *> m_clients;
    QList<Terminal *> m_terminals;
    QHash<Terminal *, bool> m_restartPending;
    QStringList m_recent;
    QTimer m_saveLater;
    QTimer m_frame;
    QTimer m_idle;
    QHash<Terminal *, QDateTime> m_codexStarted;
    QTimer m_codexWatch;
    mutable QStringList m_codexFolders;
};
