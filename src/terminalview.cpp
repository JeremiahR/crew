#include "terminalview.h"

#include <QClipboard>
#include <QFontDatabase>
#include <QFontMetricsF>
#include <QGuiApplication>
#include <QInputMethodEvent>
#include <QKeyEvent>
#include <QPainter>
#include <QWheelEvent>

#include <cmath>

namespace {

// The key that makes control codes. On macOS Qt calls Cmd "Control" and the
// real Ctrl key "Meta": Cmd is the app's (its shortcuts), Ctrl the agent's.
#ifdef Q_OS_MACOS
constexpr Qt::KeyboardModifier controlKey = Qt::MetaModifier;
constexpr Qt::KeyboardModifier appKey = Qt::ControlModifier;
#else
constexpr Qt::KeyboardModifier controlKey = Qt::ControlModifier;
constexpr Qt::KeyboardModifier appKey = Qt::NoModifier;
#endif

VTermModifier modifiers(Qt::KeyboardModifiers mods) {
    int result = VTERM_MOD_NONE;
    if (mods & Qt::ShiftModifier)
        result |= VTERM_MOD_SHIFT;
    if (mods & Qt::AltModifier)
        result |= VTERM_MOD_ALT;
    if (mods & controlKey)
        result |= VTERM_MOD_CTRL;
    return VTermModifier(result);
}

// Alt and a printable key is Esc and the key, as terminals send it. On macOS
// Option types a different character instead (Option-e, e is é), which
// arrives already composed, so it goes through as typed.
#ifdef Q_OS_MACOS
constexpr bool altPrefixesText = false;
#else
constexpr bool altPrefixesText = true;
#endif

bool continuation(const VTermScreenCell &cell) { return cell.chars[0] == uint32_t(-1); }

} // namespace

TerminalView::TerminalView(QQuickItem *parent) : QQuickPaintedItem(parent) {
    setFlag(ItemAcceptsInputMethod, true);
    setFlag(ItemIsFocusScope, false);
    setAcceptedMouseButtons(Qt::LeftButton | Qt::MiddleButton | Qt::RightButton);
    setOpaquePainting(true);
    setActiveFocusOnTab(false);
    // The system's fixed-width font until the theme names one: monospace's
    // on Linux, Menlo or SF Mono on macOS, which knows no "monospace".
    m_font = QFontDatabase::systemFont(QFontDatabase::FixedFont);
    m_font.setStyleHint(QFont::Monospace);
    m_font.setFixedPitch(true);
    m_font.setPixelSize(14);
    measure();
}

void TerminalView::setSession(QObject *object) {
    auto *session = qobject_cast<Session *>(object);
    if (session == m_session)
        return;
    if (m_session) {
        m_session->setVisible(false);
        disconnect(m_session, nullptr, this, nullptr);
    }
    m_session = session;
    m_scrollOffset = 0;
    m_hasSelection = m_selecting = false;
    if (m_session) {
        m_session->setVisible(true);
        connect(m_session, &Session::damaged, this, [this] { update(); });
        connect(m_session, &Session::stateChanged, this, [this] { update(); });
        connect(m_session, &Session::scrollbackChanged, this, [this](int delta) {
            // Someone reading back through the scrollback keeps their place
            // while the agent writes underneath.
            if (delta == 0)
                setScrollOffset(0);
            else if (m_scrollOffset > 0)
                setScrollOffset(m_scrollOffset + delta);
        });
        relayout();
    }
    emit scrollOffsetChanged();
    emit selectionChanged();
    emit sessionChanged();
    update();
}

void TerminalView::setFontFamily(const QString &family) {
    if (family.isEmpty() || family == m_font.family())
        return;
    m_font.setFamily(family);
    measure();
    relayout();
    emit fontChanged();
}

void TerminalView::setFontSize(int size) {
    size = qBound(8, size, 40);
    if (size == m_font.pixelSize())
        return;
    m_font.setPixelSize(size);
    measure();
    relayout();
    emit fontChanged();
}

void TerminalView::setForeground(const QColor &color) {
    m_foreground = color;
    emit colorsChanged();
    update();
}

void TerminalView::setBackground(const QColor &color) {
    m_background = color;
    setFillColor(color);
    emit colorsChanged();
    update();
}

void TerminalView::setCursorColor(const QColor &color) {
    m_cursorColor = color;
    emit colorsChanged();
    update();
}

void TerminalView::setSelectionColor(const QColor &color) {
    m_selectionColor = color;
    emit colorsChanged();
    update();
}

QVariantList TerminalView::ansiColors() const {
    QVariantList list;
    for (const QColor &color : m_palette)
        list << color;
    return list;
}

void TerminalView::setAnsiColors(const QVariantList &colors) {
    m_palette.clear();
    for (const QVariant &value : colors)
        m_palette << value.value<QColor>();
    emit colorsChanged();
    update();
}

void TerminalView::measure() {
    const QFontMetricsF metrics(m_font);
    m_cellWidth = metrics.horizontalAdvance(QLatin1Char('M'));
    m_cellHeight = std::ceil(metrics.height());
    m_ascent = metrics.ascent();
}

void TerminalView::relayout() {
    const int cols = qMax(10, int(width() / m_cellWidth));
    const int rows = qMax(2, int(height() / m_cellHeight));
    if (cols != m_cols || rows != m_rows) {
        m_cols = cols;
        m_rows = rows;
        emit gridChanged();
    }
    // Nothing is started until the view has a real size, or the agent would
    // draw its first screen for a terminal that is about to change shape.
    if (m_session && width() > 0 && height() > 0)
        m_session->attach(m_rows, m_cols);
    update();
}

void TerminalView::geometryChange(const QRectF &newGeometry, const QRectF &oldGeometry) {
    QQuickPaintedItem::geometryChange(newGeometry, oldGeometry);
    if (newGeometry.size() != oldGeometry.size())
        relayout();
}

QColor TerminalView::colorOf(const VTermColor &color, bool foreground) const {
    if (foreground && VTERM_COLOR_IS_DEFAULT_FG(&color))
        return m_foreground;
    if (!foreground && VTERM_COLOR_IS_DEFAULT_BG(&color))
        return m_background;
    if (VTERM_COLOR_IS_INDEXED(&color) && color.indexed.idx < m_palette.size())
        return m_palette[color.indexed.idx];
    return m_session->toRgb(color);
}

bool TerminalView::selected(int line, int col) const {
    if (!m_selecting && !m_hasSelection)
        return false;
    Cell from = m_anchor, to = m_head;
    if (to.line < from.line || (to.line == from.line && to.col < from.col))
        std::swap(from, to);
    if (line < from.line || line > to.line)
        return false;
    if (line == from.line && col < from.col)
        return false;
    if (line == to.line && col > to.col)
        return false;
    return true;
}

void TerminalView::paint(QPainter *painter) {
    painter->fillRect(QRectF(0, 0, width(), height()), m_background);
    if (!m_session)
        return;

    QFont bold = m_font, italic = m_font, boldItalic = m_font;
    bold.setBold(true);
    italic.setItalic(true);
    boldItalic.setBold(true);
    boldItalic.setItalic(true);

    const int scrollback = m_session->scrollbackLines();
    const int top = scrollback - m_scrollOffset;
    const int lastLine = scrollback + m_session->rows();
    const int cols = qMin(m_cols, m_session->cols());

    for (int row = 0; row < m_rows; ++row) {
        const int line = top + row;
        if (line >= lastLine)
            break;
        const qreal y = row * m_cellHeight;

        // Backgrounds first, so a glyph that overhangs its cell (an italic, a
        // wide emoji) isn't cut off by the next cell's background.
        for (int col = 0; col < cols; ++col) {
            const VTermScreenCell cell = m_session->cell(line, col);
            if (continuation(cell))
                continue;
            const int span = qMax(1, int(cell.width));
            QColor background = cell.attrs.reverse ? colorOf(cell.fg, true) : colorOf(cell.bg, false);
            if (selected(line, col))
                background = m_selectionColor;
            if (background != m_background)
                painter->fillRect(QRectF(col * m_cellWidth, y, span * m_cellWidth, m_cellHeight), background);
        }

        // Then the text, in runs of plain characters that share a style, so
        // a full screen is a few hundred draw calls rather than thousands.
        QString run;
        int runStart = 0;
        QColor runColor;
        const QFont *runFont = &m_font;
        int runUnderline = 0;
        bool runStrike = false;
        auto flush = [&] {
            if (run.isEmpty())
                return;
            painter->setFont(*runFont);
            painter->setPen(runColor);
            const qreal x = runStart * m_cellWidth;
            painter->drawText(QPointF(x, y + m_ascent), run);
            const qreal w = run.size() * m_cellWidth;
            if (runUnderline)
                painter->fillRect(QRectF(x, y + m_ascent + 2, w, 1), runColor);
            if (runStrike)
                painter->fillRect(QRectF(x, y + m_cellHeight / 2, w, 1), runColor);
            run.clear();
        };

        for (int col = 0; col < cols; ++col) {
            const VTermScreenCell cell = m_session->cell(line, col);
            if (continuation(cell) || cell.attrs.conceal) {
                flush();
                continue;
            }
            QColor color = cell.attrs.reverse ? colorOf(cell.bg, false) : colorOf(cell.fg, true);
            const QFont *font = cell.attrs.bold && cell.attrs.italic ? &boldItalic
                              : cell.attrs.bold                     ? &bold
                              : cell.attrs.italic                   ? &italic
                                                                    : &m_font;
            const uint32_t c = cell.chars[0];
            const bool simple = c >= 0x20 && c < 0x7f && cell.chars[1] == 0 && cell.width <= 1;
            if (simple && (run.isEmpty() || (color == runColor && font == runFont
                                             && int(cell.attrs.underline) == runUnderline
                                             && bool(cell.attrs.strike) == runStrike))) {
                if (run.isEmpty()) {
                    runStart = col;
                    runColor = color;
                    runFont = font;
                    runUnderline = cell.attrs.underline;
                    runStrike = cell.attrs.strike;
                }
                run += QChar(char16_t(c));
                continue;
            }
            flush();
            if (simple) {
                runStart = col;
                runColor = color;
                runFont = font;
                runUnderline = cell.attrs.underline;
                runStrike = cell.attrs.strike;
                run += QChar(char16_t(c));
                continue;
            }
            if (c == 0 || c == ' ')
                continue;
            // Anything else (box drawing, symbols, emoji, combining marks) is
            // placed in its own cell, so a fallback font's advance can't push
            // the rest of the line out of the grid.
            QString text;
            for (int i = 0; i < VTERM_MAX_CHARS_PER_CELL && cell.chars[i]; ++i)
                text += QString::fromUcs4(reinterpret_cast<const char32_t *>(&cell.chars[i]), 1);
            painter->setFont(*font);
            painter->setPen(color);
            painter->drawText(QPointF(col * m_cellWidth, y + m_ascent), text);
            if (cell.attrs.underline)
                painter->fillRect(QRectF(col * m_cellWidth, y + m_ascent + 2, qMax(1, int(cell.width)) * m_cellWidth, 1),
                                  color);
        }
        flush();
    }

    // The cursor, where the agent left it, unless it hid it.
    if (m_scrollOffset == 0 && m_session->running() && m_session->cursorVisible()) {
        const VTermPos pos = m_session->cursor();
        const QRectF rect(pos.col * m_cellWidth, pos.row * m_cellHeight, m_cellWidth, m_cellHeight);
        if (m_focused) {
            painter->fillRect(rect, m_cursorColor);
            const VTermScreenCell cell = m_session->cell(scrollback + pos.row, pos.col);
            if (cell.chars[0] > 0x20 && !continuation(cell)) {
                painter->setFont(m_font);
                painter->setPen(m_background);
                painter->drawText(QPointF(rect.x(), rect.y() + m_ascent),
                                  QString::fromUcs4(reinterpret_cast<const char32_t *>(&cell.chars[0]), 1));
            }
        } else {
            painter->setPen(m_cursorColor);
            painter->setBrush(Qt::NoBrush);
            painter->drawRect(rect.adjusted(0.5, 0.5, -0.5, -0.5));
        }
    }
}

void TerminalView::keyPressEvent(QKeyEvent *event) {
    if (!m_session || !m_session->running()) {
        event->ignore();
        return;
    }
    const Qt::KeyboardModifiers mods = event->modifiers();
    const VTermModifier mod = modifiers(mods);

    // Cmd is for the app, never the agent: one with no shortcut does nothing.
    if (appKey != Qt::NoModifier && (mods & appKey)) {
        event->ignore();
        return;
    }

    // Reading back through the scrollback stays in the view.
    if (mods == Qt::ShiftModifier && (event->key() == Qt::Key_PageUp || event->key() == Qt::Key_PageDown)) {
        scrollBy(event->key() == Qt::Key_PageUp ? m_rows - 1 : -(m_rows - 1));
        event->accept();
        return;
    }

    VTermKey key = VTERM_KEY_NONE;
    switch (event->key()) {
    case Qt::Key_Return:
    case Qt::Key_Enter: key = VTERM_KEY_ENTER; break;
    case Qt::Key_Tab: key = VTERM_KEY_TAB; break;
    case Qt::Key_Backtab: key = VTERM_KEY_TAB; break;
    case Qt::Key_Backspace: key = VTERM_KEY_BACKSPACE; break;
    case Qt::Key_Escape: key = VTERM_KEY_ESCAPE; break;
    case Qt::Key_Up: key = VTERM_KEY_UP; break;
    case Qt::Key_Down: key = VTERM_KEY_DOWN; break;
    case Qt::Key_Left: key = VTERM_KEY_LEFT; break;
    case Qt::Key_Right: key = VTERM_KEY_RIGHT; break;
    case Qt::Key_Insert: key = VTERM_KEY_INS; break;
    case Qt::Key_Delete: key = VTERM_KEY_DEL; break;
    case Qt::Key_Home: key = VTERM_KEY_HOME; break;
    case Qt::Key_End: key = VTERM_KEY_END; break;
    case Qt::Key_PageUp: key = VTERM_KEY_PAGEUP; break;
    case Qt::Key_PageDown: key = VTERM_KEY_PAGEDOWN; break;
    default:
        if (event->key() >= Qt::Key_F1 && event->key() <= Qt::Key_F12)
            key = VTermKey(VTERM_KEY_FUNCTION(event->key() - Qt::Key_F1 + 1));
        break;
    }

    if (key != VTERM_KEY_NONE) {
        m_session->key(key, event->key() == Qt::Key_Backtab ? VTermModifier(mod | VTERM_MOD_SHIFT) : mod);
    } else if ((mods & controlKey) && event->key() >= Qt::Key_A && event->key() <= Qt::Key_Z) {
        // Ctrl and a letter is the letter's control code whatever the layout
        // makes of Shift.
        const uint32_t letter = uint32_t('a' + (event->key() - Qt::Key_A));
        m_session->character(letter, VTermModifier(mod & ~VTERM_MOD_SHIFT));
    } else if ((mods & controlKey) && event->key() == Qt::Key_Space) {
        m_session->writeRaw(QByteArray(1, '\0'));
    } else {
        const QString text = event->text();
        if (text.isEmpty()) {
            event->ignore();
            return;
        }
        for (const char32_t c : text.toUcs4()) {
            if (c < 0x20 || c == 0x7f)
                m_session->writeRaw(QByteArray(1, char(c)));
            else
                m_session->character(c, altPrefixesText && (mods & Qt::AltModifier) ? VTERM_MOD_ALT : VTERM_MOD_NONE);
        }
    }
    event->accept();
    clearSelection();
    scrollToBottom();
}

void TerminalView::inputMethodEvent(QInputMethodEvent *event) {
    if (m_session && m_session->running()) {
        for (const char32_t c : event->commitString().toUcs4())
            m_session->character(c, VTERM_MOD_NONE);
        scrollToBottom();
    }
    event->accept();
}

QVariant TerminalView::inputMethodQuery(Qt::InputMethodQuery query) const {
    switch (query) {
    case Qt::ImEnabled:
        return true;
    case Qt::ImCursorRectangle:
        if (m_session) {
            const VTermPos pos = m_session->cursor();
            return QRectF(pos.col * m_cellWidth, pos.row * m_cellHeight, m_cellWidth, m_cellHeight);
        }
        return QRectF();
    case Qt::ImFont:
        return m_font;
    default:
        return QQuickPaintedItem::inputMethodQuery(query);
    }
}

TerminalView::Cell TerminalView::cellAt(QPointF point) const {
    const int scrollback = m_session ? m_session->scrollbackLines() : 0;
    const int row = qBound(0, int(point.y() / m_cellHeight), m_rows - 1);
    const int col = qBound(0, int(point.x() / m_cellWidth), m_cols - 1);
    return {scrollback - m_scrollOffset + row, col};
}

bool TerminalView::forwardsMouse(Qt::KeyboardModifiers modifiers) const {
    // Shift always selects, as in other terminals, even when the agent has
    // asked for the mouse.
    return m_session && m_session->running() && m_session->wantsMouse() && !(modifiers & Qt::ShiftModifier)
        && m_scrollOffset == 0;
}

void TerminalView::mousePressEvent(QMouseEvent *event) {
    forceActiveFocus(Qt::MouseFocusReason);
    if (!m_session)
        return;
    const Cell cell = cellAt(event->position());
    if (forwardsMouse(event->modifiers())) {
        const int button = event->button() == Qt::LeftButton ? 1 : event->button() == Qt::MiddleButton ? 2 : 3;
        m_mouseButtons |= event->button();
        const int row = cell.line - m_session->scrollbackLines();
        m_session->mouseMove(row, cell.col, modifiers(event->modifiers()));
        m_session->mouseButton(button, true, modifiers(event->modifiers()));
        event->accept();
        return;
    }
    if (event->button() == Qt::MiddleButton) {
        const QString text = QGuiApplication::clipboard()->text(QClipboard::Selection);
        if (!text.isEmpty() && m_session->running())
            m_session->paste(text);
        event->accept();
        return;
    }
    if (event->button() != Qt::LeftButton) {
        event->ignore();
        return;
    }
    m_hasSelection = false;
    m_selecting = true;
    m_anchor = m_head = cell;
    emit selectionChanged();
    update();
    event->accept();
}

void TerminalView::mouseMoveEvent(QMouseEvent *event) {
    if (!m_session)
        return;
    const Cell cell = cellAt(event->position());
    if (m_mouseButtons) {
        m_session->mouseMove(cell.line - m_session->scrollbackLines(), cell.col, modifiers(event->modifiers()));
        return;
    }
    if (m_selecting) {
        // Dragging past an edge reads on through the scrollback.
        if (event->position().y() < 0)
            scrollBy(1);
        else if (event->position().y() > height())
            scrollBy(-1);
        m_head = cellAt(event->position());
        update();
    }
}

void TerminalView::mouseReleaseEvent(QMouseEvent *event) {
    if (!m_session)
        return;
    if (m_mouseButtons & event->button()) {
        m_mouseButtons &= ~int(event->button());
        const Cell cell = cellAt(event->position());
        const int button = event->button() == Qt::LeftButton ? 1 : event->button() == Qt::MiddleButton ? 2 : 3;
        m_session->mouseMove(cell.line - m_session->scrollbackLines(), cell.col, modifiers(event->modifiers()));
        m_session->mouseButton(button, false, modifiers(event->modifiers()));
        return;
    }
    if (!m_selecting)
        return;
    m_selecting = false;
    m_hasSelection = m_anchor.line != m_head.line || m_anchor.col != m_head.col;
    if (m_hasSelection)
        QGuiApplication::clipboard()->setText(selectedText(), QClipboard::Selection);
    emit selectionChanged();
    update();
}

void TerminalView::mouseDoubleClickEvent(QMouseEvent *event) {
    if (!m_session || forwardsMouse(event->modifiers()) || event->button() != Qt::LeftButton) {
        mousePressEvent(event);
        return;
    }
    // A word is a run of anything but spaces, so a path or URL selects whole.
    const Cell at = cellAt(event->position());
    auto blank = [&](int col) {
        const VTermScreenCell cell = m_session->cell(at.line, col);
        return cell.chars[0] == 0 || cell.chars[0] == ' ';
    };
    if (blank(at.col))
        return;
    int from = at.col, to = at.col;
    while (from > 0 && !blank(from - 1))
        --from;
    while (to < m_cols - 1 && !blank(to + 1))
        ++to;
    m_anchor = {at.line, from};
    m_head = {at.line, to};
    m_selecting = false;
    m_hasSelection = true;
    QGuiApplication::clipboard()->setText(selectedText(), QClipboard::Selection);
    emit selectionChanged();
    update();
}

void TerminalView::wheelEvent(QWheelEvent *event) {
    if (!m_session)
        return;
    const int steps = event->angleDelta().y() / 40;
    if (steps == 0) {
        event->accept();
        return;
    }
    if (forwardsMouse(event->modifiers())) {
        const Cell cell = cellAt(event->position());
        for (int i = 0; i < qAbs(steps); ++i) {
            m_session->mouseMove(cell.line - m_session->scrollbackLines(), cell.col, VTERM_MOD_NONE);
            m_session->mouseButton(steps > 0 ? 4 : 5, true, VTERM_MOD_NONE);
        }
    } else if (m_session->altScreen() && m_session->running()) {
        // A full-screen program with no mouse of its own scrolls by arrows.
        for (int i = 0; i < qAbs(steps); ++i)
            m_session->key(steps > 0 ? VTERM_KEY_UP : VTERM_KEY_DOWN, VTERM_MOD_NONE);
    } else {
        scrollBy(steps);
    }
    event->accept();
}

void TerminalView::focusInEvent(QFocusEvent *event) {
    QQuickPaintedItem::focusInEvent(event);
    m_focused = true;
    update();
}

void TerminalView::focusOutEvent(QFocusEvent *event) {
    QQuickPaintedItem::focusOutEvent(event);
    m_focused = false;
    update();
}

QString TerminalView::selectedText() const {
    if (!m_session || (!m_hasSelection && !m_selecting))
        return {};
    Cell from = m_anchor, to = m_head;
    if (to.line < from.line || (to.line == from.line && to.col < from.col))
        std::swap(from, to);
    return m_session->text(from.line, from.col, to.line, to.col);
}

void TerminalView::copy() {
    const QString text = selectedText();
    if (!text.isEmpty())
        QGuiApplication::clipboard()->setText(text);
}

void TerminalView::paste() {
    const QString text = QGuiApplication::clipboard()->text();
    if (m_session && m_session->running() && !text.isEmpty()) {
        m_session->paste(text);
        clearSelection();
        scrollToBottom();
    }
}

void TerminalView::scrollBy(int lines) {
    if (m_session)
        setScrollOffset(m_scrollOffset + lines);
}

void TerminalView::scrollToBottom() { setScrollOffset(0); }

void TerminalView::setScrollOffset(int offset) {
    const int limit = m_session ? m_session->scrollbackLines() : 0;
    offset = qBound(0, offset, limit);
    if (offset == m_scrollOffset)
        return;
    m_scrollOffset = offset;
    emit scrollOffsetChanged();
    update();
}

void TerminalView::clearSelection() {
    if (!m_hasSelection && !m_selecting)
        return;
    m_hasSelection = m_selecting = false;
    emit selectionChanged();
    update();
}
