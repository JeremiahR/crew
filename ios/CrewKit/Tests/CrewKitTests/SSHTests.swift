@testable import CrewKit
@testable import CrewSSH
import Crypto
import Foundation
import NIOSSH
import XCTest

/// Over ssh, to a real sshd with crewd installed in ~/.local/bin, as the
/// window installs it. bin/test-ios sets one up and passes
/// $CREW_SSH_TEST (user@host:port) and $CREW_SSH_AUTHORIZED_KEYS (the file
/// to put this test's key in).
final class SSHTests: XCTestCase {
    private var endpoint: SSHEndpoint!
    private var authorizedKeys: String!
    private let queue = DispatchQueue(label: "crewkit-ssh-test")

    override func setUpWithError() throws {
        let environment = ProcessInfo.processInfo.environment
        guard let target = environment["CREW_SSH_TEST"], let endpoint = SSHEndpoint(parsing: target),
              let file = environment["CREW_SSH_AUTHORIZED_KEYS"] else {
            throw XCTSkip("Set CREW_SSH_TEST and CREW_SSH_AUTHORIZED_KEYS to test over ssh.")
        }
        self.endpoint = endpoint
        authorizedKeys = file
    }

    private func authorize(_ key: P256.Signing.PrivateKey) throws {
        let line = SSHKeys.authorizedKey(NIOSSHPrivateKey(p256Key: key).publicKey) + "\n"
        try line.write(toFile: authorizedKeys, atomically: true, encoding: .utf8)
    }

    private func on<T>(_ body: () -> T) -> T { queue.sync(execute: body) }

    private func wait(_ what: String, timeout: TimeInterval = 15, until condition: () -> Bool) {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if on(condition) { return }
            Thread.sleep(forTimeInterval: 0.02)
        }
        XCTFail("Timed out waiting for \(what)")
    }

    private func failure(of connection: Connection) -> String? {
        wait("it to fail") {
            if case .failed = connection.state { return true }
            return false
        }
        if case .failed(let reason) = on({ connection.state }) { return reason }
        return nil
    }

    func testParsesAddresses() {
        XCTAssertEqual(SSHEndpoint(parsing: "dev@box"), SSHEndpoint(host: "box", user: "dev"))
        XCTAssertEqual(SSHEndpoint(parsing: " dev@box:2222 "), SSHEndpoint(host: "box", port: 2222, user: "dev"))
        XCTAssertEqual(SSHEndpoint(parsing: "dev@[::1]:2222"), SSHEndpoint(host: "::1", port: 2222, user: "dev"))
        XCTAssertEqual(SSHEndpoint(parsing: "dev@fe80::1"), SSHEndpoint(host: "fe80::1", user: "dev"))
        XCTAssertNil(SSHEndpoint(parsing: "box"))
        XCTAssertNil(SSHEndpoint(parsing: "dev@box:0"))
        XCTAssertEqual(SSHEndpoint(host: "::1", port: 2222, user: "dev").description, "dev@[::1]:2222")
    }

    func testFingerprintsAsOpenSSHDoes() {
        // ssh-keygen -lf of this key says SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU
        // for an empty blob; check the shape on a real one instead.
        let key = NIOSSHPrivateKey(p256Key: P256.Signing.PrivateKey()).publicKey
        let fingerprint = SSHKeys.fingerprint(key)
        XCTAssertTrue(fingerprint.hasPrefix("SHA256:"))
        XCTAssertEqual(fingerprint.count, 7 + 43)
        XCTAssertTrue(SSHKeys.authorizedKey(key).hasPrefix("ecdsa-sha2-nistp256 AAAA"))
    }

    func testRunsCrewdOverSSH() throws {
        let key = P256.Signing.PrivateKey()
        try authorize(key)
        var learned: [String] = []
        let pin = HostKeyPin(nil) { learned.append($0) }
        let connection = Connection(queue: queue) { [endpoint] in
            SSHTransport(endpoint: endpoint!, key: NIOSSHPrivateKey(p256Key: key), checkHostKey: pin.check)
        }
        on { connection.connect() }
        wait("the welcome") { connection.isConnected }
        XCTAssertEqual(on { connection.welcome?.home }, "/home/\(endpoint.user)")
        XCTAssertEqual(learned.count, 1)
        XCTAssertEqual(pin.pinned, learned.first)
        XCTAssertFalse(pin.check("ssh-ed25519 AAAAsomethingelse"))

        var made: Result<String, CreateProblem>?
        on { connection.create(agent: "claude", directory: "") { made = $0 } }
        wait("create's reply") { made != nil }
        guard case .success(let id)? = made else { return XCTFail("create failed") }
        // There's no Claude Code on that computer: crewd says so.
        on { connection.attach(id, rows: 20, columns: 60) }
        wait("the problem") { connection.agent(id)?.problem == .notInstalled }
        wait("a screen") { connection.screens[id]?.hasContent == true }

        // Again, now that the host key is pinned.
        on { connection.connect() }
        wait("the welcome again") { connection.isConnected }
        XCTAssertNotNil(on { connection.agent(id) })
        XCTAssertEqual(learned.count, 1, "the pinned key is checked, not learned again")
        on {
            connection.close(id)
            connection.shutdown()
        }
        Thread.sleep(forTimeInterval: 0.3)
        on { connection.disconnect() }
    }

    func testRefusesAChangedHostKey() throws {
        let key = P256.Signing.PrivateKey()
        try authorize(key)
        let connection = Connection(queue: queue) { [endpoint] in
            SSHTransport(endpoint: endpoint!, key: NIOSSHPrivateKey(p256Key: key)) { _ in false }
        }
        on { connection.connect() }
        let reason = failure(of: connection) ?? ""
        XCTAssertTrue(reason.contains("host key isn't the one it had"), reason)
    }

    func testSaysWhenItsKeyIsntAccepted() throws {
        try authorize(P256.Signing.PrivateKey())
        let stranger = P256.Signing.PrivateKey()
        let connection = Connection(queue: queue) { [endpoint] in
            SSHTransport(endpoint: endpoint!, key: NIOSSHPrivateKey(p256Key: stranger)) { _ in true }
        }
        on { connection.connect() }
        let reason = failure(of: connection) ?? ""
        XCTAssertTrue(reason.contains("didn't accept this phone's key"), reason)
    }

    func testSaysWhenCrewdIsntThere() throws {
        let key = P256.Signing.PrivateKey()
        try authorize(key)
        let connection = Connection(queue: queue) { [endpoint] in
            SSHTransport(endpoint: endpoint!, key: NIOSSHPrivateKey(p256Key: key),
                         command: #"sh -lc 'exec crewd-not-installed --stdio'"#) { _ in true }
        }
        on { connection.connect() }
        let reason = failure(of: connection) ?? ""
        XCTAssertTrue(crewdIsMissing(reason), reason)
    }

    func testSaysWhenTheComputerIsntThere() throws {
        let key = P256.Signing.PrivateKey()
        let connection = Connection(queue: queue) {
            SSHTransport(endpoint: SSHEndpoint(host: "127.0.0.1", port: 1, user: "nobody"),
                         key: NIOSSHPrivateKey(p256Key: key)) { _ in true }
        }
        on { connection.connect() }
        let reason = failure(of: connection) ?? ""
        XCTAssertTrue(reason.hasPrefix("Couldn't connect"), reason)
    }
}
