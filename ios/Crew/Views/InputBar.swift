import CrewKit
import SwiftUI

/// A message written, or dictated, in full before it goes: sent as one
/// paste, then Enter, the way a person types one.
struct MessageSheet: View {
    let host: HostModel
    let id: String
    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Bool

    var body: some View {
        let draft = Binding(get: { host.drafts[id, default: ""] }, set: { host.drafts[id] = $0 })
        let empty = draft.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        NavigationStack {
            ScrollView {
                TextField("Message", text: draft, axis: .vertical)
                    .lineLimit(3...)
                    .textInputAutocapitalization(.sentences)
                    .focused($focused)
                    .padding()
            }
            .safeAreaInset(edge: .bottom) {
                Label("Tap the microphone on the keyboard to dictate.", systemImage: "mic")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .padding(.vertical, 8)
            }
            .navigationTitle("Message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Send") {
                        host.say(id, draft.wrappedValue)
                        host.drafts[id] = nil
                        dismiss()
                    }
                    .disabled(empty || host.state != .connected)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .onAppear { focused = true }
    }
}
