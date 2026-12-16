import SwiftUI
import UIKit

/// The Beambox palette, shared with the website and the Android app
/// (android/.../ui/BeamboxTheme.kt): tomato, sun yellow and ink black, with teal
/// for "ready" and a sharp red for recording and errors. Keep the two in step.
enum Brand {
    static let tomato = Color(hex: 0xFF5436)
    static let sun = Color(hex: 0xFFD23F)
    static let ink = Color(hex: 0x15161A)
    static let teal = Color(hex: 0x1FAE9C)
    static let alarm = Color(hex: 0xE8251A)
    static let amber = Color(hex: 0xF2B200)
    static let blue = Color(hex: 0x2B6CB0)
    /// Card fill: warm sand in light mode, Android's surfaceVariant in dark.
    static let sand = Color(light: 0xF5F2EC, dark: 0x23242B)
}

extension Color {
    init(hex: UInt32) {
        self.init(
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255
        )
    }

    init(light: UInt32, dark: UInt32) {
        self.init(UIColor { traits in
            UIColor(Color(hex: traits.userInterfaceStyle == .dark ? dark : light))
        })
    }
}

extension View {
    /// Every screen's top bar is the tomato band from the website, in both themes,
    /// with ink title and buttons (as on Android).
    func brandNavigationBar() -> some View {
        self
            .toolbarBackground(Brand.tomato, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
            .toolbarColorScheme(.light, for: .navigationBar)
    }
}
