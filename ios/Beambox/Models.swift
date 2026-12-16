import Foundation

/// Whisper GGML weights, downloaded on first use. Mirrors WhisperModel in the
/// Android ModelStore.kt, with the same files, sizes and SHA-256 digests.
enum WhisperModel: String, CaseIterable, Identifiable, Codable {
    case tiny, base, baseEn = "base_en", small, smallEn = "small_en", medium
    case largeV3Turbo = "large_v3_turbo"

    var id: String { rawValue }

    var label: String {
        switch self {
        case .tiny: "Tiny"
        case .base: "Base Multilingual"
        case .baseEn: "Base English"
        case .small: "Small Multilingual"
        case .smallEn: "Small English"
        case .medium: "Medium Multilingual"
        case .largeV3Turbo: "Large v3 Turbo"
        }
    }

    var fileName: String {
        switch self {
        case .tiny: "ggml-tiny-q5_1.bin"
        case .base: "ggml-base-q5_1.bin"
        case .baseEn: "ggml-base.en-q5_1.bin"
        case .small: "ggml-small-q5_1.bin"
        case .smallEn: "ggml-small.en-q5_1.bin"
        case .medium: "ggml-medium-q5_0.bin"
        case .largeV3Turbo: "ggml-large-v3-turbo-q5_0.bin"
        }
    }

    var bytes: Int64 {
        switch self {
        case .tiny: 32_152_673
        case .base: 59_707_625
        case .baseEn: 59_721_011
        case .small: 190_085_487
        case .smallEn: 190_098_681
        case .medium: 539_212_467
        case .largeV3Turbo: 574_041_195
        }
    }

    var sha256: String {
        switch self {
        case .tiny: "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"
        case .base: "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"
        case .baseEn: "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f"
        case .small: "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
        case .smallEn: "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30"
        case .medium: "19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f"
        case .largeV3Turbo: "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2"
        }
    }

    var blurb: String {
        switch self {
        case .tiny: "32 MB · fastest · rough"
        case .base: "60 MB · quick · every listed language"
        case .baseEn: "60 MB · quick · English"
        case .small: "190 MB · accurate · multilingual"
        case .smallEn: "190 MB · recommended for English"
        case .medium: "539 MB · slower · strong multilingual accuracy"
        case .largeV3Turbo: "574 MB · strongest · multilingual · newest iPhones"
        }
    }

    var englishOnly: Bool { self == .baseEn || self == .smallEn }

    var supportsLive: Bool {
        switch self {
        case .tiny, .base, .baseEn, .small, .smallEn: true
        case .medium, .largeV3Turbo: false
        }
    }

    var supportsFinal: Bool {
        switch self {
        case .small, .smallEn, .medium, .largeV3Turbo: true
        case .tiny, .base, .baseEn: false
        }
    }

    func supports(language: String) -> Bool { !englishOnly || language == "en" }

    var url: URL {
        let base = Config.modelBaseURL.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if !base.isEmpty { return URL(string: "\(base)/whisper/\(fileName)")! }
        return URL(string:
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/\(fileName)"
        )!
    }

    static func defaultModel(for language: String) -> WhisperModel {
        language == "en" ? .smallEn : .small
    }

    static func defaultLiveModel(for language: String) -> WhisperModel {
        language == "en" ? .baseEn : .base
    }
}

/// Languages offered for dictation, as Whisper language codes.
let dictationLanguages: [(code: String, name: String)] = [
    ("auto", "Detect automatically"),
    ("en", "English"), ("es", "Spanish"), ("fr", "French"), ("de", "German"),
    ("it", "Italian"), ("pt", "Portuguese"), ("nl", "Dutch"), ("pl", "Polish"),
    ("ru", "Russian"), ("uk", "Ukrainian"), ("tr", "Turkish"), ("ar", "Arabic"),
    ("hi", "Hindi"), ("zh", "Chinese"), ("ja", "Japanese"), ("ko", "Korean"),
]
