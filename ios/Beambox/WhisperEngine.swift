import Foundation
import os
import whisper

private final class CancelFlag: @unchecked Sendable {
    private let lock = OSAllocatedUnfairLock(initialState: false)
    func set(_ value: Bool) { lock.withLock { $0 = value } }
    func get() -> Bool { lock.withLock { $0 } }
}

/// Owns one whisper.cpp context. Loading a model takes seconds and hundreds of
/// MB, so the context stays alive between dictations and is only rebuilt when
/// the selected model changes. An actor keeps every call off the main thread
/// and one at a time, which whisper.cpp requires.
actor WhisperEngine {
    private var context: OpaquePointer?
    private var loadedPath: String?
    /// Read by whisper.cpp's abort callback from its worker thread.
    private let cancelFlag = CancelFlag()

    deinit {
        if let context { whisper_free(context) }
    }

    var isLoaded: Bool { context != nil }

    func load(_ file: URL) throws {
        if loadedPath == file.path, context != nil { return }
        unload()
        var params = whisper_context_default_params()
        #if targetEnvironment(simulator)
        params.use_gpu = false   // the simulator's Metal cannot run ggml's kernels
        #else
        params.use_gpu = true
        #endif
        params.flash_attn = true
        guard let ctx = whisper_init_from_file_with_params(file.path, params) else {
            throw WhisperError.loadFailed(file.lastPathComponent)
        }
        context = ctx
        loadedPath = file.path
    }

    func unload(ifPathMatches path: String? = nil) {
        if let path, loadedPath != path { return }
        if let context { whisper_free(context) }
        context = nil
        loadedPath = nil
    }

    /// Cancels a transcription in progress. Safe from any thread.
    nonisolated func cancel() { cancelFlag.set(true) }

    /// Transcribes 16 kHz mono samples. Same decoding settings as the Android app.
    func transcribe(
        _ pcm: [Float], language: String, prompt: String?, beamSize: Int, audioCtx: Int? = nil
    ) throws -> String {
        guard let context else { throw WhisperError.notLoaded }
        cancelFlag.set(false)

        let beam = beamSize > 1
        var p = whisper_full_default_params(beam ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY)
        if beam { p.beam_search.beam_size = Int32(beamSize) }
        p.n_threads = Int32(max(1, min(6, ProcessInfo.processInfo.activeProcessorCount - 2)))
        p.translate = false
        p.no_timestamps = false     // keeps >30 s audio aligned across windows
        p.print_progress = false
        p.print_realtime = false
        p.print_timestamps = false
        p.print_special = false
        p.single_segment = false
        p.suppress_nst = true       // no "(keyboard clacking)" artifacts
        p.suppress_blank = true
        p.no_speech_thold = 0.6
        p.entropy_thold = 2.4
        p.temperature = 0
        p.temperature_inc = 0.2
        p.detect_language = false
        // Trim encoder context for short utterances (matching Android) so a 3s
        // dictation does not pay the full 30s padding cost.
        if let audioCtx, audioCtx > 0 {
            p.audio_ctx = Int32(audioCtx)
        } else {
            let seconds = Double(pcm.count) / Recorder.sampleRate
            let neededCtx = Int(seconds / 30.0 * 1500.0) + 300
            if neededCtx < 1500 {
                p.audio_ctx = Int32(max(512, neededCtx))
            }
        }
        p.abort_callback = { userData in
            guard let userData else { return false }
            return Unmanaged<CancelFlag>.fromOpaque(userData).takeUnretainedValue().get()
        }
        p.abort_callback_user_data = Unmanaged.passUnretained(cancelFlag).toOpaque()

        let status: Int32 = language.withCString { lang in
            p.language = lang
            let run: (UnsafePointer<CChar>?) -> Int32 = { promptPtr in
                p.initial_prompt = promptPtr
                return pcm.withUnsafeBufferPointer { samples in
                    whisper_full(context, p, samples.baseAddress, Int32(samples.count))
                }
            }
            if let prompt, !prompt.isEmpty {
                return prompt.withCString { run($0) }
            }
            return run(nil)
        }
        if status != 0 {
            if cancelFlag.get() { return "" }
            throw WhisperError.transcriptionFailed
        }

        var parts: [String] = []
        for i in 0..<whisper_full_n_segments(context) {
            guard let cText = whisper_full_get_segment_text(context, i) else { continue }
            let s = String(cString: cText).trimmingCharacters(in: .whitespacesAndNewlines)
            if !s.isEmpty { parts.append(s) }
        }
        return parts.joined(separator: " ")
    }
}

enum WhisperError: LocalizedError {
    case loadFailed(String), notLoaded, transcriptionFailed
    var errorDescription: String? {
        switch self {
        case .loadFailed(let name): "Could not load \(name)"
        case .notLoaded: "No speech model is loaded"
        case .transcriptionFailed: "Transcription failed"
        }
    }
}
