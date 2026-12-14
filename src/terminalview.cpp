#include "terminalview.h"

#include "host.h"
#include "wire.h"

#include <QBuffer>
#include <QClipboard>
#include <QDragEnterEvent>
#include <QDropEvent>
#include <QFile>
#include <QFileInfo>
#include <QFontDatabase>
#include <QFontMetricsF>
#include <QGuiApplication>
#include <QImage>
#include <QInputMethodEvent>
#include <QKeyEvent>
#include <QMimeData>
#include <QPainter>
#include <QUrl>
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

bool isImageExtension(const QString &ext) {
    const QString e = ext.toLower();
    return e == QLatin1String("png") || e == QLatin1String("jpg") || e == QLatin1String("jpeg")
        || e == QLatin1String("webp") || e == QLatin1String("gif");
}

QString quotePathIfNeeded(const QString &path) {
    for (const QChar c : path) {
        if (c.isSpace() || c == QLatin1Char('\'') || c == QLatin1Char('"') || c == QLatin1Char('\\')) {
            QString escaped = path;
            escaped.replace(QLatin1Char('\''), QStringLiteral("'\\''"));
            return QLatin1Char('\'') + escaped + QLatin1Char('\'');
        }
    }
    return path;
}

bool extractImageBytes(const QMimeData *mime, QByteArray *bytes, QString *ext) {
    if (!mime)
        return false;
    struct Format {
        const char *mimeType;
        const char *ext;
    };
    static constexpr Format formats[] = {
        {"image/png", "png"},
        {"image/jpeg", "jpg"},
        {"image/webp", "webp"},
        {"image/gif", "gif"},
    };
    for (const Format &f : formats) {
        if (mime->hasFormat(QLatin1String(f.mimeType))) {
            const QByteArray raw = mime->data(QLatin1String(f.mimeType));
            if (!raw.isEmpty()) {
                *bytes = raw;
                *ext = QLatin1String(f.ext);
                return true;
            }
        }
    }
    if (mime->hasImage()) {
        const QImage img = qvariant_cast<QImage>(mime->imageData());
        if (!img.isNull()) {
            QByteArray encoded;
            QBuffer buf(&encoded);
            buf.open(QIODevice::WriteOnly);
            if (img.save(&buf, "PNG") && !encoded.isEmpty()) {
                *bytes = encoded;
                *ext = QStringLiteral("png");
                return true;
            }
        }
    }
    return false;
}

QStringList localImageFiles(const QMimeData *mime) {
    if (!mime || !mime->hasUrls())
        return {};
    const QList<QUrl> urls = mime->urls();
    if (urls.isEmpty())
        return {};
    QStringList paths;
    for (const QUrl &url : urls) {
        if (!url.isLocalFile())
            return {};
        const QFileInfo info(url.toLocalFile());
        if (!info.isFile() || !isImageExtension(info.suffix()))
            return {};
        paths << info.absoluteFilePath();
    }
    return paths;
}

} // namespace

TerminalView::TerminalView(QQuickItem *parent) : QQuickPaintedItem(parent) {
    setFlag(ItemAcceptsInputMethod, true);
    setFlag(ItemAcceptsDrops, true);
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

    m_smoothTimer.setInterval(8); // ~120 Hz for silky easing on notched mice.
    connect(&m_smoothTimer, &QTimer::timeout, this, &TerminalView::stepSmoothScroll);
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
    stopSmoothScroll();
    m_scrollPixels = 0.0;
    m_wheelRemainder = 0.0;
    m_hasSelection = m_selecting = false;
    if (m_session) {
        m_session->setVisible(true);
        connect(m_session, &Session::damaged, this, [this] { update(); });
        connect(m_session, &Session::stateChanged, this, [this] { update(); });
        connect(m_session, &Session::scrollbackChanged, this, [this](int delta) {
            // Someone reading back through the scrollback keeps their exact
            // place while the agent writes underneath.
            if (delta == 0) {
                stopSmoothScroll();
                setScrollPixels(0.0);
            } else if (m_scrollPixels > 0.0 || m_smoothActive) {
                const qreal shift = delta * m_cellHeight;
                if (m_smoothActive)
                    m_targetScrollPixels = qBound(0.0, m_targetScrollPixels + shift, maxScrollPixels());
                setScrollPixels(m_scrollPixels + shift);
            }
            emit scrollMetricsChanged();
        });
        relayout();
    }
    emit scrollMetricsChanged();
    emit scrollOffsetChanged();
    emit selectionChanged();
    emit sessionChanged();
    update();
}

void TerminalView::setFontFamily(const QString &family) {
    if (family.isEmpty() || family == m_font.family())
        return;
    const qreal oldCellHeight = m_cellHeight;
    m_font.setFamily(family);
    measure();
    if (oldCellHeight > 0.0 && m_scrollPixels > 0.0)
        m_scrollPixels = qBound(0.0, (m_scrollPixels / oldCellHeight) * m_cellHeight, maxScrollPixels());
    relayout();
    emit fontChanged();
    emit scrollMetricsChanged();
    emit scrollOffsetChanged();
}

void TerminalView::setFontSize(int size) {
    size = qBound(8, size, 40);
    if (size == m_font.pixelSize())
        return;
    const qreal oldCellHeight = m_cellHeight;
    m_font.setPixelSize(size);
    measure();
    if (oldCellHeight > 0.0 && m_scrollPixels > 0.0)
        m_scrollPixels = qBound(0.0, (m_scrollPixels / oldCellHeight) * m_cellHeight, maxScrollPixels());
    relayout();
    emit fontChanged();
    emit scrollMetricsChanged();
    emit scrollOffsetChanged();
}

void TerminalView::setScrollSpeed(qreal speed) {
    speed = qBound(0.25, speed, 5.0);
    if (qFuzzyCompare(speed, m_scrollSpeed))
        return;
    m_scrollSpeed = speed;
    emit scrollSpeedChanged();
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
    m_cellHeight = qMax<qreal>(1.0, std::ceil(metrics.height()));
    m_ascent = metrics.ascent();

    m_fontBold = m_font;
    m_fontBold.setBold(true);
    m_fontItalic = m_font;
    m_fontItalic.setItalic(true);
    m_fontBoldItalic = m_font;
    m_fontBoldItalic.setBold(true);
    m_fontBoldItalic.setItalic(true);
}

void TerminalView::relayout() {
    const int cols = qMax(10, int(width() / m_cellWidth));
    const int rows = qMax(2, int(height() / m_cellHeight));
    if (cols != m_cols || rows != m_rows) {
        m_cols = cols;
        m_rows = rows;
        emit gridChanged();
        emit scrollMetricsChanged();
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
    if (VTERM_COLOR_IS_RGB(&color))
        return QColor(color.rgb.red, color.rgb.green, color.rgb.blue);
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
    const QRectF bounds(0, 0, width(), height());
    painter->fillRect(bounds, m_background);
    if (!m_session)
        return;

    painter->setClipRect(bounds);

    const int scrollback = m_session->scrollbackLines();
    const int wholeLines = int(std::floor(m_scrollPixels / m_cellHeight));
    const qreal subPixel = m_scrollPixels - wholeLines * m_cellHeight;
    const int top = scrollback - wholeLines;
    const int lastLine = scrollback + m_session->rows();
    const int cols = qMin(m_cols, m_session->cols());
    const bool checkSel = m_selecting || m_hasSelection;

    // When scrolled by a fractional pixel amount, draw one partial line above
    // row 0 and one partial line at the bottom so scrolling glides smoothly.
    const int firstRow = subPixel > 0.0 ? -1 : 0;
    const int lastRow = m_rows;

    static const VTermScreenCell blank = wire::blankCell();

    for (int row = firstRow; row <= lastRow; ++row) {
        const int line = top + row;
        if (line < 0)
            continue;
        if (line >= lastLine)
            break;
        const qreal y = row * m_cellHeight + subPixel;
        if (y >= height() || y + m_cellHeight <= 0)
            continue;

        const QVector<VTermScreenCell> *cells = m_session->rowCells(line);
        const int rowSize = cells ? int(cells->size()) : 0;
        const VTermScreenCell *rowData = cells ? cells->constData() : nullptr;

        // Coalesce contiguous background runs so colored blocks paint in a few
        // fillRect calls instead of one per cell.
        int bgStart = -1;
        QColor bgColor;
        auto flushBg = [&](int endCol) {
            if (bgStart >= 0) {
                painter->fillRect(QRectF(bgStart * m_cellWidth, y, (endCol - bgStart) * m_cellWidth, m_cellHeight),
                                  bgColor);
                bgStart = -1;
            }
        };

        for (int col = 0; col < cols; ++col) {
            const VTermScreenCell &cell = col < rowSize ? rowData[col] : blank;
            if (continuation(cell))
                continue;
            const int span = qMax(1, int(cell.width));
            QColor background = cell.attrs.reverse ? colorOf(cell.fg, true) : colorOf(cell.bg, false);
            if (checkSel && selected(line, col))
                background = m_selectionColor;
            if (background == m_background) {
                flushBg(col);
                continue;
            }
            if (bgStart < 0) {
                bgStart = col;
                bgColor = background;
            } else if (background != bgColor) {
                flushBg(col);
                bgStart = col;
                bgColor = background;
            }
            if (span > 1) {
                // Wide cell spans `span` columns; advance flush boundary past it.
                col += span - 1;
            }
        }
        flushBg(cols);

        // Text in runs of plain ASCII characters sharing a style.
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
            const VTermScreenCell &cell = col < rowSize ? rowData[col] : blank;
            if (continuation(cell) || cell.attrs.conceal) {
                flush();
                continue;
            }
            const uint32_t c = cell.chars[0];
            if (c == 0) {
                flush();
                continue;
            }
            if (c == ' ' && !cell.attrs.underline && !cell.attrs.strike) {
                if (!run.isEmpty() && !runUnderline && !runStrike)
                    run += QLatin1Char(' ');
                else
                    flush();
                continue;
            }
            const QColor color = cell.attrs.reverse ? colorOf(cell.bg, false) : colorOf(cell.fg, true);
            const QFont *font = cell.attrs.bold && cell.attrs.italic ? &m_fontBoldItalic
                              : cell.attrs.bold                     ? &m_fontBold
                              : cell.attrs.italic                   ? &m_fontItalic
                                                                    : &m_font;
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
            // Non-ASCII (box drawing, symbols, emoji, combining marks) is
            // placed in its own cell so fallback font advances stay aligned.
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
    if (m_scrollPixels < 0.5 && m_session->running() && m_session->cursorVisible()) {
        const VTermPos pos = m_session->cursor();
        const QRectF rect(pos.col * m_cellWidth, pos.row * m_cellHeight + subPixel, m_cellWidth, m_cellHeight);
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
    if (mods == Qt::ShiftModifier) {
        if (event->key() == Qt::Key_PageUp || event->key() == Qt::Key_PageDown) {
            scrollBy(event->key() == Qt::Key_PageUp ? m_rows - 1 : -(m_rows - 1));
            event->accept();
            return;
        }
        if (event->key() == Qt::Key_Home) {
            scrollToTop();
            event->accept();
            return;
        }
        if (event->key() == Qt::Key_End) {
            scrollToBottom();
            event->accept();
            return;
        }
    }

    // Ctrl+V with an image on the clipboard (and no plain text) pastes the
    // screenshot directly — matching Claude Code, Antigravity, and Codex while
    // also working on remote SSH hosts that have no local clipboard.
    if (mods == controlKey && event->key() == Qt::Key_V) {
        const QClipboard *cb = QGuiApplication::clipboard();
        if (cb && cb->text().isEmpty() && pasteMimeData(cb->mimeData(), true)) {
            event->accept();
            return;
        }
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
    const int wholeLines = int(std::floor(m_scrollPixels / m_cellHeight));
    const qreal subPixel = m_scrollPixels - wholeLines * m_cellHeight;
    const int row = int(std::floor((point.y() - subPixel) / m_cellHeight));
    const int line = qBound(0, scrollback - wholeLines + row, scrollback + m_rows - 1);
    const int col = qBound(0, int(point.x() / m_cellWidth), m_cols - 1);
    return {line, col};
}

bool TerminalView::forwardsMouse(Qt::KeyboardModifiers modifiers) const {
    // Shift always selects, as in other terminals, even when the agent has
    // asked for the mouse.
    return m_session && m_session->running() && m_session->wantsMouse() && !(modifiers & Qt::ShiftModifier)
        && m_scrollPixels < 0.5;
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
    if (event->phase() == Qt::ScrollBegin)
        m_wheelRemainder = 0.0;

    // Prefer Wayland / trackpad pixelDelta when present; otherwise convert
    // angleDelta (120 units = 1 standard detent = 3 lines, scaled for high-res
    // wheels so small sub-detent deltas are preserved rather than truncated).
    const int pixelY = event->pixelDelta().y();
    const int angleY = event->angleDelta().y();
    qreal deltaPx = 0.0;
    bool discreteNotch = false;
    if (pixelY != 0) {
        deltaPx = qreal(pixelY) * m_scrollSpeed;
    } else if (angleY != 0) {
        deltaPx = (qreal(angleY) / 120.0) * 3.0 * m_cellHeight * m_scrollSpeed;
        discreteNotch = qAbs(angleY) >= 120;
    } else {
        event->accept();
        return;
    }

    const bool forward = forwardsMouse(event->modifiers());
    const bool altArrows = !forward && m_session->altScreen() && m_session->running();
    if (forward || altArrows) {
        const qreal deltaLines = deltaPx / m_cellHeight;
        if ((deltaLines > 0 && m_wheelRemainder < 0) || (deltaLines < 0 && m_wheelRemainder > 0))
            m_wheelRemainder = 0.0;
        m_wheelRemainder += deltaLines;
        const int steps = int(std::trunc(m_wheelRemainder));
        if (steps != 0) {
            m_wheelRemainder -= steps;
            if (forward) {
                const Cell cell = cellAt(event->position());
                m_session->mouseMove(cell.line - m_session->scrollbackLines(), cell.col, VTERM_MOD_NONE);
                for (int i = 0; i < qAbs(steps); ++i)
                    m_session->mouseButton(steps > 0 ? 4 : 5, true, VTERM_MOD_NONE);
            } else {
                for (int i = 0; i < qAbs(steps); ++i)
                    m_session->key(steps > 0 ? VTERM_KEY_UP : VTERM_KEY_DOWN, VTERM_MOD_NONE);
            }
        }
        event->accept();
        return;
    }

    if (discreteNotch) {
        const qreal base = m_smoothActive ? m_targetScrollPixels : m_scrollPixels;
        animateScrollTo(base + deltaPx);
    } else {
        stopSmoothScroll();
        setScrollPixels(m_scrollPixels + deltaPx);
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

void TerminalView::pasteLocalPath(const QString &path) {
    if (!m_session || !m_session->running() || path.isEmpty())
        return;
    const QFileInfo info(path);
    const bool remote = m_session->host() && !m_session->host()->isLocal();
    if (remote && info.isFile() && isImageExtension(info.suffix())) {
        QFile file(info.absoluteFilePath());
        if (file.open(QIODevice::ReadOnly)) {
            const QByteArray bytes = file.read(32 * 1024 * 1024 + 1);
            if (!bytes.isEmpty() && bytes.size() <= 32 * 1024 * 1024) {
                m_session->pasteImage(bytes, info.suffix());
                return;
            }
        }
    }
    m_session->paste(quotePathIfNeeded(path));
}

bool TerminalView::pasteMimeData(const QMimeData *mime, bool imagesOnly) {
    if (!m_session || !m_session->running() || !mime)
        return false;

    const QStringList imageFiles = localImageFiles(mime);
    if (!imageFiles.isEmpty()) {
        const bool remote = m_session->host() && !m_session->host()->isLocal();
        if (remote) {
            for (const QString &file : imageFiles)
                pasteLocalPath(file);
        } else {
            QStringList quoted;
            for (const QString &file : imageFiles)
                quoted << quotePathIfNeeded(file);
            m_session->paste(quoted.join(QLatin1Char(' ')));
        }
        clearSelection();
        scrollToBottom();
        return true;
    }

    if (!imagesOnly) {
        const QString text = mime->text();
        if (!text.isEmpty()) {
            m_session->paste(text);
            clearSelection();
            scrollToBottom();
            return true;
        }
    }

    QByteArray imageBytes;
    QString ext;
    if (extractImageBytes(mime, &imageBytes, &ext)) {
        m_session->pasteImage(imageBytes, ext);
        clearSelection();
        scrollToBottom();
        return true;
    }

    // Fallback: QClipboard::image() can still yield an image on some platforms
    // even when mimeData()->hasImage() wasn't populated directly.
    if (const QClipboard *cb = QGuiApplication::clipboard(); cb && mime == cb->mimeData()) {
        const QImage img = cb->image();
        if (!img.isNull()) {
            QByteArray encoded;
            QBuffer buf(&encoded);
            buf.open(QIODevice::WriteOnly);
            if (img.save(&buf, "PNG") && !encoded.isEmpty()) {
                m_session->pasteImage(encoded, QStringLiteral("png"));
                clearSelection();
                scrollToBottom();
                return true;
            }
        }
    }
    return false;
}

void TerminalView::paste() {
    if (const QClipboard *cb = QGuiApplication::clipboard())
        pasteMimeData(cb->mimeData(), false);
}

void TerminalView::dragEnterEvent(QDragEnterEvent *event) {
    const QMimeData *mime = event->mimeData();
    if (m_session && m_session->running() && mime && (mime->hasUrls() || mime->hasImage()
                                                      || mime->hasFormat(QStringLiteral("image/png"))
                                                      || mime->hasFormat(QStringLiteral("image/jpeg"))
                                                      || mime->hasFormat(QStringLiteral("image/webp")))) {
        event->acceptProposedAction();
    } else {
        event->ignore();
    }
}

void TerminalView::dropEvent(QDropEvent *event) {
    if (!m_session || !m_session->running()) {
        event->ignore();
        return;
    }
    const QMimeData *mime = event->mimeData();
    if (!mime) {
        event->ignore();
        return;
    }
    if (pasteMimeData(mime, true)) {
        event->acceptProposedAction();
        return;
    }
    if (mime->hasUrls()) {
        QStringList paths;
        for (const QUrl &url : mime->urls())
            if (url.isLocalFile())
                paths << quotePathIfNeeded(url.toLocalFile());
        if (!paths.isEmpty()) {
            m_session->paste(paths.join(QLatin1Char(' ')));
            clearSelection();
            scrollToBottom();
            event->acceptProposedAction();
            return;
        }
    }
    event->ignore();
}

int TerminalView::scrollOffset() const { return int(std::round(m_scrollPixels / m_cellHeight)); }

qreal TerminalView::maxScrollPixels() const {
    return m_session ? qreal(m_session->scrollbackLines()) * m_cellHeight : 0.0;
}

qreal TerminalView::scrollPosition() const {
    const qreal maxPx = maxScrollPixels();
    if (maxPx <= 0.0)
        return 1.0;
    return qBound(0.0, 1.0 - (m_scrollPixels / maxPx), 1.0);
}

void TerminalView::setScrollPosition(qreal position) {
    stopSmoothScroll();
    const qreal maxPx = maxScrollPixels();
    setScrollPixels((1.0 - qBound(0.0, position, 1.0)) * maxPx);
}

qreal TerminalView::visibleFraction() const {
    const int sb = scrollbackLines();
    if (sb <= 0)
        return 1.0;
    return qBound(0.02, qreal(m_rows) / qreal(m_rows + sb), 1.0);
}

void TerminalView::scrollBy(int lines) {
    if (m_session) {
        stopSmoothScroll();
        setScrollPixels(m_scrollPixels + qreal(lines) * m_cellHeight);
    }
}

void TerminalView::scrollByPixels(qreal pixels) {
    if (m_session) {
        stopSmoothScroll();
        setScrollPixels(m_scrollPixels + pixels);
    }
}

void TerminalView::scrollToTop() {
    stopSmoothScroll();
    setScrollPixels(maxScrollPixels());
}

void TerminalView::scrollToBottom() {
    stopSmoothScroll();
    setScrollPixels(0.0);
}

void TerminalView::setScrollPixels(qreal pixels) {
    pixels = qBound(0.0, pixels, maxScrollPixels());
    if (qAbs(pixels - m_scrollPixels) < 0.01)
        return;
    m_scrollPixels = pixels;
    emit scrollOffsetChanged();
    update();
}

void TerminalView::animateScrollTo(qreal targetPixels) {
    const qreal clamped = qBound(0.0, targetPixels, maxScrollPixels());
    if (qAbs(clamped - m_scrollPixels) < 0.5) {
        stopSmoothScroll();
        setScrollPixels(clamped);
        return;
    }
    m_targetScrollPixels = clamped;
    if (!m_smoothActive) {
        m_smoothActive = true;
        m_smoothClock.start();
        m_smoothTimer.start();
        // Take an immediate first step so there is zero frame-1 latency.
        stepSmoothScroll();
    }
}

void TerminalView::stepSmoothScroll() {
    if (!m_smoothActive)
        return;
    const qreal dt = qBound<qreal>(4.0, qreal(m_smoothClock.restart()), 32.0);
    // Exponential ease-out (~30ms time constant: fast, crisp, settles in ~90ms).
    const qreal factor = 1.0 - std::exp(-dt / 28.0);
    const qreal remaining = m_targetScrollPixels - m_scrollPixels;
    if (qAbs(remaining) < 0.5) {
        const qreal dest = m_targetScrollPixels;
        stopSmoothScroll();
        setScrollPixels(dest);
        return;
    }
    setScrollPixels(m_scrollPixels + remaining * factor);
}

void TerminalView::stopSmoothScroll() {
    m_smoothActive = false;
    m_smoothTimer.stop();
}

void TerminalView::clearSelection() {
    if (!m_hasSelection && !m_selecting)
        return;
    m_hasSelection = m_selecting = false;
    emit selectionChanged();
    update();
}
