import SwiftUI

@main
struct BeamboxApp: App {
    @StateObject private var app = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(app)
                .environmentObject(app.link)
                .environmentObject(app.models)
                // Cover the dictation in the app switcher snapshot.
                .overlay {
                    if scenePhase != .active {
                        ZStack {
                            Color(.systemBackground)
                            Image(systemName: "lock.fill").font(.largeTitle).foregroundStyle(.secondary)
                        }
                        .ignoresSafeArea()
                    }
                }
                .onChange(of: scenePhase) { _, phase in
                    if phase != .active { app.appLeftForeground() }
                }
                #if DEBUG
                .task {
                    if let path = UserDefaults.standard.string(forKey: "BeamboxTestAudio") {
                        await app.transcribeTestFile(path)
                    }
                }
                #endif
        }
    }
}
