@preconcurrency import AVFoundation
import Foundation
import SwiftUI

/// The app's state and the dictate → transcribe → send flow.
@MainActor
final class AppModel: ObservableObject {
    enum Phase: Equatable { case idle, recording, transcribing, sending }
    enum OtaState: Equatable { case idle, updating(Double), succeeded, failed(String) }

    let link = BridgeLink()
    let models = ModelStore()
    private let recorder = Recorder()
    private let whisper = WhisperEngine()
    private let liveWhisper = WhisperEngine()

    @Published var phase: Phase = .idle
    /// The text box. Unsent text is kept in a protected file (not UserDefaults,
    /// not backups) unless Clinical Safety Mode or "Save unsent text" says not to.
    /// A successful send removes what was typed, so sent text is never kept.
    @Published var transcript: String = "" {
        didSet { saveDraft() }
    }
    /// Waiting for the user to confirm where the text goes before it is typed.
    @Published var pendingSend: SendConfirmation?
    /// Provisional text shown while speaking when live preview is enabled.
    @Published var livePreview: String = ""
    @Published var statusLine: String = ""
    @Published var error: String?
    @Published var level: Float = 0
    @Published var elapsed: TimeInterval = 0
    /// Seconds left in a delayed send countdown, if active.
    @Published var sendCountdown: Int?
    /// Characters the last send typed, so Undo can say what it will erase.
    @Published private(set) var lastSentCount = 0
    @Published var otaState: OtaState = .idle

    // Settings
    @AppStorage("model") var modelID = WhisperModel.smallEn.rawValue
    @AppStorage("language") var language = "en"
    @AppStorage("hostOS") var hostOSRaw = HostOS.mac.rawValue
    @AppStorage("outputTarget") var outputTargetRaw = OutputTarget.usb.rawValue
    @AppStorage("hostLayout") var hostLayoutRaw = HostLayout.us.rawValue
    @AppStorage("pasteChar") var pasteChar = ""
    @AppStorage("keyDelayMs") var keyDelayMs = 6
    @AppStorage("pressEnter") var pressEnter = false
    @AppStorage("autoSend") var autoSend = false
    @AppStorage("sendDelaySeconds") var sendDelaySeconds = 0
    @AppStorage("silenceStopSeconds") var silenceStopSeconds = 0
    @AppStorage("streaming") var streaming = true
    @AppStorage("liveModel") var liveModelID = WhisperModel.baseEn.rawValue
    @AppStorage("liveBeamSize") var liveBeamSize = 3
    @AppStorage("spokenPunctuation") var spokenPunctuation = true
    @Published var vocabulary = "" {
        didSet { ProtectedStore.write("vocabulary.txt", vocabulary) }
    }
    @AppStorage("clinicalSafety") var clinicalSafety = false {
        didSet { saveDraft() }
    }
    @AppStorage("softLineBreaks") var softLineBreaks = true
    @AppStorage("keepDrafts") var keepDrafts = true {
        didSet { saveDraft() }
    }
    @AppStorage("beamSize") var beamSize = 1
    private var correctionsData = "" {
        didSet { ProtectedStore.write("corrections.txt", correctionsData) }
    }
    @AppStorage("tutorialDone") var tutorialDone = false

    @Published private(set) var corrections: [Correction] = []
    /// Rules just learned from the user's edits. Saved already; the UI says so
    /// with an Undo, as on Android (no confirm prompt).
    @Published private(set) var learned: [Correction] = []
    private var correctionsBeforeLearning: [Correction]?

    var model: WhisperModel {
        get { WhisperModel(rawValue: modelID) ?? .smallEn }
        set { modelID = newValue.rawValue; objectWillChange.send() }
    }
    var liveModel: WhisperModel {
        get { WhisperModel(rawValue: liveModelID) ?? .baseEn }
        set { liveModelID = newValue.rawValue; objectWillChange.send() }
    }
    var hostOS: HostOS {
        get { HostOS(rawValue: hostOSRaw) ?? .mac }
        set { hostOSRaw = newValue.rawValue; objectWillChange.send() }
    }
    var outputTarget: OutputTarget {
        get { OutputTarget(rawValue: outputTargetRaw) ?? .usb }
        set { outputTargetRaw = newValue.rawValue; objectWillChange.send() }
    }
    var hostLayout: HostLayout {
        get { HostLayout(rawValue: hostLayoutRaw) ?? .us }
        set { hostLayoutRaw = newValue.rawValue; objectWillChange.send() }
    }

    var modelReady: Bool { models.states[model] == .present }
    var liveModelReady: Bool { models.states[liveModel] == .present }

    /// The transcript as the recognizer last produced it, so edits before Send can be learned.
    private var lastHeardTranscript: String?
    private var meterTask: Task<Void, Never>?
    private var liveTask: Task<Void, Never>?
    private var sendDelayTask: Task<Void, Never>?

    /// Connection the last send went over; Undo refuses after a reconnect,
    /// because the focused window on the computer may have changed.
    private var lastSentGeneration = -1

    init() {
        // Earlier versions kept these in UserDefaults: unencrypted at that layer
        // and included in backups. Move them, then delete the old copies.
        // A failed move leaves the old copy in place and hands it back, so
        // nothing is lost; it is used this session and moved next launch.
        let draftLeft = ProtectedStore.migrate(defaultsKey: "draft", to: "draft.txt")
        let vocabularyLeft = ProtectedStore.migrate(defaultsKey: "vocabulary", to: "vocabulary.txt")
        let correctionsLeft = ProtectedStore.migrate(defaultsKey: "correctionsData", to: "corrections.txt")
        vocabulary = vocabularyLeft ?? ProtectedStore.read("vocabulary.txt") ?? ""
        correctionsData = correctionsLeft ?? ProtectedStore.read("corrections.txt") ?? ""
        if keepDrafts && !clinicalSafety {
            transcript = draftLeft ?? ProtectedStore.read("draft.txt") ?? ""
        } else {
            // Drafts are off: drop the old unprotected copy too, moved or not.
            UserDefaults.standard.removeObject(forKey: "draft")
            ProtectedStore.write("draft.txt", "")
        }
        if (draftLeft != nil && keepDrafts && !clinicalSafety) || vocabularyLeft != nil || correctionsLeft != nil {
            error = "Some saved text could not be moved to protected storage yet. It is kept and will be moved next time the app opens."
        }
        corrections = Corrections.decode(correctionsData)
        recorder.onInterrupted = { [weak self] in
            Task { @MainActor [weak self] in
                // A phone call or Siri cut the recording off: keep the text for
                // review, never auto-send it.
                await self?.stopRecording(interrupted: true)
            }
        }
    }

    func setLanguage(_ code: String) {
        language = code
        if !model.supports(language: code) { model = WhisperModel.defaultModel(for: code) }
        if !liveModel.supports(language: code) { liveModel = WhisperModel.defaultLiveModel(for: code) }
    }

    func deleteModel(_ model: WhisperModel) {
        let path = models.file(for: model).path
        models.delete(model)
        Task {
            await whisper.unload(ifPathMatches: path)
            await liveWhisper.unload(ifPathMatches: path)
        }
    }

    // MARK: Corrections

    func addCorrection(heard: String, meant: String, before: String = "", after: String = "") {
        guard let rule = Corrections.create(heard: heard, meant: meant, before: before, after: after) else { return }
        corrections = Corrections.add(corrections, rule)
        correctionsData = Corrections.encode(corrections)
    }

    func removeCorrection(_ rule: Correction) {
        corrections.removeAll { $0 == rule }
        correctionsData = Corrections.encode(corrections)
    }

    private func learnCorrections(from sent: String) {
        // Clinical Safety Mode keeps nothing from dictation on the phone, and a
        // learned rule would hold words (patient names) from what was sent.
        guard !clinicalSafety else { lastHeardTranscript = nil; return }
        guard let heard = lastHeardTranscript, !heard.isEmpty else { return }
        let learned = Corrections.learn(heard: heard, sent: sent)
        guard !learned.isEmpty else { return }
        var updated = corrections
        for rule in learned { updated = Corrections.add(updated, rule) }
        correctionsBeforeLearning = corrections
        corrections = updated
        correctionsData = Corrections.encode(updated)
        self.learned = learned
    }

    /// Puts the rules back exactly as they were, including any the new ones replaced.
    func undoLearned() {
        if let previous = correctionsBeforeLearning {
            corrections = previous
            correctionsData = Corrections.encode(previous)
        }
        dismissLearned()
    }

    func dismissLearned() {
        learned = []
        correctionsBeforeLearning = nil
    }

    // MARK: Dictation

    func toggleDictation() async {
        cancelSendCountdown()
        switch phase {
        case .idle: await startRecording()
        case .recording: await stopRecording()
        case .transcribing: cancelTranscription()
        case .sending: break
        }
    }

    private func startRecording() async {
        guard modelReady else {
            error = "Download a speech model in Settings first"
            return
        }
        guard await Recorder.requestPermission() else {
            error = "Beambox needs the microphone. Turn it on in Settings › Beambox."
            return
        }
        do {
            try recorder.start()
        } catch {
            self.error = error.localizedDescription
            return
        }
        phase = .recording
        elapsed = 0
        level = 0
        livePreview = ""
        statusLine = "Listening…"
        Task { await link.setListening(true) }
        // Load the final model while the user speaks, so Stop is not followed by a wait.
        let finalFile = models.file(for: model)
        Task { try? await whisper.load(finalFile) }

        if streaming && liveModelReady {
            startLivePreviewLoop()
        }

        meterTask = Task { [weak self] in
            while let self, !Task.isCancelled, self.phase == .recording {
                self.level = self.recorder.currentLevel
                self.elapsed = self.recorder.duration
                if self.elapsed >= Double(Recorder.maxSeconds) {
                    await self.stopRecording()
                    break
                }
                if self.silenceStopSeconds > 0,
                   let quiet = self.recorder.trailingSilence,
                   quiet >= Double(self.silenceStopSeconds) {
                    await self.stopRecording(fromSilence: true)
                    break
                }
                try? await Task.sleep(for: .milliseconds(80))
            }
        }
    }

    private func startLivePreviewLoop() {
        liveTask?.cancel()
        let previewModel = liveModel
        let previewFile = models.file(for: previewModel)
        let lang = language
        let prompt = vocabulary.trimmingCharacters(in: .whitespacesAndNewlines)
        let accurate = liveBeamSize > 1
        let windowSec: Double = accurate ? 18 : 14
        let beam = accurate ? 3 : 1
        let ctx = accurate ? 1024 : 768

        liveTask = Task { [weak self] in
            guard let self else { return }
            guard (try? await self.liveWhisper.load(previewFile)) != nil else { return }
            while !Task.isCancelled, self.phase == .recording {
                let snap = self.recorder.snapshot(lastSeconds: windowSec)
                var lastPassMs: Double = 0
                if snap.count >= Int(Recorder.sampleRate * 0.5) {
                    let t0 = Date()
                    if let txt = try? await self.liveWhisper.transcribe(
                        snap, language: lang, prompt: prompt.isEmpty ? nil : prompt,
                        beamSize: beam, audioCtx: ctx
                    ) {
                        if self.phase == .recording, !txt.isEmpty {
                            self.livePreview = Corrections.apply(txt, rules: self.corrections)
                        }
                    }
                    lastPassMs = Date().timeIntervalSince(t0) * 1000
                }
                let sleepMs = max(700, Int(lastPassMs / 2))
                try? await Task.sleep(for: .milliseconds(sleepMs))
            }
        }
    }

    private func stopRecording(fromSilence: Bool = false, interrupted: Bool = false) async {
        guard phase == .recording else { return }
        meterTask?.cancel()
        liveTask?.cancel()
        liveWhisper.cancel()
        let pcm = recorder.stop()
        level = 0
        livePreview = ""
        Task { await link.setListening(false) }
        guard pcm.count >= Int(Recorder.sampleRate * 0.3) else {
            phase = .idle
            statusLine = "Too short"
            return
        }
        phase = .transcribing
        statusLine = "Transcribing…"
        let started = Date()
        var producedText = false
        do {
            try await whisper.load(models.file(for: model))
            let prompt = vocabulary.trimmingCharacters(in: .whitespacesAndNewlines)
            var text = try await whisper.transcribe(
                pcm, language: language,
                prompt: prompt.isEmpty ? nil : prompt,
                beamSize: beamSize
            )
            if spokenPunctuation { text = SpokenPunctuation.convert(text) }
            text = Corrections.apply(text, rules: corrections)
            if !text.isEmpty {
                let joiner = transcript.isEmpty || transcript.hasSuffix("\n") || text.hasPrefix("\n") ? "" : " "
                transcript += joiner + text
                lastHeardTranscript = transcript
                producedText = true
            }
            let seconds = Date().timeIntervalSince(started)
            statusLine = text.isEmpty ? "Heard nothing" : String(format: "Transcribed in %.1f s", seconds)
        } catch {
            self.error = error.localizedDescription
            statusLine = ""
        }
        phase = .idle

        // Only auto-send sends by itself. A silence stop just ends recording.
        if producedText, autoSend, !clinicalSafety, !interrupted, link.isConnected {
            await send()
        }
    }

    func cancelTranscription() { whisper.cancel() }

    #if DEBUG
    /// Test hook: launched with `-BeamboxTestAudio /path/to/file`, transcribes
    /// that file through the same pipeline as a dictation (simulator testing).
    func transcribeTestFile(_ path: String) async {
        do {
            let file = try AVAudioFile(forReading: URL(fileURLWithPath: path))
            guard let target = AVAudioFormat(
                commonFormat: .pcmFormatFloat32, sampleRate: Recorder.sampleRate, channels: 1, interleaved: false
            ), let input = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: AVAudioFrameCount(file.length)),
               let converter = AVAudioConverter(from: file.processingFormat, to: target) else { return }
            try file.read(into: input)
            let out = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: AVAudioFrameCount(
                Double(input.frameLength) * target.sampleRate / file.processingFormat.sampleRate) + 32)!
            var fed = false
            converter.convert(to: out, error: nil) { _, status in
                if fed { status.pointee = .endOfStream; return nil }
                fed = true; status.pointee = .haveData; return input
            }
            let pcm = Array(UnsafeBufferPointer(start: out.floatChannelData![0], count: Int(out.frameLength)))
            phase = .transcribing
            statusLine = "Transcribing…"
            let started = Date()
            try await whisper.load(models.file(for: model))
            var text = try await whisper.transcribe(pcm, language: language, prompt: nil, beamSize: beamSize)
            NSLog("BEAMBOX_TEST_RAW: %@", text.debugDescription)
            if spokenPunctuation { text = SpokenPunctuation.convert(text) }
            text = Corrections.apply(text, rules: corrections)
            transcript = text
            statusLine = String(format: "Transcribed in %.1f s", Date().timeIntervalSince(started))
            NSLog("BEAMBOX_TEST_TRANSCRIPT: %@", text.debugDescription)
        } catch {
            self.error = error.localizedDescription
        }
        phase = .idle
    }
    #endif

    // MARK: Sending

    func cancelSendCountdown(reason: String = "Send cancelled") {
        sendDelayTask?.cancel()
        sendDelayTask = nil
        if sendCountdown != nil {
            sendCountdown = nil
            statusLine = reason
        }
    }

    /// The app left the screen: a countdown or an unanswered confirmation no
    /// longer reflects what the user is looking at, so neither goes ahead.
    func appLeftForeground() {
        cancelSendCountdown(reason: "Send cancelled: the app left the screen")
        if pendingSend != nil {
            pendingSend = nil
            pendingApproval = nil
            statusLine = "Send cancelled: the app left the screen"
        }
    }

    /// The bridge, keyboard target and options a send was approved with.
    private struct SendSettings: Equatable {
        let os: HostOS
        let layout: HostLayout
        let target: OutputTarget
        let keyDelayMs: Int
        let pressEnter: Bool
        let paste: Character?
        let softBreaks: Bool
        let clinical: Bool
    }

    /// Everything a send was approved against. Typing goes ahead only while all
    /// of it still holds. The phone cannot know which window on the computer has
    /// focus; it can only refuse when anything it does know has changed.
    private struct SendApproval: Equatable {
        let text: String
        let generation: Int
        let settings: SendSettings
    }

    private var pendingApproval: SendApproval?

    private var currentSettings: SendSettings {
        SendSettings(
            os: hostOS, layout: hostLayout, target: outputTarget, keyDelayMs: keyDelayMs,
            pressEnter: pressEnter && !clinicalSafety,
            paste: clinicalSafety ? nil : pasteChar.first,
            softBreaks: softLineBreaks || clinicalSafety,
            clinical: clinicalSafety)
    }

    private var currentApproval: SendApproval {
        SendApproval(text: transcript, generation: link.connectionGeneration, settings: currentSettings)
    }

    /// Why an approved send can no longer go ahead, or nil if it still can.
    private func approvalProblem(_ approved: SendApproval, checkText: Bool) -> String? {
        if !link.isConnected || link.connectionGeneration != approved.generation {
            return "The bridge disconnected or reconnected"
        }
        if currentSettings != approved.settings { return "Typing settings changed" }
        if checkText, transcript != approved.text { return "The text changed" }
        return nil
    }

    func confirmPendingSend() async {
        pendingSend = nil
        guard let approved = pendingApproval else { return }
        pendingApproval = nil
        if let problem = approvalProblem(approved, checkText: true) {
            error = "\(problem) since you confirmed. Nothing was typed; check and send again."
            return
        }
        await send(approved: approved)
    }

    func send() async {
        if sendCountdown != nil {
            cancelSendCountdown()
            return
        }
        let text = transcript
        guard !text.isEmpty, phase == .idle else { return }
        guard link.isConnected else {
            error = "Connect to your bridge first"
            return
        }
        let approval = currentApproval
        let untypable = TypingSafety.untypable(text, os: hostOS, layout: hostLayout)
        if clinicalSafety, !untypable.isEmpty {
            // Confidential text must arrive whole: refuse rather than type it with gaps.
            error = "This computer cannot type \(untypable.joined(separator: " ")). Edit them out, then send."
            return
        }
        if clinicalSafety || !untypable.isEmpty {
            let name: String
            if case .connected(let n, _, _, _, _, _) = link.state { name = n } else { name = "Bridge" }
            let via = outputTarget == .bluetooth ? "as a Bluetooth keyboard" : "over its USB cable"
            pendingApproval = approval
            pendingSend = SendConfirmation(
                destination: "\(name), typing \(via) into whichever window has focus on the \(hostOS.label) computer (\(hostLayout.label) layout)",
                characters: text.count,
                untypable: untypable)
            return
        }
        await send(approved: approval)
    }

    private func send(approved: SendApproval) async {
        if sendDelaySeconds > 0 {
            let task = Task { [weak self] in
                guard let self else { return }
                for remaining in stride(from: self.sendDelaySeconds, through: 1, by: -1) {
                    self.sendCountdown = remaining
                    self.statusLine = "Sending in \(remaining) s…"
                    try? await Task.sleep(for: .seconds(1))
                    if Task.isCancelled { return }
                    if let problem = self.approvalProblem(approved, checkText: true) {
                        self.sendCountdown = nil
                        self.sendDelayTask = nil
                        self.statusLine = ""
                        self.error = "\(problem) during the countdown. Nothing was typed."
                        return
                    }
                }
                self.sendCountdown = nil
                self.sendDelayTask = nil
                await self.performSend(approved)
            }
            sendDelayTask = task
            await task.value
            return
        }
        await performSend(approved)
    }

    private func performSend(_ approved: SendApproval) async {
        guard phase == .idle else { return }
        if let problem = approvalProblem(approved, checkText: true) {
            error = "\(problem). Nothing was typed; check and send again."
            return
        }
        let text = approved.text
        let settings = approved.settings
        // The bridge holds 8,192 bytes per commit, so long dictation goes in
        // pieces; Enter, if on, is pressed only after the last. Every piece is
        // checked before the first is sent.
        guard !text.isEmpty, let pieces = TypingSafety.split(text, maxBytes: Proto.maxTextBytes) else {
            error = "This text contains a character too large for the bridge. Nothing was typed."
            return
        }
        phase = .sending
        statusLine = "Sending…"
        defer { phase = .idle }
        let generation = approved.generation
        var typedCount = 0
        // Text of pieces the bridge confirmed typing, kept apart from the piece
        // in flight, whose outcome is uncertain if it fails.
        var confirmedText = ""
        do {
            for (index, piece) in pieces.enumerated() {
                // Re-check before every piece: a reconnect may mean another
                // computer, and changed settings mean a different approval.
                if let problem = approvalProblem(approved, checkText: false) {
                    throw BridgeError(message: "\(problem) while typing", mayHaveTyped: false)
                }
                let last = index == pieces.count - 1
                guard await link.applySettings(
                    os: settings.os, keyDelayMs: settings.keyDelayMs, pressEnter: settings.pressEnter && last,
                    target: settings.target, layout: settings.layout, pasteChar: settings.paste
                ) else {
                    throw BridgeError(message: "Could not configure the bridge", mayHaveTyped: false)
                }
                let wire = TypingSafety.bridgeText(
                    piece, softBreaks: settings.softBreaks,
                    firmwareVersion: link.connectedFirmwareVersion, strict: settings.clinical)
                let before = typedCount
                try await link.send(wire) { [weak self] p in
                    let done = Double(before) + p * Double(piece.count)
                    self?.statusLine = "Sending… \(Int(done / Double(max(1, text.count)) * 100))%"
                }
                typedCount += piece.count
                confirmedText += piece
            }
            learnCorrections(from: text)
            lastHeardTranscript = nil
            lastSentCount = text.count
            lastSentGeneration = generation
            removeTyped(text)
            statusLine = "Typed \(text.count) characters"
        } catch let e as BridgeError {
            // Take the confirmed pieces out of the box so a retry never types
            // them twice; keep the uncertain rest for the user to check.
            if !confirmedText.isEmpty {
                removeTyped(confirmedText)
                lastHeardTranscript = nil
            }
            if e.mayHaveTyped || typedCount > 0 {
                lastSentCount = text.count
                lastSentGeneration = generation
            }
            let note = confirmedText.isEmpty ? "" :
                " The first \(confirmedText.count) characters were typed and removed from the box."
            error = e.message + note
            statusLine = ""
        } catch {
            if !confirmedText.isEmpty { removeTyped(confirmedText) }
            self.error = error.localizedDescription
            statusLine = ""
        }
    }

    /// Removes what was just typed from the box, keeping anything the user
    /// added or changed while the bridge was typing.
    private func removeTyped(_ sent: String) {
        if transcript == sent {
            transcript = ""
        } else if transcript.hasPrefix(sent) {
            transcript = String(transcript.dropFirst(sent.count))
                .trimmingCharacters(in: .whitespaces)
        } else {
            statusLine = "Typed. Your edits made while sending are kept."
        }
    }

    private func saveDraft() {
        ProtectedStore.write("draft.txt", keepDrafts && !clinicalSafety ? transcript : "")
    }

    func undo() async {
        guard phase == .idle, link.isConnected else { return }
        // After a reconnect the computer's focus may be somewhere else entirely.
        guard lastSentGeneration == link.connectionGeneration else {
            lastSentCount = 0
            error = "The bridge reconnected since that send, so Undo is off: it could erase text in another window."
            return
        }
        phase = .sending
        statusLine = "Undoing…"
        defer { phase = .idle }
        do {
            try await link.undo(characters: lastSentCount)
            lastSentCount = 0
            statusLine = "Undone"
        } catch {
            self.error = error.localizedDescription
            statusLine = ""
        }
    }

    func clear() {
        cancelSendCountdown()
        transcript = ""
        lastHeardTranscript = nil
        statusLine = ""
    }

    // MARK: Bridge Firmware OTA

    func updateBridgeFirmware() async {
        if case .updating = otaState { return }
        guard let url = Config.bundledFirmwareURL, let data = try? Data(contentsOf: url) else {
            otaState = .failed("Bundled firmware image not found")
            return
        }
        otaState = .updating(0)
        do {
            try await link.updateFirmware(data) { [weak self] p in
                self?.otaState = .updating(p)
            }
            otaState = .succeeded
        } catch {
            otaState = .failed(error.localizedDescription)
        }
    }
}

/// What the confirm prompt shows: where the text goes and what will not survive.
struct SendConfirmation: Equatable {
    let destination: String
    let characters: Int
    let untypable: [String]
}
