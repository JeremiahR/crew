#include <algorithm>
#include "voiceaudio.h"

#include <QAudioDevice>
#include <QAudioSink>
#include <QAudioSource>
#include <QFile>
#include <QMediaDevices>
#include <QtEndian>

#include <cmath>

namespace voiceaudio {

QVector<float> toMono(const QByteArray &data, const QAudioFormat &format) {
    const int channels = qMax(1, format.channelCount());
    const int bytes = format.bytesPerSample();
    if (bytes <= 0)
        return {};
    const qsizetype frames = data.size() / (bytes * channels);
    QVector<float> out(frames);
    const char *p = data.constData();
    for (qsizetype frame = 0; frame < frames; ++frame) {
        float sum = 0;
        for (int channel = 0; channel < channels; ++channel, p += bytes)
            sum += format.normalizedSampleValue(p);
        out[frame] = sum / float(channels);
    }
    return out;
}

QByteArray fromMono(const QVector<float> &samples, const QAudioFormat &format) {
    const int channels = qMax(1, format.channelCount());
    const int bytes = format.bytesPerSample();
    QByteArray out(samples.size() * channels * bytes, Qt::Uninitialized);
    char *p = out.data();
    for (float sample : samples) {
        const float s = qBound(-1.0f, sample, 1.0f);
        for (int channel = 0; channel < channels; ++channel, p += bytes) {
            switch (format.sampleFormat()) {
            case QAudioFormat::UInt8:
                *reinterpret_cast<quint8 *>(p) = quint8(std::lround((s + 1.0f) * 127.5f));
                break;
            case QAudioFormat::Int16:
                qToLittleEndian(qint16(std::lround(s * 32767.0f)), p);
                break;
            case QAudioFormat::Int32:
                qToLittleEndian(qint32(std::llround(double(s) * 2147483647.0)), p);
                break;
            case QAudioFormat::Float:
                memcpy(p, &s, sizeof s);
                break;
            default:
                memset(p, 0, size_t(bytes));
            }
        }
    }
    return out;
}

Resampler::Resampler(int from, int to)
    : m_step(double(from) / double(to)), m_width(qMax(1, int(std::floor(double(from) / double(to))))) {}

QVector<float> Resampler::push(const QVector<float> &in) {
    QVector<float> out;
    out.reserve(qsizetype(in.size() / m_step) + 2);
    for (float x : in) {
        // A running average over as many samples as each output one spans.
        if (m_width > 1) {
            m_history.append(x);
            if (m_history.size() > m_width)
                m_history.removeFirst();
            float sum = 0;
            for (float h : std::as_const(m_history))
                sum += h;
            x = sum / float(m_history.size());
        }
        while (m_position <= 1.0) {
            out.append(m_previous + (x - m_previous) * float(m_position));
            m_position += m_step;
        }
        m_position -= 1.0;
        m_previous = x;
    }
    return out;
}

QVector<float> readWav(const QString &path, int rate, QString *error) {
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) {
        *error = file.errorString();
        return {};
    }
    const QByteArray data = file.readAll();
    if (data.size() < 12 || !data.startsWith("RIFF") || data.mid(8, 4) != "WAVE") {
        *error = QStringLiteral("not a WAV file");
        return {};
    }
    QAudioFormat format;
    bool haveFormat = false;
    QByteArray samples;
    for (qsizetype at = 12; at + 8 <= data.size();) {
        const QByteArray id = data.mid(at, 4);
        const quint32 size = qFromLittleEndian<quint32>(data.constData() + at + 4);
        const QByteArray body = data.mid(at + 8, size);
        if (id == "fmt " && body.size() >= 16) {
            quint16 tag = qFromLittleEndian<quint16>(body.constData());
            const int channels = qFromLittleEndian<quint16>(body.constData() + 2);
            const int sampleRate = int(qFromLittleEndian<quint32>(body.constData() + 4));
            const int bits = qFromLittleEndian<quint16>(body.constData() + 14);
            // WAVE_FORMAT_EXTENSIBLE: the real tag starts the subformat.
            if (tag == 0xFFFE && body.size() >= 26)
                tag = qFromLittleEndian<quint16>(body.constData() + 24);
            format.setSampleRate(sampleRate);
            format.setChannelCount(channels);
            if (tag == 3 && bits == 32)
                format.setSampleFormat(QAudioFormat::Float);
            else if (tag == 1 && bits == 8)
                format.setSampleFormat(QAudioFormat::UInt8);
            else if (tag == 1 && bits == 16)
                format.setSampleFormat(QAudioFormat::Int16);
            else if (tag == 1 && (bits == 32 || bits == 24))
                format.setSampleFormat(QAudioFormat::Int32);
            else {
                *error = QStringLiteral("an unsupported WAV encoding (%1, %2 bits)").arg(tag).arg(bits);
                return {};
            }
            haveFormat = true;
            if (tag == 1 && bits == 24) {
                // Widened to 32 bits when the data comes.
                format.setSampleFormat(QAudioFormat::Unknown);
            }
        } else if (id == "data") {
            samples = body;
        }
        at += 8 + size + (size & 1);
    }
    if (!haveFormat || samples.isEmpty() || format.sampleRate() <= 0 || format.channelCount() <= 0) {
        *error = QStringLiteral("no sound in the WAV file");
        return {};
    }
    if (format.sampleFormat() == QAudioFormat::Unknown) {
        QByteArray wide;
        wide.reserve(samples.size() / 3 * 4);
        for (qsizetype i = 0; i + 3 <= samples.size(); i += 3)
            wide.append('\0').append(samples.constData() + i, 3);
        samples = wide;
        format.setSampleFormat(QAudioFormat::Int32);
    }
    Resampler resampler(format.sampleRate(), rate);
    return resampler.push(toMono(samples, format));
}

QByteArray toPcm16(const QVector<float> &samples) {
    QAudioFormat format;
    format.setSampleFormat(QAudioFormat::Int16);
    format.setChannelCount(1);
    return fromMono(samples, format);
}

QVector<float> fromPcm16(const QByteArray &pcm) {
    QAudioFormat format;
    format.setSampleFormat(QAudioFormat::Int16);
    format.setChannelCount(1);
    return toMono(pcm, format);
}

} // namespace voiceaudio

namespace voiceaudio {

QByteArray Gain::apply(const QByteArray &pcm) {
    const int count = int(pcm.size() / 2);
    if (count == 0)
        return pcm;
    const auto *in = reinterpret_cast<const qint16 *>(pcm.constData());
    double sum = 0;
    for (int i = 0; i < count; ++i) {
        const double v = in[i] / 32768.0;
        sum += v * v;
    }
    const double rms = std::sqrt(sum / count);
    // Rise fast with speech, fall slowly (about 10 dB in 10 s of quiet),
    // so pauses don't pump the background up.
    const double seconds = double(count) / inputRate;
    m_envelope = rms > m_envelope ? rms : m_envelope * std::pow(0.3, seconds / 10);
    const double target = 0.1;  // -20 dBFS
    const double wanted = m_envelope > 1e-6 ? std::clamp(target / m_envelope, 1.0, 10.0) : 1.0;
    // Glide toward it.
    m_gain += (wanted - m_gain) * std::min(1.0, seconds * 2);
    if (m_gain <= 1.01)
        return pcm;
    QByteArray out(pcm.size(), Qt::Uninitialized);
    auto *o = reinterpret_cast<qint16 *>(out.data());
    for (int i = 0; i < count; ++i) {
        // A soft limit near full scale instead of clipping.
        double v = in[i] / 32768.0 * m_gain;
        v = std::tanh(v * 1.2) / std::tanh(1.2);
        o[i] = qint16(std::clamp(v * 32767.0, -32768.0, 32767.0));
    }
    return out;
}

} // namespace voiceaudio

// The microphone.

Microphone::~Microphone() { stop(); }

// The microphone follows the system's default input: AirPods coming and
// going, or another device chosen, moves it along. A stream that fails or
// stalls is opened again, and digital silence (a muted input) is reported
// rather than listened to forever.
bool Microphone::start() {
    if (!open())
        return false;
    m_running = true;
    if (!m_devices) {
        m_devices = new QMediaDevices(this);
        connect(m_devices, &QMediaDevices::audioInputsChanged, this, [this] {
            if (m_running && QMediaDevices::defaultAudioInput() != m_current)
                reopen();
        });
        m_watch.setInterval(500);
        connect(&m_watch, &QTimer::timeout, this, &Microphone::watch);
    }
    m_watch.start();
    return true;
}

void Microphone::reopen() {
    close();
    if (!open())
        emit notice(m_error);
}

void Microphone::watch() {
    if (!m_running)
        return;
    // Nothing at all for two seconds: the stream died (a device vanished
    // under it). Open the default again.
    if (!m_source || m_sinceData.elapsed() > 2000)
        reopen();
}

bool Microphone::open() {
    const QAudioDevice device = QMediaDevices::defaultAudioInput();
    m_current = device;
    m_sinceData.start();
    if (device.isNull()) {
        m_error = tr("There's no microphone.");
        return false;
    }
    QAudioFormat wanted;
    wanted.setSampleRate(voiceaudio::inputRate);
    wanted.setChannelCount(1);
    wanted.setSampleFormat(QAudioFormat::Int16);
    m_format = device.isFormatSupported(wanted) ? wanted : device.preferredFormat();
    m_resampler = std::make_unique<voiceaudio::Resampler>(m_format.sampleRate(), voiceaudio::inputRate);
    m_source = new QAudioSource(device, m_format, this);
    m_device = m_source->start();
    if (!m_device || m_source->error() != QAudio::NoError) {
        m_error = tr("Couldn't open the microphone.");
        close();
        return false;
    }
    connect(m_device, &QIODevice::readyRead, this, &Microphone::read);
    return true;
}

void Microphone::stop() {
    m_running = false;
    m_watch.stop();
    close();
}

void Microphone::close() {
    if (m_source) {
        m_source->stop();
        m_source->deleteLater();
    }
    m_source = nullptr;
    m_device = nullptr;
    m_pending.clear();
}

void Microphone::read() {
    if (!m_device)
        return;
    const QByteArray raw = m_device->readAll();
    if (m_format == QAudioFormat() || raw.isEmpty())
        return;
    m_sinceData.restart();
    // All zeros is a muted input, not a quiet room: say so once.
    const bool silent = std::all_of(raw.cbegin(), raw.cend(), [](char c) { return c == 0; });
    if (!silent) {
        m_silentMs = 0;
        m_toldSilent = false;
    } else if (m_format.bytesPerFrame() > 0 && m_format.sampleRate() > 0) {
        m_silentMs += qint64(raw.size() / m_format.bytesPerFrame()) * 1000 / m_format.sampleRate();
        if (m_silentMs > 3000 && !m_toldSilent) {
            m_toldSilent = true;
            emit notice(tr("The microphone (%1) is sending only silence. Is it muted?").arg(m_current.description()));
        }
    }
    if (m_format.sampleRate() == voiceaudio::inputRate && m_format.channelCount() == 1
        && m_format.sampleFormat() == QAudioFormat::Int16)
        m_pending += raw;
    else
        m_pending += voiceaudio::toPcm16(m_resampler->push(voiceaudio::toMono(raw, m_format)));
    while (m_pending.size() >= voiceaudio::chunkBytes) {
        emit chunk(m_gain.apply(m_pending.left(voiceaudio::chunkBytes)));
        m_pending.remove(0, voiceaudio::chunkBytes);
    }
}

// A file in place of the microphone.

WavInput::WavInput(const QString &path, QObject *parent) : VoiceInput(parent), m_path(path) {
    m_timer.setInterval(1000 * voiceaudio::chunkBytes / 2 / voiceaudio::inputRate);
    m_timer.setTimerType(Qt::PreciseTimer);
    connect(&m_timer, &QTimer::timeout, this, &WavInput::tick);
}

bool WavInput::start() {
    QString error;
    const QVector<float> samples = voiceaudio::readWav(m_path, voiceaudio::inputRate, &error);
    if (samples.isEmpty()) {
        m_error = tr("Can't play %1: %2").arg(m_path, error);
        return false;
    }
    m_pcm = voiceaudio::toPcm16(samples);
    m_offset = 0;
    m_timer.start();
    return true;
}

void WavInput::stop() { m_timer.stop(); }

void WavInput::tick() {
    // As a microphone would: silence once the file is over.
    if (m_held || m_offset >= m_pcm.size()) {
        emit chunk(QByteArray(voiceaudio::chunkBytes, '\0'));
        return;
    }
    QByteArray piece = m_pcm.mid(m_offset, voiceaudio::chunkBytes);
    m_offset += piece.size();
    piece.resize(voiceaudio::chunkBytes, '\0');
    emit chunk(piece);
}

// The speaker.

Speaker::Speaker(QObject *parent) : QObject(parent) {
    m_devices = new QMediaDevices(this);
    connect(m_devices, &QMediaDevices::audioOutputsChanged, this, [this] {
        if (QMediaDevices::defaultAudioOutput() != m_current)
            open();
    });
    m_timer.setInterval(15);
    connect(&m_timer, &QTimer::timeout, this, &Speaker::feed);
}

Speaker::~Speaker() { close(); }

// Opens the default output, closing the one before: what was waiting to
// be heard carries on there.
bool Speaker::open() {
    close();
    const QAudioDevice device = QMediaDevices::defaultAudioOutput();
    m_current = device;
    if (device.isNull())
        return false;
    // Stereo, the voice in both ears: one channel goes to the left alone on
    // PipeWire, which places it nowhere, and on AirPods too.
    QAudioFormat wanted;
    wanted.setSampleRate(voiceaudio::outputRate);
    wanted.setChannelConfig(QAudioFormat::ChannelConfigStereo);
    wanted.setSampleFormat(QAudioFormat::Int16);
    m_format = device.isFormatSupported(wanted) ? wanted : device.preferredFormat();
    m_resampler.reset();
    if (m_format.sampleRate() != voiceaudio::outputRate)
        m_resampler = std::make_unique<voiceaudio::Resampler>(voiceaudio::outputRate, m_format.sampleRate());
    m_sink = new QAudioSink(device, m_format, this);
    // Enough to ride out a busy moment, little enough to stop quickly.
    m_sink->setBufferSize(m_format.bytesForDuration(80000));
    if (!m_queue.isEmpty()) {
        m_device = m_sink->start();
        feed();
    } else {
        // Only the old device's last moment was left: that's done.
        m_timer.stop();
        setPlaying(false);
    }
    return true;
}

void Speaker::close() {
    if (m_sink) {
        m_sink->stop();
        m_sink->deleteLater();
    }
    m_sink = nullptr;
    m_device = nullptr;
    // Made for the old device's format: the rest is made again from m_queue.
    m_ready.clear();
}

void Speaker::warmUp() {
    if (!m_sink)
        open();
}

void Speaker::play(const QByteArray &pcm) {
    // The default may have changed while nothing was playing.
    if (!m_sink || (!m_device && QMediaDevices::defaultAudioOutput() != m_current))
        open();
    if (!m_sink)
        return;
    m_queue += pcm;
    if (!m_device)
        m_device = m_sink->start();
    m_idleTicks = 0;
    setPlaying(true);
    if (!m_timer.isActive())
        m_timer.start();
    feed();
}

void Speaker::flush() {
    m_queue.clear();
    m_ready.clear();
    if (m_sink && m_device) {
        m_sink->stop();
        m_device = nullptr;
    }
    m_timer.stop();
    setPlaying(false);
}

void Speaker::feed() {
    if (!m_sink || !m_device)
        return;
    const qsizetype room = m_sink->bytesFree();
    // Made ready a tenth of a second at a time, as there's room for it.
    constexpr qsizetype step = voiceaudio::outputRate / 10 * 2;
    while (m_ready.size() < room && !m_queue.isEmpty()) {
        const QByteArray piece = m_queue.left(step);
        m_queue.remove(0, piece.size());
        // The same sound in every channel the device has.
        QVector<float> samples = voiceaudio::fromPcm16(piece);
        if (m_resampler)
            samples = m_resampler->push(samples);
        m_ready += voiceaudio::fromMono(samples, m_format);
    }
    if (room > 0 && !m_ready.isEmpty()) {
        const qint64 written = m_device->write(m_ready.constData(), qMin(room, m_ready.size()));
        if (written > 0)
            m_ready.remove(0, written);
    }
    // Done once everything handed over has been heard.
    if (m_queue.isEmpty() && m_ready.isEmpty()
        && (m_sink->state() == QAudio::IdleState || m_sink->bytesFree() >= m_sink->bufferSize())) {
        if (++m_idleTicks >= 1) {
            m_timer.stop();
            setPlaying(false);
        }
    } else {
        m_idleTicks = 0;
    }
}

void Speaker::setPlaying(bool playing) {
    if (playing == m_playing)
        return;
    m_playing = playing;
    emit playingChanged();
}
