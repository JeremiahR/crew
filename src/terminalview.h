#pragma once

#include <QColor>
#include <QFont>
#include <QPointer>
#include <QQuickPaintedItem>
#include <QVariantList>

#include "session.h"

// Paints one session's screen and hands it the keyboard and mouse. Which
// session it shows changes; the sessions themselves keep running.
class TerminalView : public QQuickPaintedItem {
    Q_OBJECT
    Q_PROPERTY(QObject *session READ session WRITE setSession NOTIFY sessionChanged)
    Q_PROPERTY(QString fontFamily READ fontFamily WRITE setFontFamily NOTIFY fontChanged)
    Q_PROPERTY(int fontSize READ fontSize WRITE setFontSize NOTIFY fontChanged)
    Q_PROPERTY(QColor foreground MEMBER m_foreground WRITE setForeground NOTIFY colorsChanged)
    Q_PROPERTY(QColor background MEMBER m_background WRITE setBackground NOTIFY colorsChanged)
    Q_PROPERTY(QColor cursorColor MEMBER m_cursorColor WRITE setCursorColor NOTIFY colorsChanged)
    Q_PROPERTY(QColor selectionColor MEMBER m_selectionColor WRITE setSelectionColor NOTIFY colorsChanged)
    Q_PROPERTY(QVariantList ansiColors READ ansiColors WRITE setAnsiColors NOTIFY colorsChanged)
    Q_PROPERTY(int scrollOffset READ scrollOffset NOTIFY scrollOffsetChanged)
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
    void setForeground(const QColor &color);
    void setBackground(const QColor &color);
    void setCursorColor(const QColor &color);
    void setSelectionColor(const QColor &color);
    QVariantList ansiColors() const;
    void setAnsiColors(const QVariantList &colors);
    int scrollOffset() const { return m_scrollOffset; }
    bool hasSelection() const { return m_selecting || m_hasSelection; }
    int rows() const { return m_rows; }
    int columns() const { return m_cols; }

    Q_INVOKABLE void copy();
    Q_INVOKABLE void paste();
    Q_INVOKABLE void scrollBy(int lines);
    Q_INVOKABLE void scrollToBottom();
    Q_INVOKABLE QString selectedText() const;

    void paint(QPainter *painter) override;

signals:
    void sessionChanged();
    void fontChanged();
    void colorsChanged();
    void scrollOffsetChanged();
    void selectionChanged();
    void gridChanged();

protected:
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

private:
    struct Cell {
        int line = 0;
        int col = 0;
    };

    void measure();
    void relayout();
    Cell cellAt(QPointF point) const;
    bool forwardsMouse(Qt::KeyboardModifiers modifiers) const;
    bool selected(int line, int col) const;
    QColor colorOf(const VTermColor &color, bool foreground) const;
    void clearSelection();
    void setScrollOffset(int offset);

    QPointer<Session> m_session;
    QFont m_font;
    qreal m_cellWidth = 8, m_cellHeight = 16, m_ascent = 12;
    int m_rows = 24, m_cols = 80;
    QColor m_foreground = QColor("#ececee"), m_background = QColor("#0e0e10");
    QColor m_cursorColor = QColor("#FFD60A"), m_selectionColor = QColor("#3a3a40");
    QVector<QColor> m_palette;
    int m_scrollOffset = 0;

    bool m_selecting = false, m_hasSelection = false;
    Cell m_anchor, m_head;
    bool m_focused = false;
    int m_mouseButtons = 0;
};
