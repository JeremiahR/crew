#pragma once

#include <QByteArray>
#include <QIODevice>
#include <QCborArray>
#include <QCborMap>
#include <QObject>
#include <QPointer>
#include <QVector>


extern "C" {
#include <vterm.h>
}

// What crewd and a Crew window say to each other: CBOR maps, each sent as a
// frame with its length in front, over any byte stream. Locally that's a
// `crewd --stdio` on this computer; remotely it's the same command run by ssh.
namespace wire {

// Bumped whenever a message changes shape. A window and a crewd that differ
// say so instead of misreading each other.
constexpr int protocolVersion = 1;

// Where crewd listens: $CREW_SOCKET, else $XDG_RUNTIME_DIR/crew/crewd.sock,
// else a folder of the user's own under /tmp.
QString defaultSocketPath();
// Where crewd keeps its agents between runs: $CREW_STATE, else ~/.config/crew.
QString defaultStateDirectory();

VTermScreenCell blankCell();

// A row of cells as runs that share attributes and colors: [attrs, fg, bg,
// width, text], with a sixth element, true, for a single cell that holds
// several codepoints (a character and its combining marks). The right halves
// of wide characters and the blanks at the end of the row aren't sent.
QCborArray encodeRow(const VTermScreenCell *cells, int count);
// Back to cells, padded with blanks to `cols` when that's longer.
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
