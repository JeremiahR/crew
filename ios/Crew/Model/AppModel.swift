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
    private(set) var hosts: [String: HostModel] = [:]
    /// The phone's ssh key; nil, with `keyError`, if the keychain refused.
    private(set) var key: PhoneKey?
    private(set) var keyError: String?
    var path: [AgentRef] = [] {
        didSet {
            if path.last != oldValue.last {
                onFocusChanged?()
            }
        }
    }
    /// Some computer's state or agents changed (for the voice supervisor).
    @ObservationIgnored var onAgentsChanged: (() -> Void)?
    /// An agent's rendered terminal output changed (qualified id).
    @ObservationIgnored var onScreenChanged: ((String) -> Void)?
    /// The focused agent on screen changed.
    @ObservationIgnored var onFocusChanged: (() -> Void)?
    /// Relayed `crewd --config` request from any connected host.
    @ObservationIgnored var onConfigRequest: ((JSON) -> JSON)?
    /// The Supervisor's stream, from a computer's crewd, by computer id.
    @ObservationIgnored var onStream: ((String, [JSON], Bool, [String]) -> Void)?
    /// Computers currently subscribing to fleet-wide agent events (`crewd --events`).
    @ObservationIgnored private var fleetWatchers: Set<String> = []
    @ObservationIgnored private var fleetTracked: [String: JSON] = [:]
    /// Sync model that mirrors local directory edits to the hub when signed in.
    @ObservationIgnored weak var sync: SyncModel?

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
        host.onChange = { [weak self] in
            self?.onAgentsChanged?()
            self?.publishFleetDiff()
        }
        host.onScreenChange = { [weak self] id in self?.onScreenChanged?(id) }
        host.onConfigRequest = { [weak self] req in
            self?.onConfigRequest?(req) ?? ["ok": false, "error": "config isn't available"]
        }
        host.onFleetRequest = { [weak self] in
            self?.fleetSnapshotResponse() ?? ["scope": "fleet", "agents": []]
        }
        host.onFleetWatch = { [weak self] active in
            self?.setHostFleetWatch(computer.id, active: active)
        }
        host.onStream = { [weak self] entries, reset, seen in
            self?.onStream?(computer.id, entries, reset, seen)
        }
        hosts[computer.id] = host
    }

    /// The hosts, in the order of the computers.
    var orderedHosts: [HostModel] { computers.compactMap { hosts[$0.id] } }

    func host(_ id: String) -> HostModel? { hosts[id] }

    // MARK: Computers

    func add(name: String, address: String) -> Computer {
        let computer = Computer(name: name.isEmpty ? address : name, address: address)
        computers.append(computer)
        ComputerStore.save(computers)
        makeHost(computer)
        hosts[computer.id]?.connect()
        let entry = DirectoryComputer(id: computer.id, name: computer.name, address: computer.address)
        sync?.enqueueMutation { list in
            guard !list.contains(where: { $0.id == entry.id }) else { return list }
            return list + [entry]
        }
        return computer
    }

    func remove(_ id: String) {
        hosts[id]?.disconnect()
        hosts[id] = nil
        fleetWatchers.remove(id)
        if fleetWatchers.isEmpty { fleetTracked.removeAll() }
        computers.removeAll { $0.id == id }
        onAgentsChanged?()
        publishFleetDiff()
        path.removeAll { $0.computer == id }
        ComputerStore.save(computers)
        sync?.enqueueMutation { list in
            list.filter { $0.id != id }
        }
    }

    func rename(_ id: String, to name: String) {
        guard let index = computers.firstIndex(where: { $0.id == id }),
              !name.isEmpty,
              computers[index].name != name else { return }
        computers[index].name = name
        ComputerStore.save(computers)
        hosts[id]?.update(computers[index])
        publishFleetDiff()
        sync?.enqueueMutation { list in
            list.map { item in
                guard item.id == id else { return item }
                var updated = item
                updated.name = name
                return updated
            }
        }
    }

    func move(from source: IndexSet, to destination: Int) {
        let moving = source.sorted()
        let moved = moving.map { computers[$0] }
        for index in moving.reversed() { computers.remove(at: index) }
        let target = destination - moving.filter { $0 < destination }.count
        computers.insert(contentsOf: moved, at: max(0, min(target, computers.count)))
        ComputerStore.save(computers)
        let orderedIDs = computers.map(\.id)
        sync?.enqueueMutation { list in
            let byID = Dictionary(uniqueKeysWithValues: list.map { ($0.id, $0) })
            var result: [DirectoryComputer] = []
            var seen: Set<String> = []
            for id in orderedIDs {
                if let item = byID[id], seen.insert(id).inserted {
                    result.append(item)
                }
            }
            for item in list where !seen.contains(item.id) {
                result.append(item)
            }
            return result
        }
    }

    /// Reconciles the local computers with the synced hub directory,
    /// preserving local host key pins and keeping unchanged connections alive.
    func reconcile(_ remote: [DirectoryComputer]) {
        let existingByID = Dictionary(uniqueKeysWithValues: computers.map { ($0.id, $0) })
        var hostKeyByAddress: [String: String] = [:]
        for existing in computers {
            if let hostKey = existing.hostKey, hostKeyByAddress[existing.address] == nil {
                hostKeyByAddress[existing.address] = hostKey
            }
        }

        var next: [Computer] = []
        var seenIDs: Set<String> = []
        for entry in remote where seenIDs.insert(entry.id).inserted {
            let pinnedHostKey = existingByID[entry.id]?.hostKey ?? hostKeyByAddress[entry.address]
            next.append(Computer(id: entry.id, name: entry.name, address: entry.address, hostKey: pinnedHostKey))
        }

        let removedIDs = Set(hosts.keys).subtracting(seenIDs)
        for id in removedIDs {
            hosts[id]?.disconnect()
            hosts[id] = nil
        }
        if !removedIDs.isEmpty {
            path.removeAll { removedIDs.contains($0.computer) }
        }

        let changed = next != computers || !removedIDs.isEmpty
        computers = next
        if changed {
            ComputerStore.save(computers)
        }

        var hostsChanged = !removedIDs.isEmpty
        for computer in computers {
            if let existing = hosts[computer.id] {
                if existing.computer.address != computer.address || existing.computer.hostKey != computer.hostKey {
                    existing.disconnect()
                    hosts[computer.id] = nil
                    makeHost(computer)
                    hosts[computer.id]?.connect()
                    hostsChanged = true
                } else if existing.computer != computer {
                    existing.update(computer)
                    hostsChanged = true
                }
            } else {
                makeHost(computer)
                hosts[computer.id]?.connect()
                hostsChanged = true
            }
        }

        if hostsChanged {
            onAgentsChanged?()
            publishFleetDiff()
        }
    }

    private func pin(_ id: String, _ hostKey: String) {
        guard let index = computers.firstIndex(where: { $0.id == id }), computers[index].hostKey == nil else { return }
        computers[index].hostKey = hostKey
        ComputerStore.save(computers)
        hosts[id]?.update(computers[index])
        publishFleetDiff()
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

    // MARK: Fleet Events (`crewd --agents` / `crewd --events`)

    private func fleetAgentInfo(host: HostModel, agent: Agent) -> JSON {
        let reachable = host.state == .connected
        let state = VoiceAgent.state(of: agent, reachable: reachable).rawValue
        let phase = reachable ? agent.phase.rawValue : "offline"
        var question = agent.message
        if question.isEmpty && state == "needs you" {
            question = agent.kind == "permission" ? "permission to go on"
                : agent.kind == "auth" ? "signing in" : "an answer"
        }
        let focused = path.last == AgentRef(computer: host.computer.id, agent: agent.id)
        var obj: [String: JSON] = [
            "id": .string(agent.id),
            "host": .string(host.computer.id),
            "computer": .string(host.name),
            "name": .string(agent.name),
            "agent": .string(agent.agent),
            "folder": .string(host.displayPath(agent.directory)),
            "state": .string(state),
            "phase": .string(phase),
            "activity": .string(agent.activity),
            "running": .bool(agent.running),
            "busy": .bool(agent.busy),
            "attention": .bool(agent.attention),
            "failed": .bool(agent.failed),
            "reachable": .bool(reachable),
            "focused": .bool(focused),
        ]
        if !agent.kind.isEmpty { obj["kind"] = .string(agent.kind) }
        if !question.isEmpty { obj["question"] = .string(question) }
        if !agent.title.isEmpty { obj["title"] = .string(agent.title) }
        let req = agent.observation["request"]
        if case .object = req { obj["request"] = req }
        return .object(obj)
    }

    private func fleetAgentsJson() -> [JSON] {
        orderedHosts.flatMap { host in
            host.agents.map { fleetAgentInfo(host: host, agent: $0) }
        }
    }

    private func fleetSnapshotResponse() -> JSON {
        .object([
            "scope": .string("fleet"),
            "agents": .array(fleetAgentsJson()),
        ])
    }

    private func setHostFleetWatch(_ hostId: String, active: Bool) {
        if active {
            if fleetWatchers.isEmpty {
                fleetTracked.removeAll()
                for host in orderedHosts {
                    for agent in host.agents {
                        fleetTracked["\(host.computer.id)/\(agent.id)"] = fleetAgentInfo(host: host, agent: agent)
                    }
                }
            }
            fleetWatchers.insert(hostId)
            hosts[hostId]?.sendFleetSnapshot(fleetAgentsJson())
        } else {
            fleetWatchers.remove(hostId)
            if fleetWatchers.isEmpty { fleetTracked.removeAll() }
        }
    }

    private static func fleetAgentChanged(_ prev: JSON, _ next: JSON) -> Bool {
        if prev["state"].string != next["state"].string
            || prev["phase"].string != next["phase"].string
            || prev["question"].string != next["question"].string
            || prev["kind"].string != next["kind"].string
            || prev["name"].string != next["name"].string
            || prev["running"].bool != next["running"].bool
            || prev["failed"].bool != next["failed"].bool
            || prev["reachable"].bool != next["reachable"].bool {
            return true
        }
        return prev["request"]["id"].string != next["request"]["id"].string
    }

    private func publishFleetDiff() {
        guard !fleetWatchers.isEmpty else { return }
        var next: [String: JSON] = [:]
        var events: [(event: String, agent: JSON, prevState: String?, prevPhase: String?)] = []
        for host in orderedHosts {
            for agent in host.agents {
                let key = "\(host.computer.id)/\(agent.id)"
                let info = fleetAgentInfo(host: host, agent: agent)
                if let prev = fleetTracked[key] {
                    if Self.fleetAgentChanged(prev, info) {
                        events.append(("state", info, prev["state"].string, prev["phase"].string))
                    }
                } else {
                    events.append(("added", info, nil, nil))
                }
                next[key] = info
            }
        }
        for (key, prev) in fleetTracked where next[key] == nil {
            events.append(("removed", prev, nil, nil))
        }
        fleetTracked = next
        guard !events.isEmpty else { return }
        for watcherId in fleetWatchers {
            guard let watcher = hosts[watcherId], watcher.state == .connected else { continue }
            for e in events {
                watcher.sendFleetEvent(event: e.event, agent: e.agent, prevState: e.prevState, prevPhase: e.prevPhase)
            }
        }
    }
}
