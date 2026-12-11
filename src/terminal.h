#pragma once

#include <QDateTime>
#include <QElapsedTimer>
#include <QObject>
#include <QSocketNotifier>
#include <QStringList>
#include <QTimer>
#include <QVector>

#include <deque>
#include <sys/types.h>

extern "C" {
#include <vterm.h>
}

// One agent in one folder, in crewd: its process on a pseudo-terminal, and
// the screen libvterm keeps for it. It lives in crewd rather than the window,
// so an agent keeps working, and keeps its screen and scrollback, while no
// window is open at all. Windows see it through the rows it says have changed.
class Terminal : public QObject {
    Q_OBJECT

public:
    // Why an agent isn't running, beyond its exit code. The window words it.
    enum Problem { NoProblem = 0, CantStart = 1, NoFolder = 2, NotInstalled = 3 };

    // The command is run as given; Backend decides what it is (normally the
    // user's login shell running the agent, so it gets the user's PATH).
    Terminal(const QString &id, const QString &agent, const QString &directory, QObject *parent = nullptr);
    ~Terminal() override;

    QString id() const { return m_id; }
    QString agent() const { return m_agent; }
    QString directory() const { return m_directory; }
    QString name() const { return m_name; }
    void setName(const QString &name);
    QString title() const { return m_title; }
    // Whether the agent runs with --dangerously-skip-permissions: it does
    // whatever it decides to without asking first. Set when it's created.
    bool skipPermissions() const { return m_skipPermissions; }
    void setSkipPermissions(bool skip) { m_skipPermissions = skip; }
    // The agent's own id for its conversation, when Crew can't choose it up
    // front and has to learn it (Codex).
    QString conversation() const { return m_conversation; }
    void setConversation(const QString &id) { m_conversation = id; }
    bool started() const { return m_started; }
    bool running() const { return m_pid > 0; }
    int exitCode() const { return m_exitCode; }
    Problem problem() const { return m_problem; }
    // What the problem is about: the system's error, or the missing program.
    QString problemDetail() const { return m_problemDetail; }
    bool busy() const { return m_busy; }
    bool attention() const { return m_attention; }

    // How many windows show this agent: output while none does marks it for
    // attention once the agent goes quiet, and a window showing it clears that.
    void addViewer();
    void removeViewer();

    void setCommand(const QStringList &command) { m_command = command; }
    QStringList command() const { return m_command; }

    // Starts the process at this size, once; later calls only resize.
    void attach(int rows, int cols);
    void start();
    void stop();
    void resize(int rows, int cols);

    // Input, as the view hands it over.
    void key(VTermKey key, VTermModifier mod);
    void character(uint32_t c, VTermModifier mod);
    void writeRaw(const QByteArray &bytes);
    void paste(const QString &text);
    void mouseMove(int row, int col, VTermModifier mod);
    void mouseButton(int button, bool pressed, VTermModifier mod);
    bool wantsMouse() const { return m_mouseMode != VTERM_PROP_MOUSE_NONE; }
    int mouseMode() const { return m_mouseMode; }
    bool altScreen() const { return m_altScreen; }

    // What the view paints. Line 0 is the oldest line of scrollback; the
    // screen's rows follow it.
    int rows() const { return m_rows; }
    int cols() const { return m_cols; }
    int scrollbackLines() const { return int(m_scrollback.size()); }
    VTermScreenCell cell(int line, int col) const;
    // One line of scrollback, as it was pushed, or a row of the screen.
    QVector<VTermScreenCell> scrollbackLine(int line) const { return m_scrollback[size_t(line)]; }
    QVector<VTermScreenCell> screenRow(int row) const;
    VTermPos cursor() const { return m_cursor; }
    bool cursorVisible() const { return m_cursorVisible; }
    QString text(int fromLine, int fromCol, int toLine, int toCol) const;

    // Feeds bytes as if the process wrote them; the tests use it.
    void feed(const QByteArray &bytes);

signals:
    void nameChanged();
    void titleChanged();
    void stateChanged();
    void busyChanged();
    void attentionChanged();
    // Rows of the screen that have changed, from `from` up to `to`.
    void rowsChanged(int from, int to);
    // The cursor moved, or the agent changed a mode: the cursor's visibility,
    // the alternate screen, or the mouse.
    void cursorChanged();
    void resized();
    // A line scrolled off the top into the scrollback, the newest one came
    // back, or all of it was cleared.
    void linePushed(const QVector<VTermScreenCell> &line);
    void linePopped();
    void scrollbackCleared();
    void bell();

private:
    static int onDamage(VTermRect rect, void *user);
    static int onMoveCursor(VTermPos pos, VTermPos old, int visible, void *user);
    static int onTermProp(VTermProp prop, VTermValue *value, void *user);
    static int onBell(void *user);
    static int onPushLine(int cols, const VTermScreenCell *cells, void *user);
    static int onPopLine(int cols, VTermScreenCell *cells, void *user);
    static int onClearScrollback(void *user);
    static void onOutput(const char *bytes, size_t length, void *user);

    void readOutput();
    void flushInput();
    void reap();
    void finish(int status);
    void noteOutput();
    void setBusy(bool busy);

    QString m_id, m_agent, m_directory, m_name, m_title, m_titleBuffer, m_problemDetail;
    Problem m_problem = NoProblem;
    QStringList m_command;
    VTerm *m_vt = nullptr;
    VTermScreen *m_screen = nullptr;
    int m_rows = 24, m_cols = 80;
    VTermPos m_cursor{0, 0};
    bool m_cursorVisible = true;
    bool m_altScreen = false;
    int m_mouseMode = VTERM_PROP_MOUSE_NONE;
    std::deque<QVector<VTermScreenCell>> m_scrollback;

    int m_master = -1;
    pid_t m_pid = 0;
    bool m_started = false;
    int m_exitCode = 0;
    QSocketNotifier *m_notifier = nullptr;
    QSocketNotifier *m_writeNotifier = nullptr;
    QByteArray m_pending;
    QTimer m_reapRetry;

    bool m_skipPermissions = false;
    QString m_conversation;
    int m_viewers = 0;
    bool m_busy = false;
    bool m_attention = false;
    QTimer m_quiet;
    QElapsedTimer m_sinceInput;
};
