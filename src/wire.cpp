#include "wire.h"

#include <QCborValue>
#include <QDir>
#include <QIODevice>
#include <QStandardPaths>
#include <QtEndian>

#include <cstring>
#include <unistd.h>

namespace {

// Bigger than any screen or snapshot; anything larger is a stream that isn't
// crewd's.
constexpr quint32 frameLimit = 64 * 1024 * 1024;

int packAttrs(const VTermScreenCellAttrs &a) {
    return int(a.bold) | int(a.underline) << 1 | int(a.italic) << 3 | int(a.blink) << 4 | int(a.reverse) << 5
         | int(a.conceal) << 6 | int(a.strike) << 7 | int(a.font) << 8 | int(a.dwl) << 12 | int(a.dhl) << 13
         | int(a.small) << 15 | int(a.baseline) << 16;
}

VTermScreenCellAttrs unpackAttrs(qint64 v) {
    VTermScreenCellAttrs a;
    std::memset(&a, 0, sizeof a);
    a.bold = v & 1;
    a.underline = (v >> 1) & 3;
    a.italic = (v >> 3) & 1;
    a.blink = (v >> 4) & 1;
    a.reverse = (v >> 5) & 1;
    a.conceal = (v >> 6) & 1;
    a.strike = (v >> 7) & 1;
    a.font = (v >> 8) & 15;
    a.dwl = (v >> 12) & 1;
    a.dhl = (v >> 13) & 3;
    a.small = (v >> 15) & 1;
    a.baseline = (v >> 16) & 3;
    return a;
}

// The color's type flags above 24 bits of either an index or RGB.
qint64 packColor(const VTermColor &c) {
    const qint64 type = c.type;
    if (VTERM_COLOR_IS_INDEXED(&c))
        return type << 24 | c.indexed.idx;
    return type << 24 | qint64(c.rgb.red) << 16 | qint64(c.rgb.green) << 8 | c.rgb.blue;
}

VTermColor unpackColor(qint64 v) {
    VTermColor c;
    std::memset(&c, 0, sizeof c);
    c.type = uint8_t(v >> 24);
    if (VTERM_COLOR_IS_INDEXED(&c)) {
        c.indexed.idx = uint8_t(v & 0xff);
    } else {
        c.rgb.red = uint8_t(v >> 16);
        c.rgb.green = uint8_t(v >> 8);
        c.rgb.blue = uint8_t(v);
    }
    return c;
}

int codepoints(const VTermScreenCell &cell) {
    int n = 0;
    while (n < VTERM_MAX_CHARS_PER_CELL && cell.chars[n] && cell.chars[n] != uint32_t(-1))
        ++n;
    return n;
}

bool isBlank(const VTermScreenCell &cell) {
    return (cell.chars[0] == 0 || cell.chars[0] == ' ') && VTERM_COLOR_IS_DEFAULT_BG(&cell.bg)
        && !cell.attrs.reverse && !cell.attrs.underline && !cell.attrs.strike;
}

QString fromCodepoint(uint32_t c) {
    const char32_t ch = c;
    return QString::fromUcs4(&ch, 1);
}

} // namespace

namespace wire {

QString defaultSocketPath() {
    if (const QString path = qEnvironmentVariable("CREW_SOCKET"); !path.isEmpty())
        return path;
    QString folder = qEnvironmentVariable("XDG_RUNTIME_DIR");
    folder = folder.isEmpty() ? QStringLiteral("/tmp/crew-%1").arg(::getuid()) : folder + "/crew";
    return folder + "/crewd.sock";
}

QString defaultStateDirectory() {
    if (const QString path = qEnvironmentVariable("CREW_STATE"); !path.isEmpty())
        return path;
    return QDir::homePath() + "/.config/crew";
}

VTermScreenCell blankCell() {
    VTermScreenCell cell;
    std::memset(&cell, 0, sizeof cell);
    cell.width = 1;
    cell.fg.type = VTERM_COLOR_DEFAULT_FG;
    cell.bg.type = VTERM_COLOR_DEFAULT_BG;
    return cell;
}

QCborArray encodeRow(const VTermScreenCell *cells, int count) {
    while (count > 0 && isBlank(cells[count - 1]))
        --count;
    QCborArray runs;
    int i = 0;
    while (i < count) {
        const VTermScreenCell &first = cells[i];
        const int width = first.width >= 2 ? 2 : 1;
        const qint64 attrs = packAttrs(first.attrs), fg = packColor(first.fg), bg = packColor(first.bg);
        if (codepoints(first) > 1) {
            QString text;
            for (int k = 0; k < codepoints(first); ++k)
                text += fromCodepoint(first.chars[k]);
            runs.append(QCborArray{attrs, fg, bg, width, text, true});
            i += width;
            continue;
        }
        QString text;
        while (i < count) {
            const VTermScreenCell &cell = cells[i];
            if ((cell.width >= 2 ? 2 : 1) != width || codepoints(cell) > 1 || packAttrs(cell.attrs) != attrs
                || packColor(cell.fg) != fg || packColor(cell.bg) != bg)
                break;
            text += codepoints(cell) == 0 ? QStringLiteral(" ") : fromCodepoint(cell.chars[0]);
            i += width;
        }
        runs.append(QCborArray{attrs, fg, bg, width, text});
    }
    return runs;
}

QVector<VTermScreenCell> decodeRow(const QCborArray &runs, int cols) {
    QVector<VTermScreenCell> cells;
    cells.reserve(qMax(cols, 16));
    for (const QCborValue &value : runs) {
        const QCborArray run = value.toArray();
        VTermScreenCell cell = blankCell();
        cell.attrs = unpackAttrs(run.at(0).toInteger());
        cell.fg = unpackColor(run.at(1).toInteger());
        cell.bg = unpackColor(run.at(2).toInteger());
        cell.width = run.at(3).toInteger() >= 2 ? 2 : 1;
        const QList<uint> chars = run.at(4).toString().toUcs4();
        const auto add = [&](VTermScreenCell c) {
            cells << c;
            // The right half of a wide character, as libvterm gives it.
            if (c.width == 2) {
                VTermScreenCell half = c;
                std::memset(half.chars, 0, sizeof half.chars);
                half.chars[0] = uint32_t(-1);
                half.width = 1;
                cells << half;
            }
        };
        if (run.at(5).toBool()) {
            for (int k = 0; k < chars.size() && k < VTERM_MAX_CHARS_PER_CELL; ++k)
                cell.chars[k] = chars[k];
            add(cell);
            continue;
        }
        for (const uint c : chars) {
            std::memset(cell.chars, 0, sizeof cell.chars);
            cell.chars[0] = c == ' ' ? 0 : c;
            add(cell);
        }
    }
    while (cells.size() < cols)
        cells << blankCell();
    return cells;
}

} // namespace wire

Channel::Channel(QIODevice *device, QObject *parent) : QObject(parent), m_device(device) {
    connect(device, &QIODevice::readyRead, this, &Channel::read);
    // Anything that came before the channel was made.
    if (device->bytesAvailable() > 0)
        QMetaObject::invokeMethod(this, &Channel::read, Qt::QueuedConnection);
}

void Channel::send(const QCborMap &message) {
    if (!m_device || !m_device->isWritable())
        return;
    const QByteArray body = message.toCborValue().toCbor();
    char length[4];
    qToBigEndian(quint32(body.size()), length);
    m_device->write(length, 4);
    m_device->write(body);
}

qint64 Channel::backlog() const { return m_device ? m_device->bytesToWrite() : 0; }

void Channel::read() {
    if (!m_device || m_garbled)
        return;
    m_buffer += m_device->readAll();
    // A message can close the channel, and with it this object.
    QPointer<Channel> self(this);
    while (self && m_buffer.size() >= 4) {
        const quint32 length = qFromBigEndian<quint32>(m_buffer.constData());
        if (length > frameLimit) {
            m_garbled = true;
            emit garbled();
            return;
        }
        if (quint32(m_buffer.size()) < 4 + length)
            break;
        const QCborValue value = QCborValue::fromCbor(m_buffer.mid(4, int(length)));
        m_buffer.remove(0, int(4 + length));
        if (!value.isMap()) {
            m_garbled = true;
            emit garbled();
            return;
        }
        emit received(value.toMap());
    }
}
