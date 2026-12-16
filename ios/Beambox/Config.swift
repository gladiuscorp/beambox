import Foundation

enum Config {
    /// Where models download from, e.g. "https://models.example.com/beambox". Files sit
    /// under whisper/, parakeet/ and medasr/ (tools/stage_model_host.py builds the folder).
    /// Blank: Whisper comes from its pinned Hugging Face revision. Keep in step with
    /// `beamboxModelBaseUrl` in android/gradle.properties.
    static let modelBaseURL = ""

    /// Version of the bundled ESP32-S3 firmware image (matches BMB_FW_VERSION in protocol.h).
    static let bundledFirmwareVersion = 2

    static var bundledFirmwareURL: URL? {
        Bundle.main.url(forResource: "Beambox.ino", withExtension: "bin")
    }
}
