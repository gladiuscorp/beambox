import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var link: BridgeLink
    @EnvironmentObject private var models: ModelStore
    @Environment(\.dismiss) private var dismiss

    @State private var newHeard = ""
    @State private var newMeant = ""
    @State private var importing = false
    @State private var importBusy = false
    @State private var importMessage: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("Language") {
                    Picker("Spoken language", selection: Binding(
                        get: { app.language }, set: { app.setLanguage($0) }
                    )) {
                        ForEach(dictationLanguages, id: \.code) { Text($0.name).tag($0.code) }
                    }
                }

                Section {
                    ForEach(WhisperModel.allCases.filter { $0.supportsFinal && $0.supports(language: app.language) }) { model in
                        ModelRow(model: model, selected: model == app.model) { app.model = model }
                    }
                    Button {
                        importing = true
                    } label: {
                        if importBusy {
                            HStack { ProgressView(); Text("Checking files…") }
                        } else {
                            Label("Import model files", systemImage: "folder")
                        }
                    }
                    .disabled(importBusy)
                    if let importMessage {
                        Text(importMessage).font(.caption).foregroundStyle(.secondary)
                    }
                } header: {
                    Text("Final transcript model")
                } footer: {
                    Text("Models run entirely on this iPhone. Larger ones are more accurate but slower. Use Wi-Fi and keep Beambox open while a model downloads. Already have a Whisper model file, for example in Downloads? Import it; it is checked against the known file first.")
                }

                Section {
                    Toggle("Show text as I speak", isOn: $app.streaming)
                    if app.streaming {
                        ForEach(WhisperModel.allCases.filter { $0.supportsLive && $0.supports(language: app.language) }) { model in
                            ModelRow(model: model, selected: model == app.liveModel) { app.liveModel = model }
                        }
                        Picker("Preview accuracy", selection: $app.liveBeamSize) {
                            Text("Fast").tag(1)
                            Text("Accurate").tag(3)
                        }
                        .pickerStyle(.segmented)
                    }
                } header: {
                    Text("Live preview")
                } footer: {
                    Text("Provisional text shown while you speak using a smaller, faster model. Download a preview model above to enable it.")
                }

                Section {
                    Toggle("Convert spoken punctuation", isOn: $app.spokenPunctuation)
                    Picker("Final accuracy", selection: $app.beamSize) {
                        Text("Fast").tag(1)
                        Text("Balanced").tag(3)
                        Text("Accurate").tag(5)
                    }
                    .pickerStyle(.segmented)
                    VStack(alignment: .leading) {
                        TextField("Names and terms you use often", text: $app.vocabulary, axis: .vertical)
                            .lineLimit(1...4)
                    }
                } header: {
                    Text("Dictation")
                } footer: {
                    Text("Say “period”, “comma”, “question mark”, “new line” or “new paragraph”. Say “literal period” to keep the word. Higher accuracy is slower on long recordings.")
                }

                Section {
                    HStack(spacing: 8) {
                        TextField("Misheard", text: $newHeard)
                            .textInputAutocapitalization(.never)
                        Image(systemName: "arrow.right").foregroundStyle(.secondary)
                        TextField("Meant", text: $newMeant)
                            .textInputAutocapitalization(.never)
                        Button("Add") {
                            app.addCorrection(heard: newHeard, meant: newMeant)
                            newHeard = ""
                            newMeant = ""
                        }
                        .disabled(newHeard.trimmingCharacters(in: .whitespaces).isEmpty ||
                                  newMeant.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                    ForEach(app.corrections) { rule in
                        Text(rule.label)
                            .swipeActions {
                                Button("Delete", role: .destructive) { app.removeCorrection(rule) }
                            }
                    }
                } header: {
                    Text("Word corrections")
                } footer: {
                    Text("Applied automatically to every transcript. Beambox also learns recurring fixes when you edit text before sending. Swipe left to remove.")
                }

                Section {
                    Picker("Send keystrokes over", selection: Binding(
                        get: { app.outputTarget }, set: { app.outputTarget = $0 }
                    )) {
                        ForEach(OutputTarget.allCases) { Text($0.label).tag($0) }
                    }
                    .pickerStyle(.segmented)

                    Picker("Keyboard layout", selection: Binding(
                        get: { app.hostLayout }, set: { app.hostLayout = $0 }
                    )) {
                        ForEach(HostLayout.allCases) { Text($0.label).tag($0) }
                    }
                    .pickerStyle(.segmented)

                    Picker("Computer", selection: Binding(get: { app.hostOS }, set: { app.hostOS = $0 })) {
                        ForEach(HostOS.allCases) { Text($0.label).tag($0) }
                    }

                    Toggle("Clinical Safety Mode", isOn: $app.clinicalSafety)
                    Toggle("Press Enter after typing", isOn: $app.pressEnter)
                        .disabled(app.clinicalSafety)
                    Toggle("Send when dictation stops", isOn: $app.autoSend)
                        .disabled(app.clinicalSafety)
                    Toggle("New lines don't submit (Shift+Enter)", isOn: $app.softLineBreaks)
                        .disabled(app.clinicalSafety)
                    Toggle("Save unsent text on this iPhone", isOn: $app.keepDrafts)
                        .disabled(app.clinicalSafety)

                    Stepper(
                        app.sendDelaySeconds == 0
                            ? "Send delay: none"
                            : "Send delay: \(app.sendDelaySeconds) s",
                        value: $app.sendDelaySeconds, in: 0...10
                    )

                    Stepper(
                        app.silenceStopSeconds == 0
                            ? "Stop on silence: off"
                            : "Stop after \(app.silenceStopSeconds) s of silence",
                        value: $app.silenceStopSeconds, in: 0...15
                    )

                    HStack {
                        Text("Paste character")
                        Spacer()
                        TextField("Off", text: Binding(
                            get: { app.clinicalSafety ? "" : app.pasteChar },
                            set: { app.pasteChar = String($0.prefix(1)) }
                        ))
                        .multilineTextAlignment(.trailing)
                        .frame(width: 60)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    }

                    Stepper("Keystroke delay: \(app.keyDelayMs) ms", value: $app.keyDelayMs, in: 0...30)
                } header: {
                    Text("Typing")
                } footer: {
                    Text("Clinical Safety Mode asks before every send, shows where the text goes and calls the send off if the bridge or settings change. It never presses Enter, Shift+Enter or Tab (line breaks become spaces), pastes, sends by itself, saves dictated text or learns corrections from your edits. Shift+Enter line breaks add a line without submitting a chat or form. Set UK if @ swaps with quotes. Paste character sends Cmd/Ctrl+V for one tricky symbol, pasting whatever is on the computer's clipboard, which may be private. Raise keystroke delay if characters go missing. Stop on silence only sends by itself if \"Send when dictation stops\" is on.")
                }

                if Config.bundledFirmwareURL != nil {
                    BridgeFirmwareSection()
                }

                Section {
                    Button("Show the tutorial again") {
                        dismiss()
                        app.tutorialDone = false
                    }
                }

                Section("Licenses") {
                    Text("whisper.cpp and OpenAI Whisper models — MIT License.")
                    Text("Models and transcription stay on this iPhone. Only the finished text is sent, to your own bridge.")
                }
                .font(.footnote)
                .foregroundStyle(.secondary)
            }
            .tint(.accentColor)   // switches too, not iOS green: matches Android
            .fileImporter(isPresented: $importing, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
                guard case .success(let urls) = result, !urls.isEmpty else { return }
                importBusy = true
                importMessage = nil
                Task {
                    importMessage = await models.importFiles(urls)
                    importBusy = false
                }
            }
            .navigationTitle("Settings")
            .brandNavigationBar()
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.tint(Brand.ink) }
            }
        }
    }
}

private struct BridgeFirmwareSection: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var link: BridgeLink

    var body: some View {
        let bundled = Config.bundledFirmwareVersion
        Section {
            Text(statusText(bundled: bundled))
                .font(.footnote)
                .foregroundStyle(.secondary)

            switch app.otaState {
            case .updating(let progress):
                ProgressView(value: progress)
                Text("Updating bridge… \(Int(progress * 100))%")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            case .succeeded:
                Label("Bridge updated and rebooting.", systemImage: "checkmark.circle.fill")
                    .foregroundStyle(Brand.teal)
                    .font(.footnote)
            case .failed(let message):
                Text(message).font(.caption).foregroundStyle(Brand.alarm)
                updateButton(bundled: bundled)
            case .idle:
                updateButton(bundled: bundled)
            }
        } header: {
            Text("Bridge firmware")
        } footer: {
            Text("Updates the ESP32-S3 bridge wirelessly over Bluetooth — no USB cable needed.")
        }
    }

    @ViewBuilder
    private func updateButton(bundled: Int) -> some View {
        // The bridge refuses older firmware than it runs, so only offer equal or newer.
        if case .connected(_, _, _, _, let version, let supportsOta) = link.state, supportsOta,
           bundled > 0, (version ?? 0) <= bundled {
            let label = (version != nil && version! < bundled)
                ? "Update bridge to v\(bundled)"
                : "Reinstall bridge firmware (v\(bundled))"
            Button(label) {
                Task { await app.updateBridgeFirmware() }
            }
            .disabled(app.phase != .idle)
        }
    }

    private func statusText(bundled: Int) -> String {
        guard case .connected(_, _, _, _, let version, let supportsOta) = link.state else {
            return "Connect to your bridge to check its firmware version (app includes v\(bundled))."
        }
        if !supportsOta {
            return "Connected bridge does not support wireless updates yet. Flash it once over USB to enable BLE updates."
        }
        guard let version else {
            return "Reading bridge firmware version… (app includes v\(bundled))"
        }
        if version < bundled {
            return "Update available: bridge v\(version) → v\(bundled)"
        }
        return "Bridge is up to date (v\(version))."
    }
}

private struct ModelRow: View {
    @EnvironmentObject private var app: AppModel
    @EnvironmentObject private var models: ModelStore
    let model: WhisperModel
    let selected: Bool
    let select: () -> Void

    var body: some View {
        let state = models.states[model] ?? .absent
        HStack(alignment: .center, spacing: 12) {
            Button(action: select) {
                Image(systemName: selected ? "largecircle.fill.circle" : "circle")
                    .foregroundStyle(selected ? Color.accentColor : .secondary)
                    .imageScale(.large)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(selected ? "\(model.label), selected" : "Select \(model.label)")

            VStack(alignment: .leading, spacing: 2) {
                Text(model.label)
                Text(model.blurb).font(.caption).foregroundStyle(.secondary)
                if case .downloading(let p) = state {
                    ProgressView(value: p)
                    Text(p >= 1 ? "Checking…" : "\(Int(p * 100))%")
                        .font(.caption2).foregroundStyle(.secondary)
                }
                if case .failed(let message) = state {
                    Text(message).font(.caption).foregroundStyle(Brand.alarm)
                }
            }
            Spacer()
            switch state {
            case .present:
                Menu {
                    Button("Delete", role: .destructive) { app.deleteModel(model) }
                } label: {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(Brand.teal)
                }
            case .downloading(let p):
                if p < 1 {
                    Button("Cancel") { models.cancelDownloads() }.font(.caption)
                } else {
                    ProgressView()
                }
            case .absent, .failed:
                Button {
                    models.download(model)
                } label: {
                    Image(systemName: "arrow.down.circle")
                }
                .disabled(models.activeDownload != nil)
                .accessibilityLabel("Download \(model.label)")
            }
        }
        .buttonStyle(.borderless)
    }
}
