#pragma once

#include <QByteArray>
#include <QIODevice>
#include <QCborArray>
#include <QCborMap>
#include <QObject>
#include <QPointer>
#include <QVector>


#include "protocol.h"

extern "C" {
#include <vterm.h>
}

// The window's side of what it and crewd say to each other (crewd/protocol.h):
// reading crewd's rows back into cells, and frames over a QIODevice.
namespace wire {

constexpr int protocolVersion = crewd::protocolVersion;

VTermScreenCell blankCell();

// A row as crewd::encodeRow sends it, back to cells, padded with blanks to
// `cols` when that's longer.
QVector<VTermScreenCell> decodeRow(const QCborArray &runs, int cols = 0);

} // namespace wire

// Messages over a byte stream. It reads whatever arrives and hands over each
// message once all of it is there. A socket reads and writes the same device;
// a process reads its stdout and writes its stdin, which QProcess also does
// through one device.
class Channel : public QObject {
    Q_OBJECT

public:
    explicit Channel(QIODevice *device, QObject *parent = nullptr);

    void send(const QCborMap &message);
    // What has been sent but not yet written out: a slow link backs up here.
    qint64 backlog() const;
    QIODevice *device() const { return m_device; }

signals:
    void received(const QCborMap &message);
    // Something arrived that isn't a frame; the other end isn't crewd.
    void garbled();

private:
    void read();

    QPointer<QIODevice> m_device;
    QByteArray m_buffer;
    bool m_garbled = false;
};
