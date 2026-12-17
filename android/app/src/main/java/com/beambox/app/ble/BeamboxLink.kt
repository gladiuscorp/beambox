package com.beambox.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Mirrors firmware/Beambox/protocol.h — keep the two in sync. */
object Proto {
    val SERVICE: UUID = UUID.fromString("6b1d0001-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val TEXT: UUID    = UUID.fromString("6b1d0002-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val CTL: UUID     = UUID.fromString("6b1d0003-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val STAT: UUID    = UUID.fromString("6b1d0004-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val OTA: UUID     = UUID.fromString("6b1d0005-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val FWVER: UUID   = UUID.fromString("6b1d0006-8f2a-4a1e-9c5b-2f7d3e4a5b60")
    val CCCD: UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val BEGIN: Byte = 0x01
    const val COMMIT: Byte = 0x02
    const val ABORT: Byte = 0x03
    const val SET_OS: Byte = 0x04
    const val SET_DELAY: Byte = 0x05
    const val SET_ENTER: Byte = 0x06
    const val PING: Byte = 0x07
    const val UNDO: Byte = 0x08
    const val SET_ALT: Byte = 0x09
    const val SET_TARGET: Byte = 0x0A
    const val SET_PASTE: Byte = 0x0B
    const val SET_LAYOUT: Byte = 0x0C
    const val BACKSPACE: Byte = 0x0D
    const val LISTENING: Byte = 0x0E
    const val OTA_BEGIN: Byte = 0x10
    const val OTA_COMMIT: Byte = 0x11
    const val OTA_ABORT: Byte = 0x12

    const val F_USB_READY = 0x01
    const val F_HOST_AWAKE = 0x02
    const val F_HID_BOUND = 0x04
    const val F_BLE_HOST = 0x08
    const val F_TARGET_BLE = 0x10

    const val ST_IDLE = 0x00
    const val ST_RECEIVING = 0x01
    const val ST_TYPING = 0x02
    const val ST_ERROR = 0xFF

    const val RESULT_OK = 0x00
    const val RESULT_NONE = 0x01
    const val RESULT_OVERFLOW = 0x02
    const val RESULT_NO_USB = 0x03
    const val RESULT_DROPPED = 0x04
    const val RESULT_BUSY = 0x05
    const val RESULT_NOTHING = 0x06
    const val RESULT_OTA_FAIL = 0x07
    const val RESULT_OTA_HASH = 0x08
    const val RESULT_OTA_SIG = 0x09
    const val RESULT_OTA_OLD = 0x0A
    const val RESULT_HOST_LOST = 0x0B

    /** In the TEXT stream: Shift+Enter, a line break that does not submit (firmware 4+). */
    const val SOFT_BREAK = '\u0015'
    const val SOFT_BREAK_MIN_FIRMWARE = 4

    const val MAX_TEXT_BYTES = 8192
}

/**
 * How ready the computer is to receive text. USB HID has no concept of input
 * focus, so [Bound] is the strongest claim the hardware can honestly make: the
 * OS keyboard driver is talking to us. It does not mean a text field is focused.
 */
enum class HostState { NoUsb, Asleep, Awake, Bound, BluetoothHost;
    val isReady: Boolean
        get() = this == Bound || this == Awake || this == BluetoothHost
}

/** Where the bridge sends keystrokes. */
enum class OutputTarget(val code: Byte) { Usb(0), Bluetooth(1) }

/** The layout the receiving computer applies to our US keycodes. */
enum class HostLayout(val code: Byte, val label: String) {
    Us(0, "US"),
    Uk(1, "UK"),
}

internal data class BridgeStatusFrame(
    val state: Int,
    val host: HostState,
    val undoable: Int,
    val result: Int,
    val transaction: Int,
    val supportsTransactions: Boolean,
)

internal fun decodeStatusFrame(value: ByteArray): BridgeStatusFrame? {
    if (value.size < 6) return null
    val flags = value[1].toInt() and 0xFF
    val host = when {
        flags and Proto.F_TARGET_BLE != 0 ->
            if (flags and Proto.F_BLE_HOST != 0) HostState.BluetoothHost else HostState.NoUsb
        flags and Proto.F_HID_BOUND != 0 -> HostState.Bound
        flags and Proto.F_HOST_AWAKE != 0 -> HostState.Awake
        flags and Proto.F_USB_READY != 0 -> HostState.Asleep
        else -> HostState.NoUsb
    }
    return BridgeStatusFrame(
        state = value[0].toInt() and 0xFF,
        host = host,
        undoable = (value[4].toInt() and 0xFF) or ((value[5].toInt() and 0xFF) shl 8),
        result = if (value.size >= 9) value[6].toInt() and 0xFF else Proto.RESULT_NONE,
        transaction = if (value.size >= 9) {
            (value[7].toInt() and 0xFF) or ((value[8].toInt() and 0xFF) shl 8)
        } else 0,
        supportsTransactions = value.size >= 9,
    )
}

class BridgeOperationException(
    message: String,
    /** The bridge may have emitted keystrokes; offer Undo instead of retrying blindly. */
    val mayHaveTyped: Boolean = false,
) : IllegalStateException(message)

enum class HostOs(val code: Byte) { MAC(0), WINDOWS(1), LINUX(2) }

sealed interface LinkState {
    data object Disconnected : LinkState
    data object Scanning : LinkState
    data object Connecting : LinkState
    /** Waiting in the background for the saved bridge to be switched on. */
    data object Waiting : LinkState
    data class Connected(
        val deviceName: String,
        val host: HostState,
        val undoable: Int = 0,
        val protocolCompatible: Boolean? = null,
        val firmwareVersion: Int? = null,
        val supportsOta: Boolean = false,
        /** The bridge's Bluetooth address. */
        val address: String = "",
        /** New on every connection, so a reconnect is never mistaken for the approved one. */
        val session: Int = 0,
    ) : LinkState
    data class Error(val message: String) : LinkState
}

data class Discovered(val address: String, val name: String, val rssi: Int)

/**
 * BLE central for the ESP32-S3 bridge.
 *
 * Every GATT operation must complete before the next is issued — Android's stack
 * silently drops overlapping requests — so writes are serialised through
 * [writeLock] rather than fired in a loop.
 */
@SuppressLint("MissingPermission")   // callers gate on the runtime BT permissions
class BeamboxLink(private val context: Context) {

    private companion object {
        const val RESULT_PROTOCOL_MISMATCH = 0x100
        const val RESULT_DISCONNECTED = 0x101
        const val RESULT_TIMEOUT = 0x102

        /** Android's cap on one GATT attribute value; writes above it throw. */
        const val MAX_ATTR_VALUE_BYTES = 512
    }

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter

    // Retries scheduled from GATT callbacks need somewhere to run; the callbacks
    // themselves must not block the Bluetooth binder thread.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    /**
     * Asks the user for a bridge's six-digit passkey before first pairing. Each
     * bridge has its own (stored in its NVS, printed on its UART, and emailed to
     * the customer), so it cannot be built into the app. Returns null if the
     * user cancels. Only consulted for bridges this phone is not yet bonded to.
     */
    var passkeyProvider: (suspend (deviceName: String) -> String?)? = null

    private val _found = MutableStateFlow<List<Discovered>>(emptyList())
    val found: StateFlow<List<Discovered>> = _found.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var text: BluetoothGattCharacteristic? = null
    private var ctl: BluetoothGattCharacteristic? = null
    private var stat: BluetoothGattCharacteristic? = null
    private var ota: BluetoothGattCharacteristic? = null
    private var fwver: BluetoothGattCharacteristic? = null
    private var firmwareVersion: Int? = null
    private var mtu = 23
    private var discoveryStarted = false
    private var connectionSession = 0
    private var deviceName = "Beambox"
    private var host = HostState.NoUsb
    private var undoable = 0
    private var configuredDelayMs = 6
    /** When the bridge last said it was typing; while recent, a slow commit is not a timeout. */
    @Volatile private var lastTypingAt = 0L

    private data class PendingWrite(
        val characteristic: UUID,
        val done: CompletableDeferred<Boolean>,
    )
    private data class TransactionWaiter(
        val id: Int,
        val done: CompletableDeferred<Int>,
    )

    @Volatile private var pendingWrite: PendingWrite? = null
    @Volatile private var transactionWaiter: TransactionWaiter? = null
    private var ready: CompletableDeferred<Boolean>? = null
    // Completes when the radio link comes up, before services are set up.
    private var linked: CompletableDeferred<Boolean>? = null
    private val connectLock = Mutex()
    private val writeLock = Mutex()
    private val transactionLock = Mutex()
    private val nextTransaction = AtomicInteger(1)

    val isBluetoothOn: Boolean get() = adapter?.isEnabled == true

    // ---- scanning ----------------------------------------------------------

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val name = result.scanRecord?.deviceName ?: result.device.name ?: return
            val entry = Discovered(result.device.address, name, result.rssi)
            _found.value = (_found.value.filterNot { it.address == entry.address } + entry)
                .sortedByDescending { it.rssi }
        }
        override fun onScanFailed(errorCode: Int) {
            _state.value = LinkState.Error("Scan failed ($errorCode)")
        }
    }

    fun startScan() {
        // A background wait would otherwise hold the connection slot while the
        // user picks a bridge by hand.
        abortPending()
        val scanner = adapter?.bluetoothLeScanner ?: run {
            _state.value = LinkState.Error("Bluetooth is off"); return
        }
        _found.value = emptyList()
        _state.value = LinkState.Scanning
        scanner.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(Proto.SERVICE)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scanCb,
        )
    }

    fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCb) }
        if (_state.value is LinkState.Scanning) _state.value = LinkState.Disconnected
    }

    // ---- connection --------------------------------------------------------

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) {
                runCatching { g.close() }
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnection(g, "Connection failed ($status)")
                } else {
                    linked?.complete(true)
                    if (!g.requestMtu(517)) discoverServices(g)
                }
            } else {
                runCatching { g.close() }
                linked?.complete(false)
                ready?.complete(false)
                pendingWrite?.done?.complete(false)
                transactionWaiter?.done?.complete(RESULT_DISCONNECTED)
                cleanup()
                _state.value = if (status == BluetoothGatt.GATT_SUCCESS) {
                    LinkState.Disconnected
                } else {
                    LinkState.Error("Bridge disconnected ($status)")
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (g !== gatt) return
            mtu = if (status == BluetoothGatt.GATT_SUCCESS) newMtu else 23
            discoverServices(g)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection(g, "Service discovery failed ($status)")
                return
            }
            val svc: BluetoothGattService? = g.getService(Proto.SERVICE)
            if (svc == null) {
                failConnection(g, "Not a Beambox device")
                return
            }
            text = svc.getCharacteristic(Proto.TEXT)
            ctl = svc.getCharacteristic(Proto.CTL)
            stat = svc.getCharacteristic(Proto.STAT)
            ota = svc.getCharacteristic(Proto.OTA)
            fwver = svc.getCharacteristic(Proto.FWVER)
            val statusCharacteristic = stat
            val descriptor = statusCharacteristic?.getDescriptor(Proto.CCCD)
            if (text == null || ctl == null || statusCharacteristic == null || descriptor == null) {
                failConnection(g, "Bridge protocol is incomplete")
                return
            }
            if (!g.setCharacteristicNotification(statusCharacteristic, true)) {
                failConnection(g, "Could not enable bridge status")
                return
            }
            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
            if (!queued) {
                // Android refuses to queue a descriptor write while any other
                // GATT operation is outstanding, and reports it the same way as
                // a hard failure. One retry after the stack settles covers it.
                Log.d("beambox-ble", "CCCD write rejected; retrying once")
                scope.launch {
                    delay(300)
                    val again = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(
                            descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
                        ) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            g.writeDescriptor(descriptor)
                        }
                    }
                    if (!again) failConnection(g, "Could not subscribe to bridge status")
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pendingWrite?.takeIf { it.characteristic == c.uuid }
                ?.done?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            if (d.uuid != Proto.CCCD) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectionSession++
                _state.value = LinkState.Connected(
                    deviceName = deviceName,
                    address = g.device.address,
                    session = connectionSession,
                    host = host,
                    undoable = undoable,
                    firmwareVersion = firmwareVersion,
                    supportsOta = ota != null,
                )
                ready?.complete(true)
                fwver?.let { c -> runCatching { g.readCharacteristic(c) } }
            } else {
                failConnection(g, "Bridge status subscription failed ($status)")
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (g !== gatt || status != BluetoothGatt.GATT_SUCCESS) return
            onFirmwareVersion(c, value)
        }

        @Deprecated("Pre-API-33 devices only; the platform calls this instead.")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (g !== gatt || status != BluetoothGatt.GATT_SUCCESS) return
            onFirmwareVersion(c, c.value ?: return)
        }

        private fun onFirmwareVersion(c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid != Proto.FWVER) return
            val parsed = value.toString(Charsets.UTF_8).trim().toIntOrNull() ?: return
            firmwareVersion = parsed
            (_state.value as? LinkState.Connected)?.let {
                _state.value = it.copy(firmwareVersion = parsed, supportsOta = ota != null)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
        ) = onStatus(c, value)

        @Deprecated("Pre-API-33 devices only; the platform calls this instead.")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            onStatus(c, c.value ?: return)
        }

        private fun onStatus(c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid != Proto.STAT) return
            val frame = decodeStatusFrame(value) ?: return
            host = frame.host
            undoable = frame.undoable
            if (frame.state == Proto.ST_TYPING) lastTypingAt = android.os.SystemClock.elapsedRealtime()
            (_state.value as? LinkState.Connected)?.let {
                _state.value = it.copy(
                    host = host,
                    undoable = undoable,
                    protocolCompatible = frame.supportsTransactions,
                )
            }
            transactionWaiter?.let { waiter ->
                if (!frame.supportsTransactions) {
                    waiter.done.complete(RESULT_PROTOCOL_MISMATCH)
                } else if (frame.transaction == waiter.id &&
                    (frame.state == Proto.ST_IDLE || frame.state == Proto.ST_ERROR)
                ) {
                    waiter.done.complete(frame.result)
                }
            }
        }
    }

    /**
     * Drops Android's cached copy of the bridge's GATT database.
     *
     * Android caches the service layout per bonded device and reuses it on
     * reconnect. Firmware changes that add or move services — the Bluetooth
     * keyboard service, for instance — leave the phone working from a stale map,
     * where characteristics appear to resolve but operations on them fail. There
     * is no public API for this; refresh() has existed and worked since API 18.
     */
    private fun refreshGattCache(g: BluetoothGatt): Boolean = runCatching {
        val refresh = g.javaClass.getMethod("refresh")
        refresh.invoke(g) as? Boolean ?: false
    }.getOrDefault(false)

    private fun discoverServices(g: BluetoothGatt) {
        // onMtuChanged can fire twice per connection (our request plus the
        // bridge's own MTU exchange). A second discovery re-runs the CCCD write
        // while the first is in flight; its retry then collides with the first
        // ping and fails an otherwise healthy link. Discover once per connection.
        if (discoveryStarted) return
        discoveryStarted = true
        // Always refresh before discovery: a stale cache is invisible until an
        // operation fails, and re-discovering costs a few hundred milliseconds.
        val refreshed = refreshGattCache(g)
        Log.d("beambox-ble", "gatt cache refresh: $refreshed")
        if (!g.discoverServices()) failConnection(g, "Could not start service discovery")
    }

    private fun failConnection(g: BluetoothGatt, message: String) {
        if (g !== gatt) {
            runCatching { g.close() }
            return
        }
        runCatching { g.disconnect() }
        runCatching { g.close() }
        linked?.complete(false)
        ready?.complete(false)
        pendingWrite?.done?.complete(false)
        transactionWaiter?.done?.complete(RESULT_DISCONNECTED)
        if (g === gatt) cleanup()
        _state.value = LinkState.Error(message)
    }

    /**
     * The firmware marks TEXT and CTL as authentication-required, so the phone
     * must be bonded before any write will be accepted. Android will sometimes
     * bond implicitly on the first rejected write, but it drops the operation
     * when it does, so bond up front instead of relying on that.
     */
    /** Returns null once bonded, otherwise why pairing did not happen. */
    private suspend fun ensureBonded(device: BluetoothDevice): String? {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return null
        val passkey = withTimeoutOrNull(180_000) { passkeyProvider?.invoke(deviceName) }
            ?.filter { it.isDigit() }
            ?.takeIf { it.length == 6 }
            ?: return "Pairing cancelled"
        val bonded = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java,
                    )
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (dev?.address != device.address) return
                when (intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                    BluetoothDevice.BOND_BONDED -> bonded.complete(true)
                    BluetoothDevice.BOND_NONE -> bonded.complete(false)
                }
            }
        }
        // The bridge advertises as a BLE keyboard, so Android (Samsung at least)
        // classes it as one and, instead of asking for the bridge's passkey,
        // invents a random PIN for the user to type *on the bridge*. That can
        // never match. PAIRING_REQUEST is an ordered broadcast: answer it first
        // with the bridge's passkey and stop it reaching the system dialog.
        val pinReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (dev?.address != device.address) return
                val ok = runCatching { dev.setPin(passkey.toByteArray()) }.getOrDefault(false)
                Log.d("beambox-ble", "auto-answered pairing request: $ok")
                if (ok && isOrderedBroadcast) abortBroadcast()
            }
        }
        ContextCompat.registerReceiver(
            context, pinReceiver,
            IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return try {
            if (!device.createBond()) return "Could not start pairing"
            if (withTimeoutOrNull(60_000) { bonded.await() } == true) null
            else "Pairing failed. Check the passkey and try again."
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
            runCatching { context.unregisterReceiver(pinReceiver) }
        }
    }

    /**
     * Connects to the bridge at [address].
     *
     * With [waitForBridge], the platform's background connect is used instead of
     * a direct one: it has no timeout and connects the moment the bridge starts
     * advertising, so a bridge that is switched on later is picked up at once
     * rather than on the next retry. Any attempt still in progress is abandoned.
     */
    suspend fun connect(address: String, waitForBridge: Boolean = false): Boolean {
        abortPending()
        return connectLock.withLock { connectLocked(address, waitForBridge) }
    }

    private suspend fun connectLocked(address: String, waitForBridge: Boolean): Boolean {
        stopScan()
        val device: BluetoothDevice = adapter?.getRemoteDevice(address) ?: return false
        deviceName = device.name ?: "Beambox"

        _state.value = LinkState.Connecting
        ensureBonded(device)?.let { why ->
            _state.value = LinkState.Error(why)
            return false
        }
        if (waitForBridge) _state.value = LinkState.Waiting
        val attemptLinked = CompletableDeferred<Boolean>().also { linked = it }
        val attemptReady = CompletableDeferred<Boolean>().also { ready = it }
        discoveryStarted = false
        val g = device.connectGatt(context, waitForBridge, gattCb, BluetoothDevice.TRANSPORT_LE)
            ?: run {
                _state.value = LinkState.Error("Could not connect")
                return false
            }
        gatt = g
        // The background wait is re-armed now and then: if Bluetooth is toggled
        // meanwhile, the platform can drop it without calling back.
        val reached = withTimeoutOrNull(if (waitForBridge) 5 * 60_000L else 20_000L) {
            attemptLinked.await()
        } ?: false
        if (!reached && waitForBridge && g === gatt) {
            abortPending()
            _state.value = LinkState.Disconnected
            return false
        }
        if (reached && _state.value is LinkState.Waiting) _state.value = LinkState.Connecting
        val ok = reached && (withTimeoutOrNull(20_000) { attemptReady.await() } ?: false)
        // An abandoned attempt no longer owns the connection; leave it alone.
        if (!ok && g === gatt && _state.value !is LinkState.Error) {
            failConnection(g, "Could not connect")
        }
        return ok
    }

    /** Abandons a connection attempt that has not finished yet. */
    private fun abortPending() {
        val g = gatt ?: return
        if (_state.value is LinkState.Connected) return
        gatt = null   // callbacks for g are ignored from here on
        runCatching { g.disconnect(); g.close() }
        linked?.complete(false)
        ready?.complete(false)
        cleanup()
    }

    fun disconnect() {
        linked?.complete(false)
        ready?.complete(false)
        pendingWrite?.done?.complete(false)
        transactionWaiter?.done?.complete(RESULT_DISCONNECTED)
        runCatching { gatt?.disconnect(); gatt?.close() }
        cleanup()
        _state.value = LinkState.Disconnected
    }

    private fun cleanup() {
        gatt = null; text = null; ctl = null; stat = null; ota = null; fwver = null
        firmwareVersion = null; mtu = 23; discoveryStarted = false
        host = HostState.NoUsb; undoable = 0
        pendingWrite = null
        transactionWaiter = null
    }

    // ---- sending -----------------------------------------------------------

    private suspend fun write(c: BluetoothGattCharacteristic?, payload: ByteArray): Boolean =
        writeLock.withLock {
            val g = gatt ?: return@withLock false
            val ch = c ?: return@withLock false
            val operation = PendingWrite(ch.uuid, CompletableDeferred())
            pendingWrite = operation
            // The stack throws, rather than returning false, for a payload it will
            // not accept (e.g. longer than an attribute value may be). Treat that as
            // a failed write so a bad send never takes the app and the transcript down.
            val queued = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        ch.value = payload
                        g.writeCharacteristic(ch)
                    }
                }
            }.onFailure { Log.e("beambox-ble", "writeCharacteristic rejected ${payload.size} bytes", it) }
                .getOrDefault(false)
            if (!queued) {
                if (pendingWrite === operation) pendingWrite = null
                return@withLock false
            }
            val result = withTimeoutOrNull(5_000) { operation.done.await() }
            if (pendingWrite === operation) pendingWrite = null
            if (result == null && g === gatt) {
                failConnection(g, "Bridge stopped responding")
            }
            result == true
        }

    private suspend fun ctl(op: Byte, arg: Byte? = null): Boolean =
        write(ctl, if (arg == null) byteArrayOf(op) else byteArrayOf(op, arg))

    /** Backspaces exactly what the last commit typed and waits for completion. */
    /** Tells the bridge whether the phone is currently recording, for its LED. */
    suspend fun setListening(listening: Boolean): Boolean =
        write(ctl, byteArrayOf(Proto.LISTENING, if (listening) 1 else 0))

    /** Erases [count] characters on the host. */
    suspend fun backspace(count: Int): Boolean {
        if (count <= 0) return true
        val n = count.coerceAtMost(0xFFFF)
        return write(
            ctl,
            byteArrayOf(Proto.BACKSPACE, (n and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte()),
        )
    }

    suspend fun undo(): Boolean {
        val expectedMs = (undoable * (configuredDelayMs + 8L) + 10_000L)
            .coerceIn(10_000L, 10 * 60_000L)
        return transactionalControl(Proto.UNDO, expectedMs).isSuccess
    }

    suspend fun ping(): Boolean = ctl(Proto.PING)

    suspend fun applySettings(
        os: HostOs,
        keyDelayMs: Int,
        pressEnter: Boolean,
        altCodes: Boolean = false,
        target: OutputTarget = OutputTarget.Usb,
        pasteChar: Char? = null,
        layout: HostLayout = HostLayout.Us,
    ): Boolean {
        val delay = keyDelayMs.coerceIn(0, 50)
        // Only single-byte ASCII can be matched against the outgoing stream.
        val paste = pasteChar?.code?.takeIf { it in 1..127 }?.toByte() ?: 0
        val applied = ctl(Proto.SET_TARGET, target.code) &&
            ctl(Proto.SET_PASTE, paste) &&
            ctl(Proto.SET_LAYOUT, layout.code) &&
            ctl(Proto.SET_OS, os.code) &&
            ctl(Proto.SET_DELAY, delay.toByte()) &&
            ctl(Proto.SET_ALT, if (altCodes) 1 else 0) &&
            ctl(Proto.SET_ENTER, if (pressEnter) 1 else 0)
        if (applied) configuredDelayMs = delay
        return applied
    }

    private fun newTransactionId(): Int = nextTransaction.getAndUpdate {
        if (it >= 0xFFFF) 1 else it + 1
    }

    private suspend fun transactionalControl(op: Byte, timeoutMs: Long): Result<Unit> =
        transactionLock.withLock {
            val id = newTransactionId()
            val waiter = TransactionWaiter(id, CompletableDeferred())
            transactionWaiter = waiter
            val payload = byteArrayOf(op, (id and 0xFF).toByte(), (id ushr 8).toByte())
            if (!write(ctl, payload)) {
                if (transactionWaiter === waiter) transactionWaiter = null
                return@withLock Result.failure(
                    BridgeOperationException(
                        "Bridge did not confirm the request",
                        mayHaveTyped = op == Proto.COMMIT,
                    ),
                )
            }

            var code = withTimeoutOrNull(timeoutMs) { waiter.done.await() }
            // Firmware 4+ sends a status frame every second while it types. A
            // long message with slow punctuation can outlast any estimate, so
            // keep waiting as long as the bridge says it is still typing,
            // rather than reporting a failure that invites a duplicate send.
            val hardDeadline = android.os.SystemClock.elapsedRealtime() + 30 * 60_000L
            while (code == null && android.os.SystemClock.elapsedRealtime() < hardDeadline &&
                android.os.SystemClock.elapsedRealtime() - lastTypingAt < 4_000L
            ) {
                code = withTimeoutOrNull(2_000) { waiter.done.await() }
            }
            // Notifications are not guaranteed delivery. A PING asks firmware
            // to replay its retained terminal transaction before we report an
            // ambiguous timeout to the user.
            if (code == null && ctl(Proto.PING)) {
                code = withTimeoutOrNull(3_000) { waiter.done.await() }
            }
            val terminalCode = code ?: RESULT_TIMEOUT
            if (transactionWaiter === waiter) transactionWaiter = null
            when (terminalCode) {
                Proto.RESULT_OK -> Result.success(Unit)
                Proto.RESULT_OVERFLOW -> Result.failure(
                    BridgeOperationException("Text is too long for the bridge"),
                )
                Proto.RESULT_NO_USB -> Result.failure(
                    BridgeOperationException("The bridge is not connected to an awake computer"),
                )
                Proto.RESULT_DROPPED -> Result.failure(
                    BridgeOperationException(
                        "Some characters could not be typed; use Undo before editing and retrying",
                        mayHaveTyped = true,
                    ),
                )
                Proto.RESULT_BUSY -> Result.failure(
                    BridgeOperationException("The bridge is busy; try again"),
                )
                Proto.RESULT_NOTHING -> Result.failure(
                    BridgeOperationException("The bridge has nothing to undo"),
                )
                Proto.RESULT_OTA_FAIL -> Result.failure(
                    BridgeOperationException("Bridge firmware update failed"),
                )
                Proto.RESULT_OTA_HASH -> Result.failure(
                    BridgeOperationException("Bridge firmware checksum mismatch"),
                )
                Proto.RESULT_OTA_SIG -> Result.failure(
                    BridgeOperationException("The bridge refused firmware that is not signed by Beambox"),
                )
                Proto.RESULT_OTA_OLD -> Result.failure(
                    BridgeOperationException("The bridge refused older firmware than it is running"),
                )
                Proto.RESULT_HOST_LOST -> Result.failure(
                    BridgeOperationException(
                        "The computer disconnected part way through typing. Your text is kept; " +
                            "check what arrived before sending again",
                        mayHaveTyped = true,
                    ),
                )
                RESULT_PROTOCOL_MISMATCH -> Result.failure(
                    BridgeOperationException("Bridge firmware is outdated; flash the matching firmware"),
                )
                RESULT_DISCONNECTED -> Result.failure(
                    BridgeOperationException(
                        "Bridge disconnected before confirming the result",
                        mayHaveTyped = op == Proto.COMMIT,
                    ),
                )
                RESULT_TIMEOUT -> Result.failure(
                    BridgeOperationException(
                        "Timed out waiting for the bridge to confirm typing",
                        mayHaveTyped = op == Proto.COMMIT,
                    ),
                )
                else -> Result.failure(
                    BridgeOperationException("Bridge reported an unknown result ($terminalCode)"),
                )
            }
        }

    /**
     * Streams [message] to the bridge and asks it to type. The firmware only
     * touches the keyboard on COMMIT, so a failure part-way through leaves
     * nothing typed rather than half a sentence.
     */
    suspend fun sendText(message: String, onProgress: (Float) -> Unit = {}): Result<Unit> {
        val bytes = message.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return Result.success(Unit)
        if (bytes.size > Proto.MAX_TEXT_BYTES) {
            return Result.failure(
                BridgeOperationException(
                    "Text is ${bytes.size} bytes; the bridge limit is ${Proto.MAX_TEXT_BYTES}",
                ),
            )
        }
        // 3 bytes of ATT overhead per write, and Android rejects any attribute
        // value over 512 bytes even when the negotiated MTU (517) would allow 514.
        val chunkSize = (mtu - 3).coerceIn(20, MAX_ATTR_VALUE_BYTES)

        if (!ctl(Proto.BEGIN)) return Result.failure(IllegalStateException("Bridge did not accept BEGIN"))

        var sent = 0
        while (sent < bytes.size) {
            var end = minOf(sent + chunkSize, bytes.size)
            // Never split a UTF-8 sequence across writes; the firmware decodes
            // the buffer as a whole but a torn chunk would still be malformed if
            // the transfer aborted here.
            while (end < bytes.size && (bytes[end].toInt() and 0xC0) == 0x80) end--
            if (end <= sent) end = minOf(sent + chunkSize, bytes.size)

            if (!write(text, bytes.copyOfRange(sent, end))) {
                ctl(Proto.ABORT)
                return Result.failure(IllegalStateException("Transfer interrupted"))
            }
            sent = end
            onProgress(sent.toFloat() / bytes.size)
        }

        val expectedMs = (bytes.size * (configuredDelayMs + 8L) + 15_000L)
            .coerceIn(15_000L, 10 * 60_000L)
        return transactionalControl(Proto.COMMIT, expectedMs)
    }

    /**
     * Streams a compiled ESP32-S3 firmware image to the bridge's inactive OTA
     * partition over the authenticated BLE link, verifies its SHA-256 digest on
     * the bridge, and reboots into the new slot.
     */
    suspend fun updateFirmware(
        binary: ByteArray,
        onProgress: (Float) -> Unit = {},
    ): Result<Unit> {
        val otaChar = ota
            ?: return Result.failure(IllegalStateException("Connected bridge does not support wireless updates"))
        if (binary.isEmpty()) {
            return Result.failure(IllegalArgumentException("Firmware image is empty"))
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(binary)
        val size = binary.size
        val beginPayload = ByteArray(1 + 4 + 32)
        beginPayload[0] = Proto.OTA_BEGIN
        beginPayload[1] = (size and 0xFF).toByte()
        beginPayload[2] = ((size ushr 8) and 0xFF).toByte()
        beginPayload[3] = ((size ushr 16) and 0xFF).toByte()
        beginPayload[4] = ((size ushr 24) and 0xFF).toByte()
        digest.copyInto(beginPayload, destinationOffset = 5)

        if (!write(ctl, beginPayload)) {
            return Result.failure(IllegalStateException("Bridge rejected firmware update start"))
        }

        val chunkSize = (mtu - 3).coerceIn(20, MAX_ATTR_VALUE_BYTES)
        var sent = 0
        while (sent < binary.size) {
            val end = minOf(sent + chunkSize, binary.size)
            if (!write(otaChar, binary.copyOfRange(sent, end))) {
                ctl(Proto.OTA_ABORT)
                return Result.failure(IllegalStateException("Firmware transfer interrupted at ${sent * 100 / binary.size}%"))
            }
            sent = end
            onProgress(sent.toFloat() / binary.size)
        }

        return transactionalControl(Proto.OTA_COMMIT, 20_000L)
    }
}
