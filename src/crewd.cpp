// crewd: keeps Crew's agents running in their terminals whether or not a
// window is open, on this computer or on one a window reaches over ssh.
//
//   crewd                serve in the foreground
//   crewd --stdio        relay stdin and stdout to the running crewd, starting
//                        one in the background first if there isn't one;
//                        this is what a window runs, locally or through ssh
//   crewd --stop         stop every agent and the crewd running them
//
// --socket PATH and --state DIR (or $CREW_SOCKET and $CREW_STATE) choose
// where it listens and where it keeps its agents.

#include <QCborMap>
#include <QCommandLineParser>
#include <QCryptographicHash>
#include <QStandardPaths>
#include <QCoreApplication>
#include <QDir>
#include <QElapsedTimer>
#include <QFileInfo>
#include <QFile>
#include <QLocalSocket>
#include <QSocketNotifier>
#include <QThread>
#include <QTimer>

#include <cerrno>
#include <csignal>
#include <fcntl.h>
#include <sys/wait.h>
#include <unistd.h>

#include "daemon.h"
#include "wire.h"

namespace {

// What --stdio holds for the window before it stops reading from crewd.
constexpr qint64 relayLimit = 1024 * 1024;

QByteArray encode(const QString &text) { return QFile::encodeName(text); }

// Whether a systemd user manager will outlive whatever started crewd: a
// desktop session's does, and so does a lingering user's on a server.
bool systemdOutlives() {
    // CREW_SCOPE=0 always starts it plainly: the tests do, so as to leave no
    // units behind.
    if (qEnvironmentVariable("CREW_SCOPE") == "0")
        return false;
    if (QStandardPaths::findExecutable("systemd-run").isEmpty() || qEnvironmentVariableIsEmpty("XDG_RUNTIME_DIR"))
        return false;
    if (!qEnvironmentVariableIsEmpty("WAYLAND_DISPLAY") || !qEnvironmentVariableIsEmpty("DISPLAY"))
        return true;
    return QFileInfo::exists("/var/lib/systemd/linger/" + qEnvironmentVariable("USER"));
}

// Starts `crewd --socket … --state …` on its own, outside this process's
// session, so it outlives the window or the ssh connection that started it.
// With `scoped`, systemd puts it in a scope of its own too: otherwise it
// would share the window's, and go with it if that were stopped.
void spawnDaemon(const QString &socket, const QString &state, bool scoped) {
    const QByteArray self = encode(QCoreApplication::applicationFilePath());
    const QByteArray socketArg = encode(socket), stateArg = encode(state);
    QDir().mkpath(state);
    const QByteArray log = encode(state + "/crewd.log");
    // One unit name to a socket, so two windows can't start two.
    const QByteArray unit = "crewd-" + QCryptographicHash::hash(socketArg, QCryptographicHash::Sha1).toHex().left(12);
    // Kept short: a fresh log each start once it passes a megabyte.
    if (QFileInfo(QFile::decodeName(log)).size() > 1024 * 1024)
        QFile::remove(QFile::decodeName(log));

    const pid_t child = ::fork();
    if (child < 0)
        return;
    if (child == 0) {
        ::setsid();
        if (::fork() != 0)
            _exit(0);
        const int null = ::open("/dev/null", O_RDONLY);
        const int out = ::open(log.constData(), O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (null >= 0)
            ::dup2(null, 0);
        if (out >= 0) {
            ::dup2(out, 1);
            ::dup2(out, 2);
        }
        if (scoped)
            ::execlp("systemd-run", "systemd-run", "--user", "--scope", "--quiet", "--collect", "--unit",
                     unit.constData(), "--", self.constData(), "--socket", socketArg.constData(), "--state",
                     stateArg.constData(), static_cast<char *>(nullptr));
        else
            ::execl(self.constData(), "crewd", "--socket", socketArg.constData(), "--state", stateArg.constData(),
                    static_cast<char *>(nullptr));
        _exit(127);
    }
    ::waitpid(child, nullptr, 0);
}

bool connectOrStart(QLocalSocket &socket, const QString &path, const QString &state) {
    socket.connectToServer(path);
    if (socket.waitForConnected(1000))
        return true;
    const auto wait = [&](int ms) {
        QElapsedTimer waited;
        waited.start();
        while (waited.elapsed() < ms) {
            socket.abort();
            socket.connectToServer(path);
            if (socket.waitForConnected(200))
                return true;
            QThread::msleep(50);
        }
        return false;
    };
    // In a scope of its own where systemd allows it; plainly when that
    // doesn't work out.
    if (systemdOutlives()) {
        spawnDaemon(path, state, true);
        if (wait(3000))
            return true;
    }
    spawnDaemon(path, state, false);
    return wait(5000);
}

int relay(const QString &path, const QString &state) {
    QLocalSocket socket;
    if (!connectOrStart(socket, path, state)) {
        fprintf(stderr, "crewd: couldn't start or reach crewd at %s\n", qPrintable(path));
        return 1;
    }
    ::fcntl(0, F_SETFL, ::fcntl(0, F_GETFL) | O_NONBLOCK);
    ::fcntl(1, F_SETFL, ::fcntl(1, F_GETFL) | O_NONBLOCK);
    socket.setReadBufferSize(relayLimit);

    QByteArray out;
    QSocketNotifier input(0, QSocketNotifier::Read), output(1, QSocketNotifier::Write);
    output.setEnabled(false);
    bool closing = false;

    const auto take = [&] {
        if (out.size() < relayLimit && socket.bytesAvailable() > 0)
            out += socket.read(relayLimit - out.size());
        output.setEnabled(!out.isEmpty());
    };
    QObject::connect(&socket, &QLocalSocket::readyRead, take);
    QObject::connect(&output, &QSocketNotifier::activated, [&] {
        while (!out.isEmpty()) {
            const ssize_t n = ::write(1, out.constData(), size_t(out.size()));
            if (n > 0) {
                out.remove(0, n);
                continue;
            }
            if (n < 0 && errno == EINTR)
                continue;
            if (n < 0 && errno == EAGAIN)
                break;
            QCoreApplication::exit(1);
            return;
        }
        take();
        if (closing && out.isEmpty())
            QCoreApplication::exit(1);
    });
    QObject::connect(&input, &QSocketNotifier::activated, [&] {
        char buffer[65536];
        for (;;) {
            const ssize_t n = ::read(0, buffer, sizeof buffer);
            if (n > 0) {
                socket.write(buffer, n);
                continue;
            }
            if (n < 0 && (errno == EINTR))
                continue;
            if (n < 0 && errno == EAGAIN)
                break;
            // The window, or ssh, has gone.
            socket.flush();
            QCoreApplication::exit(0);
            return;
        }
    });
    QObject::connect(&socket, &QLocalSocket::disconnected, [&] {
        closing = true;
        take();
        if (out.isEmpty())
            QCoreApplication::exit(1);
    });
    return QCoreApplication::exec();
}

int stop(const QString &path) {
    QLocalSocket socket;
    socket.connectToServer(path);
    if (!socket.waitForConnected(1000)) {
        fprintf(stderr, "crewd: nothing is running at %s\n", qPrintable(path));
        return 0;
    }
    Channel channel(&socket);
    channel.send({{"t", "hello"}, {"v", wire::protocolVersion}});
    channel.send({{"t", "shutdown"}});
    socket.flush();
    // crewd goes once its agents have.
    QObject::connect(&socket, &QLocalSocket::disconnected, [] { QCoreApplication::exit(0); });
    QTimer::singleShot(10000, [] { QCoreApplication::exit(1); });
    return QCoreApplication::exec();
}

int serve(const QString &path, const QString &state) {
    // $CREW_PROGRAM_CLAUDE, _AGY or _CODEX, when set, is a shell script run
    // in place of that agent: the tests use it, and it helps when debugging.
    QHash<QString, QStringList> programs;
    for (const QString &agent : {QStringLiteral("claude"), QStringLiteral("agy"), QStringLiteral("codex")})
        if (const QString script = qEnvironmentVariable(("CREW_PROGRAM_" + agent.toUpper()).toLatin1().constData());
            !script.isEmpty())
            programs.insert(agent, {"/bin/sh", "-c", script});
    Daemon daemon(state, path, programs);
    QString error;
    if (!daemon.listen(&error)) {
        fprintf(stderr, "crewd: %s\n", qPrintable(error));
        // Another crewd got there first, which is fine.
        return 0;
    }
    // Nothing left to keep: nothing running and no window to show it.
    daemon.setIdleExit(60 * 1000);
    QObject::connect(&daemon, &Daemon::idle, [] { QCoreApplication::quit(); });
    QObject::connect(&daemon, &Daemon::shutdownRequested, [&daemon] {
        // A moment for the agents to hear the hang-up; Terminal::stop kills
        // what's left after three seconds.
        auto *wait = new QTimer(&daemon);
        auto *since = new QElapsedTimer;
        since->start();
        QObject::connect(wait, &QTimer::timeout, [&daemon, since] {
            bool running = false;
            for (Terminal *terminal : daemon.terminals())
                running = running || terminal->running();
            if (!running || since->elapsed() > 4000) {
                delete since;
                QCoreApplication::quit();
            }
        });
        wait->start(100);
    });
    fprintf(stderr, "crewd: listening on %s (pid %d)\n", qPrintable(path), int(::getpid()));
    return QCoreApplication::exec();
}

} // namespace

int main(int argc, char *argv[]) {
    // A window or ssh that goes away mid-write shouldn't take crewd with it.
    ::signal(SIGPIPE, SIG_IGN);

    QCoreApplication app(argc, argv);
    app.setApplicationName("crewd");
    app.setApplicationVersion("0.2.0");

    QCommandLineParser parser;
    parser.setApplicationDescription("Keeps Crew's agents running.");
    parser.addHelpOption();
    parser.addVersionOption();
    const QCommandLineOption stdioOption("stdio", "Relay stdin and stdout to crewd, starting it if needed.");
    const QCommandLineOption stopOption("stop", "Stop every agent and crewd.");
    const QCommandLineOption socketOption("socket", "Where crewd listens.", "path", wire::defaultSocketPath());
    const QCommandLineOption stateOption("state", "Where crewd keeps its agents.", "folder",
                                         wire::defaultStateDirectory());
    parser.addOptions({stdioOption, stopOption, socketOption, stateOption});
    parser.process(app);

    const QString socket = parser.value(socketOption), state = parser.value(stateOption);
    if (parser.isSet(stdioOption))
        return relay(socket, state);
    if (parser.isSet(stopOption))
        return stop(socket);
    return serve(socket, state);
}
