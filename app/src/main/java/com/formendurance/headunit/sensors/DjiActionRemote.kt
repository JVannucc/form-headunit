package com.formendurance.headunit.sensors

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.formendurance.headunit.model.DjiCameraState
import java.util.UUID

/**
 * BLE Remote Controller for DJI Osmo Action 4 (and Action 3 / 5 Pro).
 * Speaks DJI's DUML framing over BLE GATT characteristics 0xFFF5 (write) and 0xFFF4 (notify),
 * matching open-source lib-osmo-ble / node-osmo / osmo-action-remote protocol notes.
 */
@SuppressLint("MissingPermission")
class DjiActionRemote(
    private val context: Context,
    private val onStateChanged: (DjiCameraState) -> Unit
) {
    companion object {
        val UUID_DJI_SERVICE: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        val UUID_DJI_NOTIFY: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        val UUID_DJI_WRITE: UUID = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // DUML Command Set 0x1D (Camera Control)
        private const val CMD_SET_CAMERA = 0x1D
        private const val CMD_ID_STATUS_PUSH = 0x02
        private const val CMD_ID_RECORD = 0x03
        private const val CMD_ID_MODE_SWITCH = 0x04
        private const val CMD_ID_POWER_MODE = 0x05
        private const val CMD_ID_QUICKSWITCH = 0x06
        private const val CMD_ID_WIFI_SWITCH = 0x07
    }

    enum class DjiMode(val label: String, val code: Byte) {
        VIDEO("VIDEO", 0x01),
        SLOW_MO("SLOW-MO", 0x02),
        PHOTO("PHOTO", 0x00),
        HYPERLAPSE("HYPERLAPSE", 0x03)
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter

    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var seq: Int = 1
    private var targetAddress: String? = null
    private var retryAttempt: Int = 0
    private var pendingRetry: Runnable? = null

    @Volatile var state: DjiCameraState = DjiCameraState()
        private set

    fun connect(address: String) {
        closeGattOnly()
        targetAddress = address
        retryAttempt = 0
        openGatt(address)
    }

    private fun openGatt(address: String) {
        val dev = adapter?.getRemoteDevice(address) ?: return
        state = state.copy(deviceName = dev.name ?: "DJI Action 4")
        runCatching {
            gatt = dev.connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private fun closeGattOnly() {
        pendingRetry?.let { handler.removeCallbacks(it) }
        pendingRetry = null
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
    }

    fun disconnect() {
        targetAddress = null
        retryAttempt = 0
        closeGattOnly()
        updateState(DjiCameraState())
    }

    /** Toggle recording on/off (can be mapped directly to a physical side button!). */
    fun toggleRecording() {
        if (!state.connected) return
        if (state.recording) stopRecording() else startRecording()
    }

    fun startRecording() {
        // Payload: [0x00 = start video record]
        sendDuml(CMD_SET_CAMERA, CMD_ID_RECORD, byteArrayOf(0x00, 0x00))
        updateState(state.copy(recording = true, recordingSec = 0))
    }

    fun stopRecording() {
        // Payload: [0x01 = stop video record]
        sendDuml(CMD_SET_CAMERA, CMD_ID_RECORD, byteArrayOf(0x01, 0x00))
        updateState(state.copy(recording = false))
    }

    /** Wake camera from low-power sleep over BLE. */
    fun wakeCamera() {
        sendDuml(CMD_SET_CAMERA, CMD_ID_POWER_MODE, byteArrayOf(0x00))
    }

    /** Put camera into low-power sleep to save Action 4 battery between climbs/descents. */
    fun sleepCamera() {
        sendDuml(CMD_SET_CAMERA, CMD_ID_POWER_MODE, byteArrayOf(0x01))
    }

    /** Switch Action 4 shooting mode directly (Video / Slow-Mo / Photo / Hyperlapse). */
    fun setMode(mode: DjiMode) {
        sendDuml(CMD_SET_CAMERA, CMD_ID_MODE_SWITCH, byteArrayOf(mode.code))
        updateState(state.copy(mode = mode.label))
    }

    /** Trigger the Action 4 QuickSwitch button over BLE (cycles your configured presets). */
    fun quickSwitch() {
        sendDuml(CMD_SET_CAMERA, CMD_ID_QUICKSWITCH, byteArrayOf(0x01))
    }

    /** Temporarily enable or disable the Action 4's local Wi-Fi AP for live framing preview. */
    fun setWifiEnabled(enabled: Boolean) {
        sendDuml(CMD_SET_CAMERA, CMD_ID_WIFI_SWITCH, byteArrayOf(if (enabled) 0x01 else 0x00))
    }

    /** Called by 1 Hz ride loop to keep clip timer ticking smoothly. */
    fun tickOneSecond() {
        if (state.connected && state.recording) {
            updateState(state.copy(recordingSec = state.recordingSec + 1))
        }
    }

    private fun updateState(next: DjiCameraState) {
        state = next
        onStateChanged(next)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                retryAttempt = 0
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                writeChar = null
                updateState(state.copy(connected = false, recording = false))
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    closeGattOnly()
                    val addr = targetAddress
                    if (addr != null) {
                        val delayMs = when (retryAttempt) {
                            0 -> 2_000L
                            1 -> 5_000L
                            2 -> 12_000L
                            else -> 30_000L
                        }
                        retryAttempt = (retryAttempt + 1).coerceAtMost(4)
                        val r = Runnable {
                            pendingRetry = null
                            if (targetAddress == addr && this@DjiActionRemote.gatt == null) openGatt(addr)
                        }
                        pendingRetry = r
                        handler.postDelayed(r, delayMs)
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val svc = gatt.getService(UUID_DJI_SERVICE) ?: return
            writeChar = svc.getCharacteristic(UUID_DJI_WRITE)
            val notify = svc.getCharacteristic(UUID_DJI_NOTIFY)
            if (notify != null) {
                gatt.setCharacteristicNotification(notify, true)
                val cccd = notify.getDescriptor(UUID_CCCD)
                if (cccd != null) {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
            }
            updateState(state.copy(connected = writeChar != null))
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            parseDumlStatus(characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            parseDumlStatus(value)
        }
    }

    /**
     * Parses incoming DUML camera status notifications (recording flag & battery %).
     */
    private fun parseDumlStatus(frame: ByteArray) {
        if (frame.size < 13 || (frame[0].toInt() and 0xFF) != 0xAA) return
        val cmdSet = frame[9].toInt() and 0xFF
        val cmdId = frame[10].toInt() and 0xFF
        if (cmdSet == CMD_SET_CAMERA && cmdId == CMD_ID_STATUS_PUSH && frame.size >= 18) {
            val camMode = frame[11].toInt() and 0xFF
            val isRec = (frame[12].toInt() and 0x01) != 0 || camMode == 0x03
            val batt = (frame[15].toInt() and 0xFF).takeIf { it in 1..100 } ?: state.batteryPercent
            updateState(
                state.copy(
                    connected = true,
                    recording = isRec,
                    recordingSec = if (isRec) state.recordingSec else 0,
                    batteryPercent = batt
                )
            )
        }
    }

    /**
     * Builds and writes a DJI DUML frame:
     * [0xAA][lenLo][lenHi_ver][crc8][sender][receiver][seqLo][seqHi][cmdType][cmdSet][cmdId][payload...][crc16Lo][crc16Hi]
     */
    private fun sendDuml(cmdSet: Int, cmdId: Int, payload: ByteArray) {
        val g = gatt ?: return
        val ch = writeChar ?: return
        val totalLen = 11 + payload.size + 2
        val frame = ByteArray(totalLen)
        frame[0] = 0xAA.toByte()
        frame[1] = (totalLen and 0xFF).toByte()
        frame[2] = (((totalLen shr 8) and 0x03) or 0x04).toByte() // version 1
        frame[3] = crc8Dji(frame, 0, 3)
        frame[4] = 0x02 // sender: remote
        frame[5] = 0x01 // receiver: camera
        val s = seq++
        frame[6] = (s and 0xFF).toByte()
        frame[7] = ((s shr 8) and 0xFF).toByte()
        frame[8] = 0x40 // cmdType: request + ack
        frame[9] = cmdSet.toByte()
        frame[10] = cmdId.toByte()
        System.arraycopy(payload, 0, frame, 11, payload.size)
        val crc = crc16Dji(frame, 0, totalLen - 2)
        frame[totalLen - 2] = (crc and 0xFF).toByte()
        frame[totalLen - 1] = ((crc shr 8) and 0xFF).toByte()

        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        @Suppress("DEPRECATION")
        ch.value = frame
        @Suppress("DEPRECATION")
        g.writeCharacteristic(ch)
    }

    private fun crc8Dji(data: ByteArray, offset: Int, len: Int): Byte {
        var crc = 0x77
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x01) != 0) (crc ushr 1) xor 0x8C else crc ushr 1
            }
        }
        return (crc and 0xFF).toByte()
    }

    private fun crc16Dji(data: ByteArray, offset: Int, len: Int): Int {
        var crc = 0x3692
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x01) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }
}
