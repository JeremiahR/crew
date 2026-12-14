// crewd: keeps Crew's agents running in their terminals whether or not a
// window is open, on this computer or on one a window reaches over ssh.
//
//   crewd                serve in the foreground
//   crewd --stdio        relay stdin and stdout to the running crewd, starting
//                        one in the background first if there isn't one;
//                        this is what a window runs, locally or through ssh
//   crewd --stop         stop every agent and the crewd running them
//   crewd --hook STATE [KIND]
//                        tell crewd what the agent in $CREW_SESSION is doing;
//                        Claude Code's hooks run it
//
// --socket PATH and --state DIR (or $CREW_SOCKET and $CREW_STATE) choose
// where it listens and where it keeps its agents.
//
// It's plain C++ with libvterm and nothing else, so one static binary runs
// on any Linux, and it builds anywhere there's a C++ compiler.

#include "config.h"
#include "observer.h"
#include "daemon.h"
#include "protocol.h"
#include "system.h"

#include <cerrno>
#include <csignal>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#ifdef __APPLE__
#include <climits>
#include <mach-o/dyld.h>
#endif

using namespace crewd;

namespace {

// What --stdio holds for the window before it stops reading from crewd.
constexpr size_t relayLimit = 1024 * 1024;

std::string defaultSocketPath() {
    if (const std::string path = env("CREW_SOCKET"); !path.empty())
        return path;
    const std::string runtime = env("XDG_RUNTIME_DIR");
    const std::string folder = runtime.empty() ? "/tmp/crew-" + std::to_string(::getuid()) : runtime + "/crew";
    return folder + "/crewd.sock";
}

std::string defaultStateDirectory() {
    if (const std::string path = env("CREW_STATE"); !path.empty())
        return path;
    return homePath() + "/.config/crew";
}

// This program's own path, to start it again as the daemon.
std::string executablePath(const char *argv0) {
#ifdef __APPLE__
    char path[PATH_MAX];
    uint32_t size = sizeof path;
    if (_NSGetExecutablePath(path, &size) == 0)
        if (const std::string real = canonicalPath(path); !real.empty())
            return real;
#else
    // Linux names it here; other systems fall through to argv[0].
    if (const std::string real = canonicalPath("/proc/self/exe"); !real.empty())
        return real;
#endif
    const std::string name = argv0;
    if (name.find('/') != std::string::npos)
        return canonicalPath(name).empty() ? name : canonicalPath(name);
    const std::string found = findExecutable(name);
    return found.empty() ? name : found;
}

// A short name for the socket, the same each time: 64-bit FNV-1a, in hex.
std::string unitName(const std::string &socket) {
    uint64_t hash = 14695981039346656037ull;
    for (const char c : socket) {
        hash ^= uint8_t(c);
        hash *= 1099511628211ull;
    }
    char hex[17];
    std::snprintf(hex, sizeof hex, "%016llx", static_cast<unsigned long long>(hash));
    return "crewd-" + std::string(hex, 12);
}

// Whether a systemd user manager will outlive whatever started crewd: a
// desktop session's does, and so does a lingering user's on a server.
bool systemdOutlives() {
    // CREW_SCOPE=0 always starts it plainly: the tests do, so as to leave no
    // units behind.
    if (env("CREW_SCOPE") == "0")
        return false;
    if (findExecutable("systemd-run").empty() || env("XDG_RUNTIME_DIR").empty())
        return false;
    if (!env("WAYLAND_DISPLAY").empty() || !env("DISPLAY").empty())
        return true;
    return exists("/var/lib/systemd/linger/" + env("USER"));
}

// Starts `crewd --socket … --state …` on its own, outside this process's
// session, so it outlives the window or the ssh connection that started it.
// With `scoped`, systemd puts it in a scope of its own too: otherwise it
// would share the window's, and go with it if that were stopped.
void spawnDaemon(const std::string &self, const std::string &socket, const std::string &state, bool scoped) {
    makePath(state);
    const std::string log = state + "/crewd.log";
    const std::string unit = unitName(socket);
    // Kept short: a fresh log each start once it passes a megabyte.
    if (fileSize(log) > 1024 * 1024)
        ::unlink(log.c_str());

    const pid_t child = ::fork();
    if (child < 0)
        return;
    if (child == 0) {
        ::setsid();
        if (::fork() != 0)
            _exit(0);
        const int null = ::open("/dev/null", O_RDONLY);
        const int out = ::open(log.c_str(), O_WRONLY | O_CREAT | O_APPEND, 0600);
        if (null >= 0)
            ::dup2(null, 0);
        if (out >= 0) {
            ::dup2(out, 1);
            ::dup2(out, 2);
        }
        if (scoped)
            ::execlp("systemd-run", "systemd-run", "--user", "--scope", "--quiet", "--collect", "--unit", unit.c_str(),
                     "--", self.c_str(), "--socket", socket.c_str(), "--state", state.c_str(),
                     static_cast<char *>(nullptr));
        else
            ::execl(self.c_str(), "crewd", "--socket", socket.c_str(), "--state", state.c_str(),
                    static_cast<char *>(nullptr));
        _exit(127);
    }
    while (::waitpid(child, nullptr, 0) < 0 && errno == EINTR) {
    }
}

int connectTo(const std::string &path) {
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    if (path.size() >= sizeof address.sun_path)
        return -1;
    std::memcpy(address.sun_path, path.c_str(), path.size() + 1);
    const int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0)
        return -1;
    if (::connect(fd, reinterpret_cast<sockaddr *>(&address), sizeof address) != 0) {
        ::close(fd);
        return -1;
    }
#ifdef SO_NOSIGPIPE
    const int on = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
#endif
    return fd;
}

int connectOrStart(const std::string &self, const std::string &path, const std::string &state) {
    if (const int fd = connectTo(path); fd >= 0)
        return fd;
    const auto wait = [&](int ms) {
        for (int waited = 0; waited < ms; waited += 50) {
            if (const int fd = connectTo(path); fd >= 0)
                return fd;
            ::usleep(50 * 1000);
        }
        return -1;
    };
    // In a scope of its own where systemd allows it; plainly when that
    // doesn't work out.
    if (systemdOutlives()) {
        spawnDaemon(self, path, state, true);
        if (const int fd = wait(3000); fd >= 0)
            return fd;
    }
    spawnDaemon(self, path, state, false);
    return wait(5000);
}

void setNonblocking(int fd) { ::fcntl(fd, F_SETFL, ::fcntl(fd, F_GETFL) | O_NONBLOCK); }

// Writes what it can; false once the other end has gone.
bool drain(int fd, std::string &buffer, bool socket) {
    while (!buffer.empty()) {
#ifdef MSG_NOSIGNAL
        const ssize_t n = socket ? ::send(fd, buffer.data(), buffer.size(), MSG_NOSIGNAL)
                                 : ::write(fd, buffer.data(), buffer.size());
#else
        (void)socket;
        const ssize_t n = ::write(fd, buffer.data(), buffer.size());
#endif
        if (n > 0) {
            buffer.erase(0, size_t(n));
            continue;
        }
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            return true;
        return false;
    }
    return true;
}

// Reads what there is; false at the end.
bool fill(int fd, std::string &buffer, size_t limit) {
    char chunk[65536];
    while (buffer.size() < limit) {
        const ssize_t n = ::read(fd, chunk, std::min(sizeof chunk, limit - buffer.size()));
        if (n > 0) {
            buffer.append(chunk, size_t(n));
            continue;
        }
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            return true;
        return false;
    }
    return true;
}

int relay(const std::string &self, const std::string &path, const std::string &state) {
    const int sock = connectOrStart(self, path, state);
    if (sock < 0) {
        std::fprintf(stderr, "crewd: couldn't start or reach crewd at %s\n", path.c_str());
        return 1;
    }
    setNonblocking(0);
    setNonblocking(1);
    setNonblocking(sock);

    // Window to crewd, and crewd to window; each side stops reading while
    // the other hasn't caught up.
    std::string up, down;
    bool inputOpen = true, crewdOpen = true;
    for (;;) {
        // A descriptor with nothing to wait for is left out (-1), so a closed
        // one doesn't wake the loop over and over.
        pollfd fds[3] = {
            {inputOpen && up.size() < relayLimit ? 0 : -1, POLLIN, 0},
            {!down.empty() ? 1 : -1, POLLOUT, 0},
            {sock, short((crewdOpen && down.size() < relayLimit ? POLLIN : 0) | (!up.empty() ? POLLOUT : 0)), 0},
        };
        if (::poll(fds, 3, -1) < 0) {
            if (errno == EINTR)
                continue;
            return 1;
        }
        if (fds[0].revents) {
            // The window, or ssh, has gone: what it sent still goes to crewd.
            if (!fill(0, up, relayLimit))
                inputOpen = false;
        }
        if (fds[2].revents & (POLLIN | POLLHUP | POLLERR)) {
            if (crewdOpen && down.size() < relayLimit && !fill(sock, down, relayLimit))
                crewdOpen = false;
        }
        if (!up.empty() && !drain(sock, up, true))
            return 1;
        if (!down.empty() && !drain(1, down, false))
            return 1;
        if (!inputOpen && up.empty())
            return 0;
        if (!crewdOpen && down.empty())
            return 1;
    }
}

std::string frame(const Value &message) {
    const std::string body = message.toCbor();
    const uint32_t n = uint32_t(body.size());
    const char head[4] = {char(n >> 24), char(n >> 16), char(n >> 8), char(n)};
    return std::string(head, 4) + body;
}

int stop(const std::string &path) {
    const int sock = connectTo(path);
    if (sock < 0) {
        std::fprintf(stderr, "crewd: nothing is running at %s\n", path.c_str());
        return 0;
    }
    // A crewd from before 0.3 only stops once greeted; later ones stop for
    // this whatever version the hello names.
    std::string out = frame(Value::map({{"t", "hello"}, {"v", protocolVersion}}))
                    + frame(Value::map({{"t", "shutdown"}}));
    if (!drain(sock, out, true))
        return 1;
    // crewd goes once its agents have: wait for it to hang up.
    for (int waited = 0; waited < 10000;) {
        pollfd fd{sock, POLLIN, 0};
        const int ready = ::poll(&fd, 1, 100);
        waited += 100;
        if (ready <= 0)
            continue;
        char chunk[65536];
        const ssize_t n = ::read(sock, chunk, sizeof chunk);
        if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
            ::close(sock);
            return 0;
        }
    }
    ::close(sock);
    return 1;
}

// Waits up to `ms` for the descriptor to be ready; false when it isn't.
bool waitFor(int fd, short events, int ms) {
    pollfd p{fd, events, 0};
    for (;;) {
        const int ready = ::poll(&p, 1, ms);
        if (ready < 0 && errno == EINTR)
            continue;
        return ready > 0;
    }
}

// `crewd --hook STATE [KIND]`: a Claude Code hook telling crewd what the
// agent is doing. It sends crewd one message and goes, quickly and quietly
// whatever happens: an agent mustn't wait on it or see it fail.
int hook(const std::string &state, const std::string &kind) {
    // Never longer than this, whatever hangs.
    ::alarm(2);
    // Bound memory, but keep draining large tool events.
    std::string payload;
    bool oversized = false;
    setNonblocking(0);
    for (int64_t until = nowMs() + 1000; nowMs() < until;) {
        if (!waitFor(0, POLLIN, int(until - nowMs())))
            break;
        char chunk[65536];
        const ssize_t n = ::read(0, chunk, sizeof chunk);
        if (n > 0 && !oversized && (state == "blocked" || state == "working")) {
            oversized = payload.size() + size_t(n) > 65536;
            if (!oversized)
                payload.append(chunk, size_t(n));
        }
        if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN))
            break;
    }
    const std::string id = env("CREW_SESSION"), path = env("CREW_SOCKET");
    if (id.empty() || path.empty())
        return 0;
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    if (path.size() >= sizeof address.sun_path)
        return 0;
    std::memcpy(address.sun_path, path.c_str(), path.size() + 1);
    const int sock = ::socket(AF_UNIX, SOCK_STREAM, 0);
    if (sock < 0)
        return 0;
#ifdef SO_NOSIGPIPE
    const int on = 1;
    ::setsockopt(sock, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
#endif
    setNonblocking(sock);
    if (::connect(sock, reinterpret_cast<sockaddr *>(&address), sizeof address) != 0
        && !((errno == EINPROGRESS || errno == EAGAIN) && waitFor(sock, POLLOUT, 1000))) {
        ::close(sock);
        return 0;
    }
    const auto event = oversized ? Value() : Value::fromJson(payload);
    const auto summary = hookSummary(event, kind);
    const auto &name = event["tool_name"].toString();
    const auto tool = event["hook_event_name"].toString() == "PostToolUse"
        ? (name.size() <= 64 ? name : "other") : std::string();
    std::string out = frame(Value::map({{"t", "hook"}, {"id", id}, {"state", state}, {"kind", kind},
                                        {"msg", summary}, {"tool", tool}}));
    for (int64_t until = nowMs() + 1000; !out.empty() && nowMs() < until;) {
        if (!drain(sock, out, true) || (!out.empty() && !waitFor(sock, POLLOUT, int(until - nowMs()))))
            break;
    }
    ::close(sock);
    return 0;
}

// One local CBOR request, without starting a daemon or attaching a viewer.
bool oneShotRequest(const std::string &socketPath, const Value &req, Value *reply) {
    const int sock = connectTo(socketPath);
    if (sock < 0)
        return false;
    setNonblocking(sock);
    std::string out = frame(req);
    for (int64_t until = nowMs() + 3000; !out.empty() && nowMs() < until;) {
        if (!drain(sock, out, true) || (!out.empty() && !waitFor(sock, POLLOUT, int(until - nowMs())))) {
            ::close(sock);
            return false;
        }
    }
    if (!out.empty()) {
        ::close(sock);
        return false;
    }
    std::string in;
    for (int64_t until = nowMs() + 6000; nowMs() < until;) {
        if (in.size() >= 4) {
            const uint32_t len = (uint32_t(uint8_t(in[0])) << 24) | (uint32_t(uint8_t(in[1])) << 16)
                               | (uint32_t(uint8_t(in[2])) << 8) | uint32_t(uint8_t(in[3]));
            if (len > frameLimit) {
                ::close(sock);
                return false;
            }
            if (in.size() >= 4 + len) {
                bool ok = false;
                Value parsed = Value::fromCbor(in.substr(4, len), &ok);
                ::close(sock);
                if (!ok)
                    return false;
                *reply = std::move(parsed);
                return true;
            }
        }
        if (!waitFor(sock, POLLIN, int(until - nowMs())))
            break;
        char chunk[65536];
        const ssize_t n = ::read(sock, chunk, sizeof chunk);
        if (n > 0)
            in.append(chunk, size_t(n));
        else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK))
            break;
    }
    ::close(sock);
    return false;
}

int runConfigCli(const std::string &socketPath, const std::string &stateDir, const std::vector<std::string> &args) {
    const auto printUsage = [](FILE *out) {
        std::fprintf(out,
                     "Usage:\n"
                     "  crewd --config get [desktop|ios] [key]\n"
                     "  crewd --config set <desktop|ios> <key> <value>\n"
                     "  crewd --config path [desktop|ios]\n"
                     "  crewd --config schema\n");
    };
    if (args.empty() || args[0] == "--help" || args[0] == "-h" || args[0] == "help") {
        printUsage(stdout);
        return 0;
    }
    const std::string &cmd = args[0];
    if (cmd == "schema") {
        std::printf("%s\n", config::schema().toJson().c_str());
        return 0;
    }
    if (cmd == "path") {
        if (args.size() >= 2) {
            if (!config::validTarget(args[1])) {
                std::fprintf(stderr, "crewd --config: target must be 'desktop' or 'ios'\n");
                return 2;
            }
            std::printf("%s\n", config::filePath(stateDir, args[1]).c_str());
        } else {
            const Value paths = Value::map({
                {"desktop", config::filePath(stateDir, "desktop")},
                {"ios", config::filePath(stateDir, "ios")},
            });
            std::printf("%s\n", paths.toJson().c_str());
        }
        return 0;
    }
    if (cmd == "get" || cmd == "list") {
        const std::string target = args.size() >= 2 ? args[1] : "all";
        const std::string key = args.size() >= 3 ? args[2] : "";
        Value req = Value::map({{"t", "config"}, {"r", int64_t(1)}, {"action", "get"}, {"target", target}});
        if (!key.empty())
            req.insert("key", key);
        Value reply;
        if (!oneShotRequest(socketPath, req, &reply)) {
            if (target == "all") {
                reply = Value::map({
                    {"ok", true},
                    {"config", Value::map({
                        {"desktop", config::readFile(stateDir, "desktop")},
                        {"ios", config::readFile(stateDir, "ios")},
                    })},
                });
            } else if (!config::validTarget(target)) {
                std::fprintf(stderr, "crewd --config: target must be 'desktop', 'ios', or 'all'\n");
                return 2;
            } else {
                const Value doc = config::readFile(stateDir, target);
                if (!key.empty()) {
                    Value found;
                    if (!config::getKey(doc, key, &found)) {
                        std::fprintf(stderr, "crewd --config: no key '%s' in %s config\n", key.c_str(), target.c_str());
                        return 1;
                    }
                    reply = Value::map({{"ok", true}, {"value", found}});
                } else {
                    reply = Value::map({{"ok", true}, {"config", doc}});
                }
            }
        }
        if (!reply["ok"].toBool()) {
            std::fprintf(stderr, "crewd --config: %s\n", reply["error"].toString().c_str());
            return 1;
        }
        const Value &out = reply.contains("value") ? reply["value"] : reply["config"];
        std::printf("%s\n", out.toJson().c_str());
        return 0;
    }
    if (cmd == "set") {
        if (args.size() < 4) {
            std::fprintf(stderr, "crewd --config: set requires <desktop|ios> <key> <value>\n");
            return 2;
        }
        const std::string &target = args[1];
        const std::string &key = args[2];
        const Value val = config::parseCliValue(args[3]);
        Value req = Value::map({
            {"t", "config"},
            {"r", int64_t(1)},
            {"action", "set"},
            {"target", target},
            {"key", key},
            {"value", val},
        });
        Value reply;
        if (!oneShotRequest(socketPath, req, &reply)) {
            if (!config::validTarget(target)) {
                std::fprintf(stderr, "crewd --config: target must be 'desktop' or 'ios'\n");
                return 2;
            }
            Value doc = config::readFile(stateDir, target);
            std::string error;
            if (!config::setKey(target, doc, key, val, &error) || !config::writeFile(stateDir, target, doc, &error)) {
                std::fprintf(stderr, "crewd --config: %s\n", error.c_str());
                return 1;
            }
            reply = Value::map({{"ok", true}, {"config", doc}});
        }
        if (!reply["ok"].toBool()) {
            std::fprintf(stderr, "crewd --config: %s\n", reply["error"].toString().c_str());
            return 1;
        }
        std::printf("%s\n", reply["config"].toJson().c_str());
        return 0;
    }
    std::fprintf(stderr, "crewd --config: unknown subcommand '%s'\n", cmd.c_str());
    printUsage(stderr);
    return 2;
}

int serve(const std::string &path, const std::string &state, const std::string &self) {
    if (env("CREW_SCOPE") != "0")
        config::installAgentSkill(homePath());
    // $CREW_PROGRAM_CLAUDE, _AGY or _CODEX, when set, is a shell script run
    // in place of that agent: the tests use it, and it helps when debugging.
    std::map<std::string, Strings> programs;
    for (const char *agent : {"claude", "agy", "codex"}) {
        std::string name = std::string("CREW_PROGRAM_") + agent;
        for (char &c : name)
            c = char(c >= 'a' && c <= 'z' ? c - 'a' + 'A' : c);
        if (const std::string script = env(name.c_str()); !script.empty())
            programs[agent] = {"/bin/sh", "-c", script};
    }
    Daemon daemon(state, path, programs);
    daemon.setHookProgram(self);
    std::string error;
    if (!daemon.listen(&error)) {
        std::fprintf(stderr, "crewd: %s\n", error.c_str());
        // Another crewd got there first, which is fine.
        return 0;
    }
    Loop &loop = Loop::instance();
    // Nothing left to keep: nothing running and no window to show it.
    daemon.setIdleExit(60 * 1000);
    daemon.onIdle = [&loop] { loop.quit(0); };
    Timer waitForAgents;
    int64_t since = 0;
    daemon.onShutdown = [&] {
        // A moment for the agents to hear the hang-up; Terminal::stop kills
        // what's left after three seconds.
        since = nowMs();
        waitForAgents.setCallback([&] {
            if (!daemon.anyRunning() || nowMs() - since > 4000)
                loop.quit(0);
        });
        waitForAgents.start(100);
    };
    std::fprintf(stderr, "crewd %s: listening on %s (pid %d)\n", version, path.c_str(), int(::getpid()));
    return loop.run();
}

void usage(FILE *out) {
    std::fprintf(out,
                 "Usage: crewd [--stdio | --stop] [--socket PATH] [--state FOLDER]\n"
                 "       crewd --observe          Print recent activity without terminal content.\n"
                 "       crewd --capture-prompt ID   Print a redacted prompt layout for tests.\n"
                 "       crewd --hook STATE [KIND]\n"
                 "       crewd --config <get|set|path|schema> [ARGS...]\n"
                 "Keeps Crew's agents running.\n\n"
                 "  --stdio          Relay stdin and stdout to crewd, starting it if needed.\n"
                 "  --stop           Stop every agent and crewd.\n"
                 "  --hook STATE     Tell crewd what the agent in $CREW_SESSION is doing.\n"
                 "  --config CMD     Read or update Crew desktop/iOS configuration.\n"
                 "  --socket PATH    Where crewd listens.\n"
                 "  --state FOLDER   Where crewd keeps its agents.\n"
                 "  --version        Show crewd's version.\n");
}

} // namespace

int main(int argc, char *argv[]) {
    // A window or ssh that goes away mid-write shouldn't take crewd with it.
    ::signal(SIGPIPE, SIG_IGN);

    // Before anything else: it has to be quick.
    if (argc >= 3 && std::string(argv[1]) == "--hook")
        return hook(argv[2], argc >= 4 ? argv[3] : "");

    std::string socket = defaultSocketPath(), state = defaultStateDirectory();
    bool stdio = false, stopping = false, configMode = false, observe = false;
    std::string capture;
    std::vector<std::string> configArgs;
    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        const auto value = [&](std::string *into) {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "crewd: %s needs a value\n", arg.c_str());
                std::exit(2);
            }
            *into = argv[++i];
        };
        if (arg == "--config") {
            configMode = true;
            for (int j = i + 1; j < argc; ++j) {
                const std::string sub = argv[j];
                if (sub == "--socket" && j + 1 < argc) {
                    socket = argv[++j];
                } else if (startsWith(sub, "--socket=")) {
                    socket = sub.substr(9);
                } else if (sub == "--state" && j + 1 < argc) {
                    state = argv[++j];
                } else if (startsWith(sub, "--state=")) {
                    state = sub.substr(8);
                } else {
                    configArgs.push_back(sub);
                }
            }
            break;
        } else if (arg == "--capture-prompt") {
            value(&capture);
            if (capture.empty())
                return 2;
        } else if (arg == "--observe") {
            observe = true;
        } else if (arg == "--stdio") {
            stdio = true;
        } else if (arg == "--stop") {
            stopping = true;
        } else if (arg == "--socket") {
            value(&socket);
        } else if (startsWith(arg, "--socket=")) {
            socket = arg.substr(9);
        } else if (arg == "--state") {
            value(&state);
        } else if (startsWith(arg, "--state=")) {
            state = arg.substr(8);
        } else if (arg == "--version" || arg == "-v") {
            std::printf("crewd %s (protocol %d)\n", version, protocolVersion);
            return 0;
        } else if (arg == "--help" || arg == "-h") {
            usage(stdout);
            return 0;
        } else {
            std::fprintf(stderr, "crewd: unknown option %s\n", arg.c_str());
            usage(stderr);
            return 2;
        }
    }
    if (!capture.empty()) {
        Value reply;
        if (!oneShotRequest(socket, Value::map({{"t", "capture_prompt"}, {"id", capture}}), &reply) ||
            !reply["sample"].isMap()) {
            std::fprintf(stderr, "crewd: no capturable prompt for that session\n");
            return 1;
        }
        std::printf("%s\n", reply["sample"].toJson().c_str());
        return 0;
    }
    if (observe) {
        Value reply;
        if (!oneShotRequest(socket, Value::map({{"t", "observe"}}), &reply) ||
            reply["t"].toString() != "observations") {
            std::fprintf(stderr, "crewd: no observer available at %s\n", socket.c_str());
            return 1;
        }
        std::printf("%s\n", reply["sessions"].toJson().c_str());
        return 0;
    }
    if (configMode)
        return runConfigCli(socket, state, configArgs);
    if (stdio)
        return relay(executablePath(argv[0]), socket, state);
    if (stopping)
        return stop(socket);
    return serve(socket, state, executablePath(argv[0]));
}
