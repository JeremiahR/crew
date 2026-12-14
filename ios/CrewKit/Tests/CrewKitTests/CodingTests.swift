@testable import CrewKit
import XCTest

final class CodingTests: XCTestCase {
    func testCBORRoundTrips() throws {
        let value: CBOR = [
            "t": "update", "id": "abc", "n": -1, "big": .int(1 << 40), "neg": .int(-500), "yes": true, "no": false,
            "none": nil, "bytes": .bytes([0, 1, 255]), "list": [1, "two", [3]], "pi": 3.5, "é": "ünïcødé 🚀",
        ]
        XCTAssertEqual(try CBOR.decode(value.encoded()), value)
    }

    func testCBORReadsWhatOthersWrite() throws {
        // Indefinite-length text, array and map; a half float; a tag.
        let bytes: [UInt8] = [0xbf, 0x61, 0x61, 0x9f, 0x01, 0xf9, 0x3c, 0x00, 0xff, 0x61, 0x62, 0x7f, 0x62, 0x68, 0x69, 0xff,
                              0x61, 0x63, 0xc1, 0x18, 0x64, 0xff]
        let value = try CBOR.decode(bytes)
        XCTAssertEqual(value["a"], [1, 1.0])
        XCTAssertEqual(value["b"], "hi")
        XCTAssertEqual(value["c"], 100)
    }

    func testCBORRefusesGarbage() {
        XCTAssertThrowsError(try CBOR.decode([0x9f, 0x01]))
        XCTAssertThrowsError(try CBOR.decode([0x62, 0xff, 0xfe]))
        XCTAssertThrowsError(try CBOR.decode([0x01, 0x02]))
        XCTAssertThrowsError(try CBOR.decode([0x5b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff]))
    }

    func testFramesSplitAnywhere() throws {
        let messages: [CBOR] = [["t": "a"], ["t": "b", "list": [1, 2, 3]], ["t": "c"]]
        let bytes = messages.flatMap(Frame.encode)
        for split in 0...bytes.count {
            var decoder = FrameDecoder()
            let got = try decoder.push(Array(bytes[..<split])) + decoder.push(Array(bytes[split...]))
            XCTAssertEqual(got, messages)
        }
        var decoder = FrameDecoder()
        var got: [CBOR] = []
        for byte in bytes { got += try decoder.push([byte]) }
        XCTAssertEqual(got, messages)
    }

    func testFramesRefuseWhatIsntCrewd() {
        var decoder = FrameDecoder()
        XCTAssertThrowsError(try decoder.push([0x7f, 0xff, 0xff, 0xff]))
        var other = FrameDecoder()
        XCTAssertThrowsError(try other.push(Frame.encode([1, 2])))
    }

    func testRowsDecode() {
        let fg: Int64 = 0x01 << 24 | 2, bg: Int64 = 0x04 << 24
        let rgb: Int64 = 0x12_34_56
        let row: CBOR = [
            [1, .int(fg), .int(bg), 1, "ab c"],
            [0, .int(0x02 << 24), .int(rgb), 2, "世界"],
            [8, .int(0x02 << 24), .int(bg), 1, "e\u{301}", true],
        ]
        let line = Rows.decode(row, columns: 12)
        XCTAssertEqual(line.count, 12)
        XCTAssertEqual(line[0].text, "a")
        XCTAssertTrue(line[0].attributes.bold)
        XCTAssertEqual(line[0].foreground, .indexed(2))
        XCTAssertEqual(line[0].background, .defaultBackground)
        XCTAssertEqual(line[2].text, "")
        XCTAssertEqual(line[4].text, "世")
        XCTAssertEqual(line[4].width, 2)
        XCTAssertTrue(line[5].isContinuation)
        XCTAssertEqual(line[4].background, .rgb(0x12, 0x34, 0x56))
        XCTAssertEqual(line[6].text, "界")
        XCTAssertEqual(line[8].text, "e\u{301}")
        XCTAssertTrue(line[8].attributes.italic)
        XCTAssertEqual(line[9], .blank)
        XCTAssertEqual(Rows.text(line), "ab c世界e\u{301}")
    }

    func testXtermPalette() {
        XCTAssertTrue(TermColor.xterm(16) == (0, 0, 0))
        XCTAssertTrue(TermColor.xterm(231) == (255, 255, 255))
        XCTAssertTrue(TermColor.xterm(196) == (255, 0, 0))
        XCTAssertTrue(TermColor.xterm(232) == (8, 8, 8))
    }

    func testScreenFollowsSnapshotAndUpdates() {
        let screen = Screen()
        XCTAssertTrue(screen.apply(update: ["t": "update", "sb": 5]), "nothing to be out of step with before a snapshot")
        screen.apply(snapshot: [
            "t": "snapshot", "size": [3, 10], "sb": [[[0, .int(0x02 << 24), .int(0x04 << 24), 1, "old"]]],
            "rows": [[[0, .int(0x02 << 24), .int(0x04 << 24), 1, "one"]], [], []], "cur": [1, 2, true], "alt": false, "mouse": 0,
        ])
        XCTAssertEqual(screen.text, "old\none\n\n")
        XCTAssertEqual(screen.cursorRow, 1)
        XCTAssertEqual(screen.line(1).count, 10)

        let ok = screen.apply(update: [
            "t": "update", "sb": 2, "cur": [2, 0, false], "alt": true, "mouse": 1,
            "lines": [[[0, .int(0x02 << 24), .int(0x04 << 24), 1, "one"]]],
            "rows": [[0, [[0, .int(0x02 << 24), .int(0x04 << 24), 1, "two"]]], [2, [[0, .int(0x02 << 24), .int(0x04 << 24), 1, "$"]]]],
        ])
        XCTAssertTrue(ok)
        XCTAssertEqual(screen.text, "old\none\ntwo\n\n$")
        XCTAssertTrue(screen.alternateScreen)
        XCTAssertFalse(screen.cursorVisible)

        XCTAssertTrue(screen.apply(update: ["t": "update", "sb": 1, "lines": [-1], "cur": [0, 0, true]]))
        XCTAssertEqual(screen.scrollback.count, 1)
        XCTAssertTrue(screen.apply(update: ["t": "update", "sb": 0, "lines": [0], "cur": [0, 0, true], "size": [2, 20],
                                            "rows": [[0, []], [1, []]]]))
        XCTAssertEqual(screen.rows, 2)
        XCTAssertEqual(screen.line(0).count, 20)
        XCTAssertFalse(screen.apply(update: ["t": "update", "sb": 3, "cur": [0, 0, true]]), "out of step")
    }

    func testObservedPrompt() {
        let agent = Agent(["id": "x", "started": true, "running": true, "activity": "blocked",
                           "observation": ["source": "hook", "request": ["id": "req", "question": "Continue?",
                                "choices": [["choice": "2", "label": "Yes"]]]]])
        XCTAssertTrue(agent.needsYou)
        XCTAssertEqual(agent.message, "Continue?")
        XCTAssertEqual(agent.observation["request"]["choices"][0]["choice"].string, "2")
        XCTAssertEqual(Agent(["id": "old"]).observation, .null)
    }

    func testAgentStatus() {
        func agent(_ fields: [String: CBOR]) -> Agent {
            var meta: [String: CBOR] = ["id": "x", "agent": "claude", "started": true, "running": true]
            meta.merge(fields) { $1 }
            return Agent(.map(meta))
        }
        XCTAssertEqual(agent([:]).status, .running)
        XCTAssertEqual(agent(["busy": true]).status, .busy)
        XCTAssertEqual(agent(["attention": true]).status, .attention)
        XCTAssertEqual(agent(["started": false, "running": false]).status, .notStarted)
        XCTAssertEqual(agent(["running": false]).status, .stopped)
        XCTAssertEqual(agent(["running": false, "exit": 1]).status, .failed)
        XCTAssertEqual(agent(["running": false, "problem": 3, "detail": "claude"]).error, "claude isn't installed, or isn't on the PATH.")
        XCTAssertEqual(agent([:]).agentName, "Claude Code")
    }

    func testAgentActivity() {
        func agent(_ fields: [String: CBOR]) -> Agent {
            var meta: [String: CBOR] = ["id": "x", "agent": "claude", "started": true, "running": true]
            meta.merge(fields) { $1 }
            return Agent(.map(meta))
        }
        // An older crewd says nothing of activity: busy and attention decide.
        XCTAssertEqual(agent([:]).activity, "")
        XCTAssertEqual(agent([:]).phase, .idle)
        XCTAssertEqual(agent(["busy": true]).phase, .working)
        XCTAssertEqual(agent(["attention": true]).phase, .unread)
        // crewd 0.4 says what the agent says.
        let blocked = agent(["activity": "blocked", "kind": "permission", "msg": "Allow\n  Bash(rm -rf build)?", "busy": true])
        XCTAssertEqual(blocked.phase, .blocked)
        XCTAssertTrue(blocked.needsYou)
        XCTAssertEqual(blocked.kind, "permission")
        XCTAssertEqual(blocked.message, "Allow Bash(rm -rf build)?")
        XCTAssertEqual(blocked.status, .attention)
        XCTAssertEqual(agent(["activity": "working"]).phase, .working)
        XCTAssertEqual(agent(["activity": "idle", "busy": true]).phase, .idle, "what it says beats guessing")
        XCTAssertEqual(agent(["activity": "done", "failed": true]).phase, .failed)
        XCTAssertEqual(agent(["activity": "done", "attention": true]).phase, .unread)
        XCTAssertEqual(agent(["started": false, "running": false]).phase, .notStarted)
        XCTAssertEqual(agent(["running": false]).phase, .stopped)
        XCTAssertEqual(agent(["msg": .text(String(repeating: "a", count: 300))]).message.count, 200)
    }

    func testCrewdMissingIsRecognized() {
        XCTAssertTrue(crewdIsMissing("sh: 1: exec: crewd: not found"))
        XCTAssertTrue(crewdIsMissing("zsh:1: command not found: crewd"))
        XCTAssertFalse(crewdIsMissing("Permission denied (publickey)."))
    }
}
