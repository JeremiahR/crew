#include "wire.h"

#include <QCborValue>
#include <QIODevice>
#include <QtEndian>

#include <cstring>

namespace {

// crewd packs these in crewd/rows.cpp; the two change together.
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

} // namespace

namespace wire {

VTermScreenCell blankCell() {
    VTermScreenCell cell;
    std::memset(&cell, 0, sizeof cell);
    cell.width = 1;
    cell.fg.type = VTERM_COLOR_DEFAULT_FG;
    cell.bg.type = VTERM_COLOR_DEFAULT_BG;
    return cell;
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
        if (length > crewd::frameLimit) {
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
