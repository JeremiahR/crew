import XCTest
@testable import CrewKit

/// The Supervisor's stream as a device holds it: the same rules as the
/// primary's crewd (crewd/stream.cpp) and the window (src/feed.cpp).
final class SupervisorStreamTests: XCTestCase {
    func testKeysRanksAndOnce() {
        var stream = SupervisorStream()
        XCTAssertTrue(stream.apply(["key": "d/1", "kind": "decision", "state": "open", "rank": 0, "at": 100]))
        // Decided elsewhere: it's ended, and keeps when it was asked.
        XCTAssertTrue(stream.apply(["key": "d/1", "kind": "decision", "state": "answered", "rank": 2, "at": 500]))
        XCTAssertEqual(stream.entries[0]["state"], "answered")
        XCTAssertEqual(stream.entries[0]["at"], 100)
        // A device that hasn't heard can't reopen it, or guess another end.
        XCTAssertFalse(stream.apply(["key": "d/1", "kind": "decision", "state": "open", "rank": 0]))
        XCTAssertFalse(stream.apply(["key": "d/1", "kind": "decision", "state": "closed", "rank": 1]))
        // The same news from two devices is one entry.
        XCTAssertTrue(stream.apply(["key": "e/a/1", "once": "c/s/finished", "at": 1000]))
        XCTAssertFalse(stream.apply(["key": "e/b/1", "once": "c/s/finished", "at": 20_000]))
        XCTAssertTrue(stream.apply(["key": "e/b/2", "once": "c/s/finished", "at": 200_000]))
        XCTAssertFalse(stream.apply(["kind": "you", "text": "no key"]))
        XCTAssertEqual(stream.entries.count, 3)
    }

    func testPostsWaitForThePrimary() {
        var stream = SupervisorStream()
        let posted = stream.post(["kind": "you", "text": "hello"], device: "phone")
        XCTAssertNotNil(posted)
        XCTAssertEqual(stream.outbox.count, 1)
        // The primary's stream doesn't have it yet: it stays on show, and
        // waiting.
        stream.arrived([["key": "other", "kind": "crew", "text": "hi", "at": 1]], reset: true)
        XCTAssertEqual(stream.entries.map(\.["text"]), ["hi", "hello"])
        XCTAssertEqual(stream.outbox.count, 1)
        // Back from the primary: no longer waiting.
        stream.arrived([posted!], reset: false)
        XCTAssertTrue(stream.outbox.isEmpty)
        XCTAssertEqual(stream.entries.count, 2)
        // Left out by the primary as nothing new: no longer waiting either.
        let again = stream.post(["kind": "you", "text": "again"], device: "phone")!
        stream.arrived([], reset: false, seen: [again["key"].string!])
        XCTAssertTrue(stream.outbox.isEmpty)
    }

    func testKeptForTheSamePrimary() {
        var stream = SupervisorStream()
        _ = stream.post(["kind": "you", "text": "offline"], device: "phone")
        let data = stream.encoded(primary: "hetzner")
        XCTAssertEqual(SupervisorStream.decoded(data, primary: "hetzner"), stream)
        XCTAssertNil(SupervisorStream.decoded(data, primary: "laptop"))
    }

}
