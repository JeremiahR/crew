import CrewKit
import SwiftUI

/// One agent: its terminal, and a way to answer it.
struct AgentView: View {
    let ref: AgentRef
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @AppStorage("keyboardMode") private var keyboardMode = false
    @State private var renaming = false
    @State private var closing = false
    @State private var newName = ""

    var body: some View {
        if let host = model.host(ref.computer) {
            content(host)
        } else {
            ContentUnavailableView("This computer was removed", systemImage: "server.rack")
        }
    }

    @ViewBuilder
    private func content(_ host: HostModel) -> some View {
        let agent = host.agent(ref.agent)
        VStack(spacing: 0) {
            if let problem = host.problem {
                Banner(text: problem, action: "Try again") { host.connect() }
            } else if let agent, !agent.error.isEmpty {
                Banner(text: agent.error, action: "Restart") { host.restart(agent.id) }
            }
            TerminalView(host: host, id: ref.agent)
            Divider()
            if keyboardMode {
                KeyboardModeBar(host: host, id: ref.agent)
            } else {
                InputBar(host: host, id: ref.agent)
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack(spacing: 0) {
                    Text(agent?.name ?? "").font(.headline).lineLimit(1)
                    Text(subtitle(host, agent)).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Toggle(isOn: $keyboardMode) { Label("Keyboard mode", systemImage: "keyboard") }
                    Divider()
                    Button("Rename", systemImage: "pencil") {
                        newName = agent?.name ?? ""
                        renaming = true
                    }
                    Button("Restart", systemImage: "arrow.clockwise") { host.restart(ref.agent) }
                    Button("Close", systemImage: "xmark", role: .destructive) { closing = true }
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
            }
        }
        .onAppear { host.view(ref.agent) }
        .onDisappear { host.unview(ref.agent) }
        .onChange(of: agent == nil) { _, gone in
            // Closed, here or elsewhere.
            if gone && host.state == .connected { dismiss() }
        }
        .alert("Rename", isPresented: $renaming) {
            TextField("Name", text: $newName)
            Button("Rename") { host.rename(ref.agent, to: newName) }
            Button("Cancel", role: .cancel) {}
        }
        .confirmationDialog("Close \(agent?.name ?? "")?", isPresented: $closing, titleVisibility: .visible) {
            Button("Close", role: .destructive) { host.close(ref.agent) }
        } message: {
            Text("This stops the agent and forgets it.")
        }
    }

    private func subtitle(_ host: HostModel, _ agent: Agent?) -> String {
        guard let agent else { return host.name }
        let detail = agent.title.isEmpty ? host.displayPath(agent.directory) : agent.title
        return "\(host.name) · \(detail)"
    }
}

private struct Banner: View {
    var text: String
    var action: String
    var perform: () -> Void

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(text).font(.callout)
            Spacer()
            Button(action, action: perform).font(.callout.weight(.semibold))
        }
        .padding(.horizontal)
        .padding(.vertical, 10)
        .background(.orange.opacity(0.15))
    }
}
