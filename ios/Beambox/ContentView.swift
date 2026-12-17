import SwiftUI

struct ContentView: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var link: BridgeLink
    @EnvironmentObject private var models: ModelStore
    @State private var showSettings = false
    @State private var showDevices = false
    @FocusState private var editing: Bool

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                if !app.modelReady {
                    Button { showSettings = true } label: {
                        Label("Download a speech model to start", systemImage: "arrow.down.circle")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                }

                ZStack(alignment: .topLeading) {
                    TextEditor(text: $app.transcript)
                        .focused($editing)
                        .scrollContentBackground(.hidden)
                        .padding(8)
                        .background(Brand.sand, in: RoundedRectangle(cornerRadius: 14))
                    if app.transcript.isEmpty && app.livePreview.isEmpty {
                        Text("Tap Dictate and start talking.")
                            .foregroundStyle(.secondary)
                            .padding(16)
                            .allowsHitTesting(false)
                    }
                }

                if !app.learned.isEmpty {
                    LearnedBanner(rules: app.learned, undo: app.undoLearned, dismiss: app.dismissLearned)
                        .transition(.move(edge: .bottom).combined(with: .opacity))
                }

                if app.phase == .recording && !app.livePreview.isEmpty {
                    Text(app.livePreview)
                        .font(.callout)
                        .foregroundStyle(.secondary)
                        .italic()
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(10)
                        .background(Color(.tertiarySystemBackground), in: RoundedRectangle(cornerRadius: 10))
                }

                Text(app.statusLine)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .frame(minHeight: 18)

                controls
            }
            .padding()
            .navigationTitle("Beambox")
            .brandNavigationBar()
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    ConnectionChip(state: link.state) { showDevices = true }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showSettings = true } label: { Image(systemName: "gearshape") }
                        .tint(Brand.ink)
                        .accessibilityLabel("Settings")
                }
                ToolbarItemGroup(placement: .keyboard) {
                    Spacer()
                    Button("Done") { editing = false }
                }
            }
            .sheet(isPresented: $showSettings) { SettingsView() }
            .sheet(isPresented: $showDevices) { DevicesView() }
            .fullScreenCover(isPresented: Binding(
                get: { !app.tutorialDone }, set: { if !$0 { app.tutorialDone = true } }
            )) {
                TutorialView { app.tutorialDone = true }
            }
            .alert(
                "Type \(app.pendingSend?.characters ?? 0) characters?",
                isPresented: Binding(get: { app.pendingSend != nil }, set: { if !$0 { app.pendingSend = nil } }),
                presenting: app.pendingSend
            ) { _ in
                Button("Type it") { Task { await app.confirmPendingSend() } }
                Button("Cancel", role: .cancel) { app.pendingSend = nil }
            } message: { c in
                Text(c.untypable.isEmpty
                     ? c.destination
                     : c.destination + "\n\nThese can't be typed on that computer and will be left out: "
                        + c.untypable.joined(separator: " "))
            }
            .alert("Beambox", isPresented: Binding(
                get: { app.error != nil }, set: { if !$0 { app.error = nil } }
            )) {
                Button("OK", role: .cancel) {}
            } message: {
                Text(app.error ?? "")
            }
        }
    }

    private var controls: some View {
        VStack(spacing: 12) {
            Button {
                editing = false
                Task { await app.toggleDictation() }
            } label: {
                HStack {
                    Image(systemName: dictateIcon)
                    Text(dictateLabel)
                    if app.phase == .recording {
                        Text(timeString(app.elapsed)).monospacedDigit()
                    }
                }
                .font(.title3.weight(.semibold))
                .frame(maxWidth: .infinity, minHeight: 56)
                .background(alignment: .leading) {
                    if app.phase == .recording {
                        GeometryReader { geo in
                            Color.white.opacity(0.18)
                                .frame(width: geo.size.width * CGFloat(app.level))
                                .animation(.linear(duration: 0.08), value: app.level)
                        }
                    }
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(app.phase == .recording ? Brand.alarm : (app.phase == .transcribing ? Brand.tomato : .accentColor))
            .foregroundStyle(app.phase == .recording ? Color.white
                             : app.phase == .transcribing ? Brand.ink : Color(uiColor: .systemBackground))
            .disabled(app.phase == .sending)

            HStack(spacing: 12) {
                Button(role: .destructive) { app.clear() } label: {
                    Label("Clear", systemImage: "trash").frame(maxWidth: .infinity)
                }
                .disabled(app.transcript.isEmpty || app.phase != .idle)

                Button { Task { await app.undo() } } label: {
                    Label("Undo", systemImage: "arrow.uturn.backward").frame(maxWidth: .infinity)
                }
                .disabled(app.lastSentCount == 0 || !link.isConnected || app.phase != .idle)

                Button {
                    editing = false
                    Task { await app.send() }
                } label: {
                    if let countdown = app.sendCountdown {
                        Label("Cancel (\(countdown)s)", systemImage: "xmark").frame(maxWidth: .infinity)
                    } else {
                        Label("Send", systemImage: "paperplane.fill").frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent)
                .tint(app.sendCountdown != nil ? Brand.sun : .accentColor)
                .foregroundStyle(app.sendCountdown != nil ? AnyShapeStyle(Brand.ink)
                                 : sendDisabled ? AnyShapeStyle(.tertiary)
                                 : AnyShapeStyle(Color(uiColor: .systemBackground)))
                .disabled(sendDisabled)
            }
            .buttonStyle(.bordered)
            .controlSize(.large)
        }
    }

    private var dictateIcon: String {
        switch app.phase {
        case .idle, .sending: "mic.fill"
        case .recording: "stop.fill"
        case .transcribing: "xmark.circle.fill"
        }
    }

    private var sendDisabled: Bool {
        app.sendCountdown == nil && (app.transcript.isEmpty || !link.isConnected || app.phase != .idle)
    }

    private var dictateLabel: String {
        switch app.phase {
        case .idle: "Dictate"
        case .recording: "Stop"
        case .transcribing: "Cancel transcribing"
        case .sending: "Sending…"
        }
    }

    private func timeString(_ t: TimeInterval) -> String {
        String(format: "%d:%02d", Int(t) / 60, Int(t) % 60)
    }
}

/// Reads "Ready" only when the bridge is connected *and* a computer is listening.
struct ConnectionChip: View {
    let state: LinkState
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                Circle().fill(color).frame(width: 8, height: 8)
                Text(label).font(.subheadline.weight(.medium))
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(color.opacity(0.15), in: Capsule())
            .fixedSize()
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Bridge: \(label)")
    }

    private var label: String {
        switch state {
        case .bluetoothOff: "Bluetooth off"
        case .disconnected: "Not connected"
        case .scanning: "Searching…"
        case .connecting: "Connecting…"
        case .pairing: "Pairing…"
        case .waiting: "Waiting for bridge"
        case .connected(_, let host, _, let compatible, _, _):
            if !compatible { "Update bridge" }
            else {
                switch host {
                case .bound, .awake, .bluetoothHost: "Ready"
                case .asleep: "Computer asleep"
                case .noUsb: "No USB"
                }
            }
        case .error: "Error"
        }
    }

    private var color: Color {
        switch state {
        case .connected(_, let host, _, let compatible, _, _): compatible && host.isReady ? Brand.teal : Brand.amber
        case .error, .bluetoothOff: Brand.alarm
        case .connecting, .pairing, .scanning, .waiting: Brand.blue
        case .disconnected: .gray
        }
    }
}

/// Corrections save on their own; this only says so, with a way back.
private struct LearnedBanner: View {
    let rules: [Correction]
    let undo: () -> Void
    let dismiss: () -> Void

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: "sparkles").foregroundStyle(Brand.tomato)
            Text("Learned: " + rules.map(\.label).joined(separator: "; "))
                .font(.subheadline)
                .frame(maxWidth: .infinity, alignment: .leading)
            Button("Undo", action: undo).font(.subheadline.weight(.semibold))
        }
        .padding(12)
        .background(Brand.sand, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Brand.tomato.opacity(0.4)))
        .task(id: rules) {
            try? await Task.sleep(for: .seconds(8))
            if !Task.isCancelled { dismiss() }
        }
    }
}
