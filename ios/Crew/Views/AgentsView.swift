import CrewKit
import SwiftUI

/// Home: every agent on every computer, the ones waiting for you first.
struct AgentsView: View {
    @Environment(AppModel.self) private var model
    @Environment(SyncModel.self) private var sync
    @State private var showingComputers = false
    @State private var showingNewAgent = false
    @State private var renaming: AppModel.Entry?
    @State private var closing: AppModel.Entry?
    @State private var newName = ""

    var body: some View {
        Group {
            if model.computers.isEmpty {
                welcome
            } else {
                list
            }
        }
        .navigationTitle("Crew")
        .toolbar {
            ToolbarItem(placement: .topBarLeading) {
                Button { showingComputers = true } label: { Image(systemName: "server.rack") }
                    .accessibilityLabel("Computers")
            }
            ToolbarItem(placement: .topBarTrailing) {
                VoiceButton()
            }
            ToolbarItem(placement: .topBarTrailing) {
                Button { showingNewAgent = true } label: { Image(systemName: "plus") }
                    .disabled(model.connectedHosts.isEmpty)
                    .accessibilityLabel("New agent")
            }
        }
        .sheet(isPresented: $showingComputers) { ComputersView() }
        .sheet(isPresented: $showingNewAgent) { NewAgentView() }
        .alert("Rename", isPresented: Binding(get: { renaming != nil }, set: { if !$0 { renaming = nil } })) {
            TextField("Name", text: $newName)
            Button("Rename") {
                if let entry = renaming { entry.host.rename(entry.agent.id, to: newName) }
            }
            Button("Cancel", role: .cancel) {}
        }
        .confirmationDialog(
            closing.map { "Close \($0.agent.name)?" } ?? "",
            isPresented: Binding(get: { closing != nil }, set: { if !$0 { closing = nil } }),
            titleVisibility: .visible
        ) {
            Button("Close", role: .destructive) {
                if let entry = closing { entry.host.close(entry.agent.id) }
            }
        } message: {
            Text("This stops the agent and forgets it.")
        }
    }

    private var welcome: some View {
        ContentUnavailableView {
            Label("No computers yet", systemImage: "server.rack")
        } description: {
            Text("Add a computer that runs Crew's agents, and watch and answer them from here.")
        } actions: {
            Button("Add a computer") { showingComputers = true }
                .buttonStyle(.borderedProminent)
        }
    }

    private var list: some View {
        List {
            let waiting = model.waiting
            if !waiting.isEmpty {
                Section("Waiting for you") {
                    ForEach(waiting) { entry in
                        row(entry, showComputer: true)
                    }
                }
            }
            ForEach(model.orderedHosts, id: \.computer.id) { host in
                Section {
                    if let problem = host.problem {
                        VStack(alignment: .leading, spacing: 8) {
                            Text(problem).font(.callout).foregroundStyle(.secondary)
                            Button("Try again") { host.connect() }
                                .buttonStyle(.bordered)
                        }
                        .padding(.vertical, 4)
                    } else if host.state == .connected && host.agents.isEmpty {
                        Text("No agents on \(host.name).").foregroundStyle(.secondary)
                    }
                    ForEach(host.agents) { agent in
                        row(AppModel.Entry(host: host, agent: agent), showComputer: false)
                    }
                } header: {
                    HStack(spacing: 6) {
                        Text(host.name)
                        if host.state == .connecting { ProgressView().controlSize(.mini) }
                    }
                }
            }
        }
        .refreshable {
            model.connectAll()
            await sync.syncNow()
        }
    }

    private func row(_ entry: AppModel.Entry, showComputer: Bool) -> some View {
        NavigationLink(value: entry.id) {
            AgentRow(entry: entry, showComputer: showComputer)
        }
        .swipeActions(edge: .trailing) {
            Button("Close", role: .destructive) { closing = entry }
            Button("Restart") { entry.host.restart(entry.agent.id) }
                .tint(.orange)
        }
        .contextMenu {
            Button("Rename", systemImage: "pencil") {
                newName = entry.agent.name
                renaming = entry
            }
            Button("Restart", systemImage: "arrow.clockwise") { entry.host.restart(entry.agent.id) }
            Button("Close", systemImage: "xmark", role: .destructive) { closing = entry }
        }
    }
}

struct AgentRow: View {
    var entry: AppModel.Entry
    var showComputer: Bool

    var body: some View {
        let agent = entry.agent
        HStack(spacing: 12) {
            StatusDot(status: agent.status)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(agent.name).font(.body.weight(.medium)).lineLimit(1)
                    if agent.skipPermissions {
                        Image(systemName: "exclamationmark.shield")
                            .font(.caption).foregroundStyle(.orange)
                            .accessibilityLabel("Runs without permission prompts")
                    }
                }
                Text(subtitle).font(.subheadline).foregroundStyle(.secondary)
                    .lineLimit(showComputer && agent.needsYou ? 3 : 1)
            }
            Spacer(minLength: 0)
            Text(agent.agentName).font(.caption).foregroundStyle(.tertiary)
        }
    }

    private var subtitle: String {
        let agent = entry.agent
        if !agent.error.isEmpty { return agent.error }
        if agent.needsYou && !agent.message.isEmpty {
            return showComputer ? "\(entry.host.name) · \(agent.message)" : agent.message
        }
        let detail = agent.title.isEmpty ? entry.host.displayPath(agent.directory) : agent.title
        return showComputer ? "\(entry.host.name) · \(detail)" : detail
    }
}
