import CrewKit
import Foundation
import Observation

/// The Supervisor's stream on this phone: a copy of the one the primary
/// computer's crewd keeps (docs/protocol.md), so the phone shows the same
/// conversation, agent news and decisions as every window. Kept on disk for
/// when the primary can't be reached; what's said meanwhile is sent when
/// it's back.
@MainActor
@Observable
final class StreamModel {
    enum Where: Equatable {
        case connected
        case offline
        /// Its crewd is too old to keep history.
        case old
    }

    private(set) var stream = SupervisorStream()
    var entries: [JSON] { stream.entries }

    /// The conversation changed: for the Supervisor to carry on from.
    @ObservationIgnored var onChange: (() -> Void)?

    @ObservationIgnored private let app: AppModel
    @ObservationIgnored private let config: ConfigModel
    @ObservationIgnored private var keptFor: String
    @ObservationIgnored private let device: String
    @ObservationIgnored private var saving: Task<Void, Never>?

    init(app: AppModel, config: ConfigModel) {
        self.app = app
        self.config = config
        let defaults = UserDefaults.standard
        if let device = defaults.string(forKey: "supervisorDevice") {
            self.device = device
        } else {
            device = String(UUID().uuidString.prefix(8)).lowercased()
            defaults.set(device, forKey: "supervisorDevice")
        }
        keptFor = ""
        keptFor = primaryID
        if let data = try? Data(contentsOf: Self.cacheURL), let saved = SupervisorStream.decoded(data, primary: keptFor) {
            stream = saved
        }
        app.onStream = { [weak self] computer, entries, reset, seen in
            self?.arrived(from: computer, entries, reset: reset, seen: seen)
        }
    }

    // MARK: Where it's kept

    /// The computer that keeps it: the one chosen, else the first.
    var primaryID: String {
        let chosen = config.supervisorPrimary
        if !chosen.isEmpty { return chosen }
        return app.computers.first?.id ?? ""
    }

    var primary: HostModel? { app.host(primaryID) }

    var computerName: String { primary?.name ?? "a computer that isn't in your list" }

    var place: Where {
        guard let primary, primary.state == .connected else { return .offline }
        return primary.connection.welcome?.supportsStream == true ? .connected : .old
    }

    /// Another computer keeps it now: start from what that one has.
    func checkPrimary() {
        let now = primaryID
        guard now != keptFor else { return }
        keptFor = now
        stream.reset()
        changed()
        if place == .connected { primary?.connection.getStream() }
    }

    // MARK: Posting and receiving

    func post(_ entry: [String: JSON]) {
        checkPrimary()
        guard let posted = stream.post(entry, device: device) else { return }
        changed()
        if place == .connected { primary?.connection.postToStream([posted]) }
    }

    /// A line of the conversation, said here.
    func post(_ line: VoiceLine) {
        post(["kind": .string(line.kind), "text": .string(line.text), "at": .number(line.at)])
    }

    private func arrived(from computer: String, _ entries: [JSON], reset: Bool, seen: [String]) {
        checkPrimary()
        guard computer == keptFor else { return }
        let changedAny = stream.arrived(entries, reset: reset, seen: seen)
        // Back: what was said meanwhile goes now.
        if reset, !stream.outbox.isEmpty, place == .connected {
            primary?.connection.postToStream(stream.outbox)
        }
        if changedAny || reset { changed() }
    }

    func clear() {
        stream.reset()
        changed()
        if place == .connected { primary?.connection.clearStream() }
    }

    private func changed() {
        onChange?()
        saving?.cancel()
        let data = stream.encoded(primary: keptFor)
        saving = Task {
            try? await Task.sleep(for: .seconds(1))
            guard !Task.isCancelled else { return }
            try? FileManager.default.createDirectory(at: Self.cacheURL.deletingLastPathComponent(),
                                                     withIntermediateDirectories: true)
            try? data.write(to: Self.cacheURL, options: [.atomic, .completeFileProtection])
        }
    }

    private static var cacheURL: URL {
        URL.applicationSupportDirectory.appending(path: "crew/supervisor-stream.json")
    }

    // MARK: Decisions

    /// The computer an item is on, by its crewd's id.
    private func host(crewd: String) -> HostModel? {
        app.orderedHosts.first { $0.connection.welcome?.id == crewd && $0.state == .connected }
    }

    func canAnswer(_ item: JSON) -> Bool { host(crewd: item["host"].string ?? "") != nil }

    /// Answers an agent's question with one of its own choices.
    func answer(_ decision: JSON, choice: JSON) {
        let item = decision["item"]
        guard let host = host(crewd: item["host"].string ?? "") else { return }
        host.connection.answer(item["session"].string ?? "", requestID: item["request"].string ?? "",
                               choice: choice["choice"].string ?? "") { [weak self] ok in
            MainActor.assumeIsolated {
                guard ok, let self, var ended = decision.object else { return }
                ended["state"] = "answered"
                ended["detail"] = choice["label"]
                ended["ended"] = .number((Date().timeIntervalSince1970 * 1000).rounded())
                ended["rank"] = 2
                self.post(ended)
            }
        }
    }

    /// Sends a message one agent wrote to another, or declines it.
    func approve(_ decision: JSON, ok: Bool) {
        let item = decision["item"]
        guard let host = host(crewd: item["host"].string ?? ""), var entry = decision.object else { return }
        host.connection.approveMessage(item["id"].string ?? "", ok: ok)
        if ok {
            // Sent once its agent is free; the computers' windows say when.
            entry["state"] = "queued"
        } else {
            entry["state"] = decision["state"] == "queued" ? "cancelled" : "declined"
            entry["ended"] = .number((Date().timeIntervalSince1970 * 1000).rounded())
            entry["rank"] = 2
        }
        post(entry)
    }

    func show(_ item: JSON) {
        guard let host = host(crewd: item["host"].string ?? "") else { return }
        app.path = [AgentRef(computer: host.computer.id, agent: item["session"].string ?? "")]
    }
}
