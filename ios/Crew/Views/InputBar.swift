import CrewKit
import SwiftUI

/// A key that answers an agent at a touch.
struct QuickKey: Identifiable {
    enum Action {
        case text(String)
        case key(Key, Modifiers)
        case control(Unicode.Scalar)
    }

    var label: String
    var accessibility: String
    var action: Action
    var id: String { label }

    /// What Claude Code, Codex and Antigravity ask for most.
    static let all: [QuickKey] = [
        QuickKey(label: "1", accessibility: "1", action: .text("1")),
        QuickKey(label: "2", accessibility: "2", action: .text("2")),
        QuickKey(label: "3", accessibility: "3", action: .text("3")),
        QuickKey(label: "y", accessibility: "y", action: .text("y")),
        QuickKey(label: "n", accessibility: "n", action: .text("n")),
        QuickKey(label: "⏎", accessibility: "Enter", action: .key(.enter, [])),
        QuickKey(label: "esc", accessibility: "Escape", action: .key(.escape, [])),
        QuickKey(label: "^C", accessibility: "Control C", action: .control("c")),
        QuickKey(label: "⇥", accessibility: "Tab", action: .key(.tab, [])),
        QuickKey(label: "⇧⇥", accessibility: "Shift Tab", action: .key(.tab, .shift)),
        QuickKey(label: "↑", accessibility: "Up", action: .key(.up, [])),
        QuickKey(label: "↓", accessibility: "Down", action: .key(.down, [])),
        QuickKey(label: "←", accessibility: "Left", action: .key(.left, [])),
        QuickKey(label: "→", accessibility: "Right", action: .key(.right, [])),
    ]

    @MainActor
    func send(to host: HostModel, _ id: String) {
        switch action {
        case .text(let text):
            for scalar in text.unicodeScalars { host.character(id, scalar) }
        case .key(let key, let modifiers):
            host.key(id, key, modifiers)
        case .control(let scalar):
            host.character(id, scalar, .control)
        }
    }
}

struct QuickKeys: View {
    let host: HostModel
    let id: String

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(QuickKey.all) { key in
                    Button {
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        key.send(to: host, id)
                    } label: {
                        Text(key.label)
                            .font(.system(.callout, design: .monospaced).weight(.medium))
                            .frame(minWidth: 30)
                    }
                    .buttonStyle(.bordered)
                    .accessibilityLabel(key.accessibility)
                }
            }
            .padding(.horizontal, 8)
        }
    }
}

/// Quick keys, and a box to write a message in: sent as a paste, then
/// Enter, the way a person types one.
struct InputBar: View {
    let host: HostModel
    let id: String
    @FocusState private var focused: Bool

    var body: some View {
        let draft = Binding(get: { host.drafts[id, default: ""] }, set: { host.drafts[id] = $0 })
        VStack(spacing: 8) {
            QuickKeys(host: host, id: id)
            HStack(alignment: .bottom, spacing: 8) {
                TextField("Message", text: draft, axis: .vertical)
                    .lineLimit(1...6)
                    .textInputAutocapitalization(.sentences)
                    .focused($focused)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 18))
                Button {
                    host.say(id, draft.wrappedValue)
                    draft.wrappedValue = ""
                } label: {
                    Image(systemName: "arrow.up.circle.fill").font(.system(size: 32))
                }
                .disabled(host.state != .connected)
                .accessibilityLabel(draft.wrappedValue.isEmpty ? "Enter" : "Send")
            }
            .padding(.horizontal, 8)
        }
        .padding(.vertical, 8)
        .background(.bar)
    }
}

/// Keyboard mode: every key goes straight to the terminal.
struct KeyboardModeBar: View {
    let host: HostModel
    let id: String
    @State private var active = true

    var body: some View {
        VStack(spacing: 8) {
            QuickKeys(host: host, id: id)
            HStack {
                Text(active ? "Typing goes to the terminal." : "Keyboard hidden.")
                    .font(.footnote).foregroundStyle(.secondary)
                Spacer()
                Button(active ? "Hide keyboard" : "Show keyboard") { active.toggle() }
                    .font(.footnote)
            }
            .padding(.horizontal, 12)
            KeyCapture(active: $active) { event in
                switch event {
                case .text(let text):
                    for scalar in text.unicodeScalars {
                        if scalar == "\n" || scalar == "\r" {
                            host.key(id, .enter)
                        } else {
                            host.character(id, scalar)
                        }
                    }
                case .key(let key, let modifiers):
                    host.key(id, key, modifiers)
                case .character(let scalar, let modifiers):
                    host.character(id, scalar, modifiers)
                }
            }
            .frame(width: 1, height: 1)
            .opacity(0.01)
        }
        .padding(.vertical, 8)
        .background(.bar)
    }
}
