import Foundation

/// A byte stream to `crewd --stdio`: over ssh in the app, a local process in
/// tests, and later the hub's relay.
///
/// Callbacks may come on any thread. After `onClose`, a transport sends
/// nothing more.
public protocol Transport: AnyObject {
    func start(onReceive: @escaping ([UInt8]) -> Void, onClose: @escaping (_ reason: String?) -> Void)
    func send(_ bytes: [UInt8])
    func close()
}

/// The command that runs crewd's relay on another computer, exactly as the
/// window runs it (Backend::remoteCommand in src/backend.cpp; a test there
/// checks they match): crewd on the PATH the person's own login shell gives,
/// as a hint only, so a profile that fails can't keep the computer out of
/// reach, in ~/.local/bin, where the window installs it, and inside
/// Crew.app on macOS.
public let crewdRemoteCommand = #"sh -c 'p=$("${SHELL:-sh}" -lc env </dev/null 2>/dev/null | sed -n "s/^PATH=//p" | tail -n 1); [ -n "$p" ] && PATH=$p; PATH="$HOME/.local/bin:/Applications/Crew.app/Contents/MacOS:$PATH"; export PATH; exec crewd --stdio'"#

/// Tells, from what a failed connection wrote on stderr, that crewd isn't
/// installed there.
public func crewdIsMissing(_ errors: String) -> Bool {
    let lower = errors.lowercased()
    return lower.contains("crewd") && (lower.contains("not found") || lower.contains("no such file"))
}

#if os(macOS) || os(Linux)
/// Runs crewd (or anything that speaks like it) as a local process.
public final class ProcessTransport: Transport {
    private let process = Process()
    private let input = Pipe(), output = Pipe(), errors = Pipe()
    private let lock = NSLock()
    private var errorText = Data()
    private var closed = false

    public init(executable: String, arguments: [String] = ["--stdio"], environment: [String: String]? = nil) {
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = arguments
        if let environment { process.environment = environment }
        process.standardInput = input
        process.standardOutput = output
        process.standardError = errors
    }

    public func start(onReceive: @escaping ([UInt8]) -> Void, onClose: @escaping (String?) -> Void) {
        errors.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            guard let self else { return }
            if data.isEmpty {
                handle.readabilityHandler = nil
                return
            }
            self.lock.lock()
            self.errorText.append(data)
            self.lock.unlock()
        }
        output.fileHandleForReading.readabilityHandler = { [weak self] handle in
            let data = handle.availableData
            guard let self else { return }
            if data.isEmpty {
                handle.readabilityHandler = nil
                self.finish(onClose)
                return
            }
            onReceive([UInt8](data))
        }
        do {
            try process.run()
        } catch {
            finish(onClose, reason: error.localizedDescription)
        }
    }

    private func finish(_ onClose: (String?) -> Void, reason: String? = nil) {
        lock.lock()
        let first = !closed
        closed = true
        // Give stderr a moment to arrive: it says why.
        lock.unlock()
        guard first else { return }
        if reason == nil { Thread.sleep(forTimeInterval: 0.05) }
        lock.lock()
        let text = String(decoding: errorText, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        lock.unlock()
        onClose(reason ?? (text.isEmpty ? nil : text))
    }

    public func send(_ bytes: [UInt8]) {
        lock.lock()
        defer { lock.unlock() }
        guard !closed else { return }
        try? input.fileHandleForWriting.write(contentsOf: Data(bytes))
    }

    public func close() {
        try? input.fileHandleForWriting.close()
        if process.isRunning { process.terminate() }
    }
}
#endif
