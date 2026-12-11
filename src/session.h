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

// One agent in one folder: its process on a pseudo-terminal, and the screen
// libvterm keeps for it. The screen lives here rather than in the view, so an
// agent keeps working, and keeps its scrollback, while another one is shown.
class Session : public QObject {
    Q_OBJECT
    Q_PROPERTY(QString id READ id CONSTANT)
    Q_PROPERTY(QString agent READ agent CONSTANT)
    Q_PROPERTY(QString agentName READ agentName CONSTANT)
    Q_PROPERTY(QString directory READ directory CONSTANT)
    Q_PROPERTY(QString name READ name WRITE setName NOTIFY nameChanged)
    Q_PROPERTY(QString title READ title NOTIFY titleChanged)
    Q_PROPERTY(bool skipPermissions READ skipPermissions CONSTANT)
    Q_PROPERTY(bool started READ started NOTIFY stateChanged)
    Q_PROPERTY(bool running READ running NOTIFY stateChanged)
    Q_PROPERTY(int exitCode READ exitCode NOTIFY stateChanged)
    Q_PROPERTY(QString error READ error NOTIFY stateChanged)
    Q_PROPERTY(bool busy READ busy NOTIFY busyChanged)
    Q_PROPERTY(bool attention READ attention NOTIFY attentionChanged)

public:
    // The command is run as given; Backend decides what it is (normally the
    // user's login shell running the agent, so it gets the user's PATH).
    Session(const QString &id, const QString &agent, const QString &directory, QObject *parent = nullptr);
    ~Session() override;

    QString id() const { return m_id; }
    QString agent() const { return m_agent; }
    QString agentName() const;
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
    QString error() const { return m_error; }
    bool busy() const { return m_busy; }
    bool attention() const { return m_attention; }

    // Whether the session is the one on screen: output while it isn't marks
    // it for attention once the agent goes quiet.
    void setVisible(bool visible);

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
    bool altScreen() const { return m_altScreen; }

    // What the view paints. Line 0 is the oldest line of scrollback; the
    // screen's rows follow it.
    int rows() const { return m_rows; }
    int cols() const { return m_cols; }
    int scrollbackLines() const { return int(m_scrollback.size()); }
    VTermScreenCell cell(int line, int col) const;
    VTermPos cursor() const { return m_cursor; }
    bool cursorVisible() const { return m_cursorVisible; }
    QColor toRgb(VTermColor color) const;
    QString text(int fromLine, int fromCol, int toLine, int toCol) const;

    // Feeds bytes as if the process wrote them; the tests use it.
    void feed(const QByteArray &bytes);

signals:
    void nameChanged();
    void titleChanged();
    void stateChanged();
    void busyChanged();
    void attentionChanged();
    void damaged();
    // +1 when a line scrolls off the top, -1 when one comes back, 0 when
    // the scrollback is cleared.
    void scrollbackChanged(int delta);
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

    QString m_id, m_agent, m_directory, m_name, m_title, m_titleBuffer, m_error;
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
    bool m_visible = false;
    bool m_busy = false;
    bool m_attention = false;
    QTimer m_quiet;
    QElapsedTimer m_sinceInput;
};
