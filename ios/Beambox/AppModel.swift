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
    @Published var transcript: String = UserDefaults.standard.string(forKey: "draft") ?? "" {
        didSet { UserDefaults.standard.set(transcript, forKey: "draft") }
    }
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
    @AppStorage("vocabulary") var vocabulary = ""
    @AppStorage("beamSize") var beamSize = 1
    @AppStorage("correctionsData") private var correctionsData = ""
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

    init() {
        corrections = Corrections.decode(correctionsData)
        recorder.onInterrupted = { [weak self] in
            Task { @MainActor [weak self] in
                await self?.stopRecording()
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

    private func stopRecording(fromSilence: Bool = false) async {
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

        if producedText, (autoSend || fromSilence), link.isConnected {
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

    func cancelSendCountdown() {
        sendDelayTask?.cancel()
        sendDelayTask = nil
        if sendCountdown != nil {
            sendCountdown = nil
            statusLine = "Send cancelled"
        }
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
        if sendDelaySeconds > 0 {
            let task = Task { [weak self] in
                guard let self else { return }
                for remaining in stride(from: self.sendDelaySeconds, through: 1, by: -1) {
                    self.sendCountdown = remaining
                    self.statusLine = "Sending in \(remaining) s…"
                    try? await Task.sleep(for: .seconds(1))
                    if Task.isCancelled { return }
                }
                self.sendCountdown = nil
                self.sendDelayTask = nil
                await self.performSend()
            }
            sendDelayTask = task
            await task.value
            return
        }
        await performSend()
    }

    private func performSend() async {
        let text = transcript
        guard !text.isEmpty, phase == .idle, link.isConnected else { return }
        phase = .sending
        statusLine = "Sending…"
        defer { phase = .idle }
        let configured = await link.applySettings(
            os: hostOS,
            keyDelayMs: keyDelayMs,
            pressEnter: pressEnter,
            target: outputTarget,
            layout: hostLayout,
            pasteChar: pasteChar.first
        )
        guard configured else {
            error = "Could not configure the bridge"
            statusLine = ""
            return
        }
        do {
            try await link.send(text) { [weak self] p in
                self?.statusLine = p < 1 ? "Sending… \(Int(p * 100))%" : "Typing…"
            }
            learnCorrections(from: text)
            lastHeardTranscript = nil
            lastSentCount = text.count
            transcript = ""
            statusLine = "Typed \(text.count) characters"
        } catch let e as BridgeError {
            // Keep the text: the user may want to fix and resend it.
            if e.mayHaveTyped { lastSentCount = text.count }
            error = e.message
            statusLine = ""
        } catch {
            self.error = error.localizedDescription
            statusLine = ""
        }
    }

    func undo() async {
        guard phase == .idle, link.isConnected else { return }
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
