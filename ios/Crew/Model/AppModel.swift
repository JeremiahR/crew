import CrewKit
import CrewSSH
import Foundation
import Observation

/// Everything the app shows: the computers, a connection to each, and
/// where the user is.
@MainActor
@Observable
final class AppModel {
    private(set) var computers: [Computer] = []
    private(set) var hosts: [UUID: HostModel] = [:]
    /// The phone's ssh key; nil, with `keyError`, if the keychain refused.
    private(set) var key: PhoneKey?
    private(set) var keyError: String?
    var path: [AgentRef] = []
    /// Some computer's state or agents changed (for the voice supervisor).
    @ObservationIgnored var onAgentsChanged: (() -> Void)?

    init() {
        do {
            key = try PhoneKey.load()
        } catch {
            keyError = String(describing: error)
        }
        computers = ComputerStore.load()
        for computer in computers { makeHost(computer) }
    }

    private func makeHost(_ computer: Computer) {
        guard let key else { return }
        let host = HostModel(computer: computer, key: key)
        host.onHostKey = { [weak self] hostKey in self?.pin(computer.id, hostKey) }
        host.onChange = { [weak self] in self?.onAgentsChanged?() }
        hosts[computer.id] = host
    }

    /// The hosts, in the order of the computers.
    var orderedHosts: [HostModel] { computers.compactMap { hosts[$0.id] } }

    func host(_ id: UUID) -> HostModel? { hosts[id] }

    // MARK: Computers

    func add(name: String, address: String) -> Computer {
        let computer = Computer(name: name.isEmpty ? address : name, address: address)
        computers.append(computer)
        ComputerStore.save(computers)
        makeHost(computer)
        hosts[computer.id]?.connect()
        return computer
    }

    func remove(_ id: UUID) {
        hosts[id]?.disconnect()
        hosts[id] = nil
        computers.removeAll { $0.id == id }
        onAgentsChanged?()
        path.removeAll { $0.computer == id }
        ComputerStore.save(computers)
    }

    func rename(_ id: UUID, to name: String) {
        guard let index = computers.firstIndex(where: { $0.id == id }), !name.isEmpty else { return }
        computers[index].name = name
        ComputerStore.save(computers)
        hosts[id]?.update(computers[index])
    }

    func move(from source: IndexSet, to destination: Int) {
        let moving = source.sorted()
        let moved = moving.map { computers[$0] }
        for index in moving.reversed() { computers.remove(at: index) }
        let target = destination - moving.filter { $0 < destination }.count
        computers.insert(contentsOf: moved, at: max(0, min(target, computers.count)))
        ComputerStore.save(computers)
    }

    private func pin(_ id: UUID, _ hostKey: String) {
        guard let index = computers.firstIndex(where: { $0.id == id }), computers[index].hostKey == nil else { return }
        computers[index].hostKey = hostKey
        ComputerStore.save(computers)
        hosts[id]?.update(computers[index])
    }

    // MARK: Connecting

    /// When the app comes to the screen: iOS will have closed every
    /// connection while it was away.
    func connectAll() {
        for host in hosts.values { host.connect() }
    }

    func disconnectAll() {
        for host in hosts.values { host.disconnect() }
    }

    // MARK: Agents

    struct Entry: Identifiable {
        let host: HostModel
        let agent: Agent
        let id: AgentRef

        @MainActor init(host: HostModel, agent: Agent) {
            self.host = host
            self.agent = agent
            id = AgentRef(computer: host.computer.id, agent: agent.id)
        }
    }

    /// Agents that want you, on every computer.
    var waiting: [Entry] {
        orderedHosts.flatMap { host in
            host.agents.filter { $0.attention || $0.needsYou }.map { Entry(host: host, agent: $0) }
        }
    }

    var connectedHosts: [HostModel] { orderedHosts.filter { $0.state == .connected } }
}
