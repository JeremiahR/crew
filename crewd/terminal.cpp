#include "terminal.h"

#include "system.h"

#include <algorithm>
#include <cerrno>
#include <csignal>
#include <cstring>
#include <fcntl.h>
#ifdef __APPLE__
#if __has_include(<util.h>)
#include <util.h>
#else
// The SDK zig cross-compiles with leaves out util.h; forkpty is in libSystem.
#include <termios.h>
extern "C" int forkpty(int *, char *, struct termios *, struct winsize *);
#endif
#else
#include <pty.h>
#endif
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

namespace crewd {

namespace {

// Lines kept above the screen, per agent.
constexpr size_t scrollbackLimit = 10000;

// Output this soon after a key press is the agent echoing what was typed,
// not the agent working.
constexpr auto echoWindow = std::chrono::milliseconds(400);

// How long an agent has to be silent to count as done and waiting.
constexpr int quietMs = 1500;

// The environment an agent starts with: crewd's own, as a terminal's.
std::vector<std::string> agentEnvironment() {
    std::vector<std::string> entries;
    for (char **entry = environ; entry && *entry; ++entry) {
        const std::string text = *entry;
        const std::string name = text.substr(0, text.find('='));
        // Crew sets these three. The other two are set when crewd itself was
        // started from an agent; the agent would take them to mean it is
        // running nested inside another.
        if (name == "TERM" || name == "COLORTERM" || name == "TERM_PROGRAM" || name == "CLAUDECODE"
            || name == "CLAUDE_CODE_ENTRYPOINT")
            continue;
        entries.push_back(text);
    }
    entries.push_back("TERM=xterm-256color");
    entries.push_back("COLORTERM=truecolor");
    entries.push_back("TERM_PROGRAM=crew");
    return entries;
}

} // namespace

Terminal::Terminal(std::string id, std::string agent, std::string directory)
    : m_id(std::move(id)), m_agent(std::move(agent)), m_directory(std::move(directory)) {
    m_name = fileName(m_directory);
    if (m_name.empty())
        m_name = m_directory;

    m_vt = vterm_new(m_rows, m_cols);
    vterm_set_utf8(m_vt, 1);
    vterm_output_set_callback(m_vt, &Terminal::onOutput, this);
    m_screen = vterm_obtain_screen(m_vt);

    static const VTermScreenCallbacks callbacks = [] {
        VTermScreenCallbacks c;
        std::memset(&c, 0, sizeof c);
        c.damage = &Terminal::onDamage;
        c.movecursor = &Terminal::onMoveCursor;
        c.settermprop = &Terminal::onTermProp;
        c.bell = &Terminal::onBell;
        c.sb_pushline = &Terminal::onPushLine;
        c.sb_popline = &Terminal::onPopLine;
        c.sb_clear = &Terminal::onClearScrollback;
        return c;
    }();
    vterm_screen_set_callbacks(m_screen, &callbacks, this);
    vterm_screen_set_damage_merge(m_screen, VTERM_DAMAGE_SCROLL);
    vterm_screen_enable_altscreen(m_screen, 1);
    vterm_screen_enable_reflow(m_screen, true);
    vterm_screen_reset(m_screen, 1);

    m_quiet.setSingleShot(true);
    m_quiet.setInterval(quietMs);
    m_quiet.setCallback([this] {
        setBusy(false);
        if (m_viewers == 0)
            markForAttention();
    });

    m_reapRetry.setInterval(200);
    m_reapRetry.setCallback([this] { reap(); });
    m_kill.setSingleShot(true);
}

Terminal::~Terminal() {
    if (m_watch)
        Loop::instance().unwatch(m_watch);
    if (m_pid > 0) {
        ::kill(-m_pid, SIGHUP);
        ::waitpid(m_pid, nullptr, WNOHANG);
    }
    if (m_master >= 0)
        ::close(m_master);
    vterm_free(m_vt);
}

void Terminal::setName(const std::string &name) {
    const std::string clean = trimmed(name);
    if (clean.empty() || clean == m_name)
        return;
    m_name = clean;
    fire(on.name);
}

void Terminal::addViewer() {
    ++m_viewers;
    if (m_attention) {
        m_attention = false;
        fire(on.attention);
    }
}

void Terminal::removeViewer() { m_viewers = std::max(0, m_viewers - 1); }

void Terminal::markForAttention() {
    if (m_attention)
        return;
    m_attention = true;
    fire(on.attention);
}

void Terminal::attach(int rows, int cols) {
    resize(rows, cols);
    if (!m_started)
        start();
}

void Terminal::start() {
    if (m_pid > 0 || m_command.empty())
        return;

    // Everything the child needs is made before the fork: after it, only
    // async-signal-safe calls are allowed.
    std::vector<std::string> environment = agentEnvironment();
    std::vector<char *> envp, argv;
    for (std::string &entry : environment)
        envp.push_back(entry.data());
    envp.push_back(nullptr);
    std::vector<std::string> command = m_command;
    for (std::string &arg : command)
        argv.push_back(arg.data());
    argv.push_back(nullptr);
    const std::string directory = m_directory;

    struct winsize size {};
    size.ws_row = static_cast<unsigned short>(m_rows);
    size.ws_col = static_cast<unsigned short>(m_cols);

    int master = -1;
    const pid_t pid = ::forkpty(&master, nullptr, nullptr, &size);
    if (pid < 0) {
        m_problem = CantStart;
        m_problemDetail = std::strerror(errno);
        m_started = true;
        fire(on.state);
        return;
    }
    if (pid == 0) {
        if (::chdir(directory.c_str()) != 0)
            _exit(126);
        // execvp looks the program up on this PATH; macOS has no execvpe.
        environ = envp.data();
        ::execvp(argv[0], argv.data());
        _exit(127);
    }

    m_master = master;
    m_pid = pid;
    m_started = true;
    m_problem = NoProblem;
    m_problemDetail.clear();
    m_exitCode = 0;
    ::fcntl(m_master, F_SETFL, ::fcntl(m_master, F_GETFL) | O_NONBLOCK);
    ::fcntl(m_master, F_SETFD, FD_CLOEXEC);
    m_watch = Loop::instance().watch(m_master, [this] { readOutput(); }, [this] { flushInput(); });
    Loop::instance().setWritable(m_watch, !m_pending.empty());
    fire(on.state);
}

void Terminal::stop() {
    if (m_pid <= 0)
        return;
    // forkpty makes the child a session leader, so this reaches everything it
    // started in its terminal too.
    ::kill(-m_pid, SIGHUP);
    const pid_t pid = m_pid;
    m_kill.setCallback([this, pid] {
        if (m_pid == pid)
            ::kill(-pid, SIGKILL);
    });
    m_kill.start(3000);
}

void Terminal::resize(int rows, int cols) {
    rows = std::max(2, rows);
    cols = std::max(10, cols);
    if (rows == m_rows && cols == m_cols)
        return;
    m_rows = rows;
    m_cols = cols;
    vterm_set_size(m_vt, rows, cols);
    vterm_screen_flush_damage(m_screen);
    if (m_master >= 0) {
        struct winsize size {};
        size.ws_row = static_cast<unsigned short>(rows);
        size.ws_col = static_cast<unsigned short>(cols);
        ::ioctl(m_master, TIOCSWINSZ, &size);
    }
    fire(on.resized);
}

void Terminal::noteInput() { m_lastInput = std::chrono::steady_clock::now(); }

void Terminal::key(VTermKey key, VTermModifier mod) {
    noteInput();
    vterm_keyboard_key(m_vt, key, mod);
}

void Terminal::character(uint32_t c, VTermModifier mod) {
    noteInput();
    vterm_keyboard_unichar(m_vt, c, mod);
}

void Terminal::writeRaw(const std::string &bytes) {
    noteInput();
    onOutput(bytes.data(), bytes.size(), this);
}

void Terminal::paste(const std::string &text) {
    noteInput();
    // Lines end in a carriage return, as typed.
    std::string normalized;
    normalized.reserve(text.size());
    for (size_t i = 0; i < text.size(); ++i) {
        if (text[i] == '\r' && i + 1 < text.size() && text[i + 1] == '\n')
            continue;
        normalized += text[i] == '\n' ? '\r' : text[i];
    }
    vterm_keyboard_start_paste(m_vt);
    onOutput(normalized.data(), normalized.size(), this);
    vterm_keyboard_end_paste(m_vt);
}

void Terminal::mouseMove(int row, int col, VTermModifier mod) { vterm_mouse_move(m_vt, row, col, mod); }

void Terminal::mouseButton(int button, bool pressed, VTermModifier mod) {
    noteInput();
    vterm_mouse_button(m_vt, button, pressed, mod);
}

Cells Terminal::screenRow(int row) const {
    Cells cells(static_cast<size_t>(m_cols));
    for (int col = 0; col < m_cols; ++col)
        if (!vterm_screen_get_cell(m_screen, VTermPos{row, col}, &cells[size_t(col)]))
            cells[size_t(col)] = blankCell();
    return cells;
}

VTermScreenCell Terminal::cell(int line, int col) const {
    const int scrollback = int(m_scrollback.size());
    if (line < scrollback) {
        const Cells &row = m_scrollback[size_t(line)];
        return col < int(row.size()) ? row[size_t(col)] : blankCell();
    }
    VTermScreenCell cell;
    if (!vterm_screen_get_cell(m_screen, VTermPos{line - scrollback, col}, &cell))
        return blankCell();
    return cell;
}

std::string Terminal::text(int fromLine, int fromCol, int toLine, int toCol) const {
    std::string all;
    for (int line = fromLine; line <= toLine; ++line) {
        const int first = line == fromLine ? fromCol : 0;
        const int last = line == toLine ? toCol : m_cols - 1;
        std::string text;
        for (int col = first; col <= last; ++col) {
            const VTermScreenCell c = cell(line, col);
            // The right half of a wide character holds no character of its own.
            if (c.chars[0] == uint32_t(-1))
                continue;
            if (c.chars[0] == 0) {
                text += ' ';
                continue;
            }
            for (int i = 0; i < VTERM_MAX_CHARS_PER_CELL && c.chars[i]; ++i)
                appendUtf8(text, c.chars[i]);
            if (c.width > 1)
                col += c.width - 1;
        }
        while (!text.empty() && text.back() == ' ')
            text.pop_back();
        if (line > fromLine)
            all += '\n';
        all += text;
    }
    return all;
}

void Terminal::feed(const std::string &bytes) {
    vterm_input_write(m_vt, bytes.data(), bytes.size());
    vterm_screen_flush_damage(m_screen);
}

void Terminal::readOutput() {
    char buffer[65536];
    bool any = false;
    for (;;) {
        const ssize_t n = ::read(m_master, buffer, sizeof buffer);
        if (n > 0) {
            vterm_input_write(m_vt, buffer, size_t(n));
            any = true;
            continue;
        }
        if (n < 0 && errno == EINTR)
            continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))
            break;
        // EOF, or EIO once nothing holds the terminal open: the agent is gone.
        Loop::instance().setReadable(m_watch, false);
        Loop::instance().setWritable(m_watch, false);
        reap();
        if (m_pid > 0)
            m_reapRetry.start();
        break;
    }
    if (any) {
        vterm_screen_flush_damage(m_screen);
        noteOutput();
    }
}

void Terminal::flushInput() {
    while (!m_pending.empty() && m_master >= 0) {
        const ssize_t n = ::write(m_master, m_pending.data(), m_pending.size());
        if (n > 0) {
            m_pending.erase(0, size_t(n));
            continue;
        }
        if (n < 0 && errno == EINTR)
            continue;
        break;
    }
    if (m_watch)
        Loop::instance().setWritable(m_watch, !m_pending.empty() && m_master >= 0);
}

void Terminal::reap() {
    if (m_pid <= 0)
        return;
    int status = 0;
    const pid_t result = ::waitpid(m_pid, &status, WNOHANG);
    if (result == 0)
        return;
    m_reapRetry.stop();
    finish(result == m_pid ? status : 0);
}

void Terminal::finish(int status) {
    m_pid = 0;
    m_kill.stop();
    if (WIFEXITED(status))
        m_exitCode = WEXITSTATUS(status);
    else if (WIFSIGNALED(status))
        m_exitCode = 128 + WTERMSIG(status);
    if (m_exitCode == 126) {
        m_problem = NoFolder;
    } else if (m_exitCode == 127) {
        m_problem = NotInstalled;
        m_problemDetail = m_command.empty() ? std::string() : m_command[0];
    }
    if (m_watch) {
        Loop::instance().unwatch(m_watch);
        m_watch = 0;
    }
    ::close(m_master);
    m_master = -1;
    m_pending.clear();
    m_quiet.stop();
    setBusy(false);
    fire(on.state);
}

void Terminal::noteOutput() {
    if (std::chrono::steady_clock::now() - m_lastInput < echoWindow)
        return;
    setBusy(true);
    m_quiet.start();
}

void Terminal::setBusy(bool busy) {
    if (busy == m_busy)
        return;
    m_busy = busy;
    fire(on.busy);
}

int Terminal::onDamage(VTermRect rect, void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->on.rows)
        self->on.rows(rect.start_row, rect.end_row);
    return 1;
}

int Terminal::onMoveCursor(VTermPos pos, VTermPos, int visible, void *user) {
    auto *self = static_cast<Terminal *>(user);
    self->m_cursor = pos;
    self->m_cursorVisible = visible;
    fire(self->on.cursor);
    return 1;
}

int Terminal::onTermProp(VTermProp prop, VTermValue *value, void *user) {
    auto *self = static_cast<Terminal *>(user);
    switch (prop) {
    case VTERM_PROP_TITLE: {
        if (value->string.initial)
            self->m_titleBuffer.clear();
        self->m_titleBuffer.append(value->string.str, value->string.len);
        if (value->string.final && self->m_titleBuffer != self->m_title) {
            self->m_title = self->m_titleBuffer;
            fire(self->on.title);
        }
        return 1;
    }
    case VTERM_PROP_CURSORVISIBLE:
        self->m_cursorVisible = value->boolean;
        break;
    case VTERM_PROP_ALTSCREEN:
        self->m_altScreen = value->boolean;
        break;
    case VTERM_PROP_MOUSE:
        self->m_mouseMode = value->number;
        break;
    default:
        return 1;
    }
    fire(self->on.cursor);
    return 1;
}

int Terminal::onBell(void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_viewers == 0)
        self->markForAttention();
    fire(self->on.bell);
    return 1;
}

int Terminal::onPushLine(int cols, const VTermScreenCell *cells, void *user) {
    auto *self = static_cast<Terminal *>(user);
    Cells line(cells, cells + cols);
    // Trailing blanks take no memory in a long scrollback.
    while (!line.empty() && line.back().chars[0] == 0 && VTERM_COLOR_IS_DEFAULT_BG(&line.back().bg))
        line.pop_back();
    self->m_scrollback.push_back(std::move(line));
    if (self->m_scrollback.size() > scrollbackLimit)
        self->m_scrollback.pop_front();
    if (self->on.pushed)
        self->on.pushed(self->m_scrollback.back());
    return 1;
}

int Terminal::onPopLine(int cols, VTermScreenCell *cells, void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_scrollback.empty())
        return 0;
    const Cells line = std::move(self->m_scrollback.back());
    self->m_scrollback.pop_back();
    for (int col = 0; col < cols; ++col)
        cells[col] = col < int(line.size()) ? line[size_t(col)] : blankCell();
    fire(self->on.popped);
    return 1;
}

int Terminal::onClearScrollback(void *user) {
    auto *self = static_cast<Terminal *>(user);
    self->m_scrollback.clear();
    fire(self->on.cleared);
    return 1;
}

void Terminal::onOutput(const char *bytes, size_t length, void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_master < 0)
        return;
    self->m_pending.append(bytes, length);
    self->flushInput();
}

} // namespace crewd
