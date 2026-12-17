import SwiftUI

struct DevicesView: View {
    @EnvironmentObject private var link: BridgeLink
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text(statusText).foregroundStyle(.secondary)
                    if case .connected = link.state {
                        Button("Disconnect") { link.disconnect() }
                        Button("Forget this bridge", role: .destructive) { link.disconnect(forget: true) }
                    }
                }
                Section {
                    if link.found.isEmpty {
                        HStack {
                            if link.state == .scanning { ProgressView() }
                            Text(link.state == .scanning ? "Looking for bridges…" : "No bridges found")
                                .foregroundStyle(.secondary)
                        }
                    }
                    ForEach(link.found) { bridge in
                        Button {
                            link.connect(to: bridge.id)
                        } label: {
                            HStack {
                                Image(systemName: "keyboard")
                                Text(bridge.name)
                                Spacer()
                                if bridge.rssi != 0 {
                                    Text("\(bridge.rssi) dBm").font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                } header: {
                    Text("Nearby bridges")
                } footer: {
                    Text("The first time, iOS asks for the bridge's six-digit passkey. To see it, plug the bridge's COM port into a computer, open the web installer's Logs & Console (or any serial monitor at 115200 baud) and press BOOT: the passkey appears there for two minutes. After that it reconnects by itself.")
                }
            }
            .navigationTitle("Bridge")
            .brandNavigationBar()
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.tint(Brand.ink) }
                ToolbarItem(placement: .topBarLeading) {
                    Button("Scan") { link.startScan() }.tint(Brand.ink).disabled(link.state == .scanning)
                }
            }
            .onAppear {
                if link.state == .disconnected || link.state == .waiting { link.startScan() }
                else if case .error = link.state { link.startScan() }
            }
            .onDisappear { link.stopScan() }
            .onChange(of: link.isConnected) { _, connected in if connected { dismiss() } }
        }
    }

    private var statusText: String {
        switch link.state {
        case .bluetoothOff: "Bluetooth is off or not allowed for Beambox."
        case .disconnected: "Not connected."
        case .scanning: "Searching for bridges…"
        case .connecting: "Connecting…"
        case .pairing: "Pairing — enter the bridge's passkey if iOS asks."
        case .waiting: "Waiting for your bridge to come in range."
        case .connected(let name, _, _, _, _, _): "Connected to \(name)."
        case .error(let message): message
        }
    }
}
