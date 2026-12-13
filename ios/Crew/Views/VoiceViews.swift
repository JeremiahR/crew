import CrewKit
import SwiftUI
import UIKit

extension VoiceState {
    var label: String {
        switch self {
        case .off: return "Voice is off"
        case .connecting: return "Connecting…"
        case .listening: return "Listening"
        case .speaking: return "Speaking"
        case .thinking: return "Thinking"
        case .error(let reason): return reason
        }
    }

    var symbol: String {
        switch self {
        case .off: return "waveform"
        case .connecting: return "ellipsis"
        case .listening: return "waveform"
        case .speaking: return "speaker.wave.2.fill"
        case .thinking: return "sparkles"
        case .error: return "exclamationmark.triangle.fill"
        }
    }

    var color: Color {
        switch self {
        case .off, .connecting: return .secondary
        case .listening, .thinking, .speaking: return .crewAccent
        case .error: return .orange
        }
    }
}

/// The toolbar's mic: starts and stops the voice supervisor. Without a
/// key, it opens Voice settings.
struct VoiceButton: View {
    @Environment(VoiceModel.self) private var voice

    var body: some View {
        Button {
            voice.toggle()
        } label: {
            Image(systemName: voice.isOn ? "waveform.circle.fill" : "waveform.circle")
                .symbolRenderingMode(.hierarchical)
                .foregroundStyle(voice.isOn ? Color.crewAccent : Color.primary)
        }
        .accessibilityLabel(voice.isOn ? "Stop voice" : "Talk to your agents")
        .contextMenu {
            Button("Transcript", systemImage: "text.bubble") { voice.showingTranscript = true }
            Button("Voice settings", systemImage: "gearshape") { voice.openSettings() }
        }
    }
}

/// While the supervisor is on: what it's doing, the last thing said, and
/// mute, transcript and stop.
struct VoiceBar: View {
    @Environment(VoiceModel.self) private var voice

    var body: some View {
        if voice.isOn || isError {
            HStack(spacing: 12) {
                Image(systemName: voice.state.symbol)
                    .font(.title3)
                    .foregroundStyle(voice.state.color)
                    .symbolEffect(.variableColor.iterative, isActive: voice.state == .speaking || voice.state == .listening && !voice.muted)
                    .frame(width: 28)
                VStack(alignment: .leading, spacing: 1) {
                    Text(voice.muted && voice.isOn ? "Muted" : voice.state.label)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(2)
                    if let last = voice.transcript.last(where: { $0.role != .action }) {
                        Text(last.text).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                    }
                    if voice.isOn, !voice.diagnostics.isEmpty {
                        // While voice is new: where the sound gets to.
                        Text(voice.diagnostics).font(.caption2.monospaced()).foregroundStyle(.tertiary).lineLimit(1)
                            .minimumScaleFactor(0.7)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
                .onTapGesture { voice.showingTranscript = true }
                if voice.isOn {
                    Button { voice.toggleMute() } label: {
                        Image(systemName: voice.muted ? "mic.slash.fill" : "mic.fill")
                            .foregroundStyle(voice.muted ? Color.orange : Color.primary)
                    }
                    .accessibilityLabel(voice.muted ? "Unmute" : "Mute")
                } else {
                    Button("Settings") { voice.openSettings() }.font(.callout.weight(.medium))
                }
                Button { voice.showingTranscript = true } label: { Image(systemName: "text.bubble") }
                    .accessibilityLabel("Transcript")
                Button { voice.stop() } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }
                    .accessibilityLabel(voice.isOn ? "Stop voice" : "Dismiss")
            }
            .font(.title3)
            .buttonStyle(.plain)
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
            .padding(.horizontal, 12)
            .padding(.bottom, 4)
        }
    }

    private var isError: Bool {
        if case .error = voice.state { return true }
        return false
    }
}

/// Everything said, both ways, and what the tools did.
struct TranscriptView: View {
    @Environment(VoiceModel.self) private var voice
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollViewReader { reader in
                List {
                    if voice.transcript.isEmpty {
                        Text(voice.isOn ? "Say something: “What's everyone doing?”" : "Nothing yet. Tap the waveform to start talking.")
                            .foregroundStyle(.secondary)
                    }
                    ForEach(voice.transcript) { line in
                        TranscriptRow(line: line).id(line.id)
                            .listRowSeparator(.hidden)
                    }
                }
                .listStyle(.plain)
                .onAppear { reader.scrollTo(voice.transcript.last?.id, anchor: .bottom) }
                .onChange(of: voice.transcript.last?.id) { _, id in
                    withAnimation { reader.scrollTo(id, anchor: .bottom) }
                }
                .onChange(of: voice.transcript.last?.text) { _, _ in
                    reader.scrollTo(voice.transcript.last?.id, anchor: .bottom)
                }
            }
            .safeAreaInset(edge: .bottom) { VoiceBar() }
            .navigationTitle("Voice")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done") { dismiss() }
                }
                ToolbarItem(placement: .primaryAction) {
                    Menu {
                        Button("Clear", systemImage: "trash", role: .destructive) { voice.clearTranscript() }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                }
                ToolbarItem(placement: .primaryAction) {
                    NavigationLink { VoiceSettingsView() } label: { Image(systemName: "gearshape") }
                        .accessibilityLabel("Voice settings")
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

private struct TranscriptRow: View {
    let line: VoiceLine

    var body: some View {
        switch line.role {
        case .you:
            HStack {
                Spacer(minLength: 40)
                Text(line.text)
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .background(Color.crewAccent.opacity(0.15), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            }
        case .supervisor:
            HStack {
                Text(line.text)
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .background(Color.secondary.opacity(0.12), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                Spacer(minLength: 40)
            }
        case .action:
            Label(line.text, systemImage: "wrench.and.screwdriver")
                .font(.caption).foregroundStyle(.secondary).lineLimit(2)
        case .notice:
            Label(line.text, systemImage: "bell")
                .font(.caption).foregroundStyle(.secondary)
        }
    }
}

/// Voice settings, as a sheet of its own.
struct VoiceSettingsSheet: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VoiceSettingsView()
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { dismiss() }
                    }
                }
        }
    }
}

/// The Gemini API key, and the voice.
struct VoiceSettingsView: View {
    @Environment(VoiceModel.self) private var voice
    @State private var key = ""
    @State private var replacing = false
    @State private var saveFailed = false
    @State private var voiceName = VoiceSettings.voice
    @State private var language = VoiceSettings.language
    @FocusState private var keyFocused: Bool

    var body: some View {
            Form {
                Section {
                    if voice.hasKey && !replacing {
                        LabeledContent("Saved key", value: voice.keyHint ?? "")
                        Button("Replace key") { replacing = true }
                        Button("Remove key", role: .destructive) { voice.removeKey() }
                    } else {
                        SecureField("Paste your API key", text: $key)
                            .textContentType(.password)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .focused($keyFocused)
                            .submitLabel(.done)
                            .onSubmit(save)
                        Button {
                            if let pasted = UIPasteboard.general.string { key = GeminiKey.clean(pasted) }
                        } label: {
                            Label("Paste", systemImage: "doc.on.clipboard")
                        }
                        Button("Save key", action: save)
                            .disabled(GeminiKey.clean(key).isEmpty)
                    }
                } header: {
                    Text("Gemini API key")
                } footer: {
                    VStack(alignment: .leading, spacing: 6) {
                        if saveFailed { Text("The keychain didn't take the key. Try again.").foregroundStyle(.orange) }
                        Text("Voice uses Google's Gemini Live with your own key, so the conversation is between this phone and Google. Make a key at aistudio.google.com/apikey, keep it in your password manager, and paste it here. It's kept in this phone's keychain and never leaves it except to Google.")
                    }
                }

                Section {
                    Picker("Voice", selection: $voiceName) {
                        ForEach(GeminiLive.voices, id: \.self) { Text($0).tag($0) }
                    }
                    .onChange(of: voiceName) { _, name in VoiceSettings.voice = name }
                    Picker("Language", selection: $language) {
                        Text("Automatic: \(Self.name(GeminiLive.language().code))").tag("")
                        ForEach(Self.languages, id: \.self) { Text(Self.name($0)).tag($0) }
                    }
                    .onChange(of: language) { _, code in VoiceSettings.language = code }
                } footer: {
                    Text("It speaks the language, with its accent, and listens for it. Automatic follows the phone's. Changes take effect the next time you start talking.")
                }

                Section("How it works") {
                    Label("Tap the waveform in the top bar and talk: “What's everyone doing?”, “Tell crew to run the tests”, “Approve it”.", systemImage: "waveform")
                    Label("It tells you when an agent needs you or finishes. Before anything that deletes, force-pushes or overwrites, it reads it back and waits for a yes.", systemImage: "checkmark.shield")
                    Label("It keeps going with the phone locked and AirPods in. Stop it from the bar at the bottom.", systemImage: "airpodspro")
                }
                .font(.callout)
            }
            .navigationTitle("Voice settings")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear { if !voice.hasKey { keyFocused = true } }
    }

    /// "English (United Kingdom)", in the phone's language.
    private static func name(_ code: String) -> String {
        Locale.current.localizedString(forIdentifier: code.replacingOccurrences(of: "-", with: "_")) ?? code
    }

    private static let languages = GeminiLive.languages.sorted { name($0).localizedCompare(name($1)) == .orderedAscending }

    private func save() {
        guard !GeminiKey.clean(key).isEmpty else { return }
        saveFailed = !voice.saveKey(key)
        if !saveFailed {
            key = ""
            replacing = false
        }
    }
}
