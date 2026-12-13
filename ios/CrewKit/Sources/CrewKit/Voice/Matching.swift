import Foundation

/// Finds the agent a spoken name means, by SPEC.md's "Matching spoken
/// names" rules (and share/voice/cases.json).
public enum NameMatcher {
    public struct Candidate: Equatable, Sendable {
        public var id: String
        public var name: String
        /// The folder, as shown (`~/Work/crew`); its last part counts.
        public var folder: String
        public var computer: String

        public init(id: String, name: String, folder: String, computer: String) {
            self.id = id
            self.name = name
            self.folder = folder
            self.computer = computer
        }
    }

    public enum Result: Equatable, Sendable {
        case agent(String)
        case ambiguous([String])
        case none
    }

    /// Lowercase; no leading "the" or trailing " agent"; no spaces, hyphens,
    /// underscores or dots.
    public static func normalize(_ spoken: String) -> String {
        var text = spoken.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("the ") { text = String(text.dropFirst(4)) }
        if text.hasSuffix(" agent") { text = String(text.dropLast(6)) }
        return String(text.filter { !" -_.\t".contains($0) })
    }

    public static func basename(_ folder: String) -> String {
        var path = folder
        while path.count > 1 && path.hasSuffix("/") { path.removeLast() }
        return path.split(separator: "/").last.map(String.init) ?? path
    }

    public static func match(_ spoken: String, in candidates: [Candidate]) -> Result {
        let trimmed = spoken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return .none }

        // 1. Exact id.
        let exact = candidates.filter { $0.id == trimmed }
        if !exact.isEmpty { return result(exact) }

        // 2. name@computer, or name on computer.
        if let (name, computer) = splitComputer(trimmed) {
            let computerKey = normalize(computer)
            let there = candidates.filter { normalize($0.computer) == computerKey }
            if !there.isEmpty {
                let hits = byName(name, in: there)
                if !hits.isEmpty { return result(hits) }
            }
        }

        // 3–5.
        let hits = byName(trimmed, in: candidates)
        return hits.isEmpty ? .none : result(hits)
    }

    private static func result(_ hits: [Candidate]) -> Result {
        hits.count == 1 ? .agent(hits[0].id) : .ambiguous(hits.map(\.id))
    }

    private static func splitComputer(_ spoken: String) -> (String, String)? {
        if let at = spoken.lastIndex(of: "@") {
            let name = String(spoken[..<at]), computer = String(spoken[spoken.index(after: at)...])
            if !name.isEmpty && !computer.isEmpty { return (name, computer) }
        }
        if let range = spoken.range(of: " on ", options: [.caseInsensitive, .backwards]) {
            let name = String(spoken[..<range.lowerBound]), computer = String(spoken[range.upperBound...])
            if !name.isEmpty && !computer.isEmpty { return (name, computer) }
        }
        return nil
    }

    /// Steps 3–5, the first that hits anything.
    private static func byName(_ spoken: String, in candidates: [Candidate]) -> [Candidate] {
        let key = normalize(spoken)
        guard !key.isEmpty else { return [] }
        let keys = candidates.map { [normalize($0.name), normalize(basename($0.folder))] }

        let equal = zip(candidates, keys).filter { $0.1.contains(key) }.map(\.0)
        if !equal.isEmpty { return equal }

        let stem = dropS(key)
        let plural = zip(candidates, keys).filter { $0.1.contains { dropS($0) == stem } }.map(\.0)
        if !plural.isEmpty { return plural }

        let limit = key.count >= 5 ? 2 : 1
        return zip(candidates, keys).filter { pair in
            pair.1.contains { !$0.isEmpty && distance(key, $0) <= limit }
        }.map(\.0)
    }

    private static func dropS(_ text: String) -> String {
        text.count > 1 && text.hasSuffix("s") ? String(text.dropLast()) : text
    }

    /// Levenshtein distance.
    static func distance(_ a: String, _ b: String) -> Int {
        let a = Array(a), b = Array(b)
        if a.isEmpty { return b.count }
        if b.isEmpty { return a.count }
        var previous = Array(0...b.count)
        var current = Array(repeating: 0, count: b.count + 1)
        for i in 1...a.count {
            current[0] = i
            for j in 1...b.count {
                current[j] = min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (a[i - 1] == b[j - 1] ? 0 : 1))
            }
            swap(&previous, &current)
        }
        return previous[b.count]
    }
}

/// Tells an instruction or a prompt that could lose work, so the supervisor
/// reads it back first (SPEC.md's "Destructive"). False positives cost one
/// extra read-back; false negatives aren't allowed.
public enum Destructive {
    private static let insensitive: [NSRegularExpression] = [
        // rm with -r, -f, -rf, -fr, -R…, wherever the flag is.
        #"\brm\s+(?:[^;&|\n]*\s)?(?:-[a-z]*[rf][a-z]*|--recursive|--force)\b"#,
        #"\bpush\b[^;&|\n]*\s(?:--force(?:-with-lease)?|-f|--mirror|--delete)\b"#,
        #"\bpush\b[^;&|\n]*\s\+\S"#,
        #"\breset\s+(?:[^;&|\n]*\s)?--hard\b"#,
        #"\bclean\s+(?:[^;&|\n]*\s)?-[a-z]*f"#,
        #"\bdrop\s+(?:table|database|schema|collection|index)\b"#,
        #"\b(?:kubectl|terraform|helm|tofu|pulumi|gcloud|aws|az|docker|podman|fly|flyctl)\b[^\n]*\b(?:delete|destroy|rm|prune|purge)\b"#,
        #"\bdelete\s+from\b"#,
        #"\btruncate\b"#,
        // delete / destroy at the start, perhaps inside a tool's parentheses.
        #"^\W*(?:[a-z]+\()?\s*(?:delete|destroy|truncate|wipe|erase)\b"#,
        #"\boverwrit(?:e|es|ing|ten)\b"#,
        #"\b(?:npm|pnpm|yarn|cargo|gem|poetry|uv)\s+publish\b"#,
        #"\btwine\s+upload\b"#,
        #"\bdd\s+[^\n]*\bof="#,
        #"\bmkfs\b"#,
        #"\bshred\b"#,
    ].map { try! NSRegularExpression(pattern: $0, options: [.caseInsensitive, .anchorsMatchLines]) }

    // Case-insensitive like the rest, so the safe `branch -d` counts too
    // (as on the desktop): one extra read-back.
    private static let branchDelete: [NSRegularExpression] = [
        #"\bbranch\s+(?:[^;&|\n]*\s)?(?:-[a-z]*d\b|--delete\b)"#,
    ].map { try! NSRegularExpression(pattern: $0, options: [.caseInsensitive, .anchorsMatchLines]) }

    public static func isDestructive(_ text: String) -> Bool {
        let range = NSRange(text.startIndex..., in: text)
        return (insensitive + branchDelete).contains { $0.firstMatch(in: text, range: range) != nil }
    }
}
