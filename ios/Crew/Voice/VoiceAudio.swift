import AVFoundation
import Foundation

/// The phone's side of the conversation's sound: the microphone (or, in
/// debug builds, a WAV file) as 16 kHz mono Int16 in 100 ms chunks, and
/// the supervisor's 24 kHz mono Int16 played as it comes. Echo
/// cancellation is the system's voice processing, so the supervisor
/// doesn't hear itself through the speaker.
///
/// Use it from the main queue; its callbacks come there.
final class VoiceAudio: @unchecked Sendable {
    /// 16 kHz mono s16le, 100 ms at a time.
    var onChunk: ((Data) -> Void)?
    /// The microphone heard something loud enough to be the person.
    var onSpeech: (() -> Void)?
    /// Playback started, or everything queued has been played.
    var onPlaying: ((Bool) -> Void)?
    /// Something else took the audio (a call), or gave it back.
    var onInterrupted: ((Bool) -> Void)?
    /// A problem worth showing.
    var onProblem: ((String) -> Void)?

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let playFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 24_000, channels: 1, interleaved: false)!
    private let sendFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16_000, channels: 1, interleaved: true)!

    private var running = false
    /// Holds a WAV file's streaming (debug input only).
    var holdFile: Bool {
        get { file?.hold ?? false }
        set { file?.hold = newValue }
    }
    private var observers: [NSObjectProtocol] = []
    private var capture: Capture?
    private var file: FilePump?
    private var queued = 0
    private var generation = 0
    private var restarting = false
    /// When the engine last started: starting (voice processing) changes
    /// the configuration itself, which mustn't start it again.
    private var started = Date.distantPast

    // What's happening, for the diagnostics line: the microphone's format
    // as the tap sees it, chunks handed on, the last chunk's level, and
    // how often the audio has had to restart.
    private(set) var inputDescription = "–"
    private(set) var chunks = 0
    private(set) var level: Double = 0
    private(set) var restarts = 0
    private var lastChunk = Date.distantPast
    /// The microphone format the tap was installed with.
    private var tapFormat: AVAudioFormat?

    /// Bytes in a 40 ms chunk at 16 kHz Int16 (matches desktop and SPEC.md).
    static let chunkBytes = 1_280

    /// A debug build's launch argument, `-CrewVoiceWAV name.wav`: streams
    /// that file (bundled, in Documents, or a full path) in place of the
    /// microphone, in real time.
    static var wavInput: URL? {
        #if DEBUG
        guard let name = UserDefaults.standard.string(forKey: "CrewVoiceWAV"), !name.isEmpty else { return nil }
        if name.hasPrefix("/") { return URL(fileURLWithPath: name) }
        if let bundled = Bundle.main.url(forResource: name, withExtension: nil) { return bundled }
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return documents.appendingPathComponent(name)
        #else
        return nil
        #endif
    }

    // MARK: Permission

    /// Asks for the microphone if it hasn't been asked; true when allowed.
    static func requestMicrophone() async -> Bool {
        if wavInput != nil { return true }
        switch AVAudioApplication.shared.recordPermission {
        case .granted: return true
        case .denied: return false
        default: return await AVAudioApplication.requestRecordPermission()
        }
    }

    // MARK: Starting and stopping

    func start() throws {
        guard !running else { return }
        let session = AVAudioSession.sharedInstance()
        // .allowBluetooth (renamed .allowBluetoothHFP in iOS 26) is 0x4:
        // AirPods' microphone. A2DP plays through them at full quality.
        let options: AVAudioSession.CategoryOptions = [
            AVAudioSession.CategoryOptions(rawValue: 0x4), .allowBluetoothA2DP, .defaultToSpeaker,
        ]
        try session.setCategory(.playAndRecord, mode: .voiceChat, options: options)
        try? session.setPreferredIOBufferDuration(0.02)
        try session.setActive(true)
        observe()
        try startEngine()
        running = true
    }

    func stop() {
        guard running else { return }
        running = false
        for observer in observers { NotificationCenter.default.removeObserver(observer) }
        observers.removeAll()
        stopEngine()
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    private func startEngine() throws {
        let input = engine.inputNode
        if Self.wavInput == nil {
            // Echo cancellation. The simulator may not have it.
            try? input.setVoiceProcessingEnabled(true)
        }
        if player.engine == nil { engine.attach(player) }
        engine.connect(player, to: engine.mainMixerNode, format: playFormat)

        if let url = Self.wavInput {
            inputDescription = "file"
            let pump = try FilePump(url: url, format: sendFormat) { [weak self] chunk in
                DispatchQueue.main.async { self?.took(chunk) }
            }
            file = pump
            pump.start()
        } else {
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else {
                throw VoiceAudioError.noMicrophone
            }
            inputDescription = "\(Int(format.sampleRate / 1000)) kHz \(format.channelCount) ch"
            tapFormat = format
            let capture = try Capture(from: format, to: sendFormat,
                                      chunk: { [weak self] data in DispatchQueue.main.async { self?.took(data) } },
                                      speech: { [weak self] in DispatchQueue.main.async { self?.onSpeech?() } })
            self.capture = capture
            input.installTap(onBus: 0, bufferSize: 2_048, format: format) { buffer, _ in
                capture.take(buffer)
            }
        }
        engine.prepare()
        try engine.start()
        player.play()
        started = Date()
    }

    private func took(_ chunk: Data) {
        chunks += 1
        lastChunk = Date()
        level = Capture.rms(chunk)
        onChunk?(chunk)
    }

    /// Call often: if the microphone has gone quiet in a way that means the
    /// engine stopped (no chunks at all, not just silence), start it again.
    /// iOS stops the engine itself when the hardware changes underneath it.
    func check() {
        guard running, !restarting else { return }
        let since = Date().timeIntervalSince(max(lastChunk, started))
        if since > 2 { restart(always: true) }
    }

    private func stopEngine() {
        flush()
        file?.stop()
        file = nil
        if capture != nil { engine.inputNode.removeTap(onBus: 0) }
        capture = nil
        player.stop()
        engine.stop()
    }

    /// Starts again after the route or the hardware's format changed.
    private func restart(always: Bool = false) {
        guard running, !restarting else { return }
        // Starting the engine with voice processing, and AirPods switching
        // to their microphone, both change the configuration just after a
        // start, and iOS stops the engine when they do. Never drop such a
        // change: wait for the dust to settle, then restart once.
        let wait = always ? 0.2 : max(0.2, 1 - Date().timeIntervalSince(started))
        restarting = true
        DispatchQueue.main.asyncAfter(deadline: .now() + wait) { [weak self] in
            guard let self else { return }
            self.restarting = false
            guard self.running else { return }
            // Nothing actually changed: the engine still runs, in the format
            // the tap expects.
            if !always, self.engine.isRunning, let tap = self.tapFormat,
               self.engine.inputNode.outputFormat(forBus: 0) == tap { return }
            self.restarts += 1
            self.stopEngine()
            do {
                try AVAudioSession.sharedInstance().setActive(true)
                try self.startEngine()
            } catch {
                self.onProblem?("The audio couldn't restart: \(error.localizedDescription)")
            }
        }
    }

    private func observe() {
        let center = NotificationCenter.default
        let session = AVAudioSession.sharedInstance()
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: session, queue: .main) {
            [weak self] note in
            guard let self, let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
            switch type {
            case .began:
                self.flush()
                self.engine.pause()
                self.onInterrupted?(true)
            case .ended:
                self.onInterrupted?(false)
                self.restart(always: true)
            @unknown default:
                break
            }
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: session, queue: .main) {
            [weak self] note in
            guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: raw) else { return }
            switch reason {
            case .newDeviceAvailable, .oldDeviceUnavailable, .override, .routeConfigurationChange:
                // AirPods in or out: the input's format changes with them.
                self?.restart()
            default:
                break
            }
        })
        observers.append(center.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main) {
            [weak self] _ in self?.restart()
        })
        observers.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: session,
                                            queue: .main) { [weak self] _ in self?.restart(always: true) })
    }

    // MARK: Playing

    /// Queues 24 kHz mono s16le to play after what's queued.
    func play(_ pcm: Data) {
        guard running, engine.isRunning else { return }
        let frames = pcm.count / 2
        guard frames > 0, let buffer = AVAudioPCMBuffer(pcmFormat: playFormat, frameCapacity: AVAudioFrameCount(frames)),
              let out = buffer.floatChannelData?[0] else { return }
        buffer.frameLength = AVAudioFrameCount(frames)
        pcm.withUnsafeBytes { raw in
            for i in 0..<frames {
                let sample = Int16(littleEndian: raw.loadUnaligned(fromByteOffset: i * 2, as: Int16.self))
                out[i] = Float(sample) / 32_768
            }
        }
        let current = generation
        queued += 1
        if queued == 1 { onPlaying?(true) }
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            DispatchQueue.main.async {
                guard let self, self.generation == current else { return }
                self.queued -= 1
                if self.queued == 0 { self.onPlaying?(false) }
            }
        }
        if !player.isPlaying { player.play() }
    }

    /// Stops playing at once and drops what's queued.
    func flush() {
        generation += 1
        let wasPlaying = queued > 0
        queued = 0
        if engine.isRunning {
            player.stop()
            player.play()
        }
        if wasPlaying { onPlaying?(false) }
    }
}

enum VoiceAudioError: LocalizedError {
    case noMicrophone
    case unreadableFile

    var errorDescription: String? {
        switch self {
        case .noMicrophone: return "There's no microphone to listen with."
        case .unreadableFile: return "The WAV file couldn't be read."
        }
    }
}

/// Converts the microphone's buffers to 16 kHz mono Int16 and hands them on
/// in 100 ms chunks. Runs on the audio thread.
private final class Capture: @unchecked Sendable {
    private let converter: AVAudioConverter
    private let output: AVAudioFormat
    private let ratio: Double
    private let chunk: (Data) -> Void
    private let speech: () -> Void
    private var pending = Data()

    init(from input: AVAudioFormat, to output: AVAudioFormat, chunk: @escaping (Data) -> Void, speech: @escaping () -> Void) throws {
        guard let converter = AVAudioConverter(from: input, to: output) else { throw VoiceAudioError.noMicrophone }
        // Voice processing can hand over several channels; mix them down.
        converter.downmix = true
        self.converter = converter
        self.output = output
        ratio = output.sampleRate / input.sampleRate
        self.chunk = chunk
        self.speech = speech
    }

    func take(_ buffer: AVAudioPCMBuffer) {
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let converted = AVAudioPCMBuffer(pcmFormat: output, frameCapacity: capacity) else { return }
        var given = false
        var error: NSError?
        converter.convert(to: converted, error: &error) { _, status in
            if given {
                status.pointee = .noDataNow
                return nil
            }
            given = true
            status.pointee = .haveData
            return buffer
        }
        guard error == nil, converted.frameLength > 0, let samples = converted.int16ChannelData?[0] else { return }
        let count = Int(converted.frameLength)
        pending.append(UnsafeBufferPointer(start: samples, count: count))
        while pending.count >= VoiceAudio.chunkBytes {
            let piece = pending.prefix(VoiceAudio.chunkBytes)
            pending.removeFirst(VoiceAudio.chunkBytes)
            if Capture.loud(piece) { speech() }
            chunk(Data(piece))
        }
    }

    /// Loud enough to be someone talking into the phone or AirPods (echo
    /// is already cancelled).
    static func loud(_ pcm: Data) -> Bool { rms(pcm) > 0.03 }

    static func rms(_ pcm: Data) -> Double {
        var sum: Double = 0
        let count = pcm.count / 2
        guard count > 0 else { return 0 }
        pcm.withUnsafeBytes { raw in
            for i in 0..<count {
                let sample = Double(Int16(littleEndian: raw.loadUnaligned(fromByteOffset: i * 2, as: Int16.self))) / 32_768
                sum += sample * sample
            }
        }
        return (sum / Double(count)).squareRoot()
    }
}

/// Streams a WAV file as if it were the microphone: 40 ms every 40 ms,
/// then silence, so the model hears the person stop.
private final class FilePump: @unchecked Sendable {
    private let pcm: Data
    private let send: (Data) -> Void
    private var offset = 0
    private var timer: DispatchSourceTimer?
    private let lock = NSLock()
    private var held = false
    /// Waits where it is: nothing goes while held.
    var hold: Bool {
        get { lock.lock(); defer { lock.unlock() }; return held }
        set { lock.lock(); held = newValue; lock.unlock() }
    }

    init(url: URL, format: AVAudioFormat, send: @escaping (Data) -> Void) throws {
        let file = try AVAudioFile(forReading: url)
        guard let source = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: AVAudioFrameCount(file.length)),
              let converter = AVAudioConverter(from: file.processingFormat, to: format) else {
            throw VoiceAudioError.unreadableFile
        }
        try file.read(into: source)
        let capacity = AVAudioFrameCount(Double(source.frameLength) * format.sampleRate / file.processingFormat.sampleRate) + 1_024
        guard let converted = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: capacity) else { throw VoiceAudioError.unreadableFile }
        var given = false
        var error: NSError?
        converter.convert(to: converted, error: &error) { _, status in
            if given {
                status.pointee = .endOfStream
                return nil
            }
            given = true
            status.pointee = .haveData
            return source
        }
        if let error { throw error }
        guard let samples = converted.int16ChannelData?[0] else { throw VoiceAudioError.unreadableFile }
        pcm = Data(buffer: UnsafeBufferPointer(start: samples, count: Int(converted.frameLength)))
        self.send = send
    }

    func start() {
        let timer = DispatchSource.makeTimerSource(queue: DispatchQueue(label: "crew.voice.wav"))
        timer.schedule(deadline: .now() + 0.5, repeating: 0.04)
        timer.setEventHandler { [weak self] in
            guard let self, !self.hold else { return }
            let size = VoiceAudio.chunkBytes
            if self.offset < self.pcm.count {
                let end = min(self.offset + size, self.pcm.count)
                var piece = self.pcm.subdata(in: self.offset..<end)
                if piece.count < size { piece.append(Data(count: size - piece.count)) }
                self.offset = end
                self.send(piece)
            } else {
                self.send(Data(count: size))
            }
        }
        self.timer = timer
        timer.resume()
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
