#pragma once

#include <QCborMap>
#include <QHash>
#include <QObject>
#include <QPointer>
#include <QStringList>
#include <QTimer>

#include <functional>

class Channel;
class QIODevice;
class QLocalSocket;
class QProcess;
class Session;

// One computer's crewd, as a window sees it: the connection to it, the agents
// it runs, and the folders started there lately. This computer's is reached
// by running `crewd --stdio`; another's by running the same through ssh. When
// the connection drops it tries again, the agents' screens staying as they
// were meanwhile.
class Host : public QObject {
    Q_OBJECT
    // "local" for this computer; for another, how ssh reaches it (an alias
    // from ~/.ssh/config, or user@host).
    Q_PROPERTY(QString key READ key CONSTANT)
    Q_PROPERTY(QString name READ name NOTIFY nameChanged)
    Q_PROPERTY(bool local READ isLocal CONSTANT)
    // connecting, connected or offline.
    Q_PROPERTY(QString status READ status NOTIFY stateChanged)
    Q_PROPERTY(bool connected READ connected NOTIFY stateChanged)
    // Why it's offline, in words for the user.
    Q_PROPERTY(QString error READ error NOTIFY stateChanged)
    Q_PROPERTY(QStringList recentDirectories READ recentDirectories NOTIFY recentDirectoriesChanged)
    Q_PROPERTY(int sessionCount READ sessionCount NOTIFY sessionsChanged)

public:
    // Reaches crewd by running `command` and talking over its stdin and stdout.
    Host(const QString &key, const QStringList &command, QObject *parent = nullptr);
    // Reaches crewd straight over its socket: the tests, and look mode.
    static Host *overSocket(const QString &key, const QString &socketPath, QObject *parent = nullptr);
    ~Host() override;

    void start();
    Q_INVOKABLE void retry();

    QString key() const { return m_key; }
    QString name() const;
    bool isLocal() const { return m_key == QLatin1String("local"); }
    QString status() const { return m_status; }
    bool connected() const { return m_status == QLatin1String("connected"); }
    QString error() const { return m_error; }
    QStringList recentDirectories() const;
    int sessionCount() const { return int(m_sessions.size()); }
    QList<Session *> sessions() const { return m_sessions; }
    Session *session(const QString &id) const;
    QStringList command() const { return m_command; }

    // Paths as the user writes them on that computer: ~ for its home.
    Q_INVOKABLE QString displayPath(const QString &path) const;

    // Sent once connected; dropped while it isn't.
    void send(const QCborMap &message);
    // Sends a request and calls back with crewd's reply, or with {"lost":
    // true} when the connection goes first.
    void request(QCborMap message, const std::function<void(const QCborMap &)> &reply);

signals:
    void nameChanged();
    void stateChanged();
    void recentDirectoriesChanged();
    // The list of agents, or their order, has changed.
    void sessionsChanged();
    // Something about one agent has changed, such as whether it runs.
    void sessionChanged(Session *session);

private:
    void connectTo();
    void attachDevice(QIODevice *device);
    void received(const QCborMap &message);
    void lost(const QString &why);
    void setStatus(const QString &status, const QString &error = {});

    QString m_key;
    QStringList m_command;
    QString m_socketPath;
    QProcess *m_process = nullptr;
    QLocalSocket *m_socket = nullptr;
    Channel *m_channel = nullptr;
    QString m_status = QStringLiteral("connecting");
    QString m_error, m_hostName, m_home, m_stderr;
    bool m_incompatible = false;
    QStringList m_recent;
    QList<Session *> m_sessions;
    QHash<qint64, std::function<void(const QCborMap &)>> m_requests;
    qint64 m_nextRequest = 1;
    QTimer m_retry;
    int m_retryDelay = 500;
};
