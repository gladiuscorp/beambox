package com.beambox.app.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test
    fun decodesTransactionalTerminalStatus() {
        val frame = decodeStatusFrame(
            byteArrayOf(
                Proto.ST_IDLE.toByte(),
                (Proto.F_USB_READY or Proto.F_HOST_AWAKE or Proto.F_HID_BOUND).toByte(),
                0x00, 0x00,
                0x34, 0x12,
                Proto.RESULT_OK.toByte(),
                0xEF.toByte(), 0xBE.toByte(),
            ),
        )

        requireNotNull(frame)
        assertEquals(HostState.Bound, frame.host)
        assertEquals(0x1234, frame.undoable)
        assertEquals(Proto.RESULT_OK, frame.result)
        assertEquals(0xBEEF, frame.transaction)
        assertTrue(frame.supportsTransactions)
    }

    @Test
    fun recognizesLegacyStatusWithoutTreatingItAsCompletion() {
        val frame = decodeStatusFrame(
            byteArrayOf(
                Proto.ST_IDLE.toByte(), Proto.F_USB_READY.toByte(),
                0x00, 0x00, 0x00, 0x00,
            ),
        )

        requireNotNull(frame)
        assertEquals(HostState.Asleep, frame.host)
        assertEquals(0, frame.transaction)
        assertEquals(Proto.RESULT_NONE, frame.result)
        assertFalse(frame.supportsTransactions)
    }

    @Test
    fun readinessFollowsTheSelectedOutputTarget() {
        fun host(flags: Int) = requireNotNull(decodeStatusFrame(
            byteArrayOf(0, flags.toByte(), 0, 0, 0, 0, Proto.RESULT_NONE.toByte(), 0, 0),
        )).host
        assertEquals(HostState.BluetoothHost, host(Proto.F_TARGET_BLE or Proto.F_BLE_HOST))
        assertEquals(HostState.NoUsb, host(Proto.F_TARGET_BLE or Proto.F_HID_BOUND))
        assertEquals(HostState.NoUsb, host(Proto.F_BLE_HOST))
        assertEquals(HostState.Bound, host(Proto.F_BLE_HOST or Proto.F_HID_BOUND))
    }

    @Test
    fun rejectsTruncatedStatus() {
        assertNull(decodeStatusFrame(byteArrayOf(Proto.ST_IDLE.toByte(), 0x00)))
    }
}
