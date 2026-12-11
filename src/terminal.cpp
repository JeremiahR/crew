#include "terminal.h"
#include "wire.h"

#include <QFileInfo>
#include <QProcessEnvironment>

#include <cerrno>
#include <csignal>
#include <cstring>
#include <fcntl.h>
#ifdef __APPLE__
#include <util.h>
#else
#include <pty.h>
#endif
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <unistd.h>

namespace {

// Lines kept above the screen, per session.
constexpr int scrollbackLimit = 10000;

// Output this soon after a key press is the agent echoing what was typed,
// not the agent working.
constexpr int echoWindowMs = 400;

// How long an agent has to be silent to count as done and waiting.
constexpr int quietMs = 1500;

using wire::blankCell;

const VTermScreenCallbacks callbacks = {
    nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr, nullptr,
};

} // namespace

Terminal::Terminal(const QString &id, const QString &agent, const QString &directory, QObject *parent)
    : QObject(parent), m_id(id), m_agent(agent), m_directory(directory) {
    m_name = QFileInfo(directory).fileName();
    if (m_name.isEmpty())
        m_name = directory;

    m_vt = vterm_new(m_rows, m_cols);
    vterm_set_utf8(m_vt, 1);
    vterm_output_set_callback(m_vt, &Terminal::onOutput, this);
    m_screen = vterm_obtain_screen(m_vt);

    static VTermScreenCallbacks screenCallbacks = callbacks;
    screenCallbacks.damage = &Terminal::onDamage;
    screenCallbacks.movecursor = &Terminal::onMoveCursor;
    screenCallbacks.settermprop = &Terminal::onTermProp;
    screenCallbacks.bell = &Terminal::onBell;
    screenCallbacks.sb_pushline = &Terminal::onPushLine;
    screenCallbacks.sb_popline = &Terminal::onPopLine;
    screenCallbacks.sb_clear = &Terminal::onClearScrollback;
    vterm_screen_set_callbacks(m_screen, &screenCallbacks, this);
    vterm_screen_set_damage_merge(m_screen, VTERM_DAMAGE_SCROLL);
    vterm_screen_enable_altscreen(m_screen, 1);
    vterm_screen_enable_reflow(m_screen, true);
    vterm_screen_reset(m_screen, 1);

    m_quiet.setSingleShot(true);
    m_quiet.setInterval(quietMs);
    connect(&m_quiet, &QTimer::timeout, this, [this] {
        setBusy(false);
        if (m_viewers == 0 && !m_attention) {
            m_attention = true;
            emit attentionChanged();
        }
    });

    m_reapRetry.setInterval(200);
    connect(&m_reapRetry, &QTimer::timeout, this, &Terminal::reap);
}

Terminal::~Terminal() {
    if (m_pid > 0) {
        ::kill(-m_pid, SIGHUP);
        ::waitpid(m_pid, nullptr, WNOHANG);
    }
    if (m_master >= 0)
        ::close(m_master);
    vterm_free(m_vt);
}

void Terminal::setName(const QString &name) {
    const QString trimmed = name.trimmed();
    if (trimmed.isEmpty() || trimmed == m_name)
        return;
    m_name = trimmed;
    emit nameChanged();
}

void Terminal::addViewer() {
    ++m_viewers;
    if (m_attention) {
        m_attention = false;
        emit attentionChanged();
    }
}

void Terminal::removeViewer() { m_viewers = qMax(0, m_viewers - 1); }

void Terminal::attach(int rows, int cols) {
    resize(rows, cols);
    if (!m_started)
        start();
}

void Terminal::start() {
    if (m_pid > 0 || m_command.isEmpty())
        return;

    // Everything the child needs is built before the fork: after it, only
    // async-signal-safe calls are allowed.
    QProcessEnvironment environment = QProcessEnvironment::systemEnvironment();
    environment.insert("TERM", "xterm-256color");
    environment.insert("COLORTERM", "truecolor");
    environment.insert("TERM_PROGRAM", "crew");
    // Set when Crew itself was started from an agent; the agent would take
    // it to mean it is running nested inside another.
    environment.remove("CLAUDECODE");
    environment.remove("CLAUDE_CODE_ENTRYPOINT");
    QList<QByteArray> envStrings, argStrings;
    for (const QString &entry : environment.toStringList())
        envStrings << entry.toLocal8Bit();
    for (const QString &arg : m_command)
        argStrings << arg.toLocal8Bit();
    QVector<char *> envp, argv;
    for (QByteArray &entry : envStrings)
        envp << entry.data();
    envp << nullptr;
    for (QByteArray &arg : argStrings)
        argv << arg.data();
    argv << nullptr;
    const QByteArray directory = m_directory.toLocal8Bit();

    struct winsize size {};
    size.ws_row = static_cast<unsigned short>(m_rows);
    size.ws_col = static_cast<unsigned short>(m_cols);

    int master = -1;
    const pid_t pid = ::forkpty(&master, nullptr, nullptr, &size);
    if (pid < 0) {
        m_problem = CantStart;
        m_problemDetail = QString::fromLocal8Bit(std::strerror(errno));
        m_started = true;
        emit stateChanged();
        return;
    }
    if (pid == 0) {
        if (::chdir(directory.constData()) != 0)
            _exit(126);
        ::execvpe(argv[0], argv.data(), envp.data());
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

    m_notifier = new QSocketNotifier(m_master, QSocketNotifier::Read, this);
    connect(m_notifier, &QSocketNotifier::activated, this, &Terminal::readOutput);
    m_writeNotifier = new QSocketNotifier(m_master, QSocketNotifier::Write, this);
    m_writeNotifier->setEnabled(!m_pending.isEmpty());
    connect(m_writeNotifier, &QSocketNotifier::activated, this, &Terminal::flushInput);
    emit stateChanged();
}

void Terminal::stop() {
    if (m_pid <= 0)
        return;
    // forkpty makes the child a session leader, so this reaches everything it
    // started in its terminal too.
    ::kill(-m_pid, SIGHUP);
    const pid_t pid = m_pid;
    QTimer::singleShot(3000, this, [this, pid] {
        if (m_pid == pid)
            ::kill(-pid, SIGKILL);
    });
}

void Terminal::resize(int rows, int cols) {
    rows = qMax(2, rows);
    cols = qMax(10, cols);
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
    emit resized();
}

void Terminal::key(VTermKey key, VTermModifier mod) {
    m_sinceInput.start();
    vterm_keyboard_key(m_vt, key, mod);
}

void Terminal::character(uint32_t c, VTermModifier mod) {
    m_sinceInput.start();
    vterm_keyboard_unichar(m_vt, c, mod);
}

void Terminal::writeRaw(const QByteArray &bytes) {
    m_sinceInput.start();
    onOutput(bytes.constData(), size_t(bytes.size()), this);
}

void Terminal::paste(const QString &text) {
    m_sinceInput.start();
    QString normalized = text;
    normalized.replace("\r\n", "\r").replace('\n', '\r');
    vterm_keyboard_start_paste(m_vt);
    const QByteArray bytes = normalized.toUtf8();
    onOutput(bytes.constData(), size_t(bytes.size()), this);
    vterm_keyboard_end_paste(m_vt);
}

void Terminal::mouseMove(int row, int col, VTermModifier mod) { vterm_mouse_move(m_vt, row, col, mod); }

void Terminal::mouseButton(int button, bool pressed, VTermModifier mod) {
    m_sinceInput.start();
    vterm_mouse_button(m_vt, button, pressed, mod);
}

QVector<VTermScreenCell> Terminal::screenRow(int row) const {
    QVector<VTermScreenCell> cells(m_cols);
    for (int col = 0; col < m_cols; ++col)
        if (!vterm_screen_get_cell(m_screen, VTermPos{row, col}, &cells[col]))
            cells[col] = blankCell();
    return cells;
}

VTermScreenCell Terminal::cell(int line, int col) const {
    const int scrollback = int(m_scrollback.size());
    if (line < scrollback) {
        const QVector<VTermScreenCell> &row = m_scrollback[size_t(line)];
        return col < row.size() ? row[col] : blankCell();
    }
    VTermScreenCell cell;
    if (!vterm_screen_get_cell(m_screen, VTermPos{line - scrollback, col}, &cell))
        return blankCell();
    return cell;
}

QString Terminal::text(int fromLine, int fromCol, int toLine, int toCol) const {
    QStringList lines;
    for (int line = fromLine; line <= toLine; ++line) {
        const int first = line == fromLine ? fromCol : 0;
        const int last = line == toLine ? toCol : m_cols - 1;
        QString text;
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
                text += QString::fromUcs4(reinterpret_cast<const char32_t *>(&c.chars[i]), 1);
            if (c.width > 1)
                col += c.width - 1;
        }
        while (text.endsWith(' '))
            text.chop(1);
        lines << text;
    }
    return lines.join('\n');
}

void Terminal::feed(const QByteArray &bytes) {
    vterm_input_write(m_vt, bytes.constData(), size_t(bytes.size()));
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
        if (n < 0 && errno == EAGAIN)
            break;
        // EOF, or EIO once nothing holds the terminal open: the agent is gone.
        m_notifier->setEnabled(false);
        m_writeNotifier->setEnabled(false);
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
    while (!m_pending.isEmpty() && m_master >= 0) {
        const ssize_t n = ::write(m_master, m_pending.constData(), size_t(m_pending.size()));
        if (n > 0) {
            m_pending.remove(0, n);
            continue;
        }
        if (n < 0 && errno == EINTR)
            continue;
        break;
    }
    if (m_writeNotifier)
        m_writeNotifier->setEnabled(!m_pending.isEmpty() && m_master >= 0);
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
    if (WIFEXITED(status))
        m_exitCode = WEXITSTATUS(status);
    else if (WIFSIGNALED(status))
        m_exitCode = 128 + WTERMSIG(status);
    if (m_exitCode == 126) {
        m_problem = NoFolder;
    } else if (m_exitCode == 127) {
        m_problem = NotInstalled;
        m_problemDetail = m_command.value(0);
    }
    delete m_notifier;
    m_notifier = nullptr;
    delete m_writeNotifier;
    m_writeNotifier = nullptr;
    ::close(m_master);
    m_master = -1;
    m_pending.clear();
    m_quiet.stop();
    setBusy(false);
    emit stateChanged();
}

void Terminal::noteOutput() {
    if (m_sinceInput.isValid() && m_sinceInput.elapsed() < echoWindowMs)
        return;
    setBusy(true);
    m_quiet.start();
}

void Terminal::setBusy(bool busy) {
    if (busy == m_busy)
        return;
    m_busy = busy;
    emit busyChanged();
}

int Terminal::onDamage(VTermRect rect, void *user) {
    emit static_cast<Terminal *>(user)->rowsChanged(rect.start_row, rect.end_row);
    return 1;
}

int Terminal::onMoveCursor(VTermPos pos, VTermPos, int visible, void *user) {
    auto *self = static_cast<Terminal *>(user);
    self->m_cursor = pos;
    self->m_cursorVisible = visible;
    emit self->cursorChanged();
    return 1;
}

int Terminal::onTermProp(VTermProp prop, VTermValue *value, void *user) {
    auto *self = static_cast<Terminal *>(user);
    switch (prop) {
    case VTERM_PROP_TITLE: {
        if (value->string.initial)
            self->m_titleBuffer.clear();
        self->m_titleBuffer += QString::fromUtf8(value->string.str, qsizetype(value->string.len));
        if (value->string.final && self->m_titleBuffer != self->m_title) {
            self->m_title = self->m_titleBuffer;
            emit self->titleChanged();
        }
        break;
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
    emit self->cursorChanged();
    return 1;
}

int Terminal::onBell(void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_viewers == 0 && !self->m_attention) {
        self->m_attention = true;
        emit self->attentionChanged();
    }
    emit self->bell();
    return 1;
}

int Terminal::onPushLine(int cols, const VTermScreenCell *cells, void *user) {
    auto *self = static_cast<Terminal *>(user);
    QVector<VTermScreenCell> line(cells, cells + cols);
    // Trailing blanks take no memory in a long scrollback.
    while (!line.isEmpty() && line.last().chars[0] == 0 && VTERM_COLOR_IS_DEFAULT_BG(&line.last().bg))
        line.removeLast();
    self->m_scrollback.push_back(std::move(line));
    if (self->m_scrollback.size() > size_t(scrollbackLimit))
        self->m_scrollback.pop_front();
    emit self->linePushed(self->m_scrollback.back());
    return 1;
}

int Terminal::onPopLine(int cols, VTermScreenCell *cells, void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_scrollback.empty())
        return 0;
    const QVector<VTermScreenCell> line = std::move(self->m_scrollback.back());
    self->m_scrollback.pop_back();
    for (int col = 0; col < cols; ++col)
        cells[col] = col < line.size() ? line[col] : blankCell();
    emit self->linePopped();
    return 1;
}

int Terminal::onClearScrollback(void *user) {
    auto *self = static_cast<Terminal *>(user);
    self->m_scrollback.clear();
    emit self->scrollbackCleared();
    return 1;
}

void Terminal::onOutput(const char *bytes, size_t length, void *user) {
    auto *self = static_cast<Terminal *>(user);
    if (self->m_master < 0)
        return;
    self->m_pending.append(bytes, qsizetype(length));
    self->flushInput();
}
