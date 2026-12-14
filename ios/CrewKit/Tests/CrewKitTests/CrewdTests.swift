@testable import CrewKit
import Foundation
import XCTest

#if os(macOS) || os(Linux)
/// Against a real crewd: $CREWD names its binary (bin/test-ios sets it).
final class CrewdTests: XCTestCase {
    private var folder: URL!
    private var queue: DispatchQueue!
    private var connection: Connection!

    /// Stands in for Claude Code: says hello, then echoes each line typed.
    static let fakeClaude = #"printf 'hello from the fake agent\n'; while IFS= read -r line; do printf 'got: %s\n' "$line"; done"#

    override func setUpWithError() throws {
        guard let crewd = ProcessInfo.processInfo.environment["CREWD"], !crewd.isEmpty else {
            throw XCTSkip("Set CREWD to a crewd binary to test against it.")
        }
        signal(SIGPIPE, SIG_IGN)
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("crewkit-\(UUID().uuidString.prefix(8))")
        try FileManager.default.createDirectory(at: folder.appendingPathComponent("project"), withIntermediateDirectories: true)
        var environment = ProcessInfo.processInfo.environment
        environment["HOME"] = folder.path
        environment["CREW_SOCKET"] = folder.appendingPathComponent("crewd.sock").path
        environment["CREW_STATE"] = folder.appendingPathComponent("state").path
        environment["CREW_SCOPE"] = "0"
        environment["CREW_PROGRAM_CLAUDE"] = CrewdTests.fakeClaude
        queue = DispatchQueue(label: "crewkit-test")
        connection = Connection(queue: queue) { ProcessTransport(executable: crewd, environment: environment) }
    }

    override func tearDown() {
        if let connection, let queue {
            queue.sync {
                connection.shutdown()
            }
            Thread.sleep(forTimeInterval: 0.3)
            queue.sync { connection.disconnect() }
        }
        if let folder { try? FileManager.default.removeItem(at: folder) }
    }

    private func on<T>(_ body: () -> T) -> T { queue.sync(execute: body) }

    private func wait(_ what: String, timeout: TimeInterval = 10, until condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if on(condition) { return }
            Thread.sleep(forTimeInterval: 0.02)
        }
        XCTFail("Timed out waiting for \(what)")
    }

    private func create(_ directory: String) -> Result<String, CreateProblem>? {
        var result: Result<String, CreateProblem>?
        on { connection.create(agent: "claude", directory: directory) { result = $0 } }
        wait("create's reply") { result != nil }
        return result
    }

    func testTalksToAnAgentThroughCrewd() throws {
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        XCTAssertEqual(on { connection.welcome?.version }, protocolVersion)
        XCTAssertEqual(on { connection.welcome?.home }, folder.path)

        guard case .success(let id)? = create("~/project") else { return XCTFail("create failed") }
        wait("the new agent in the list") { connection.agent(id) != nil }
        XCTAssertEqual(on { connection.agent(id)?.name }, "project")
        XCTAssertEqual(on { connection.displayPath(connection.agent(id)!.directory) }, "~/project")
        XCTAssertEqual(on { connection.recent.first.map(connection.displayPath) }, "~/project")

        on { connection.attach(id, rows: 12, columns: 50) }
        wait("the agent's greeting") { connection.screens[id]?.text.contains("hello from the fake agent") == true }
        XCTAssertEqual(on { connection.screens[id]?.columns }, 50)
        wait("it to run") { connection.agent(id)?.running == true }

        on { connection.say(id, "approve it") }
        wait("its answer") { connection.screens[id]?.text.contains("got: approve it") == true }

        on {
            connection.character(id, "y")
            connection.key(id, .enter)
        }
        wait("a typed y") { connection.screens[id]?.text.contains("got: y") == true }

        // Resizing reflows it.
        on { connection.attach(id, rows: 8, columns: 30) }
        wait("the new size") { connection.screens[id]?.columns == 30 && connection.screens[id]?.rows == 8 }

        on { connection.rename(id, to: "Renamed") }
        wait("the new name") { connection.agent(id)?.name == "Renamed" }

        on { connection.close(id) }
        wait("it to go") { connection.agent(id) == nil && connection.screens[id] == nil }
    }

    func testCatchesUpAfterReconnecting() throws {
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        guard case .success(let id)? = create("~/project") else { return XCTFail("create failed") }
        on {
            connection.attach(id, rows: 10, columns: 40)
            connection.view(id)
        }
        wait("the greeting") { connection.screens[id]?.text.contains("hello from the fake agent") == true }

        // The relay goes away; the agent keeps running in the daemon.
        on { connection.connect() }
        wait("the welcome again") { connection.isConnected }
        on { connection.say(id, "still here") }
        wait("the answer, after reconnecting") { connection.screens[id]?.text.contains("got: still here") == true }
    }

    func testSaysWhyCreateFailed() throws {
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        guard case .failure(let problem)? = create("~/nowhere") else { return XCTFail("create succeeded") }
        XCTAssertEqual(problem.code, "missing")

        var completions: [String]?
        on { connection.complete("~/pro") { completions = $0 } }
        wait("completions") { completions != nil }
        XCTAssertEqual(completions, ["~/project/"])
    }

    func testAttentionWhenNobodyViews() throws {
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        guard case .success(let id)? = create("~/project") else { return XCTFail("create failed") }
        on { connection.attach(id, rows: 10, columns: 40) }
        // It writes its greeting, goes quiet, and nobody views it.
        wait("attention", timeout: 15) { connection.agent(id)?.attention == true }
        XCTAssertEqual(on { connection.agent(id)?.status }, .attention)
        on { connection.view(id) }
        wait("attention cleared") { connection.agent(id)?.attention == false }
    }

    func testReportsAMissingCrewd() throws {
        let missing = Connection(queue: queue) {
            ProcessTransport(executable: "/bin/sh", arguments: ["-c", "exec crewd-that-isnt-there --stdio"])
        }
        on { missing.connect() }
        wait("it to fail") {
            if case .failed = missing.state { return true }
            return false
        }
        guard case .failed(let reason) = on({ missing.state }) else { return }
        XCTAssertTrue(crewdIsMissing(reason ?? ""), reason ?? "no reason")
    }

    func testPeeksScrollbackWithoutAttaching() throws {
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        XCTAssertEqual(on { connection.welcome?.supportsPeek }, true)

        guard case .success(let id)? = create("~/project") else { return XCTFail("create failed") }
        wait("the new agent in the list") { connection.agent(id) != nil }

        // Peeking an unstarted agent returns empty without starting it.
        var unstarted: [String]?
        on { connection.peek(id, lines: 20) { unstarted = $0 } }
        wait("unstarted peek") { unstarted != nil }
        XCTAssertEqual(unstarted, [])
        XCTAssertEqual(on { connection.agent(id)?.started }, false)

        // Attach to a short 5-row terminal and produce >10 lines so earlier ones scroll into scrollback.
        on { connection.attach(id, rows: 5, columns: 50) }
        wait("the greeting") { connection.screens[id]?.text.contains("hello from the fake agent") == true }
        for n in 1...12 {
            on { connection.say(id, "row-\(n)") }
        }
        wait("the last echoed row") { connection.screens[id]?.text.contains("got: row-12") == true }

        // Detach so there is no attached screen, then peek scrollback + visible rows.
        on { connection.detach(id) }
        var peeked: [String]?
        on { connection.peek(id, lines: 40) { peeked = $0 } }
        wait("peeked screen") { peeked != nil }
        XCTAssertTrue(peeked?.contains("hello from the fake agent") == true, "scrollback missing: \(peeked ?? [])")
        XCTAssertTrue(peeked?.contains("got: row-12") == true, "visible tail missing: \(peeked ?? [])")

        var smallTail: [String]?
        on { connection.peek(id, lines: 3) { smallTail = $0 } }
        wait("small peek") { smallTail != nil }
        XCTAssertEqual(smallTail?.count, 3)
        XCTAssertEqual(smallTail?.last, "got: row-12")
    }

    func testRelaysCrewdConfigCliToConnectedClient() throws {
        var desktopCfg = CrewConfig.defaults(for: "desktop")
        var iosCfg = CrewConfig.defaults(for: "ios")
        on {
            connection.onConfigRequest = { req in
                let outcome = CrewConfig.handleRequest(
                    action: req["action"].string ?? "",
                    target: req["target"].string ?? "",
                    key: req["key"].string ?? "",
                    value: req["value"],
                    desktop: desktopCfg,
                    ios: iosCfg
                )
                if let d = outcome.updatedDesktop { desktopCfg = d }
                if let i = outcome.updatedIos { iosCfg = i }
                return outcome.response
            }
            connection.connect()
        }
        wait("the welcome") { connection.isConnected }

        // Run `crewd --config set ios display.fontSize 18` against the live daemon;
        // crewd relays it to `connection.onConfigRequest` and returns the updated JSON!
        let crewd = ProcessInfo.processInfo.environment["CREWD"]!
        let process = Process()
        process.executableURL = URL(fileURLWithPath: crewd)
        process.arguments = [
            "--config",
            "--socket", folder.appendingPathComponent("crewd.sock").path,
            "--state", folder.appendingPathComponent("state").path,
            "set", "ios", "display.fontSize", "18",
        ]
        let pipe = Pipe()
        process.standardOutput = pipe
        try process.run()
        process.waitUntilExit()
        XCTAssertEqual(process.terminationStatus, 0)
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        let out = try JSON.parse(data)
        XCTAssertEqual(out["display"]["fontSize"].int, 18)
        XCTAssertEqual(on { iosCfg["display"]["fontSize"].int }, 18)
    }
}
#endif
