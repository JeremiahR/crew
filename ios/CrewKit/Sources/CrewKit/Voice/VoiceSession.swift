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
    /// Microphone and speaker are active. When false, typed replies are read
    /// in the transcript without playing audio.
    public private(set) var voiceOn = true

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
    private var outbox: [String] = []
    private var nextLine = 0
    /// Agent ids whose screen changed and should be pushed silently once output settles.
    private var dirtyScreens: [String: Date] = [:]
    /// Last screen tail sent to Gemini for each agent id (for deduplication).
    private var lastSentScreen: [String: String] = [:]
    private var lastFocusedAgent: String?
    private var readingAnnouncement = false
    private var readingScreenUpdate = false

    /// How long without hearing the person before an announcement may go.
    public static let quietBeforeAnnouncing: TimeInterval = 1.5
    /// And without the supervisor speaking.
    public static let quietAfterSupervisor: TimeInterval = 0.5
    /// How long terminal output must settle before pushing a silent screen update.
    public static let screenSettleDelay: TimeInterval = 2.5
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
        tools.onActed = { [weak self] id in self?.scheduleScreenUpdate(id, delay: Self.screenSettleDelay) }
    }

    public var isOn: Bool { configuration != nil }

    // MARK: Starting and stopping

    public func start(_ configuration: Configuration, voiceOn: Bool = true) {
        stop()
        guard !configuration.apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            setState(.error("Add your Gemini API key in Settings."))
            return
        }
        self.configuration = configuration
        self.voiceOn = voiceOn
        failures = 0
        retriedFresh = false
        handle = nil
        dirtyScreens.removeAll()
        lastSentScreen.removeAll()
        lastFocusedAgent = tools.source?.focusedAgent
        readingAnnouncement = false
        readingScreenUpdate = false
        _ = tools.update()
        connect()
    }

    public func stop() {
        configuration = nil
        dropSocket()
        handle = nil
        pendingCalls.removeAll()
        announcements = AnnouncementQueue()
        outbox.removeAll()
        dirtyScreens.removeAll()
        lastSentScreen.removeAll()
        lastFocusedAgent = nil
        readingAnnouncement = false
        readingScreenUpdate = false
        voiceOn = false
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
        readingAnnouncement = false
        readingScreenUpdate = false
        let reason = reason?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        // Refused before setup completed: a bad key, a bad setup, or a
        // handle it won't resume from.
        if !wasReady, let refusal = VoiceSession.refusal(code: code, reason: reason) {
            if usedHandle && !retriedFresh {
                handle = nil
                lastSentScreen.removeAll()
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
            if !voiceOn || muted || paused { send(GeminiLive.audioStreamEnd) }
            if !outbox.isEmpty {
                let queued = outbox
                outbox.removeAll()
                for message in queued {
                    send(GeminiLive.text(message))
                    awaitingReplySince = now()
                }
            }
            if let focused = tools.source?.focusedAgent, !focused.isEmpty, lastSentScreen[focused] == nil {
                scheduleScreenUpdate(focused, delay: 0.3)
            }
            updateState()
        case .audio(let pcm):
            lastSupervisor = now()
            modelTurn = true
            awaitingReplySince = nil
            // Typed mode: replies are read in the transcript, not played.
            if voiceOn { onAudio?(pcm) }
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
        guard ready, voiceOn, !muted, !paused, !pcm.isEmpty else { return }
        audioSent += 1
        send(GeminiLive.audio(pcm))
    }

    /// Toggles voice (microphone + speaker) on the active conversation without
    /// closing the session.
    public func setVoiceOn(_ on: Bool) {
        guard on != voiceOn else { return }
        voiceOn = on
        if !on {
            if playing || state == .speaking { onInterrupted?() }
            playing = false
            if ready { send(GeminiLive.audioStreamEnd) }
        }
        updateState()
    }

    /// Sends a typed message to the supervisor, expanding `@mentions` to name
    /// the exact agent(s) and attaching the current screen tail when changed.
    /// Queues until setup finishes if still connecting.
    public func sendText(_ typed: String) {
        let text = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        append(.you, text, open: false)
        let agents = tools.source?.voiceAgents ?? []
        let resolved = VoiceSession.resolveMentions(text, agents: agents)
        let baseMessage = resolved.text
        let target: VoiceAgent?
        if let firstMentioned = resolved.ids.first {
            target = agents.first { $0.id == firstMentioned }
        } else if let focused = tools.source?.focusedAgent {
            target = agents.first { $0.id == focused }
        } else {
            target = nil
        }

        let dispatch: (String) -> Void = { [weak self] message in
            guard let self, self.isOn else { return }
            if self.ready {
                self.send(GeminiLive.text(message))
                self.awaitingReplySince = self.now()
                self.updateState()
            } else {
                self.outbox.append(message)
            }
        }

        guard let target, let source = tools.source else {
            dispatch(baseMessage)
            return
        }
        let current = generation
        source.readScreen(target.id) { [weak self] lines in
            guard let self, self.isOn, self.generation == current else { return }
            var message = baseMessage
            let tail = VoiceTools.lastLines(lines ?? [], 30)
            if !tail.isEmpty, tail != self.lastSentScreen[target.id] {
                self.lastSentScreen[target.id] = tail
                self.dirtyScreens.removeValue(forKey: target.id)
                message += "\n\n[crew] Current screen of \(target.name) (on \(target.computer)):\n\(tail)"
            }
            dispatch(message)
        }
    }

    /// Expands `@agent` mentions into trailing `[crew]` lines so the model
    /// knows exactly which agent the person meant, matching desktop's
    /// `Voice::withMentions`.
    public static func withMentions(_ text: String, agents: [VoiceAgent]) -> String {
        resolveMentions(text, agents: agents).text
    }

    static func resolveMentions(_ text: String, agents: [VoiceAgent]) -> (text: String, ids: [String]) {
        guard !agents.isEmpty, text.contains("@") else { return (text, []) }
        // Longest names first, so "@Crew iOS" isn't taken for an agent called "Crew".
        let byLength = agents.enumerated().sorted { lhs, rhs in
            if lhs.element.name.count != rhs.element.name.count {
                return lhs.element.name.count > rhs.element.name.count
            }
            return lhs.offset < rhs.offset
        }.map(\.element)
        let candidates = agents.map {
            NameMatcher.Candidate(id: $0.id, name: $0.name, folder: $0.folder, computer: $0.computer)
        }
        let byId = Dictionary(uniqueKeysWithValues: agents.map { ($0.id, $0) })

        var lines: [String] = []
        var ids: [String] = []
        var seen: Set<String> = []
        var index = text.startIndex
        while index < text.endIndex {
            guard text[index] == "@" else {
                index = text.index(after: index)
                continue
            }
            let precededByWord = index > text.startIndex && {
                let prev = text[text.index(before: index)]
                return prev.isLetter || prev.isNumber
            }()
            let afterAt = text.index(after: index)
            index = afterAt
            guard !precededByWord, afterAt < text.endIndex else { continue }
            let rest = text[afterAt...]

            var found: VoiceAgent?
            var typedAs = ""
            for agent in byLength where !agent.name.isEmpty {
                if rest.count >= agent.name.count {
                    let end = rest.index(rest.startIndex, offsetBy: agent.name.count)
                    let prefix = rest[..<end]
                    if prefix.compare(agent.name, options: [.caseInsensitive]) == .orderedSame {
                        let boundary = end == rest.endIndex || !(rest[end].isLetter || rest[end].isNumber)
                        if boundary {
                            found = agent
                            typedAs = String(prefix)
                            break
                        }
                    }
                }
            }
            if found == nil {
                var end = rest.startIndex
                while end < rest.endIndex {
                    let ch = rest[end]
                    if ch.isLetter || ch.isNumber || ch == "_" || ch == "." || ch == "@" || ch == "-" {
                        end = rest.index(after: end)
                    } else {
                        break
                    }
                }
                typedAs = String(rest[..<end])
                while typedAs.hasSuffix(".") || typedAs.hasSuffix("-") {
                    typedAs.removeLast()
                }
                if !typedAs.isEmpty, case .agent(let id) = NameMatcher.match(typedAs, in: candidates) {
                    found = byId[id]
                }
            }
            if let found, seen.insert(found.id).inserted {
                ids.append(found.id)
                lines.append("[crew] @\(typedAs) is the agent \(found.name) (\(found.agent), \(found.folder), on \(found.computer)).")
            }
        }
        return (lines.isEmpty ? text : text + "\n\n" + lines.joined(separator: "\n"), ids)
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
        focusChanged()
        deliver()
    }

    /// Rendered terminal output changed for agent `id`. Schedules a debounced
    /// silent screen update if it's the focused or most recently acted-on agent.
    public func screenChanged(_ id: String) {
        guard isOn, !id.isEmpty else { return }
        if id == tools.source?.focusedAgent || id == tools.lastActedOn {
            scheduleScreenUpdate(id, delay: Self.screenSettleDelay)
        }
    }

    /// The focused agent changed: schedule a brief silent screen update for the
    /// newly focused agent so the supervisor sees what's on screen.
    public func focusChanged() {
        guard isOn else { return }
        let focused = tools.source?.focusedAgent
        guard focused != lastFocusedAgent else { return }
        lastFocusedAgent = focused
        if let focused, !focused.isEmpty {
            scheduleScreenUpdate(focused, delay: 0.3)
        }
    }

    private func scheduleScreenUpdate(_ id: String, delay: TimeInterval) {
        guard isOn, !id.isEmpty else { return }
        dirtyScreens[id] = now().addingTimeInterval(delay)
    }

    /// Call often (every quarter second): delivers announcements when the
    /// moment comes, pushes settled silent screen updates, and gives up on
    /// replies that don't.
    public func tick() {
        if let since = awaitingReplySince, now().timeIntervalSince(since) > VoiceSession.replyTimeout {
            awaitingReplySince = nil
            updateState()
        }
        deliver()
        flushScreenUpdates()
    }

    /// Whether an announcement may go now: connected, quiet, and the person
    /// hasn't spoken for a moment.
    private var canAnnounce: Bool {
        ready && !paused && !playing && !modelTurn && pendingCalls.isEmpty && awaitingReplySince == nil
            && now().timeIntervalSince(lastSpeech) >= VoiceSession.quietBeforeAnnouncing
            && now().timeIntervalSince(lastSupervisor) >= VoiceSession.quietAfterSupervisor
    }

    private func deliver() {
        guard !announcements.isEmpty, canAnnounce, !readingAnnouncement else { return }
        let ordered = announcements.takeItems(stillTrue: tools.stillTrue)
        guard !ordered.isEmpty else { return }
        let baseText = ordered.map { "[crew] " + $0.text }.joined(separator: "\n")
        append(.notice, ordered.map(\.text).joined(separator: "\n"), open: false)

        let primaryId = ordered[0].id
        let primary = tools.source?.voiceAgents.first { $0.id == primaryId }
        guard let source = tools.source else {
            send(GeminiLive.text(baseText))
            awaitingReplySince = now()
            updateState()
            return
        }
        readingAnnouncement = true
        let current = generation
        source.readScreen(primaryId) { [weak self] lines in
            guard let self else { return }
            self.readingAnnouncement = false
            guard self.ready, self.generation == current else { return }
            var payload = baseText
            if let primary, !primary.observation["request"].isNull {
                let request = primary.observation["request"]
                payload += "\n[crew] Pending request for \(primary.name): \(request.text)"
            }
            let tail = VoiceTools.lastLines(lines ?? [], 25)
            if !tail.isEmpty {
                self.lastSentScreen[primaryId] = tail
                self.dirtyScreens.removeValue(forKey: primaryId)
                let label = (primary?.name.isEmpty == false) ? primary!.name : primaryId
                let wherePart = (primary?.computer.isEmpty == false) ? " (on \(primary!.computer))" : ""
                payload += "\n\n[crew] Current screen of \(label)\(wherePart):\n\(tail)"
            }
            self.send(GeminiLive.text(payload))
            self.awaitingReplySince = self.now()
            self.updateState()
        }
    }

    private func flushScreenUpdates() {
        guard ready, !paused, !playing, !modelTurn, pendingCalls.isEmpty, awaitingReplySince == nil,
              !readingAnnouncement, !readingScreenUpdate, !dirtyScreens.isEmpty else { return }
        let currentTime = now()
        guard let readyId = dirtyScreens.first(where: { $0.value <= currentTime })?.key else { return }
        dirtyScreens.removeValue(forKey: readyId)
        guard let source = tools.source,
              let target = source.voiceAgents.first(where: { $0.id == readyId }) else { return }
        readingScreenUpdate = true
        let current = generation
        source.readScreen(readyId) { [weak self] lines in
            guard let self else { return }
            self.readingScreenUpdate = false
            guard self.ready, self.generation == current else { return }
            let tail = VoiceTools.lastLines(lines ?? [], 25)
            guard !tail.isEmpty, tail != self.lastSentScreen[target.id] else { return }
            self.lastSentScreen[target.id] = tail
            self.send(GeminiLive.context("[crew] Screen update for \(target.name) (on \(target.computer)):\n\(tail)"))
        }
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
