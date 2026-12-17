import CoreBluetooth
import CryptoKit
import Foundation

/// Mirrors firmware/Beambox/protocol.h and the Android BeamboxLink.kt — keep all three in step.
enum Proto {
    static let service = CBUUID(string: "6b1d0001-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    static let text = CBUUID(string: "6b1d0002-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    static let ctl = CBUUID(string: "6b1d0003-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    static let stat = CBUUID(string: "6b1d0004-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    static let ota = CBUUID(string: "6b1d0005-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    static let fwver = CBUUID(string: "6b1d0006-8f2a-4a1e-9c5b-2f7d3e4a5b60")

    static let begin: UInt8 = 0x01, commit: UInt8 = 0x02, abort: UInt8 = 0x03
    static let setOS: UInt8 = 0x04, setDelay: UInt8 = 0x05, setEnter: UInt8 = 0x06
    static let ping: UInt8 = 0x07, undo: UInt8 = 0x08, setAlt: UInt8 = 0x09
    static let setTarget: UInt8 = 0x0A, setPaste: UInt8 = 0x0B, setLayout: UInt8 = 0x0C
    static let backspace: UInt8 = 0x0D, listening: UInt8 = 0x0E
    static let otaBegin: UInt8 = 0x10, otaCommit: UInt8 = 0x11, otaAbort: UInt8 = 0x12

    static let fUsbReady: UInt8 = 0x01, fHostAwake: UInt8 = 0x02, fHidBound: UInt8 = 0x04
    static let fBleHost: UInt8 = 0x08, fTargetBle: UInt8 = 0x10

    static let stIdle: UInt8 = 0x00, stTyping: UInt8 = 0x02, stError: UInt8 = 0xFF

    static let resultOK = 0x00, resultOverflow = 0x02, resultNoUsb = 0x03, resultDropped = 0x04
    static let resultBusy = 0x05, resultNothing = 0x06
    static let resultOtaFail = 0x07, resultOtaHash = 0x08
    static let resultOtaSig = 0x09, resultOtaOld = 0x0A, resultHostLost = 0x0B

    /// In the TEXT stream: Shift+Enter, a line break that does not submit (firmware 4+).
    static let softBreak: Character = "\u{15}"
    static let softBreakMinFirmware = 4

    static let maxTextBytes = 8192
}

/// How ready the computer is for text. USB HID has no notion of input focus,
/// so "bound" (the OS keyboard driver is talking to the bridge) is the most
/// the hardware can honestly claim.
enum HostState: Equatable {
    case noUsb, asleep, awake, bound, bluetoothHost
    var isReady: Bool { self == .bound || self == .awake || self == .bluetoothHost }
}

enum HostOS: Int, CaseIterable, Identifiable, Codable {
    case mac = 0, windows = 1, linux = 2
    var id: Int { rawValue }
    var label: String { ["Mac", "Windows", "Linux"][rawValue] }
}

enum OutputTarget: Int, CaseIterable, Identifiable, Codable {
    case usb = 0, bluetooth = 1
    var id: Int { rawValue }
    var label: String { self == .usb ? "USB cable" : "Bluetooth" }
}

enum HostLayout: Int, CaseIterable, Identifiable, Codable {
    case us = 0, uk = 1
    var id: Int { rawValue }
    var label: String { self == .us ? "US" : "UK" }
}

enum LinkState: Equatable {
    case bluetoothOff, disconnected, scanning, connecting, pairing, waiting
    case connected(
        name: String,
        host: HostState,
        undoable: Int,
        compatible: Bool,
        firmwareVersion: Int? = nil,
        supportsOta: Bool = false
    )
    case error(String)
}

struct StatusFrame {
    let state: UInt8
    let host: HostState
    let undoable: Int
    let result: Int
    let transaction: Int
    let supportsTransactions: Bool

    init?(_ data: Data) {
        let b = [UInt8](data)
        guard b.count >= 6 else { return nil }
        let flags = b[1]
        if flags & Proto.fTargetBle != 0 {
            host = flags & Proto.fBleHost != 0 ? .bluetoothHost : .noUsb
        } else if flags & Proto.fHidBound != 0 {
            host = .bound
        } else if flags & Proto.fHostAwake != 0 {
            host = .awake
        } else if flags & Proto.fUsbReady != 0 {
            host = .asleep
        } else {
            host = .noUsb
        }
        state = b[0]
        undoable = Int(b[4]) | Int(b[5]) << 8
        supportsTransactions = b.count >= 9
        result = b.count >= 9 ? Int(b[6]) : 0x01
        transaction = b.count >= 9 ? Int(b[7]) | Int(b[8]) << 8 : 0
    }
}

struct BridgeError: LocalizedError {
    let message: String
    /// The bridge may have typed something; offer Undo rather than a blind retry.
    var mayHaveTyped = false
    var errorDescription: String? { message }
}

struct DiscoveredBridge: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
}

/// A value delivered once, possibly before anyone waits for it, or never (timeout).
@MainActor
private final class OneShot<T> {
    private var continuation: CheckedContinuation<T?, Never>?
    private var timeoutTask: Task<Void, Never>?
    private var early: T??

    func resume(_ value: T?) {
        timeoutTask?.cancel()
        timeoutTask = nil
        if let c = continuation {
            continuation = nil
            c.resume(returning: value)
        } else if early == nil {
            early = .some(value)
        }
    }

    func wait(seconds: Double) async -> T? {
        if let early { return early }
        return await withCheckedContinuation { c in
            continuation = c
            timeoutTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(seconds))
                guard !Task.isCancelled else { return }
                self?.resume(nil)
            }
        }
    }
}

/// Serialises async work on the main actor, like a mutex.
@MainActor
private final class SerialGate {
    private var busy = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func run<T>(_ body: () async -> T) async -> T {
        if busy { await withCheckedContinuation { waiters.append($0) } }
        busy = true
        defer {
            if waiters.isEmpty { busy = false } else { waiters.removeFirst().resume() }
        }
        return await body()
    }
}

/// BLE central for the ESP32-S3 bridge. The bridge requires an encrypted,
/// authenticated link, so iOS shows its own passkey prompt the first time the
/// app writes to it.
@MainActor
final class BridgeLink: NSObject, ObservableObject {
    @Published private(set) var state: LinkState = .disconnected
    @Published private(set) var found: [DiscoveredBridge] = []

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var textChar: CBCharacteristic?
    private var ctlChar: CBCharacteristic?
    private var statChar: CBCharacteristic?
    private var otaChar: CBCharacteristic?
    private var fwverChar: CBCharacteristic?
    private var firmwareVersion: Int?

    private var servicesReady: OneShot<Bool>?
    private var subscribed: OneShot<Bool>?
    private var pendingWrite: (uuid: CBUUID, op: OneShot<Bool>)?
    private var transactionWaiter: (id: Int, result: OneShot<Int>)?
    private var connectionGen = 0
    private let writeGate = SerialGate()
    private let transactionGate = SerialGate()
    private var nextTransaction = 1
    private var configuredDelayMs = 6
    private var userDisconnected = false
    private var lastFrame: StatusFrame?
    /// When the bridge last reported it was typing; while recent, a slow commit is not a timeout.
    private var lastTypingAt = Date.distantPast

    /// Changes on every connect and disconnect. Undo checks it, so a reconnect
    /// (maybe to another computer, another window) never erases anything there.
    var connectionGeneration: Int { connectionGen }
    var connectedFirmwareVersion: Int? { firmwareVersion }

    private static let savedKey = "bridge.identifier"
    private var savedIdentifier: UUID? {
        get { UserDefaults.standard.string(forKey: Self.savedKey).flatMap(UUID.init) }
        set { UserDefaults.standard.set(newValue?.uuidString, forKey: Self.savedKey) }
    }
    var hasSavedBridge: Bool { savedIdentifier != nil }

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: .main)
    }

    var isConnected: Bool { if case .connected = state { true } else { false } }

    // MARK: Scanning

    func startScan() {
        guard central.state == .poweredOn else { state = .bluetoothOff; return }
        found = []
        // A bridge already connected to this iPhone (for example as a keyboard)
        // stops advertising, so list those too.
        for p in central.retrieveConnectedPeripherals(withServices: [Proto.service]) {
            found.append(DiscoveredBridge(id: p.identifier, name: p.name ?? "Beambox", rssi: 0))
        }
        state = .scanning
        central.scanForPeripherals(withServices: [Proto.service])
    }

    func stopScan() {
        if central.state == .poweredOn { central.stopScan() }
        if state == .scanning {
            state = .disconnected
            reconnectSaved()
        }
    }

    // MARK: Connecting

    func connect(to id: UUID) {
        stopScan()
        guard let p = central.retrievePeripherals(withIdentifiers: [id]).first else {
            state = .error("Bridge not found; scan again")
            return
        }
        userDisconnected = false
        savedIdentifier = id
        attach(p)
        state = .connecting
        central.connect(p)
    }

    /// Reconnects to the saved bridge whenever it is in range. iOS keeps a
    /// pending connection open with no timeout, so a bridge switched on later
    /// is picked up at once.
    func reconnectSaved() {
        guard central.state == .poweredOn, !userDisconnected, peripheral == nil || !isConnected,
              let id = savedIdentifier,
              let p = central.retrievePeripherals(withIdentifiers: [id]).first else { return }
        attach(p)
        state = .waiting
        central.connect(p)
    }

    func disconnect(forget: Bool = false) {
        userDisconnected = true
        if forget { savedIdentifier = nil }
        if let peripheral { central.cancelPeripheralConnection(peripheral) }
        reset()
        state = .disconnected
    }

    private func attach(_ p: CBPeripheral) {
        if let old = peripheral, old.identifier != p.identifier {
            central.cancelPeripheralConnection(old)
        }
        peripheral = p
        p.delegate = self
    }

    private func reset() {
        connectionGen &+= 1
        textChar = nil; ctlChar = nil; statChar = nil; otaChar = nil; fwverChar = nil
        firmwareVersion = nil
        servicesReady?.resume(false)
        subscribed?.resume(false)
        pendingWrite?.op.resume(false)
        pendingWrite = nil
        transactionWaiter?.result.resume(0x101)
        transactionWaiter = nil
        lastFrame = nil
    }

    /// Discovers the bridge's characteristics, subscribes to its status, and
    /// makes the first authenticated write — which is what makes iOS pair.
    private func setUp(_ p: CBPeripheral) async {
        let gen = connectionGen
        let services = OneShot<Bool>()
        servicesReady = services
        p.discoverServices([Proto.service])
        guard await services.wait(seconds: 20) == true else {
            if connectionGen == gen { fail("Not a Beambox bridge, or its firmware is incomplete") }
            return
        }
        guard connectionGen == gen else { return }
        guard textChar != nil, ctlChar != nil, let stat = statChar else {
            fail("Not a Beambox bridge, or its firmware is incomplete")
            return
        }
        state = .pairing
        // Generous: the user may be typing the passkey into iOS's prompt.
        let sub = OneShot<Bool>()
        subscribed = sub
        p.setNotifyValue(true, for: stat)
        guard await sub.wait(seconds: 90) == true else {
            if connectionGen == gen { fail("Pairing failed or was cancelled") }
            return
        }
        guard connectionGen == gen else { return }
        guard await control(Proto.ping, timeout: 90) else {
            if connectionGen == gen { fail("Pairing failed or was cancelled") }
            return
        }
        guard connectionGen == gen else { return }
        if case .pairing = state {
            state = .connected(
                name: p.name ?? "Beambox", host: lastFrame?.host ?? .noUsb,
                undoable: lastFrame?.undoable ?? 0, compatible: lastFrame?.supportsTransactions ?? true,
                firmwareVersion: firmwareVersion, supportsOta: otaChar != nil
            )
        }
        if let fw = fwverChar { p.readValue(for: fw) }
    }

    private func fail(_ message: String) {
        if let peripheral { central.cancelPeripheralConnection(peripheral) }
        reset()
        state = .error(message)
    }

    // MARK: Writing

    private func write(
        _ c: CBCharacteristic?, _ bytes: [UInt8], timeout: Double = 5, failOnTimeout: Bool = true
    ) async -> Bool {
        await writeGate.run {
            guard let p = peripheral, let c else { return false }
            let op = OneShot<Bool>()
            pendingWrite = (c.uuid, op)
            p.writeValue(Data(bytes), for: c, type: .withResponse)
            let ok = await op.wait(seconds: timeout)
            if pendingWrite?.op === op { pendingWrite = nil }
            if ok == nil, failOnTimeout { fail("Bridge stopped responding") }
            return ok == true
        }
    }

    private func control(
        _ op: UInt8, _ arg: UInt8? = nil, timeout: Double = 5, failOnTimeout: Bool = true
    ) async -> Bool {
        await write(ctlChar, arg.map { [op, $0] } ?? [op], timeout: timeout, failOnTimeout: failOnTimeout)
    }

    func setListening(_ on: Bool) async {
        guard isConnected else { return }
        _ = await control(Proto.listening, on ? 1 : 0, failOnTimeout: false)
    }

    func applySettings(
        os: HostOS,
        keyDelayMs: Int,
        pressEnter: Bool,
        target: OutputTarget = .usb,
        layout: HostLayout = .us,
        pasteChar: Character? = nil,
        altCodes: Bool = false
    ) async -> Bool {
        let delay = UInt8(min(50, max(0, keyDelayMs)))
        let paste: UInt8 = pasteChar?.asciiValue.flatMap { (1...127).contains($0) ? $0 : nil } ?? 0
        let steps: [(UInt8, UInt8)] = [
            (Proto.setTarget, UInt8(target.rawValue)),
            (Proto.setPaste, paste),
            (Proto.setLayout, UInt8(layout.rawValue)),
            (Proto.setOS, UInt8(os.rawValue)),
            (Proto.setDelay, delay),
            (Proto.setAlt, altCodes ? 1 : 0),
            (Proto.setEnter, pressEnter ? 1 : 0),
        ]
        for (op, arg) in steps {
            guard await control(op, arg) else { return false }
        }
        configuredDelayMs = Int(delay)
        return true
    }

    func backspace(_ count: Int) async -> Bool {
        guard count > 0 else { return true }
        let n = min(0xFFFF, count)
        return await write(ctlChar, [Proto.backspace, UInt8(n & 0xFF), UInt8((n >> 8) & 0xFF)])
    }

    /// Streams a compiled ESP32-S3 firmware image to the bridge's inactive OTA
    /// partition over the authenticated BLE link, verifies SHA-256, and reboots.
    func updateFirmware(_ binary: Data, progress: @escaping (Double) -> Void = { _ in }) async throws {
        guard let p = peripheral, let otaChar else {
            throw BridgeError(message: "Connected bridge does not support wireless updates")
        }
        guard !binary.isEmpty else {
            throw BridgeError(message: "Firmware image is empty")
        }
        let digest = Array(SHA256.hash(data: binary))
        let size = UInt32(binary.count)
        var beginPayload: [UInt8] = [
            Proto.otaBegin,
            UInt8(size & 0xFF),
            UInt8((size >> 8) & 0xFF),
            UInt8((size >> 16) & 0xFF),
            UInt8((size >> 24) & 0xFF),
        ]
        beginPayload.append(contentsOf: digest)
        guard await write(ctlChar, beginPayload) else {
            throw BridgeError(message: "Bridge rejected firmware update start")
        }

        let bytes = [UInt8](binary)
        let chunk = min(512, max(20, p.maximumWriteValueLength(for: .withResponse)))
        var sent = 0
        while sent < bytes.count {
            let end = min(sent + chunk, bytes.count)
            guard await write(otaChar, Array(bytes[sent..<end])) else {
                _ = await control(Proto.otaAbort)
                throw BridgeError(message: "Firmware transfer interrupted at \(sent * 100 / bytes.count)%")
            }
            sent = end
            progress(Double(sent) / Double(bytes.count))
        }
        try await transaction(Proto.otaCommit, timeout: 20)
    }

    /// Streams `message` to the bridge, then asks it to type. Firmware only
    /// touches the keyboard on COMMIT, so a failed transfer types nothing.
    func send(_ message: String, progress: @escaping (Double) -> Void = { _ in }) async throws {
        let bytes = Array(message.utf8)
        if bytes.isEmpty { return }
        guard bytes.count <= Proto.maxTextBytes else {
            throw BridgeError(message: "Text is \(bytes.count) bytes; the bridge limit is \(Proto.maxTextBytes)")
        }
        guard let p = peripheral else { throw BridgeError(message: "Bridge is not connected") }
        let chunk = min(512, max(20, p.maximumWriteValueLength(for: .withResponse)))
        guard await control(Proto.begin) else { throw BridgeError(message: "Bridge did not accept the text") }

        var sent = 0
        while sent < bytes.count {
            var end = min(sent + chunk, bytes.count)
            // Never split a UTF-8 sequence across writes.
            while end < bytes.count && bytes[end] & 0xC0 == 0x80 { end -= 1 }
            if end <= sent { end = min(sent + chunk, bytes.count) }
            guard await write(textChar, Array(bytes[sent..<end])) else {
                _ = await control(Proto.abort)
                throw BridgeError(message: "Transfer interrupted")
            }
            sent = end
            progress(Double(sent) / Double(bytes.count))
        }
        let expected = Double(bytes.count * (configuredDelayMs + 8) + 15_000) / 1000
        try await transaction(Proto.commit, timeout: min(600, max(15, expected)))
    }

    func undo(characters: Int) async throws {
        let expected = Double(characters * (configuredDelayMs + 8) + 10_000) / 1000
        try await transaction(Proto.undo, timeout: min(600, max(10, expected)))
    }

    private func transaction(_ op: UInt8, timeout: Double) async throws {
        let code: Int = await transactionGate.run {
            let id = nextTransaction
            nextTransaction = nextTransaction >= 0xFFFF ? 1 : nextTransaction + 1
            let waiter = OneShot<Int>()
            transactionWaiter = (id, waiter)
            defer { if transactionWaiter?.id == id { transactionWaiter = nil } }
            guard await write(ctlChar, [op, UInt8(id & 0xFF), UInt8(id >> 8)]) else { return 0x100 }
            if let code = await waiter.wait(seconds: timeout) { return code }
            // Firmware 4+ reports every second while it types. Long text with
            // slow punctuation can outlast any estimate, so keep waiting while
            // the bridge says it is still typing rather than report a failure
            // that invites a duplicate send.
            let hardDeadline = Date().addingTimeInterval(30 * 60)
            while Date() < hardDeadline, Date().timeIntervalSince(lastTypingAt) < 4 {
                if let code = await waiter.wait(seconds: 2) { return code }
            }
            // Notifications are not guaranteed: PING asks the bridge to repeat
            // its last result before reporting an ambiguous timeout.
            if await control(Proto.ping), let code = await waiter.wait(seconds: 3) { return code }
            return 0x102
        }
        let typing = op == Proto.commit
        switch code {
        case Proto.resultOK: return
        case Proto.resultOverflow: throw BridgeError(message: "Text is too long for the bridge")
        case Proto.resultNoUsb: throw BridgeError(message: "The bridge is not connected to an awake computer")
        case Proto.resultDropped:
            throw BridgeError(message: "Some characters could not be typed; use Undo before retrying", mayHaveTyped: true)
        case Proto.resultBusy: throw BridgeError(message: "The bridge is busy; try again")
        case Proto.resultNothing: throw BridgeError(message: "The bridge has nothing to undo")
        case Proto.resultOtaFail: throw BridgeError(message: "Bridge firmware update failed")
        case Proto.resultOtaHash: throw BridgeError(message: "Bridge firmware checksum mismatch")
        case Proto.resultOtaSig: throw BridgeError(message: "The bridge refused firmware that is not signed by Beambox")
        case Proto.resultOtaOld: throw BridgeError(message: "The bridge refused older firmware than it is running")
        case Proto.resultHostLost:
            throw BridgeError(
                message: "The computer disconnected part way through typing. Your text is kept; check what arrived before sending again",
                mayHaveTyped: true)
        case 0x100: throw BridgeError(message: "Bridge did not confirm the request", mayHaveTyped: typing)
        case 0x101: throw BridgeError(message: "Bridge disconnected before confirming", mayHaveTyped: typing)
        case 0x102: throw BridgeError(message: "Timed out waiting for the bridge", mayHaveTyped: typing)
        case 0x103: throw BridgeError(message: "Bridge firmware is outdated; flash the matching firmware")
        default: throw BridgeError(message: "Bridge reported an unknown result (\(code))")
        }
    }
}

extension BridgeLink: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        MainActor.assumeIsolated {
            if central.state == .poweredOn {
                if state == .bluetoothOff { state = .disconnected }
                reconnectSaved()
            } else {
                reset()
                peripheral = nil
                state = .bluetoothOff
            }
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager, didDiscover p: CBPeripheral,
        advertisementData: [String: Any], rssi: NSNumber
    ) {
        MainActor.assumeIsolated {
            let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? p.name ?? "Beambox"
            let entry = DiscoveredBridge(id: p.identifier, name: name, rssi: rssi.intValue)
            found = (found.filter { $0.id != entry.id } + [entry]).sorted { $0.rssi > $1.rssi }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        MainActor.assumeIsolated {
            guard p.identifier == peripheral?.identifier else { return }
            state = .connecting
            Task { await setUp(p) }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        MainActor.assumeIsolated {
            guard p.identifier == peripheral?.identifier else { return }
            reset()
            state = .error(error?.localizedDescription ?? "Could not connect")
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?
    ) {
        MainActor.assumeIsolated {
            guard p.identifier == peripheral?.identifier else { return }
            let wasError: Bool = { if case .error = state { true } else { false } }()
            reset()
            if userDisconnected { return }
            if wasError { return }
            state = .disconnected
            // Keep a pending connection open so the bridge comes back by itself.
            reconnectSaved()
        }
    }
}

extension BridgeLink: CBPeripheralDelegate {
    nonisolated func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        MainActor.assumeIsolated {
            guard let service = p.services?.first(where: { $0.uuid == Proto.service }) else {
                servicesReady?.resume(false)
                return
            }
            p.discoverCharacteristics([Proto.text, Proto.ctl, Proto.stat, Proto.ota, Proto.fwver], for: service)
        }
    }

    nonisolated func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        MainActor.assumeIsolated {
            for c in service.characteristics ?? [] {
                switch c.uuid {
                case Proto.text: textChar = c
                case Proto.ctl: ctlChar = c
                case Proto.stat: statChar = c
                case Proto.ota: otaChar = c
                case Proto.fwver: fwverChar = c
                default: break
                }
            }
            servicesReady?.resume(error == nil)
        }
    }

    nonisolated func peripheral(_ p: CBPeripheral, didUpdateNotificationStateFor c: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            if c.uuid == Proto.stat { subscribed?.resume(error == nil && c.isNotifying) }
        }
    }

    nonisolated func peripheral(_ p: CBPeripheral, didWriteValueFor c: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            if let pending = pendingWrite, pending.uuid == c.uuid {
                pending.op.resume(error == nil)
            }
        }
    }

    nonisolated func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
        MainActor.assumeIsolated {
            guard error == nil, let data = c.value else { return }
            if c.uuid == Proto.fwver {
                if let str = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines),
                   let version = Int(str) {
                    firmwareVersion = version
                    if case .connected(let name, let host, let undoable, let compatible, _, _) = state {
                        state = .connected(
                            name: name, host: host, undoable: undoable, compatible: compatible,
                            firmwareVersion: version, supportsOta: otaChar != nil
                        )
                    }
                }
                return
            }
            guard c.uuid == Proto.stat, let frame = StatusFrame(data) else { return }
            lastFrame = frame
            if frame.state == Proto.stTyping { lastTypingAt = Date() }
            if case .connected(let name, _, _, _, let fw, let ota) = state {
                state = .connected(
                    name: name, host: frame.host, undoable: frame.undoable,
                    compatible: frame.supportsTransactions,
                    firmwareVersion: fw ?? firmwareVersion,
                    supportsOta: ota || otaChar != nil
                )
            }
            if let waiter = transactionWaiter {
                if !frame.supportsTransactions {
                    waiter.result.resume(0x103)
                } else if frame.transaction == waiter.id,
                          frame.state == Proto.stIdle || frame.state == Proto.stError {
                    waiter.result.resume(frame.result)
                }
            }
        }
    }
}
