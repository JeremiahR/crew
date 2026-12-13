#include "voice.h"

#include <algorithm>
#include <utility>

#include <QCoreApplication>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QLocale>
#include <QJsonDocument>
#include <QLoggingCategory>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QSaveFile>
#include <QStandardPaths>
#include <QWebSocket>

#if QT_CONFIG(permissions)
#include <QPermissions>
#endif

#include "voiceaudio.h"

// QT_LOGGING_RULES=crew.voice.debug=true shows the conversation and the
// tools it calls; never the key.
Q_LOGGING_CATEGORY(voiceLog, "crew.voice", QtInfoMsg)

namespace {

qint64 now() { return QDateTime::currentMSecsSinceEpoch(); }

constexpr int transcriptLimit = 200;

bool validLanguage(const QString &code) {
    static const QRegularExpression withCountry("^[a-z]{2,3}-[A-Z]{2}$");
    return withCountry.match(code).hasMatch();
}

// The ones Gemini Live speaks, and Danish, Crew's other language.
const char *const spokenLanguages[] = {
    "ar-EG", "bn-IN", "da-DK", "de-DE", "en-AU", "en-GB", "en-IN", "en-US", "es-ES", "es-US",
    "fi-FI", "fr-CA", "fr-FR", "gu-IN", "hi-IN", "id-ID", "it-IT", "ja-JP", "kn-IN", "ko-KR",
    "ml-IN", "mr-IN", "nb-NO", "nl-NL", "pl-PL", "pt-BR", "ru-RU", "sv-SE", "ta-IN", "te-IN",
    "th-TH", "tr-TR", "uk-UA", "vi-VN", "zh-CN",
};

} // namespace

Voice::Options Voice::fromEnvironment() {
    Options options;
    options.url = QUrl(qEnvironmentVariable(
        "CREW_VOICE_URL",
        QStringLiteral("wss://generativelanguage.googleapis.com/ws/"
                       "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")));
    const QString folder = QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + "/crew";
    options.keyFile = folder + "/gemini.env";
    options.settingsFile = folder + "/voice.json";
    options.cacheFolder = QStandardPaths::writableLocation(QStandardPaths::GenericCacheLocation) + "/crew/voices";
    options.inputFile = qEnvironmentVariable("CREW_VOICE_INPUT");
    return options;
}

Voice::Voice(VoiceAgents *agents, const Options &options, QObject *parent)
    : QObject(parent), m_agents(agents), m_tools(agents), m_options(options) {
    if (!m_options.settingsFile.isEmpty()) {
        QFile file(m_options.settingsFile);
        if (file.open(QIODevice::ReadOnly)) {
            const QJsonObject settings = QJsonDocument::fromJson(file.readAll()).object();
            m_bargeIn = settings.value("bargeIn").toBool();
            if (const QString name = settings.value("voice").toString(); voices().contains(name))
                m_options.voiceName = name;
            if (const QString code = settings.value("language").toString(); validLanguage(code))
                m_language = code;
        }
    }
    m_automatic = spokenLanguage(m_options.systemLanguages.isEmpty() ? QLocale::system().uiLanguages()
                                                                     : m_options.systemLanguages);
    m_announcer.update(m_agents->agents(), now());
    connect(m_agents, &VoiceAgents::changed, this, [this] {
        m_announcer.update(m_agents->agents(), now());
        if (!m_on)
            m_announcer.clear();
    });
    connect(&m_tools, &VoiceTools::acted, this, [this](const QString &id) { m_announcer.acted(id, now()); });

    // A sample that never comes stops waiting.
    m_previewTimeout.setSingleShot(true);
    m_previewTimeout.setInterval(15000);
    connect(&m_previewTimeout, &QTimer::timeout, this, &Voice::stopPreview);

    m_retry.setSingleShot(true);
    connect(&m_retry, &QTimer::timeout, this, &Voice::connectNow);
    m_tick.setInterval(250);
    connect(&m_tick, &QTimer::timeout, this, [this] {
        // A reply that never came shouldn't leave it thinking for good.
        if ((m_awaitingReply || m_expectingReply) && m_calls.isEmpty() && now() - m_waitingSince > 15000) {
            m_awaitingReply = m_expectingReply = false;
            updateState();
        }
        announce();
    });
}

Voice::~Voice() {
    m_on = false;
    dropSocket();
}

QString Voice::key() const {
    if (!m_options.key.isEmpty())
        return m_options.key;
    if (const QString fromEnvironment = qEnvironmentVariable("GEMINI_API_KEY").trimmed(); !fromEnvironment.isEmpty())
        return fromEnvironment;
    QFile file(m_options.keyFile);
    if (m_options.keyFile.isEmpty() || !file.open(QIODevice::ReadOnly))
        return {};
    for (QString line : QString::fromUtf8(file.readAll()).split('\n')) {
        line = line.trimmed();
        if (line.startsWith(QLatin1String("export ")))
            line = line.mid(7).trimmed();
        if (!line.startsWith(QLatin1String("GEMINI_API_KEY=")))
            continue;
        QString value = line.mid(15).trimmed();
        if (value.size() >= 2 && (value.front() == '"' || value.front() == '\'') && value.back() == value.front())
            value = value.mid(1, value.size() - 2);
        return value;
    }
    return {};
}

void Voice::setMuted(bool muted) {
    if (muted == m_muted)
        return;
    m_muted = muted;
    if (muted && m_ready)
        send({{"realtimeInput", QJsonObject{{"audioStreamEnd", true}}}});
    emit mutedChanged();
}

void Voice::setBargeIn(bool bargeIn) {
    if (bargeIn == m_bargeIn)
        return;
    m_bargeIn = bargeIn;
    saveSettings();
    emit bargeInChanged();
}

QStringList Voice::voices() {
    return {"Puck", "Charon", "Kore", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr"};
}

void Voice::setVoiceName(const QString &name) {
    if (name == m_options.voiceName || !voices().contains(name))
        return;
    m_options.voiceName = name;
    saveSettings();
    emit voiceNameChanged();
    if (!m_on) {
        preview(name);
        return;
    }
    // The voice is part of the setup, so it takes a new connection, which
    // picks the conversation up where it was.
    m_introduce = QStringLiteral("[crew] The person just gave you a new voice. Say hello in one short sentence, so "
                                 "they can hear it. Don't use any tools.");
    m_retry.stop();
    if (m_speaker)
        m_speaker->flush();
    reconnect(true);
}

void Voice::setLanguage(const QString &code) {
    if (code == m_language || (!code.isEmpty() && !validLanguage(code)))
        return;
    const QString before = speaks();
    m_language = code;
    saveSettings();
    emit languageChanged();
    if (!m_on || speaks() == before)
        return;
    m_introduce = QStringLiteral("[crew] The person just changed the language. Say hello in it in one short "
                                 "sentence. Don't use any tools.");
    m_retry.stop();
    if (m_speaker)
        m_speaker->flush();
    reconnect(true);
}

QString Voice::languageName(const QString &code) {
    const QLocale locale(code);
    if (locale.language() == QLocale::C)
        return code;
    // Qt calls every English "American English", which says the country
    // twice, or wrongly.
    QString language = locale.language() == QLocale::English ? QStringLiteral("English")
                                                              : QLocale(locale.language()).nativeLanguageName();
    if (!language.isEmpty())
        language[0] = language[0].toUpper();
    return QStringLiteral("%1 (%2)").arg(language, locale.nativeTerritoryName());
}

QVariantList Voice::languages() const {
    QStringList codes;
    for (const char *code : spokenLanguages)
        codes.append(QString::fromLatin1(code));
    for (const QString &code : {m_automatic, m_language})
        if (!code.isEmpty() && !codes.contains(code))
            codes.append(code);
    QList<QPair<QString, QString>> named;
    for (const QString &code : codes)
        named.append({languageName(code), code});
    std::sort(named.begin(), named.end(), [](const auto &a, const auto &b) {
        return QString::localeAwareCompare(a.first, b.first) < 0;
    });
    QVariantList list;
    for (const auto &[name, code] : named)
        list.append(QVariantMap{{"code", code}, {"name", name}});
    return list;
}

QString Voice::keySource() const {
    if (!m_options.key.isEmpty() || !qEnvironmentVariable("GEMINI_API_KEY").trimmed().isEmpty())
        return QStringLiteral("environment");
    return key().isEmpty() ? QString() : QStringLiteral("file");
}

QString Voice::saveKey(const QString &typed) {
    const QString key = typed.trimmed();
    if (key.isEmpty() || key.contains(QRegularExpression("\\s")))
        return tr("That doesn't look like a key.");
    if (m_options.keyFile.isEmpty())
        return tr("There's nowhere to keep it.");
    // Other settings in the file stay; only the key's line changes.
    QStringList lines;
    QFile old(m_options.keyFile);
    if (old.open(QIODevice::ReadOnly)) {
        for (const QString &line : QString::fromUtf8(old.readAll()).split('\n')) {
            const QString bare = line.trimmed().startsWith(QLatin1String("export "))
                                     ? line.trimmed().mid(7).trimmed() : line.trimmed();
            if (!bare.startsWith(QLatin1String("GEMINI_API_KEY=")))
                lines.append(line);
        }
        old.close();
    }
    while (!lines.isEmpty() && lines.last().trimmed().isEmpty())
        lines.removeLast();
    lines.append(QStringLiteral("GEMINI_API_KEY=") + key);
    QDir().mkpath(QFileInfo(m_options.keyFile).path());
    QSaveFile file(m_options.keyFile);
    if (!file.open(QIODevice::WriteOnly))
        return tr("Couldn't write %1.").arg(QDir::toNativeSeparators(m_options.keyFile));
    file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    file.write((lines.join('\n') + '\n').toUtf8());
    if (!file.commit())
        return tr("Couldn't write %1.").arg(QDir::toNativeSeparators(m_options.keyFile));
    QFile::setPermissions(m_options.keyFile, QFileDevice::ReadOwner | QFileDevice::WriteOwner);
    // A conversation that couldn't start for want of one is cleared.
    if (m_failed && !m_on) {
        m_failed = false;
        m_error.clear();
    }
    updateState();
    emit stateChanged();
    return {};
}

QString Voice::previewFile(const QString &name) const {
    if (m_options.cacheFolder.isEmpty())
        return {};
    // The number goes up when the sentence changes, so an old one isn't played.
    return m_options.cacheFolder + "/" + name + "-" + speaks() + "-2.pcm";
}

void Voice::setPreviewing(const QString &name) {
    if (name == m_previewing)
        return;
    m_previewing = name;
    emit previewingChanged();
}

void Voice::stopPreview() {
    m_previewTimeout.stop();
    if (m_preview) {
        m_preview->disconnect(this);
        m_preview->abort();
        m_preview->deleteLater();
    }
    m_preview = nullptr;
    if (!m_speaker || !m_speaker->playing())
        setPreviewing({});
}

void Voice::preview(const QString &name) {
    if (m_on || !voices().contains(name))
        return;
    stopPreview();
    if (m_speaker)
        m_speaker->flush();
    if (m_options.audio && !m_speaker) {
        m_speaker = new Speaker(this);
        connect(m_speaker, &Speaker::playingChanged, this, [this] {
            if (!m_on && !m_speaker->playing() && !m_preview)
                setPreviewing({});
            updateState();
        });
    }
    const QString sampleKey = name + "-" + speaks();
    QByteArray sample = m_samples.value(sampleKey);
    if (sample.isEmpty()) {
        QFile file(previewFile(name));
        if (!file.fileName().isEmpty() && file.open(QIODevice::ReadOnly))
            sample = file.readAll();
    }
    if (!sample.isEmpty()) {
        m_samples.insert(sampleKey, sample);
        m_previewAudio = sample;
        if (m_speaker) {
            setPreviewing(name);
            m_speaker->play(sample);
        }
        return;
    }
    if (key().isEmpty())
        return;

    setPreviewing(name);
    m_previewAudio.clear();
    auto *socket = new QWebSocket(QString(), QWebSocketProtocol::VersionLatest, this);
    m_preview = socket;
    const QString language = speaks();
    connect(socket, &QWebSocket::connected, this, [this, socket, name, language] {
        const QString instruction =
            QStringLiteral("You give a short sample of your voice. When asked, say exactly this, warmly and "
                           "naturally, and nothing else: \"Hi, I'm %1. I'm the voice you'll talk with about your work "
                           "in Crew.\" Speak %2 (%3): in another language than English, say the same in it, keeping "
                           "the names %1 and Crew.")
                .arg(name, QLocale::languageToString(QLocale(language).language()), language);
        const QJsonObject setup{
            {"model", m_options.model},
            {"generationConfig",
             QJsonObject{{"responseModalities", QJsonArray{"AUDIO"}},
                         {"speechConfig",
                          QJsonObject{{"languageCode", language},
                                      {"voiceConfig",
                                       QJsonObject{{"prebuiltVoiceConfig", QJsonObject{{"voiceName", name}}}}}}}}},
            {"systemInstruction", QJsonObject{{"parts", QJsonArray{QJsonObject{{"text", instruction}}}}}},
            // What it said, for the debug log.
            {"outputAudioTranscription", QJsonObject{}},
        };
        socket->sendTextMessage(QString::fromUtf8(QJsonDocument(QJsonObject{{"setup", setup}}).toJson(QJsonDocument::Compact)));
    });
    const auto received = [this, socket, sampleKey, name](const QByteArray &data) {
        const QJsonObject message = QJsonDocument::fromJson(data).object();
        if (message.contains("setupComplete")) {
            const QJsonObject turn{{"turns", QJsonArray{QJsonObject{
                                                 {"role", "user"},
                                                 {"parts", QJsonArray{QJsonObject{{"text", "Introduce yourself."}}}}}}},
                                   {"turnComplete", true}};
            socket->sendTextMessage(
                QString::fromUtf8(QJsonDocument(QJsonObject{{"clientContent", turn}}).toJson(QJsonDocument::Compact)));
            return;
        }
        const QJsonObject content = message.value("serverContent").toObject();
        if (const QString said = content.value("outputTranscription").toObject().value("text").toString(); !said.isEmpty())
            qCDebug(voiceLog).noquote() << "sample of" << name << "says:" << said;
        for (const QJsonValue &part : content.value("modelTurn").toObject().value("parts").toArray()) {
            const QJsonObject inline_ = part.toObject().value("inlineData").toObject();
            if (!inline_.value("mimeType").toString().startsWith(QLatin1String("audio/pcm")))
                continue;
            const QByteArray pcm = QByteArray::fromBase64(inline_.value("data").toString().toLatin1());
            m_previewAudio += pcm;
            if (m_speaker)
                m_speaker->play(pcm);
        }
        if (content.value("turnComplete").toBool()) {
            if (!m_previewAudio.isEmpty()) {
                m_samples.insert(sampleKey, m_previewAudio);
                if (const QString path = previewFile(name); !path.isEmpty()) {
                    QDir().mkpath(QFileInfo(path).path());
                    QSaveFile file(path);
                    if (file.open(QIODevice::WriteOnly)) {
                        file.write(m_previewAudio);
                        file.commit();
                    }
                }
            }
            stopPreview();
        }
    };
    connect(socket, &QWebSocket::textMessageReceived, this, [received](const QString &text) { received(text.toUtf8()); });
    connect(socket, &QWebSocket::binaryMessageReceived, this, received);
    connect(socket, &QWebSocket::disconnected, this, [this, socket] {
        if (m_preview == socket)
            stopPreview();
    });
    QNetworkRequest request(m_options.url);
    request.setRawHeader("x-goog-api-key", key().toUtf8());
    socket->open(request);
    m_previewTimeout.start();
}

void Voice::saveSettings() const {
    if (m_options.settingsFile.isEmpty())
        return;
    QDir().mkpath(QFileInfo(m_options.settingsFile).path());
    QSaveFile file(m_options.settingsFile);
    if (file.open(QIODevice::WriteOnly)) {
        QJsonObject settings{{"bargeIn", m_bargeIn}, {"voice", m_options.voiceName}};
        if (!m_language.isEmpty())
            settings.insert("language", m_language);
        file.write(QJsonDocument(settings).toJson());
        file.commit();
    }
}

void Voice::start() {
    setVoiceOn(true);
}

void Voice::setVoiceOn(bool on) {
    if (on == m_voiceOn && (!on || m_on))
        return;
    m_voiceOn = on;
    emit voiceOnChanged();
    if (on) {
        if (!m_on)
            startSession();
        if (m_speaker)
            m_speaker->flush();
        startInput();
    } else {
        stopInput();
        if (m_speaker)
            m_speaker->flush();
        if (m_ready)
            send({{"realtimeInput", QJsonObject{{"audioStreamEnd", true}}}});
    }
    updateState();
}

void Voice::send(const QString &typed) {
    const QString text = typed.trimmed();
    if (text.isEmpty())
        return;
    note("you", text);
    m_openWho.clear();
    const QString message = withMentions(text, m_agents->agents());
    if (!m_on || m_failed)
        startSession();
    if (m_ready)
        tell(message);
    else
        m_outbox << message;
}

QString Voice::withMentions(const QString &text, const QList<voice::Agent> &agents) {
    QStringList lines;
    QSet<QString> seen;
    // Longest names first, so "@Crew iOS" isn't taken for an agent called Crew.
    QList<voice::Agent> byLength = agents;
    std::stable_sort(byLength.begin(), byLength.end(),
                     [](const voice::Agent &a, const voice::Agent &b) { return a.name.size() > b.name.size(); });
    static const QRegularExpression word(QStringLiteral("^[\\w.@-]+"));
    for (int at = text.indexOf('@'); at >= 0; at = text.indexOf('@', at + 1)) {
        if (at > 0 && (text[at - 1].isLetterOrNumber()))
            continue;
        const QString rest = text.mid(at + 1);
        const voice::Agent *found = nullptr;
        QString typedAs;
        for (const voice::Agent &agent : byLength) {
            if (!agent.name.isEmpty() && rest.startsWith(agent.name, Qt::CaseInsensitive)
                && (rest.size() == agent.name.size() || !rest[agent.name.size()].isLetterOrNumber())) {
                found = &agent;
                typedAs = rest.left(agent.name.size());
                break;
            }
        }
        if (!found) {
            // A word that sounds like one: "@fulldna" for "FullDNA", or "@monorepo@devbox".
            typedAs = word.match(rest).captured(0);
            while (typedAs.endsWith('.') || typedAs.endsWith('-'))
                typedAs.chop(1);
            if (const QList<int> hits = voice::match(typedAs, agents); !typedAs.isEmpty() && hits.size() == 1)
                found = &agents[hits.first()];
        }
        if (!found || seen.contains(found->id))
            continue;
        seen.insert(found->id);
        lines << QStringLiteral("[crew] @%1 is the agent %2 (%3, %4, on %5).")
                     .arg(typedAs, found->name, found->agent, found->folder, found->computer);
    }
    return lines.isEmpty() ? text : text + "\n\n" + lines.join('\n');
}

void Voice::startSession() {
    m_on = true;
    m_failed = false;
    m_error.clear();
    m_handle.clear();
    // A sample stops for the conversation.
    stopPreview();
    if (m_speaker)
        m_speaker->flush();
    setPreviewing({});
    m_introduce.clear();
    m_backoff = 1;
    m_announcer.clear();
    if (key().isEmpty()) {
        fail(tr("The Supervisor needs a Gemini API key. Paste one in Settings, or put GEMINI_API_KEY=your-key in %1.")
                 .arg(QDir::toNativeSeparators(m_options.keyFile)));
        return;
    }
    if (m_options.audio && !m_speaker) {
        m_speaker = new Speaker(this);
        connect(m_speaker, &Speaker::playingChanged, this, &Voice::updateState);
    }
    m_tick.start();
    connectNow();
    updateState();
}

void Voice::stopInput() {
    if (m_input) {
        m_input->stop();
        m_input->deleteLater();
    }
    m_input = nullptr;
}

void Voice::startInput() {
    if (!m_on || !m_voiceOn || m_input)
        return;
    VoiceInput *input = nullptr;
    if (!m_options.inputFile.isEmpty()) {
        input = new WavInput(m_options.inputFile, this);
    } else if (m_options.audio) {
#if QT_CONFIG(permissions)
        QMicrophonePermission microphone;
        switch (qApp->checkPermission(microphone)) {
        case Qt::PermissionStatus::Undetermined:
            qApp->requestPermission(microphone, this, [this](const QPermission &permission) {
                if (permission.status() == Qt::PermissionStatus::Granted)
                    startInput();
                else if (m_on)
                    fail(tr("Crew isn't allowed to use the microphone. Allow it in the system's privacy settings."));
            });
            return;
        case Qt::PermissionStatus::Denied:
            fail(tr("Crew isn't allowed to use the microphone. Allow it in the system's privacy settings."));
            return;
        case Qt::PermissionStatus::Granted:
            break;
        }
#endif
        input = new Microphone(this);
    } else {
        return;
    }
    connect(input, &VoiceInput::chunk, this, &Voice::hear);
    connect(input, &VoiceInput::notice, this, [this](const QString &text) { note("note", text); });
    if (!input->start()) {
        const QString why = input->error();
        delete input;
        fail(why);
        return;
    }
    m_input = input;
}

void Voice::stop() {
    if (!m_on)
        return;
    m_on = false;
    m_failed = false;
    m_error.clear();
    m_retry.stop();
    m_tick.stop();
    dropSocket();
    stopInput();
    m_outbox.clear();
    if (m_voiceOn) {
        m_voiceOn = false;
        emit voiceOnChanged();
    }
    if (m_speaker)
        m_speaker->flush();
    m_calls.clear();
    m_modelTalking = m_awaitingReply = m_expectingReply = false;
    m_handle.clear();
    endTurn();
    updateState();
}

void Voice::fail(const QString &reason) {
    m_failed = true;
    m_error = reason;
    m_retry.stop();
    m_tick.stop();
    dropSocket();
    if (m_input) {
        m_input->stop();
        m_input->deleteLater();
    }
    m_input = nullptr;
    if (m_speaker)
        m_speaker->flush();
    m_on = false;
    if (m_voiceOn) {
        m_voiceOn = false;
        emit voiceOnChanged();
    }
    updateState();
}

void Voice::dropSocket() {
    m_ready = false;
    if (!m_socket)
        return;
    QWebSocket *socket = m_socket;
    m_socket = nullptr;
    socket->disconnect(this);
    socket->close();
    socket->deleteLater();
}

void Voice::connectNow() {
    if (!m_on)
        return;
    dropSocket();
    auto *socket = new QWebSocket(QString(), QWebSocketProtocol::VersionLatest, this);
    m_socket = socket;
    connect(socket, &QWebSocket::connected, this, &Voice::sendSetup);
    connect(socket, &QWebSocket::textMessageReceived, this, [this](const QString &text) { received(text.toUtf8()); });
    connect(socket, &QWebSocket::binaryMessageReceived, this, &Voice::received);
    connect(socket, &QWebSocket::disconnected, this, &Voice::closed);
    // The key goes in a header, so it's never part of a URL anyone logs.
    QNetworkRequest request(m_options.url);
    request.setRawHeader("x-goog-api-key", key().toUtf8());
    socket->open(request);
    updateState();
}

void Voice::reconnect(bool immediately) {
    dropSocket();
    m_calls.clear();
    m_modelTalking = m_awaitingReply = m_expectingReply = false;
    endTurn();
    if (immediately) {
        connectNow();
    } else {
        m_retry.start(m_backoff * 1000);
        m_backoff = qMin(m_backoff * 2, 30);
    }
    updateState();
}

void Voice::closed() {
    if (!m_on || !m_socket)
        return;
    const int code = m_socket->closeCode();
    qCDebug(voiceLog) << "closed" << code << m_socket->closeReason();
    const QString reason = m_socket->closeReason().isEmpty() ? m_socket->errorString() : m_socket->closeReason();
    const bool wasReady = m_ready;
    // Turned down before it began: a key, model or setup Gemini won't take.
    // Trying again won't help, unless it was the old session it wouldn't resume.
    if (!wasReady && (code == QWebSocketProtocol::CloseCodeWrongDatatype || code == QWebSocketProtocol::CloseCodePolicyViolated)) {
        if (!m_handle.isEmpty()) {
            m_handle.clear();
            reconnect(true);
            return;
        }
        fail(tr("Gemini turned the connection down: %1").arg(reason));
        return;
    }
    m_error = tr("Lost the connection to Gemini (%1). Trying again…").arg(reason);
    reconnect(false);
}

QString Voice::spokenLanguage(const QStringList &languages) {
    for (const QString &language : languages)
        if (validLanguage(language))
            return language;
    return QStringLiteral("en-US");
}

void Voice::sendSetup() {
    const QList<voice::Agent> agents = m_agents->agents();
    QJsonArray vocabulary;
    for (const QString &word : voice::vocabulary(agents))
        vocabulary.append(word);
    QJsonArray declarations = voice::declarations();
    QJsonObject resumption;
    if (!m_handle.isEmpty())
        resumption.insert("handle", m_handle);
    // Say the language outright: left to guess from a quiet microphone,
    // Gemini has answered in Korean.
    const QString language = speaks();
    const QString speak = QStringLiteral("\n\nAlways speak %1 (%2), and expect the person to speak it too.")
                              .arg(QLocale::languageToString(QLocale(language).language()), language);
    const QJsonObject setup{
        {"model", m_options.model},
        {"generationConfig",
         QJsonObject{{"responseModalities", QJsonArray{"AUDIO"}},
                     {"speechConfig",
                      QJsonObject{{"languageCode", language},
                                  {"voiceConfig",
                                   QJsonObject{{"prebuiltVoiceConfig",
                                                QJsonObject{{"voiceName", m_options.voiceName}}}}}}}}},
        {"systemInstruction", QJsonObject{{"parts", QJsonArray{QJsonObject{{"text", voice::instruction(agents) + speak}}}}}},
        {"tools", QJsonArray{QJsonObject{{"functionDeclarations", declarations}}}},
        {"inputAudioTranscription",
         QJsonObject{{"customVocabulary", vocabulary}, {"languageCodes", QJsonArray{language}}}},
        {"outputAudioTranscription", QJsonObject{}},
        {"sessionResumption", resumption},
        {"contextWindowCompression", QJsonObject{{"slidingWindow", QJsonObject{}}}},
    };
    send({{"setup", setup}});
}

void Voice::send(const QJsonObject &message) {
    if (m_socket && m_socket->state() == QAbstractSocket::ConnectedState)
        m_socket->sendTextMessage(QString::fromUtf8(QJsonDocument(message).toJson(QJsonDocument::Compact)));
}

void Voice::hear(const QByteArray &pcm) {
    // A file waits while the supervisor answers, so what it says next
    // doesn't talk over it.
    if (m_input)
        m_input->setHeld(!m_bargeIn && (m_state == "speaking" || !m_calls.isEmpty() || m_awaitingReply));
    if (!m_ready || m_muted)
        return;
    // No echo cancellation: on speakers it would hear itself.
    if (m_state == "speaking" && !m_bargeIn)
        return;
    send({{"realtimeInput",
           QJsonObject{{"audio", QJsonObject{{"mimeType", "audio/pcm;rate=16000"},
                                             {"data", QString::fromLatin1(pcm.toBase64())}}}}}});
}

void Voice::received(const QByteArray &data) {
    const QJsonObject message = QJsonDocument::fromJson(data).object();
    if (message.contains("setupComplete")) {
        m_ready = true;
        m_backoff = 1;
        m_error.clear();
        ++m_connections;
        if (!m_introduce.isEmpty())
            tell(std::exchange(m_introduce, QString()));
        // What was typed while it connected.
        for (const QString &message : std::exchange(m_outbox, {}))
            tell(message);
    }
    if (const QJsonObject update = message.value("sessionResumptionUpdate").toObject();
        update.value("resumable").toBool() && !update.value("newHandle").toString().isEmpty())
        m_handle = update.value("newHandle").toString();
    if (message.contains("toolCall"))
        toolCall(message.value("toolCall").toObject());
    for (const QJsonValue &id : message.value("toolCallCancellation").toObject().value("ids").toArray())
        m_calls.remove(id.toString());

    const QJsonObject content = message.value("serverContent").toObject();
    if (const QString heard = content.value("inputTranscription").toObject().value("text").toString(); !heard.isEmpty()) {
        note("you", heard, true);
        m_lastHeard = now();
        if (!m_modelTalking) {
            m_expectingReply = true;
            m_waitingSince = now();
        }
    }
    for (const QJsonValue &part : content.value("modelTurn").toObject().value("parts").toArray()) {
        const QJsonObject inline_ = part.toObject().value("inlineData").toObject();
        if (!inline_.value("mimeType").toString().startsWith(QLatin1String("audio/pcm")))
            continue;
        const QByteArray pcm = QByteArray::fromBase64(inline_.value("data").toString().toLatin1());
        m_audioReceived += pcm.size();
        m_modelTalking = true;
        m_awaitingReply = m_expectingReply = false;
        m_lastSpoke = now();
        // Typed, its words are read, not heard.
        if (m_speaker && m_voiceOn)
            m_speaker->play(pcm);
    }
    if (const QString said = content.value("outputTranscription").toObject().value("text").toString(); !said.isEmpty()) {
        note("crew", said, true);
        m_awaitingReply = m_expectingReply = false;
        m_modelTalking = true;
        m_lastSpoke = now();
    }
    if (content.value("interrupted").toBool()) {
        qCDebug(voiceLog) << "interrupted";
        if (m_speaker)
            m_speaker->flush();
        m_modelTalking = false;
        endTurn();
    }
    // The turn before a tool's reply ends too; the reply comes as a new one.
    if (content.value("turnComplete").toBool()) {
        qCDebug(voiceLog) << "turn complete; sound received so far:" << m_audioReceived << "bytes";
        m_modelTalking = false;
        if (!m_awaitingReply) {
            m_expectingReply = false;
            endTurn();
        }
    }
    updateState();

    if (message.contains("goAway") && m_on)
        reconnect(true);
}

void Voice::toolCall(const QJsonObject &call) {
    for (const QJsonValue &value : call.value("functionCalls").toArray()) {
        const QJsonObject function = value.toObject();
        const QString id = function.value("id").toString(), name = function.value("name").toString();
        m_calls.insert(id);
        qCDebug(voiceLog).noquote() << "tool" << name
                                    << QJsonDocument(function.value("args").toObject()).toJson(QJsonDocument::Compact);
        QPointer<Voice> guard(this);
        const QPointer<QWebSocket> socket = m_socket;
        m_tools.call(name, function.value("args").toObject(),
                     [this, guard, socket, id, name](const QJsonObject &response, const QString &action) {
                         // Cancelled, or the connection it came on is gone.
                         if (!guard || !m_calls.remove(id) || socket != m_socket)
                             return;
                         if (!action.isEmpty())
                             note("action", action);
                         qCDebug(voiceLog).noquote()
                             << "response" << name
                             << QString::fromUtf8(QJsonDocument(response).toJson(QJsonDocument::Compact)).left(300);
                         send({{"toolResponse",
                                QJsonObject{{"functionResponses",
                                             QJsonArray{QJsonObject{{"id", id},
                                                                    {"name", name},
                                                                    {"response", response},
                                                                    {"scheduling", "WHEN_IDLE"}}}}}}});
                         m_awaitingReply = true;
                         m_waitingSince = now();
                         updateState();
                     });
    }
    updateState();
}

// Tells the supervisor what changed, once nobody's talking.
void Voice::announce() {
    if (!m_ready || m_state != "listening" || !m_announcer.pending())
        return;
    if (now() - m_lastHeard < 1500 || now() - m_lastSpoke < 500)
        return;
    const QString text = m_announcer.take();
    for (const QString &line : text.split('\n'))
        note("note", line.startsWith(QLatin1String("[crew] ")) ? line.mid(7) : line);
    tell(text);
    updateState();
}

// Says something to the supervisor as Crew, which it answers out loud.
void Voice::tell(const QString &text) {
    send({{"clientContent",
           QJsonObject{{"turns", QJsonArray{QJsonObject{{"role", "user"},
                                                        {"parts", QJsonArray{QJsonObject{{"text", text}}}}}}},
                       {"turnComplete", true}}}});
    m_awaitingReply = true;
    m_waitingSince = now();
}

void Voice::note(const QString &who, const QString &text, bool append) {
    if (append && m_openWho == who && !m_transcript.isEmpty()) {
        QVariantMap last = m_transcript.last().toMap();
        last["text"] = last.value("text").toString() + text;
        m_transcript.last() = last;
        emit transcriptChanged();
        return;
    }
    endTurn();
    const QString trimmed = append ? text.trimmed() : text;
    if (trimmed.isEmpty())
        return;
    m_transcript.append(QVariantMap{{"who", who}, {"text", trimmed}});
    if (m_transcript.size() > transcriptLimit)
        m_transcript.removeFirst();
    if (append)
        m_openWho = who;
    else
        qCDebug(voiceLog).noquote() << who + ":" << trimmed;
    emit transcriptChanged();
}

// The line being said is over; the next starts a new one.
void Voice::endTurn() {
    if (!m_openWho.isEmpty() && !m_transcript.isEmpty())
        qCDebug(voiceLog).noquote() << m_openWho + ":" << m_transcript.last().toMap().value("text").toString();
    m_openWho.clear();
}

void Voice::updateState() {
    const bool speakerPlaying = m_speaker && m_speaker->playing();
    const QString state = m_failed                                                     ? QStringLiteral("error")
        : !m_on                                                                        ? QStringLiteral("off")
        : !m_ready                                                                     ? QStringLiteral("connecting")
        : speakerPlaying || m_modelTalking                                             ? QStringLiteral("speaking")
        : !m_calls.isEmpty() || m_awaitingReply || m_expectingReply                    ? QStringLiteral("thinking")
                                                                                       : QStringLiteral("listening");
    if (state == m_state && !(state == "error" || state == "connecting"))
        return;
    if (state != m_state)
        qCDebug(voiceLog).noquote() << "state" << state << m_error;
    m_state = state;
    emit stateChanged();
}
