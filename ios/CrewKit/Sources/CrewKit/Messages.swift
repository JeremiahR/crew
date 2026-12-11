/// The protocol version this speaks: crewd/protocol.h's protocolVersion.
public let protocolVersion = 1

public struct Welcome: Equatable, Sendable {
    public var version: Int
    /// crewd's own version, such as "0.3.0". Empty from crewds before it.
    public var crewdVersion: String
    public var host: String
    public var home: String

    init(_ message: CBOR) {
        version = message["v"].intValue
        crewdVersion = message["version"].string
        host = message["host"].string
        home = message["home"].string
    }
}

/// An agent, as `sessions` and `meta` describe it.
public struct Agent: Identifiable, Equatable, Sendable {
    public enum Problem: Int, Sendable {
        case none = 0
        case cantStart = 1
        case noFolder = 2
        case notInstalled = 3
    }

    /// What the status dot shows.
    public enum Status: Equatable, Sendable {
        case notStarted
        case running
        case busy
        case attention
        case stopped
        case failed
    }

    public var id: String
    /// "claude", "codex" or "agy".
    public var agent: String
    public var directory: String
    public var name: String
    public var title: String
    public var skipPermissions: Bool
    public var started: Bool
    public var running: Bool
    public var exitCode: Int
    public var problem: Problem
    public var detail: String
    public var busy: Bool
    public var attention: Bool

    public init(_ meta: CBOR) {
        id = meta["id"].string
        agent = meta["agent"].string
        directory = meta["dir"].string
        name = meta["name"].string
        title = meta["title"].string
        skipPermissions = meta["skip"].bool
        started = meta["started"].bool
        running = meta["running"].bool
        exitCode = meta["exit"].intValue
        problem = Problem(rawValue: meta["problem"].intValue) ?? .cantStart
        detail = meta["detail"].string
        busy = meta["busy"].bool
        attention = meta["attention"].bool
    }

    public var agentName: String { Agent.displayName(agent) }

    public static func displayName(_ agent: String) -> String {
        switch agent {
        case "claude": return "Claude Code"
        case "codex": return "Codex"
        case "agy": return "Antigravity"
        default: return agent
        }
    }

    public static let kinds = ["claude", "codex", "agy"]

    public var status: Status {
        if problem != .none { return .failed }
        if attention { return .attention }
        if running { return busy ? .busy : .running }
        if !started { return .notStarted }
        return exitCode == 0 ? .stopped : .failed
    }

    /// Why it isn't running, in words; empty when there's nothing to say.
    public var error: String {
        switch problem {
        case .none: return started && !running && exitCode != 0 ? "It stopped, with exit code \(exitCode)." : ""
        case .cantStart: return "Couldn't start a terminal: \(detail)"
        case .noFolder: return "The folder \(directory) can't be opened."
        case .notInstalled: return "\(detail) isn't installed, or isn't on the PATH."
        }
    }
}

/// Why `create` didn't make an agent.
public struct CreateProblem: Error, Equatable, Sendable {
    /// "agent", "missing" or "file"; "unreachable" when crewd went away.
    public var code: String
    public var argument: String

    public var message: String {
        switch code {
        case "agent": return "\(argument) isn't an agent Crew knows."
        case "missing": return "There's no folder \(argument)."
        case "file": return "\(argument) is a file, not a folder."
        default: return "The computer couldn't be reached."
        }
    }
}

/// Keys, as libvterm numbers them.
public enum Key: Int, Sendable {
    case enter = 1, tab, backspace, escape, up, down, left, right, insert, delete, home, end, pageUp, pageDown

    public static func function(_ n: Int) -> Int { 256 + n }
}

public struct Modifiers: OptionSet, Sendable {
    public let rawValue: Int
    public init(rawValue: Int) { self.rawValue = rawValue }

    public static let shift = Modifiers(rawValue: 1)
    public static let alt = Modifiers(rawValue: 2)
    public static let control = Modifiers(rawValue: 4)
}
