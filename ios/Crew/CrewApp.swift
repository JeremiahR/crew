import SwiftUI

@main
struct CrewApp: App {
    @State private var model: AppModel
    @State private var voice: VoiceModel
    @Environment(\.scenePhase) private var scenePhase

    init() {
        let model = AppModel()
        _model = State(initialValue: model)
        _voice = State(initialValue: VoiceModel(app: model))
    }

    var body: some Scene {
        WindowGroup {
            NavigationStack(path: $model.path) {
                AgentsView()
                    .navigationDestination(for: AgentRef.self) { ref in
                        AgentView(ref: ref)
                    }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) { VoiceBar() }
            .sheet(isPresented: $voice.showingTranscript) { TranscriptView() }
            .sheet(isPresented: $voice.showingSettings) { VoiceSettingsSheet() }
            .environment(model)
            .environment(voice)
            .tint(.crewAccent)
        }
        .onChange(of: scenePhase) { _, phase in
            // iOS closes the connections soon after the app leaves the
            // screen; the agents keep running in crewd either way. Coming
            // back, connect again and catch up. While the voice supervisor
            // is on, the app keeps running (background audio) and keeps
            // its connections, so it can hear and answer the agents.
            switch phase {
            case .active: model.connectAll()
            case .background: if !voice.isOn { model.disconnectAll() }
            default: break
            }
        }
        .onChange(of: voice.isOn) { _, on in
            if !on && scenePhase == .background { model.disconnectAll() }
        }
    }
}
