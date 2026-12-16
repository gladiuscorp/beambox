import SwiftUI

@main
struct BeamboxApp: App {
    @StateObject private var app = AppModel()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(app)
                .environmentObject(app.link)
                .environmentObject(app.models)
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
