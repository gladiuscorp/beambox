import AVFoundation

/// Energy gate for pause detection; never learns the speaker as background noise.
/// Mirrors Android's SpeechActivityDetector.kt.
final class SpeechActivityDetector {
    private var noiseFloor: Float = 0.001

    func reset() { noiseFloor = 0.001 }

    func isSpeech(rms: Float) -> Bool {
        let speaking = rms > max(0.003, noiseFloor * 3)
        if !speaking {
            let weight: Float = rms < noiseFloor ? 0.1 : 0.005
            noiseFloor += weight * (rms - noiseFloor)
        }
        return speaking
    }
}

/// 16 kHz mono capture, the only rate Whisper accepts. The microphone runs at
/// its own rate, so each buffer is converted as it arrives.
final class Recorder {
    static let sampleRate = 16_000.0
    /// Matches the Android limit: recordings stop after fifteen minutes.
    static let maxSeconds = 15 * 60

    private let engine = AVAudioEngine()
    private let lock = NSLock()
    private var samples: [Float] = []
    private var level: Float = 0
    private var detector = SpeechActivityDetector()
    private var heardSpeech = false
    private var lastSpeechSample = 0
    private var observers: [NSObjectProtocol] = []
    private(set) var isRecording = false

    /// Called on the main queue if an audio interruption (call, Siri, route change) ends capture.
    var onInterrupted: (() -> Void)?

    /// Loudness of recent audio, 0…1, for the level meter.
    var currentLevel: Float { lock.withLock { level } }
    var duration: TimeInterval { lock.withLock { Double(samples.count) / Self.sampleRate } }

    /// Seconds of trailing silence since speech was last detected, or nil if no speech yet.
    var trailingSilence: TimeInterval? {
        lock.withLock {
            guard heardSpeech else { return nil }
            return Double(max(0, samples.count - lastSpeechSample)) / Self.sampleRate
        }
    }

    /// Returns up to the most recent `seconds` of captured audio for live preview.
    func snapshot(lastSeconds: Double) -> [Float] {
        let maxSamples = Int(lastSeconds * Self.sampleRate)
        return lock.withLock {
            guard !samples.isEmpty else { return [] }
            if samples.count <= maxSamples { return samples }
            return Array(samples[(samples.count - maxSamples)...])
        }
    }

    static func requestPermission() async -> Bool {
        await AVAudioApplication.requestRecordPermission()
    }

    func start() throws {
        let session = AVAudioSession.sharedInstance()
        // Measurement mode turns off automatic gain, matching how Android records.
        try session.setCategory(.record, mode: .measurement)
        try session.setActive(true)

        lock.withLock {
            samples.removeAll(keepingCapacity: true)
            level = 0
            detector.reset()
            heardSpeech = false
            lastSpeechSample = 0
        }
        let input = engine.inputNode
        input.removeTap(onBus: 0)
        let inputFormat = input.outputFormat(forBus: 0)
        guard inputFormat.sampleRate > 0, inputFormat.channelCount > 0,
              let target = AVAudioFormat(
                  commonFormat: .pcmFormatFloat32, sampleRate: Self.sampleRate, channels: 1, interleaved: false
              ), let converter = AVAudioConverter(from: inputFormat, to: target) else {
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            throw RecorderError.unsupportedInput
        }

        input.installTap(onBus: 0, bufferSize: 4096, format: inputFormat) { [weak self] buffer, _ in
            self?.append(buffer, converter: converter, target: target)
        }
        engine.prepare()
        do {
            try engine.start()
        } catch {
            input.removeTap(onBus: 0)
            try? session.setActive(false, options: .notifyOthersOnDeactivation)
            throw error
        }
        isRecording = true
        installObservers()
    }

    private func installObservers() {
        removeObservers()
        let nc = NotificationCenter.default
        let interrupted = nc.addObserver(
            forName: AVAudioSession.interruptionNotification, object: AVAudioSession.sharedInstance(), queue: .main
        ) { [weak self] note in
            let typeVal = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            if typeVal == AVAudioSession.InterruptionType.began.rawValue {
                self?.onInterrupted?()
            }
        }
        let configChanged = nc.addObserver(
            forName: .AVAudioEngineConfigurationChange, object: engine, queue: .main
        ) { [weak self] _ in
            self?.onInterrupted?()
        }
        observers = [interrupted, configChanged]
    }

    private func removeObservers() {
        let nc = NotificationCenter.default
        for o in observers { nc.removeObserver(o) }
        observers.removeAll()
    }

    private func append(_ buffer: AVAudioPCMBuffer, converter: AVAudioConverter, target: AVAudioFormat) {
        let ratio = target.sampleRate / buffer.format.sampleRate
        let capacity = AVAudioFrameCount(Double(buffer.frameLength) * ratio) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: capacity) else { return }
        var supplied = false
        var error: NSError?
        converter.convert(to: out, error: &error) { _, status in
            if supplied { status.pointee = .noDataNow; return nil }
            supplied = true
            status.pointee = .haveData
            return buffer
        }
        guard error == nil, let data = out.floatChannelData?[0] else { return }
        let chunk = UnsafeBufferPointer(start: data, count: Int(out.frameLength))
        var peak: Float = 0
        var sumSq: Float = 0
        for s in chunk {
            let a = abs(s)
            if a > peak { peak = a }
            sumSq += s * s
        }
        let rms = chunk.isEmpty ? 0 : sqrt(sumSq / Float(chunk.count))
        lock.withLock {
            guard samples.count < Int(Self.sampleRate) * Self.maxSeconds else { return }
            samples.append(contentsOf: chunk)
            level = min(1, peak * 2)
            if detector.isSpeech(rms: rms) {
                heardSpeech = true
                lastSpeechSample = samples.count
            }
        }
    }

    /// Stops and returns everything recorded.
    func stop() -> [Float] {
        removeObservers()
        if isRecording {
            engine.inputNode.removeTap(onBus: 0)
            engine.stop()
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
        isRecording = false
        return lock.withLock { samples }
    }
}

enum RecorderError: LocalizedError {
    case unsupportedInput
    var errorDescription: String? { "This microphone's audio format is not supported" }
}
