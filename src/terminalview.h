#pragma once

#include <QColor>
#include <QElapsedTimer>
#include <QFont>
#include <QPointer>
#include <QQuickItem>
#include <QTimer>
#include <QVariantList>

#include "session.h"

class QPainter;

// Paints one session's screen and hands it the keyboard and mouse. Which
// session it shows changes; the sessions themselves keep running.
class TerminalView : public QQuickItem {
    Q_OBJECT
    Q_PROPERTY(QObject *session READ session WRITE setSession NOTIFY sessionChanged)
    Q_PROPERTY(QString fontFamily READ fontFamily WRITE setFontFamily NOTIFY fontChanged)
    Q_PROPERTY(int fontSize READ fontSize WRITE setFontSize NOTIFY fontChanged)
    Q_PROPERTY(qreal scrollSpeed READ scrollSpeed WRITE setScrollSpeed NOTIFY scrollSpeedChanged)
    Q_PROPERTY(QColor foreground MEMBER m_foreground WRITE setForeground NOTIFY colorsChanged)
    Q_PROPERTY(QColor background MEMBER m_background WRITE setBackground NOTIFY colorsChanged)
    Q_PROPERTY(QColor cursorColor MEMBER m_cursorColor WRITE setCursorColor NOTIFY colorsChanged)
    Q_PROPERTY(QColor selectionColor MEMBER m_selectionColor WRITE setSelectionColor NOTIFY colorsChanged)
    Q_PROPERTY(QVariantList ansiColors READ ansiColors WRITE setAnsiColors NOTIFY colorsChanged)
    Q_PROPERTY(int scrollOffset READ scrollOffset NOTIFY scrollOffsetChanged)
    Q_PROPERTY(int scrollbackLines READ scrollbackLines NOTIFY scrollMetricsChanged)
    // Normalized scrollbar position: 0.0 at the top of scrollback, 1.0 at the bottom.
    Q_PROPERTY(qreal scrollPosition READ scrollPosition WRITE setScrollPosition NOTIFY scrollOffsetChanged)
    // Fraction of total (scrollback + screen) rows currently visible.
    Q_PROPERTY(qreal visibleFraction READ visibleFraction NOTIFY scrollMetricsChanged)
    Q_PROPERTY(bool hasSelection READ hasSelection NOTIFY selectionChanged)
    Q_PROPERTY(int rows READ rows NOTIFY gridChanged)
    Q_PROPERTY(int columns READ columns NOTIFY gridChanged)

public:
    explicit TerminalView(QQuickItem *parent = nullptr);

    QObject *session() const { return m_session; }
    void setSession(QObject *session);
    QString fontFamily() const { return m_font.family(); }
    void setFontFamily(const QString &family);
    int fontSize() const { return m_font.pixelSize(); }
    void setFontSize(int size);
    qreal scrollSpeed() const { return m_scrollSpeed; }
    void setScrollSpeed(qreal speed);
    void setForeground(const QColor &color);
    void setBackground(const QColor &color);
    void setCursorColor(const QColor &color);
    void setSelectionColor(const QColor &color);
    QVariantList ansiColors() const;
    void setAnsiColors(const QVariantList &colors);
    int scrollOffset() const;
    int scrollbackLines() const { return m_session ? m_session->scrollbackLines() : 0; }
    qreal scrollPixels() const { return m_scrollPixels; }
    qreal scrollPosition() const;
    void setScrollPosition(qreal position);
    qreal visibleFraction() const;
    bool hasSelection() const { return m_selecting || m_hasSelection; }
    int rows() const { return m_rows; }
    int columns() const { return m_cols; }

    Q_INVOKABLE void copy();
    Q_INVOKABLE void paste();
    Q_INVOKABLE void scrollBy(int lines);
    Q_INVOKABLE void scrollByPixels(qreal pixels);
    Q_INVOKABLE void scrollToTop();
    Q_INVOKABLE void scrollToBottom();
    Q_INVOKABLE QString selectedText() const;

    // Base multiplier for touchpad pixelDelta on each platform. On Linux/Wayland
    // (Omarchy Hyprland sets input.touchpad.scroll_factor = 0.4 globally), 2.5x
    // restores natural 1:1 touchpad responsiveness without needing compositor rules.
    static constexpr qreal touchpadScrollMultiplier() {
#ifdef Q_OS_MACOS
        return 1.0;
#else
        return 2.5;
#endif
    }

    // Offscreen / direct QPainter rendering (used by unit tests and row rasterization).
    void paint(QPainter *painter);

signals:
    void sessionChanged();
    void fontChanged();
    void scrollSpeedChanged();
    void colorsChanged();
    void scrollOffsetChanged();
    void scrollMetricsChanged();
    void selectionChanged();
    void gridChanged();

protected:
    QSGNode *updatePaintNode(QSGNode *oldNode, UpdatePaintNodeData *data) override;
    void geometryChange(const QRectF &newGeometry, const QRectF &oldGeometry) override;
    void keyPressEvent(QKeyEvent *event) override;
    void inputMethodEvent(QInputMethodEvent *event) override;
    QVariant inputMethodQuery(Qt::InputMethodQuery query) const override;
    void mousePressEvent(QMouseEvent *event) override;
    void mouseMoveEvent(QMouseEvent *event) override;
    void mouseReleaseEvent(QMouseEvent *event) override;
    void mouseDoubleClickEvent(QMouseEvent *event) override;
    void wheelEvent(QWheelEvent *event) override;
    void focusInEvent(QFocusEvent *event) override;
    void focusOutEvent(QFocusEvent *event) override;
    void dragEnterEvent(QDragEnterEvent *event) override;
    void dropEvent(QDropEvent *event) override;

private:
    struct Cell {
        int line = 0;
        int col = 0;
    };

    void measure();
    void relayout();
    void paintRow(QPainter *painter, int line, qreal y, int cols, bool checkSel) const;
    void selectionSpan(int line, int cols, int *startCol, int *endCol) const;
    Cell cellAt(QPointF point) const;
    bool forwardsMouse(Qt::KeyboardModifiers modifiers) const;
    bool selected(int line, int col) const;
    QColor colorOf(const VTermColor &color, bool foreground) const;
    void clearSelection();
    bool pasteClipboard(bool imagesOnly = false);
    bool pasteMimeData(const class QMimeData *mime, bool imagesOnly = false);
    void pasteLocalPath(const QString &path);
    qreal maxScrollPixels() const;
    void setScrollPixels(qreal pixels);
    void animateScrollTo(qreal targetPixels);
    void startKineticInertia(qreal velocityPxPerMs, bool forTui, QPointF tuiPos);
    void forwardWheelLines(qreal deltaPx, QPointF pos, Qt::KeyboardModifiers mods);
    void stepSmoothScroll();
    void stopSmoothScroll();

    QPointer<Session> m_session;
    QFont m_font, m_fontBold, m_fontItalic, m_fontBoldItalic;
    qreal m_cellWidth = 8, m_cellHeight = 16, m_ascent = 12;
    int m_rows = 24, m_cols = 80;
    QColor m_foreground = QColor("#ececee"), m_background = QColor("#0e0e10");
    QColor m_cursorColor = QColor("#FFD60A"), m_selectionColor = QColor("#3a3a40");
    QVector<QColor> m_palette;
    quint64 m_renderStyleVersion = 1;

    // Distance scrolled up from the live bottom, in fractional pixels (0 = at bottom).
    qreal m_scrollPixels = 0.0;
    qreal m_scrollSpeed = 1.0;
    // Fractional line accumulator for mouse-reporting / alt-screen TUIs so small
    // Wayland touchpad or high-res wheel deltas are never discarded.
    qreal m_wheelRemainder = 0.0;

    // Short exponential ease-out for discrete notched mouse wheel clicks, plus
    // synthetic kinetic inertia on Linux/Wayland touchpad lift (Qt::ScrollEnd).
    QTimer m_smoothTimer;
    QElapsedTimer m_smoothClock;
    qreal m_targetScrollPixels = 0.0;
    bool m_smoothActive = false;

    // Touchpad gesture velocity tracking (px/ms, signed) for velocity acceleration
    // and kinetic fling deceleration on platforms without OS-level momentum.
    QElapsedTimer m_lastWheelClock;
    qreal m_gestureVelocity = 0.0;
    qreal m_lastVisualVelocity = 0.0;
    bool m_gestureActive = false;
    bool m_sawOsMomentum = false;
    bool m_inertiaActive = false;
    qreal m_inertiaVelocity = 0.0;
    bool m_inertiaForTui = false;
    QPointF m_inertiaTuiPos;

    bool m_selecting = false, m_hasSelection = false;
    Cell m_anchor, m_head;
    bool m_focused = false;
    int m_mouseButtons = 0;
};
