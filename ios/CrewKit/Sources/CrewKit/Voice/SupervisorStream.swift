import Foundation

/// The Supervisor's stream, as one device holds it: what you and the
/// Supervisor said, what it did, what agents did, and decisions with how
/// they ended. One computer's crewd, the primary, keeps the real one
/// (docs/protocol.md, "The Supervisor's stream"); this is a copy of it,
/// with what this device posted that the primary hasn't confirmed yet.
///
/// Entries have keys. A post with a known key replaces that entry unless it
/// knows less (a lower `rank`), keeping when it was first posted (`at`); a
/// new one with the same `once` as one within a minute is the same news.
/// The same rules as crewd/stream.cpp and src/feed.cpp.
public struct SupervisorStream: Equatable, Sendable {
    public static let limit = 2000
    static let onceWindow: Double = 60_000

    public private(set) var entries: [JSON] = []
    /// Posted here, and not yet back from the primary.
    public private(set) var outbox: [JSON] = []

    public init() {}

    /// Takes an entry in, by key. True when that changed anything.
    @discardableResult
    public mutating func apply(_ incoming: JSON) -> Bool {
        guard var entry = incoming.object, let key = entry["key"]?.string, !key.isEmpty else { return false }
        if let index = entries.lastIndex(where: { $0["key"].string == key }) {
            let stored = entries[index]
            if (entry["rank"]?.int ?? 0) < (stored["rank"].int ?? 0) { return false }
            if let at = stored["at"].number, at != 0 { entry["at"] = .number(at) }
            if JSON.object(entry) == stored { return false }
            entries[index] = .object(entry)
            return true
        }
        if let once = entry["once"]?.string, !once.isEmpty {
            let at = entry["at"]?.number ?? 0
            if entries.contains(where: { $0["once"].string == once && abs(($0["at"].number ?? 0) - at) < Self.onceWindow }) {
                return false
            }
        }
        entries.append(.object(entry))
        if entries.count > Self.limit { entries.removeFirst(entries.count - Self.limit) }
        return true
    }

    /// Something said or done here: shown at once, and kept to send until
    /// the primary has it. Returns the entry to send, or nil when it said
    /// nothing new.
    public mutating func post(_ entry: [String: JSON], device: String, now: Date = Date()) -> JSON? {
        var entry = entry
        let ms = (now.timeIntervalSince1970 * 1000).rounded()
        if entry["key"] == nil {
            entry["key"] = .string("p/\(device)/\(Int64(ms))/\(UUID().uuidString.prefix(8))")
        }
        if entry["at"] == nil { entry["at"] = .number(ms) }
        let posted = JSON.object(entry)
        guard apply(posted) else { return nil }
        outbox.append(posted)
        if outbox.count > 500 { outbox.removeFirst(outbox.count - 500) }
        return posted
    }

    /// What the primary sent: all of it when `reset`. What this device
    /// posted and the primary hasn't confirmed stays on show.
    @discardableResult
    public mutating func arrived(_ incoming: [JSON], reset: Bool, seen: [String] = []) -> Bool {
        var changed = false
        if reset {
            changed = !entries.isEmpty
            entries.removeAll()
        }
        var confirmed = Set(seen)
        for entry in incoming {
            if let key = entry["key"].string { confirmed.insert(key) }
            changed = apply(entry) || changed
        }
        outbox.removeAll { confirmed.contains($0["key"].string ?? "") }
        for entry in outbox { changed = apply(entry) || changed }
        return changed
    }

    /// Kept somewhere else now: start again from what that one has.
    public mutating func reset() {
        entries.removeAll()
        outbox.removeAll()
    }

    // MARK: Kept on disk, for when the primary can't be reached

    public func encoded(primary: String) -> Data {
        Data(JSON.object(["primary": .string(primary), "feed": .array(entries), "outbox": .array(outbox)]).text.utf8)
    }

    /// What was saved, if it was saved for the same primary.
    public static func decoded(_ data: Data, primary: String) -> SupervisorStream? {
        guard let saved = try? JSON.parse(data), saved["primary"].string == primary else { return nil }
        var stream = SupervisorStream()
        stream.entries = saved["feed"].array
        stream.outbox = saved["outbox"].array
        return stream
    }
}
