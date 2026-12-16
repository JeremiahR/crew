#pragma once

#include <QAudioFormat>
#include <QByteArray>
#include <QObject>
#include <QMediaDevices>
#include <QAudioDevice>
#include <QElapsedTimer>
#include <QPointer>
#include <QTimer>
#include <QVector>

#include <memory>

class QAudioSink;
class QAudioSource;
class QIODevice;

// The voice supervisor's sound: 16 kHz mono 16-bit in, 24 kHz out, as
// share/voice/SPEC.md has it, whatever the devices or a file give.
namespace voiceaudio {

constexpr int inputRate = 16000;
constexpr int outputRate = 24000;
// 40 ms of input, the size each piece is sent in.
constexpr int chunkBytes = inputRate / 25 * 2;

// Samples, mixed down to one channel, as floats from -1 to 1.
QVector<float> toMono(const QByteArray &data, const QAudioFormat &format);
// The other way: mono floats as interleaved samples in the format.
QByteArray fromMono(const QVector<float> &samples, const QAudioFormat &format);

// One rate to another, a piece at a time: linear between samples, averaged
// first when going down, so speech keeps clear.
class Resampler {
public:
    Resampler(int from, int to);
    QVector<float> push(const QVector<float> &in);

private:
    double m_step;
    double m_position = 0;
    float m_previous = 0;
    int m_width;
    QVector<float> m_history;
};

// A WAV file's sound at `rate`, mono. Any rate, channels, 8 to 32-bit
// integers or 32-bit floats; an error says what's wrong.
QVector<float> readWav(const QString &path, int rate, QString *error);

QByteArray toPcm16(const QVector<float> &samples);
QVector<float> fromPcm16(const QByteArray &pcm);

} // namespace voiceaudio

// What the supervisor hears: 40 ms pieces of 16 kHz mono PCM.
namespace voiceaudio {
// Brings a quiet microphone up to a normal speaking level, for speech
// recognition that otherwise hears a murmur in noise: it follows the
// loudness of recent speech, slowly, and amplifies 16 kHz mono s16le
// toward about -20 dBFS, by at most 20 dB, never clipping.
class Gain {
public:
    QByteArray apply(const QByteArray &pcm);
    double gain() const { return m_gain; }

private:
    double m_envelope = 0;  // recent speech's RMS, 0..1
    double m_gain = 1;
};
} // namespace voiceaudio

class VoiceInput : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;
    virtual bool start() = 0;
    virtual void stop() = 0;
    // While held, a file waits; a microphone's sound is let go.
    virtual void setHeld(bool) {}
    QString error() const { return m_error; }

signals:
    void chunk(const QByteArray &pcm);
    // Something the person should know, that doesn't end the session
    // ("the microphone is muted").
    void notice(const QString &text);

protected:
    QString m_error;
};

// The default microphone.
class Microphone : public VoiceInput {
    Q_OBJECT
public:
    using VoiceInput::VoiceInput;
    ~Microphone() override;
    bool start() override;
    void stop() override;

private:
    bool open();
    void close();
    void reopen();
    void read();
    void watch();

    QAudioSource *m_source = nullptr;
    QIODevice *m_device = nullptr;
    QAudioDevice m_current;
    QAudioFormat m_format;
    std::unique_ptr<voiceaudio::Resampler> m_resampler;
    QByteArray m_pending;
    QMediaDevices *m_devices = nullptr;
    QTimer m_watch;
    QElapsedTimer m_sinceData;
    // How long only digital silence has come, and whether we said so.
    qint64 m_silentMs = 0;
    bool m_toldSilent = false;
    voiceaudio::Gain m_gain;
    bool m_running = false;
};

// A WAV file played in as if it were spoken, in real time, then silence:
// CREW_VOICE_INPUT, for trying the loop without a microphone.
class WavInput : public VoiceInput {
    Q_OBJECT
public:
    WavInput(const QString &path, QObject *parent = nullptr);
    bool start() override;
    void stop() override;
    void setHeld(bool held) override { m_held = held; }

private:
    void tick();

    QString m_path;
    QByteArray m_pcm;
    qsizetype m_offset = 0;
    bool m_held = false;
    QTimer m_timer;
};

// The supervisor's voice, played in order as it arrives, on the system's
// default output: choosing another output, or headphones coming and going,
// moves it along, as the microphone follows the default input.
class Speaker : public QObject {
    Q_OBJECT
public:
    explicit Speaker(QObject *parent = nullptr);
    ~Speaker() override;
    // 24 kHz mono 16-bit PCM.
    void play(const QByteArray &pcm);
    // Pre-open the default audio output so the first chunk plays without setup delay.
    void warmUp();
    // Stop at once, and drop what's waiting.
    void flush();
    bool playing() const { return m_playing; }

signals:
    void playingChanged();

private:
    bool open();
    void close();
    void feed();
    void setPlaying(bool playing);

    QMediaDevices *m_devices = nullptr;
    QAudioDevice m_current;
    QAudioSink *m_sink = nullptr;
    QIODevice *m_device = nullptr;
    QAudioFormat m_format;
    std::unique_ptr<voiceaudio::Resampler> m_resampler;
    // What's still to play, as it came (24 kHz mono), and the next bit of
    // it made ready for the device.
    QByteArray m_queue;
    QByteArray m_ready;
    QTimer m_timer;
    bool m_playing = false;
    int m_idleTicks = 0;
};
