import Foundation

enum Config {
    /// Where models download from, e.g. "https://models.example.com/beambox". Files sit
    /// under whisper/, parakeet/ and medasr/ (tools/stage_model_host.py builds the folder).
    /// Blank: Whisper comes from its pinned Hugging Face revision. Keep in step with
    /// `beamboxModelBaseUrl` in android/gradle.properties.
    static let modelBaseURL = ""

    static var bundledFirmwareURL: URL? {
        Bundle.main.url(forResource: "Beambox.ino", withExtension: "bin")
    }

    /// Version of the bundled bridge image, read from the image itself (its
    /// "BEAMBOX_FW_VERSION=n;" tag), so the label can never drift from the bytes.
    /// 0 when no image is bundled. tools/build_firmware.sh puts the signed image here.
    static let bundledFirmwareVersion: Int = {
        guard let url = bundledFirmwareURL, let data = try? Data(contentsOf: url) else { return 0 }
        return firmwareVersion(in: data) ?? 0
    }()

    static func firmwareVersion(in data: Data) -> Int? {
        let prefix = Array("BEAMBOX_FW_VERSION=".utf8)
        let bytes = [UInt8](data)
        guard bytes.count > prefix.count else { return nil }
        var i = 0
        while i + prefix.count < bytes.count {
            if bytes[i] == prefix[0], Array(bytes[i..<(i + prefix.count)]) == prefix {
                var j = i + prefix.count
                var value = 0
                var digits = 0
                while j < bytes.count, bytes[j] >= 0x30, bytes[j] <= 0x39, digits < 6 {
                    value = value * 10 + Int(bytes[j] - 0x30); j += 1; digits += 1
                }
                if digits > 0, j < bytes.count, bytes[j] == 0x3B { return value }
            }
            i += 1
        }
        return nil
    }
}
