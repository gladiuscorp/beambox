import SwiftUI

private struct Page {
    let icon: String
    let title: String
    let body: String
}

private let pages = [
    Page(icon: "keyboard", title: "Type with your voice",
         body: "Beambox turns what you say into text and types it into your computer, wherever your cursor is. Speech is recognized on this iPhone; your voice is never uploaded."),
    Page(icon: "cable.connector", title: "You need a Beambox bridge",
         body: "The bridge is a small USB board that plugs into your computer and acts as a keyboard. It works with any app and needs no software on the computer. Use the port labelled USB, not UART."),
    Page(icon: "arrow.down.circle", title: "Download a speech model",
         body: "Open Settings and pick a model. Small English (190 MB) is a good start; larger models are more accurate but slower. Use Wi-Fi and keep Beambox open until it finishes."),
    Page(icon: "dot.radiowaves.left.and.right", title: "Pair the bridge",
         body: "Tap the connection chip at the top, choose your bridge, and enter its six-digit passkey when iOS asks. To see the passkey, plug the bridge's COM port into a computer, open the web installer's Logs & Console and press BOOT. After that it reconnects by itself. The chip reads Ready when the bridge is paired and plugged into a computer."),
    Page(icon: "mic.fill", title: "Dictate and send",
         body: "Tap Dictate, speak, then tap Stop. Fix anything you like, then tap Send. Say “period”, “comma” or “new line” for punctuation. Always read the text before you send it."),
]

/// Shown once on first launch, and again from Settings on request.
struct TutorialView: View {
    let onDone: () -> Void
    @State private var index = 0

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Spacer()
                if index < pages.count - 1 { Button("Skip", action: onDone) }
            }
            .frame(height: 44)

            TabView(selection: $index) {
                ForEach(pages.indices, id: \.self) { i in
                    VStack(spacing: 24) {
                        Spacer()
                        Image(systemName: pages[i].icon)
                            .font(.system(size: 44))
                            .foregroundStyle(Color.accentColor)
                            .frame(width: 96, height: 96)
                            .background(Color.accentColor.opacity(0.15), in: Circle())
                        Text(pages[i].title).font(.title2.bold()).multilineTextAlignment(.center)
                        Text(pages[i].body)
                            .multilineTextAlignment(.center)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    .padding(.horizontal, 8)
                    .tag(i)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .always))
            .indexViewStyle(.page(backgroundDisplayMode: .always))

            HStack {
                Button("Back") { withAnimation { index -= 1 } }.disabled(index == 0)
                Spacer()
                Button(index == pages.count - 1 ? "Get started" : "Next") {
                    if index == pages.count - 1 { onDone() } else { withAnimation { index += 1 } }
                }
                .buttonStyle(.borderedProminent)
            }
            .padding(.vertical)
        }
        .padding(.horizontal, 24)
    }
}
