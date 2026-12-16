import CryptoKit
import Foundation

/// Downloads Whisper models into Application Support and checks every byte
/// against the pinned size and SHA-256 before native code is allowed to read it.
@MainActor
final class ModelStore: NSObject, ObservableObject {
    enum State: Equatable {
        case absent, downloading(Double), present, failed(String)
    }

    @Published private(set) var states: [WhisperModel: State] = [:]

    private var session: URLSession!
    private var tasks: [Int: WhisperModel] = [:]

    let directory: URL = {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("models", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var url = dir
        // Hundreds of MB that can be downloaded again: keep them out of iCloud backups.
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
        return dir
    }()

    override init() {
        super.init()
        session = URLSession(configuration: .default, delegate: self, delegateQueue: .main)
        for model in WhisperModel.allCases {
            states[model] = isPresent(model) ? .present : .absent
        }
    }

    func file(for model: WhisperModel) -> URL { directory.appendingPathComponent(model.fileName) }

    func isPresent(_ model: WhisperModel) -> Bool {
        let size = (try? FileManager.default.attributesOfItem(atPath: file(for: model).path)[.size] as? Int64) ?? nil
        return size == model.bytes
    }

    var activeDownload: WhisperModel? {
        states.first { if case .downloading = $0.value { true } else { false } }?.key
    }

    func download(_ model: WhisperModel) {
        guard activeDownload == nil, !isPresent(model) else { return }
        let needed = model.bytes + 64 * 1024 * 1024
        if let free = try? directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            .volumeAvailableCapacityForImportantUsage, free < needed {
            states[model] = .failed("Not enough storage; free at least \(needed / 1_000_000) MB")
            return
        }
        let task = session.downloadTask(with: model.url)
        tasks[task.taskIdentifier] = model
        states[model] = .downloading(0)
        task.resume()
    }

    func cancelDownloads() {
        session.getAllTasks { $0.forEach { $0.cancel() } }
    }

    func delete(_ model: WhisperModel) {
        try? FileManager.default.removeItem(at: file(for: model))
        states[model] = .absent
    }

    // MARK: Importing files the user already has

    /// Installs Whisper model files picked in the Files app (e.g. from Downloads),
    /// whatever they are named. Each is copied aside and identified by its SHA-256;
    /// only an exact match for a known model is moved into place. Returns a
    /// sentence for the user.
    func importFiles(_ urls: [URL]) async -> String {
        let directory = self.directory
        let results = await Task.detached(priority: .userInitiated) {
            urls.map { url -> (String, WhisperModel?) in
                (url.lastPathComponent, Self.importOne(url, into: directory))
            }
        }.value
        var installed: [String] = []
        var refused: [String] = []
        for (name, model) in results {
            if let model {
                states[model] = .present
                installed.append(model.label)
            } else {
                refused.append(name)
            }
        }
        var parts: [String] = []
        if !installed.isEmpty { parts.append("Installed \(installed.joined(separator: ", "))") }
        if !refused.isEmpty {
            parts.append("Not a Whisper model this app knows: \(refused.joined(separator: ", ")). "
                + "MedASR and Parakeet run on Android only for now.")
        }
        return parts.isEmpty ? "Nothing imported" : parts.joined(separator: ". ")
    }

    nonisolated private static func importOne(_ url: URL, into directory: URL) -> WhisperModel? {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let part = directory.appendingPathComponent("import-\(UUID().uuidString).part")
        defer { try? FileManager.default.removeItem(at: part) }
        do {
            try FileManager.default.copyItem(at: url, to: part)
            let handle = try FileHandle(forReadingFrom: part)
            var hasher = SHA256()
            var total: Int64 = 0
            while let chunk = try handle.read(upToCount: 1 << 20), !chunk.isEmpty {
                hasher.update(data: chunk)
                total += Int64(chunk.count)
            }
            try? handle.close()
            let digest = hasher.finalize().map { String(format: "%02x", $0) }.joined()
            guard let model = WhisperModel.allCases.first(where: { $0.sha256 == digest && $0.bytes == total }) else {
                return nil
            }
            try verify(part, model: model)   // also checks the GGML header
            let target = directory.appendingPathComponent(model.fileName)
            try? FileManager.default.removeItem(at: target)
            try FileManager.default.moveItem(at: part, to: target)
            return model
        } catch {
            return nil
        }
    }

    /// Moves a finished download into place only if it is exactly the pinned file.
    nonisolated private static func verify(_ temp: URL, model: WhisperModel) throws {
        let handle = try FileHandle(forReadingFrom: temp)
        defer { try? handle.close() }
        var hasher = SHA256()
        var total: Int64 = 0
        var header = Data()
        while let chunk = try handle.read(upToCount: 1 << 20), !chunk.isEmpty {
            if header.count < 4 { header.append(chunk.prefix(4 - header.count)) }
            hasher.update(data: chunk)
            total += Int64(chunk.count)
        }
        guard total == model.bytes else {
            throw DownloadError("Unexpected size for \(model.label) (\(total) of \(model.bytes) bytes)")
        }
        let digest = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        guard digest == model.sha256 else { throw DownloadError("Model checksum failed; please retry") }
        guard header == Data([0x6C, 0x6D, 0x67, 0x67]) else {
            throw DownloadError("Downloaded file is not a Whisper model")
        }
    }
}

extension ModelStore: URLSessionDownloadDelegate {
    nonisolated func urlSession(
        _ session: URLSession, downloadTask: URLSessionDownloadTask,
        didWriteData _: Int64, totalBytesWritten: Int64, totalBytesExpectedToWrite _: Int64
    ) {
        MainActor.assumeIsolated {
            guard let model = tasks[downloadTask.taskIdentifier] else { return }
            states[model] = .downloading(Double(totalBytesWritten) / Double(model.bytes))
        }
    }

    nonisolated func urlSession(
        _ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL
    ) {
        // The temporary file is deleted when this returns, so verify and move it now.
        MainActor.assumeIsolated {
            guard let model = tasks[downloadTask.taskIdentifier] else { return }
            if let http = downloadTask.response as? HTTPURLResponse, http.statusCode != 200 {
                states[model] = .failed("Download failed (HTTP \(http.statusCode))")
                return
            }
            // Hashing hundreds of MB takes seconds: park the file, check it off
            // the main thread, and only then give it the name the app loads.
            let target = file(for: model)
            let part = target.appendingPathExtension("part")
            do {
                try? FileManager.default.removeItem(at: part)
                try FileManager.default.moveItem(at: location, to: part)
            } catch {
                states[model] = .failed(error.localizedDescription)
                return
            }
            states[model] = .downloading(1)
            Task.detached(priority: .utility) {
                let result = Result { try Self.verify(part, model: model) }
                await MainActor.run {
                    do {
                        try result.get()
                        try? FileManager.default.removeItem(at: target)
                        try FileManager.default.moveItem(at: part, to: target)
                        self.states[model] = .present
                    } catch {
                        try? FileManager.default.removeItem(at: part)
                        self.states[model] = .failed(error.localizedDescription)
                    }
                }
            }
        }
    }

    nonisolated func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        MainActor.assumeIsolated {
            guard let model = tasks.removeValue(forKey: task.taskIdentifier) else { return }
            if let error, case .downloading = states[model] {
                let cancelled = (error as? URLError)?.code == .cancelled
                states[model] = cancelled ? .absent : .failed(error.localizedDescription)
            }
        }
    }

    /// Model files are parsed by native code: never follow a redirect off HTTPS.
    nonisolated func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(request.url?.scheme == "https" ? request : nil)
    }
}

struct DownloadError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
