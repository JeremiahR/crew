import Foundation

/// A WebSocket to Gemini Live. The app's is URLSession's; tests use a fake.
/// Callbacks may come on any thread; after `onClose`, nothing more.
public protocol VoiceSocket: AnyObject {
    /// `onMessage` gets each message's bytes, from text and binary frames
    /// alike. `onClose` gets the close code and reason, when there are any.
    func open(onMessage: @escaping (Data) -> Void, onClose: @escaping (_ code: Int?, _ reason: String?) -> Void)
    func send(_ text: String)
    func close()
}

/// What the mic button shows.
public enum VoiceState: Equatable, Sendable {
    case off
    case connecting
    case listening
    /// The supervisor's voice is playing.
    case speaking
    /// A tool is running, or a reply is on its way.
    case thinking
    case error(String)
}

/// A line of the transcript.
public struct VoiceLine: Identifiable, Equatable, Sendable {
    public enum Role: Sendable {
        /// What the person said.
        case you
        /// What the supervisor said.
        case supervisor
        /// What a tool did.
        case action
        /// What Crew said: announcements, connection news.
        case notice
    }

    public let id: Int
    public var role: Role
    public var text: String
    /// More may be added (transcription comes in pieces).
    var open: Bool
}

/// The spoken conversation with Gemini Live: setup, audio both ways, tools,
/// announcements, and staying connected (resumption, goAway, backoff). Use
/// it on one queue (the main one in the app); its callbacks come there.
public final class VoiceSession {
    public struct Configuration: Equatable, Sendable {
        public var apiKey: String
        public var voice: String
        /// share/voice/prompt.md.
        public var prompt: String
        /// The tools, from SPEC.md; nil for the copy built in.
        public var declarations: JSON?
        /// BCP-47, such as "en-GB"; nil follows the device's.
        public var language: String?

        public init(apiKey: String, voice: String, prompt: String, declarations: JSON? = nil, language: String? = nil) {
            self.apiKey = apiKey
            self.voice = voice
            self.prompt = prompt
            self.declarations = declarations
            self.language = language
        }
    }

    public let tools: VoiceTools
    public private(set) var state: VoiceState = .off
    public private(set) var transcript: [VoiceLine] = []
    public private(set) var muted = false
    /// Audio is held: a phone call, or Siri.
    public private(set) var paused = false

    public var onState: ((VoiceState) -> Void)?
    public var onTranscript: (() -> Void)?
    /// 24 kHz mono s16le PCM to play, in order.
    public var onAudio: ((Data) -> Void)?
    /// The person talked over the supervisor: stop playing, and drop what's
    /// queued.
    public var onInterrupted: (() -> Void)?

    private let makeSocket: (_ apiKey: String) -> VoiceSocket
    private let after: (TimeInterval, @escaping () -> Void) -> Void
    private let now: () -> Date
    /// Where the socket's callbacks are brought back to.
    private let queue: DispatchQueue?

    private var configuration: Configuration?
    private var socket: VoiceSocket?
    private var generation = 0
    private var ready = false
    private var handle: String?
    private var usedHandle = false
    private var failures = 0

    private var pendingCalls: [String: String] = [:]  // id → name
    /// For the diagnostics line: audio chunks sent, messages from Gemini,
    /// and pieces of the person's speech it transcribed, this session.
    public private(set) var audioSent = 0
    public private(set) var messagesReceived = 0
    public private(set) var heardPieces = 0
    private var awaitingReplySince: Date?
    private var modelTurn = false
    private var playing = false
    private var lastSpeech = Date.distantPast
    private var lastSupervisor = Date.distantPast
    /// Starting afresh after a refused resumption is tried once.
    private var retriedFresh = false
    private var announcements = AnnouncementQueue()
    private var nextLine = 0

    /// How long without hearing the person before an announcement may go.
    public static let quietBeforeAnnouncing: TimeInterval = 1.5
    /// And without the supervisor speaking.
    public static let quietAfterSupervisor: TimeInterval = 0.5
    /// Longest to show "thinking" for a reply that doesn't come.
    public static let replyTimeout: TimeInterval = 12

    /// `after` runs a block later (on the session's queue); `queue`, when
    /// given, is where socket callbacks are sent.
    public init(tools: VoiceTools,
                queue: DispatchQueue? = .main,
                now: @escaping () -> Date = Date.init,
                after: @escaping (TimeInterval, @escaping () -> Void) -> Void = { delay, block in
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: block)
                },
                makeSocket: @escaping (_ apiKey: String) -> VoiceSocket) {
        self.tools = tools
        self.queue = queue
        self.now = now
        self.after = after
        self.makeSocket = makeSocket
        tools.onAction = { [weak self] text in self?.append(.action, text, open: false) }
    }

    public var isOn: Bool { configuration != nil }

    // MARK: Starting and stopping

    public func start(_ configuration: Configuration) {
        stop()
        guard !configuration.apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            setState(.error("Add your Gemini API key in Settings."))
            return
        }
        self.configuration = configuration
        failures = 0
        retriedFresh = false
        handle = nil
        _ = tools.update()
        connect()
    }

    public func stop() {
        configuration = nil
        dropSocket()
        handle = nil
        pendingCalls.removeAll()
        announcements = AnnouncementQueue()
        awaitingReplySince = nil
        modelTurn = false
        if playing || state == .speaking { onInterrupted?() }
        playing = false
        closeLines()
        setState(.off)
    }

    private func dropSocket() {
        generation += 1
        ready = false
        socket?.close()
        socket = nil
    }

    private func connect() {
        guard let configuration else { return }
        dropSocket()
        let current = generation
        setState(.connecting)
        let socket = makeSocket(configuration.apiKey)
        self.socket = socket
        socket.open(
            onMessage: { [weak self] data in self?.onQueue { $0.received(data, generation: current) } },
            onClose: { [weak self] code, reason in self?.onQueue { $0.closed(code: code, reason: reason, generation: current) } })
        usedHandle = handle != nil
        let language = configuration.language.map { GeminiLive.language(code: $0) } ?? GeminiLive.language()
        let instruction = configuration.prompt + "\n\n" + tools.roster()
            + "\n\nAlways speak \(language.name) (\(language.code)), and expect the person to speak it too."
        send(GeminiLive.setup(instruction: instruction, voice: configuration.voice,
                              vocabulary: tools.vocabulary(), handle: handle,
                              declarations: configuration.declarations ?? GeminiLive.toolDeclarations,
                              language: language.code))
    }

    private func onQueue(_ block: @escaping (VoiceSession) -> Void) {
        if let queue {
            queue.async { [weak self] in if let self { block(self) } }
        } else {
            block(self)
        }
    }

    private func send(_ message: JSON) {
        socket?.send(message.text)
    }

    private func closed(code: Int?, reason: String?, generation: Int) {
        guard generation == self.generation, configuration != nil else { return }
        let wasReady = ready
        dropSocket()
        pendingCalls.removeAll()
        awaitingReplySince = nil
        modelTurn = false
        let reason = reason?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        // Refused before setup completed: a bad key, a bad setup, or a
        // handle it won't resume from.
        if !wasReady, let refusal = VoiceSession.refusal(code: code, reason: reason) {
            if usedHandle && !retriedFresh {
                handle = nil
                retriedFresh = true
                append(.notice, "Couldn't resume the conversation; starting a new one.", open: false)
                connect()
                return
            }
            append(.notice, refusal, open: false)
            configuration = nil
            setState(.error(refusal))
            return
        }
        failures += 1
        let delay = min(30, pow(2, Double(failures - 1)))
        append(.notice, reason.isEmpty ? "Lost the connection. Trying again." : "Lost the connection (\(reason)). Trying again.",
               open: false)
        setState(.error("Reconnecting…"))
        let current = self.generation
        after(delay) { [weak self] in
            guard let self, self.configuration != nil, self.generation == current else { return }
            self.connect()
        }
    }

    /// A close before setup completed that trying again won't fix (1007,
    /// 1008, or a refused key), in words; nil for ones it might.
    static func refusal(code: Int?, reason: String) -> String? {
        let lower = reason.lowercased()
        let badKey = lower.contains("api key") || lower.contains("api_key") || lower.contains("unauthenticated")
            || lower.contains("permission denied")
        guard badKey || code == 1007 || code == 1008 else { return nil }
        if badKey { return "Gemini didn't accept the API key. Check it in Settings." }
        return reason.isEmpty ? "Gemini refused the session." : "Gemini refused the session: \(reason)"
    }

    // MARK: Receiving

    private func received(_ data: Data, generation: Int) {
        guard generation == self.generation else { return }
        messagesReceived += 1
        guard let events = try? GeminiLive.events(data) else { return }
        for event in events {
            guard generation == self.generation else { return }
            handle(event)
        }
    }

    private func handle(_ event: GeminiLive.Event) {
        switch event {
        case .setupComplete:
            ready = true
            failures = 0
            retriedFresh = false
            if muted || paused { send(GeminiLive.audioStreamEnd) }
            updateState()
        case .audio(let pcm):
            lastSupervisor = now()
            modelTurn = true
            awaitingReplySince = nil
            onAudio?(pcm)
            updateState()
        case .outputTranscription(let text):
            lastSupervisor = now()
            modelTurn = true
            awaitingReplySince = nil
            append(.supervisor, text)
            updateState()
        case .inputTranscription(let text):
            lastSpeech = now()
            heardPieces += 1
            append(.you, text)
        case .interrupted:
            modelTurn = false
            onInterrupted?()
            closeLines()
            updateState()
        case .generationComplete:
            break
        case .turnComplete:
            modelTurn = false
            closeLines()
            updateState()
        case .toolCall(let calls):
            closeLines()
            for call in calls { run(call) }
        case .toolCallCancellation(let ids):
            for id in ids { pendingCalls[id] = nil }
            updateState()
        case .resumptionHandle(let newHandle):
            handle = newHandle
        case .goAway:
            // The server is about to close: carry on in a new session.
            if configuration != nil { connect() }
        case .error(let message):
            append(.notice, message, open: false)
        }
    }

    private func run(_ call: GeminiLive.FunctionCall) {
        pendingCalls[call.id] = call.name
        updateState()
        let current = generation
        tools.run(call.name, call.args) { [weak self] response in
            guard let self, current == self.generation, self.pendingCalls.removeValue(forKey: call.id) != nil else { return }
            self.send(GeminiLive.toolResponse(id: call.id, name: call.name, response: response))
            // The reply comes as a turn of its own.
            self.awaitingReplySince = self.now()
            self.updateState()
        }
    }

    // MARK: Audio and the person

    /// 16 kHz mono s16le PCM from the microphone, 20–100 ms at a time.
    public func sendAudio(_ pcm: Data) {
        guard ready, !muted, !paused, !pcm.isEmpty else { return }
        audioSent += 1
        send(GeminiLive.audio(pcm))
    }

    public func setMuted(_ muted: Bool) {
        guard muted != self.muted else { return }
        self.muted = muted
        if muted && ready && !paused { send(GeminiLive.audioStreamEnd) }
        updateState()
    }

    /// Holds the conversation while something else has the audio (a call).
    public func setPaused(_ paused: Bool) {
        guard paused != self.paused else { return }
        self.paused = paused
        if paused {
            if ready && !muted { send(GeminiLive.audioStreamEnd) }
            onInterrupted?()
            playing = false
        }
        updateState()
    }

    /// The player started or finished playing the supervisor's audio.
    public func playbackChanged(playing: Bool) {
        guard playing != self.playing else { return }
        self.playing = playing
        lastSupervisor = now()
        updateState()
    }

    /// The microphone heard the person (the app's own level check), which
    /// holds announcements back as transcription does.
    public func heardSpeech() { lastSpeech = now() }

    // MARK: Agents and announcements

    /// The agents changed: queue what's worth announcing.
    public func agentsChanged() {
        guard isOn else { return }
        for announcement in tools.update() { announcements.add(announcement) }
        deliver()
    }

    /// Call often (every quarter second): delivers announcements when the
    /// moment comes, and gives up on replies that don't.
    public func tick() {
        if let since = awaitingReplySince, now().timeIntervalSince(since) > VoiceSession.replyTimeout {
            awaitingReplySince = nil
            updateState()
        }
        deliver()
    }

    /// Whether an announcement may go now: connected, quiet, and the person
    /// hasn't spoken for a moment.
    private var canAnnounce: Bool {
        ready && !paused && !playing && !modelTurn && pendingCalls.isEmpty && awaitingReplySince == nil
            && now().timeIntervalSince(lastSpeech) >= VoiceSession.quietBeforeAnnouncing
            && now().timeIntervalSince(lastSupervisor) >= VoiceSession.quietAfterSupervisor
    }

    private func deliver() {
        guard !announcements.isEmpty, canAnnounce else { return }
        guard let text = announcements.take(stillTrue: tools.stillTrue) else { return }
        append(.notice, text.replacingOccurrences(of: "[crew] ", with: ""), open: false)
        send(GeminiLive.text(text))
        awaitingReplySince = now()
        updateState()
    }

    public var pendingAnnouncements: Int { announcements.items.count }

    // MARK: State and transcript

    private func updateState() {
        guard configuration != nil else { return }
        if socket == nil { return }
        if !ready {
            setState(.connecting)
        } else if playing {
            setState(.speaking)
        } else if !pendingCalls.isEmpty || awaitingReplySince != nil || modelTurn {
            setState(.thinking)
        } else {
            setState(.listening)
        }
    }

    private func setState(_ state: VoiceState) {
        guard state != self.state else { return }
        self.state = state
        onState?(state)
    }

    private func append(_ role: VoiceLine.Role, _ text: String, open: Bool = true) {
        if open, let last = transcript.indices.last, transcript[last].open, transcript[last].role == role {
            transcript[last].text += text
        } else {
            // A new line from the other side closes the one before.
            if let last = transcript.indices.last { transcript[last].open = false }
            let trimmed = open ? text.drop(while: { $0 == " " }) : Substring(text)
            transcript.append(VoiceLine(id: nextLine, role: role, text: String(trimmed), open: open))
            nextLine += 1
            if transcript.count > 500 { transcript.removeFirst(transcript.count - 500) }
        }
        onTranscript?()
    }

    private func closeLines() {
        if let last = transcript.indices.last, transcript[last].open {
            transcript[last].open = false
            onTranscript?()
        }
    }

    public func clearTranscript() {
        transcript.removeAll()
        onTranscript?()
    }
}
