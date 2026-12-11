#pragma once

#include <QDateTime>
#include <QHash>
#include <QObject>
#include <QStringList>
#include <QTimer>

#include "session.h"

// The list of agents in the sidebar, which one is shown, and what Crew
// remembers about them between runs.
class Backend : public QObject {
    Q_OBJECT
    Q_PROPERTY(QList<QObject *> sessions READ sessions NOTIFY sessionsChanged)
    Q_PROPERTY(int current READ current WRITE setCurrent NOTIFY currentChanged)
    Q_PROPERTY(QObject *currentSession READ currentSession NOTIFY currentChanged)
    Q_PROPERTY(int runningCount READ runningCount NOTIFY runningChanged)
    Q_PROPERTY(QStringList recentDirectories READ recentDirectories NOTIFY recentDirectoriesChanged)
    Q_PROPERTY(int fontSize READ fontSize WRITE setFontSize NOTIFY fontSizeChanged)
    Q_PROPERTY(QString lastAgent READ lastAgent NOTIFY lastAgentChanged)

public:
    // Tests give a temp state directory and run a fake program in place of
    // each agent; normally each agent runs in the user's login shell, so it
    // finds the same PATH a terminal would.
    explicit Backend(const QString &stateDirectory = {}, const QHash<QString, QStringList> &programs = {},
                     QObject *parent = nullptr);
    ~Backend() override;

    QList<QObject *> sessions() const;
    int current() const { return m_current; }
    void setCurrent(int index);
    QObject *currentSession() const;
    int runningCount() const;
    QStringList recentDirectories() const { return m_recent; }
    int fontSize() const { return m_fontSize; }
    void setFontSize(int size);
    QString lastAgent() const { return m_lastAgent; }

    // Starts an agent in a folder and shows it. Returns what's wrong, or an
    // empty string when it started. With skipPermissions the agent never
    // asks before it acts.
    Q_INVOKABLE QString create(const QString &agent, const QString &directory, const QString &name = {},
                               bool skipPermissions = false);
    Q_INVOKABLE void close(int index);
    Q_INVOKABLE void restart(int index);
    Q_INVOKABLE void rename(int index, const QString &name);
    Q_INVOKABLE void move(int from, int to);
    Q_INVOKABLE void next();
    Q_INVOKABLE void previous();
    Q_INVOKABLE void stopAll();

    // Paths as the user writes them: ~ for home.
    Q_INVOKABLE QString displayPath(const QString &path) const;
    Q_INVOKABLE QString expandPath(const QString &path) const;
    // The folders a partly typed path could go on to, for Tab in the dialog.
    Q_INVOKABLE QStringList completions(const QString &partial) const;

    QStringList commandFor(Session *session) const;
    // claude, agy or codex.
    static bool knownAgent(const QString &agent);
    // Codex picks its own conversation id once something has been said.
    // Crew finds it in Codex's session files: the first one that starts in
    // the agent's folder after the agent did, and that no other agent has.
    // It runs every couple of seconds while a Codex agent has none yet.
    void findCodexConversations();
    Session *session(int index) const { return m_sessions.value(index); }

signals:
    void sessionsChanged();
    void currentChanged();
    void runningChanged();
    void recentDirectoriesChanged();
    void fontSizeChanged();
    void lastAgentChanged();

private:
    Session *add(const QString &id, const QString &agent, const QString &directory, const QString &name,
                 bool skipPermissions);
    void load();
    void save();
    void remember(const QString &directory);
    QStringList codexSessionFolders() const;
    bool codexConversationExists(const QString &id) const;

    QString m_stateFile;
    QHash<QString, QStringList> m_programs;
    QList<Session *> m_sessions;
    QHash<Session *, bool> m_restartPending;
    int m_current = -1;
    QStringList m_recent;
    int m_fontSize = 14;
    QString m_lastAgent = QStringLiteral("claude");
    QTimer m_saveLater;
    QHash<Session *, QDateTime> m_codexStarted;
    QTimer m_codexWatch;
    mutable QStringList m_codexFolders;
    bool m_loading = false;
};
