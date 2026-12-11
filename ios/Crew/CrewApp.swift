import SwiftUI

@main
struct CrewApp: App {
    @State private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            NavigationStack(path: $model.path) {
                AgentsView()
                    .navigationDestination(for: AgentRef.self) { ref in
                        AgentView(ref: ref)
                    }
            }
            .environment(model)
            .tint(.crewAccent)
        }
        .onChange(of: scenePhase) { _, phase in
            // iOS closes the connections soon after the app leaves the
            // screen; the agents keep running in crewd either way. Coming
            // back, connect again and catch up.
            switch phase {
            case .active: model.connectAll()
            case .background: model.disconnectAll()
            default: break
            }
        }
    }
}
