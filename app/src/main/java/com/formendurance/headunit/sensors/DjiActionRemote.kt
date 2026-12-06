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
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.formendurance.headunit.model.DjiCameraState
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * BLE Remote Controller for DJI Osmo Action 4 / Action 5 Pro / Osmo 360.
 *
 * Implements DJI's official MIT-licensed R-SDK BLE protocol (dji-sdk/Osmo-GPS-Controller-Demo):
 *  - Service 0xFFF0, Notify 0xFFF4, Write 0xFFF5 (WRITE_TYPE_NO_RESPONSE)
 *  - Official 0xAA frame header (CRC-16 init 0x3AA3) & tail (CRC-32 init 0x00003AA3)
 *  - Official 4-step 0019 pairing handshake + user confirmation code
 *  - Camera Status Subscription (1D05) & Status Push parsing (1D02)
 *  - Record Start/Stop (1D03), Mode Switch (1D04), QuickSwitch/Highlight (0011), Sleep/Wake (001A), GPS Push (0017)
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

        private const val SOF: Byte = 0xAA.toByte()

        /** Failed connection attempts (about 4 minutes of back-off) before the link goes idle. */
        private const val MAX_RETRIES = 10

        // R-SDK CmdType flags
        private const val CMD_NO_RESPONSE: Byte = 0x00
        private const val CMD_RESPONSE_OR_NOT: Byte = 0x01
        private const val CMD_WAIT_RESULT: Byte = 0x02
        private const val ACK_NO_RESPONSE: Byte = 0x20

        // CmdSet 0x00 (Common)
        private const val CMD_SET_COMMON = 0x00
        private const val CMD_ID_KEY_REPORT = 0x11
        private const val CMD_ID_GPS_PUSH = 0x17
        private const val CMD_ID_CONNECTION = 0x19
        private const val CMD_ID_POWER_MODE = 0x1A

        // CmdSet 0x1D (Camera)
        private const val CMD_SET_CAMERA = 0x1D
        private const val CMD_ID_STATUS_PUSH = 0x02
        private const val CMD_ID_RECORD = 0x03
        private const val CMD_ID_MODE_SWITCH = 0x04
        private const val CMD_ID_STATUS_SUB = 0x05

        private const val CLIENT_DEVICE_ID = 0x464F524D // "FORM"
        private const val RECORD_DEVICE_ID = 0x33FF0000
        private const val MODE_DEVICE_ID = 0xFF330000.toInt()
    }

    enum class DjiMode(val label: String, val code: Byte) {
        SLOW_MO("SLOW-MO", 0x00),
        VIDEO("VIDEO", 0x01),
        PHOTO("PHOTO", 0x05),
        HYPERLAPSE("HYPERLAPSE", 0x0A)
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    /**
     * The camera link as one value. Each state owns exactly the resources that exist in it, so
     * "handshake done but no GATT" or "rejected and still retrying" cannot be represented.
     *
     * Everything in this class runs on the main thread: Bluetooth callbacks arrive on binder
     * threads and are re-posted through [onMain] before they touch [link] or call [onStateChanged].
     */
    private sealed class Link {
        /** No camera wanted. */
        object Off : Link()
        /** GATT connect in flight (the [attempt]-th since the link was last healthy). */
        data class Connecting(val address: String, val attempt: Int, val gatt: BluetoothGatt) : Link()
        /** Link dropped or failed; a reconnect is scheduled. */
        data class WaitingToRetry(val address: String, val attempt: Int, val retry: Runnable) : Link()
        /** Radio link up; services, notifications and the 0019 pairing handshake still in progress. */
        data class Pairing(
            val address: String,
            val gatt: BluetoothGatt,
            val write: BluetoothGattCharacteristic?
        ) : Link()
        /** Handshake approved: the camera accepts commands. */
        data class Ready(
            val address: String,
            val gatt: BluetoothGatt,
            val write: BluetoothGattCharacteristic
        ) : Link()
        /** Pairing was declined on the camera. Stays here until [connect] is called again. */
        data class Rejected(val address: String) : Link()
        /** Camera never answered after [MAX_RETRIES] tries. Idle (no radio) until [resumeRetries] or [connect]. */
        data class GaveUp(val address: String) : Link()

        val gattOrNull: BluetoothGatt?
            get() = when (this) {
                is Connecting -> gatt
                is Pairing -> gatt
                is Ready -> gatt
                is Off, is WaitingToRetry, is Rejected, is GaveUp -> null
            }
    }

    private var link: Link = Link.Off
    private val isReady: Boolean get() = link is Link.Ready
    private var seq: Int = 1
    private val rxBuf = ByteArrayOutputStream()

    // Outbound frames. Android allows one GATT write in flight per connection and silently
    // refuses the rest, so frames queue here and the next one goes out when the last completes.
    private class TxFrame(val bytes: ByteArray, val replaceable: Boolean)
    private val txQueue = ArrayDeque<TxFrame>()
    private var txInFlight = false
    private val txWatchdog = Runnable {
        txInFlight = false
        drainTx()
    }

    @Volatile var state: DjiCameraState = DjiCameraState()
        private set

    fun connect(address: String, immediate: Boolean = false) {
        val current = link
        val alreadyOnIt = when (current) {
            is Link.Pairing -> current.address == address
            is Link.Ready -> current.address == address
            is Link.Connecting -> current.address == address && !immediate
            is Link.WaitingToRetry -> current.address == address && !immediate
            is Link.Off, is Link.Rejected, is Link.GaveUp -> false
        }
        // Asking again for the camera we are already linked to must not drop and re-pair it.
        if (alreadyOnIt) return
        openGatt(address, attempt = 0, autoConnect = !immediate)
    }

    fun disconnect() {
        moveTo(Link.Off)
        updateState(DjiCameraState())
    }

    /** Sole place [link] changes: releases whatever the old state owned and the new one does not. */
    private fun moveTo(next: Link) {
        val old = link
        if (old is Link.WaitingToRetry) handler.removeCallbacks(old.retry)
        val oldGatt = old.gattOrNull
        if (oldGatt != null && oldGatt !== next.gattOrNull) {
            runCatching { oldGatt.close() }
            rxBuf.reset()
            txQueue.clear()
            txInFlight = false
            handler.removeCallbacks(txWatchdog)
        }
        link = next
    }

    private fun openGatt(address: String, attempt: Int, autoConnect: Boolean) {
        // getRemoteDevice throws on anything that is not a MAC address (e.g. an iOS peripheral
        // UUID that arrived through device sync), so check first.
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            moveTo(Link.Off)
            updateState(DjiCameraState(statusText = "Camera address not valid on this device"))
            return
        }
        val dev = adapter?.getRemoteDevice(address)
        val gatt = dev?.let {
            runCatching { it.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE) }.getOrNull()
        }
        if (dev == null || gatt == null) {
            scheduleRetry(address, attempt)
            return
        }
        moveTo(Link.Connecting(address, attempt, gatt))
        updateState(
            state.copy(
                deviceName = runCatching { dev.name }.getOrNull() ?: "DJI Osmo Action",
                connected = false,
                recording = false,
                statusText = "Connecting…"
            )
        )
    }

    /** Starts trying again after the link gave up (wake from standby, ride start). No-op otherwise. */
    fun resumeRetries() {
        val l = link as? Link.GaveUp ?: return
        openGatt(l.address, attempt = 0, autoConnect = true)
    }

    private fun scheduleRetry(address: String, attempt: Int) {
        // A camera that is off or out of range would otherwise keep the radio scanning forever.
        if (attempt >= MAX_RETRIES) {
            moveTo(Link.GaveUp(address))
            updateState(state.copy(connected = false, recording = false, statusText = "Camera not found"))
            return
        }
        val delayMs = when (attempt) {
            0 -> 2_000L
            1 -> 5_000L
            2 -> 12_000L
            else -> 30_000L
        }
        val retry = Runnable { openGatt(address, attempt + 1, autoConnect = true) }
        moveTo(Link.WaitingToRetry(address, attempt, retry))
        handler.postDelayed(retry, delayMs)
    }

    /** Toggle recording on/off (also mapped to Long Vol- on side button). */
    fun toggleRecording() {
        if (!isReady) return
        if (state.recording) stopRecording() else startRecording()
    }

    fun startRecording() {
        if (!isReady) return
        val payload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(RECORD_DEVICE_ID)
            put(0x00) // Start recording
            putInt(0)
        }.array()
        sendRSdkFrame(CMD_SET_CAMERA, CMD_ID_RECORD, CMD_RESPONSE_OR_NOT, nextSeq(), payload)
    }

    fun stopRecording() {
        if (!isReady) return
        val payload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(RECORD_DEVICE_ID)
            put(0x01) // Stop recording
            putInt(0)
        }.array()
        sendRSdkFrame(CMD_SET_CAMERA, CMD_ID_RECORD, CMD_RESPONSE_OR_NOT, nextSeq(), payload)
    }

    fun wakeCamera() {
        if (!isReady) return
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_POWER_MODE, CMD_RESPONSE_OR_NOT, nextSeq(), byteArrayOf(0x00))
    }

    fun sleepCamera() {
        if (!isReady) return
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_POWER_MODE, CMD_RESPONSE_OR_NOT, nextSeq(), byteArrayOf(0x03))
        updateState(state.copy(statusText = "Sleeping"))
    }

    fun setMode(mode: DjiMode) {
        if (!isReady) return
        val payload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(MODE_DEVICE_ID)
            put(mode.code)
            put(0x01); put(0x47); put(0x39); put(0x36)
        }.array()
        sendRSdkFrame(CMD_SET_CAMERA, CMD_ID_MODE_SWITCH, CMD_RESPONSE_OR_NOT, nextSeq(), payload)
        updateState(state.copy(mode = mode.label))
    }

    /** Cycles Action 4 QuickSwitch button over BLE (short press QS key code 0x02). */
    fun quickSwitch() {
        if (!isReady) return
        val payload = byteArrayOf(0x02, 0x01, 0x00, 0x00)
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_KEY_REPORT, CMD_RESPONSE_OR_NOT, nextSeq(), payload)
    }

    /** Drops a highlight marker during video or takes a snapshot (key code 0x03). */
    fun highlightTag() {
        if (!isReady) return
        val payload = byteArrayOf(0x03, 0x01, 0x00, 0x00)
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_KEY_REPORT, CMD_RESPONSE_OR_NOT, nextSeq(), payload)
    }

    /** Streams 1 Hz GPS coordinates & velocity to Action 4 so videos embed speed/route telemetry. */
    fun pushGpsLocation(loc: Location) {
        if (!isReady) return
        val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT+08:00")).apply {
            timeInMillis = loc.time.takeIf { it > 0L } ?: System.currentTimeMillis()
        }
        val ymd = cal.get(Calendar.YEAR) * 10000 + (cal.get(Calendar.MONTH) + 1) * 100 + cal.get(Calendar.DAY_OF_MONTH)
        val hms = cal.get(Calendar.HOUR_OF_DAY) * 10000 + cal.get(Calendar.MINUTE) * 100 + cal.get(Calendar.SECOND)

        val lonScaled = (loc.longitude * 10_000_000.0).roundToInt()
        val latScaled = (loc.latitude * 10_000_000.0).roundToInt()
        val altMm = if (loc.hasAltitude()) (loc.altitude * 1000.0).roundToInt() else 0

        val speedCmS = if (loc.hasSpeed()) loc.speed * 100f else 0f
        val bearingRad = Math.toRadians(if (loc.hasBearing()) loc.bearing.toDouble() else 0.0)
        val vNorth = (speedCmS * cos(bearingRad)).toFloat()
        val vEast = (speedCmS * sin(bearingRad)).toFloat()
        val hAccMm = if (loc.hasAccuracy()) (loc.accuracy * 1000f).toInt().coerceAtLeast(1000) else 5000
        val satCount = loc.extras?.getInt("satellites", 10)?.coerceIn(4, 30) ?: 10

        val payload = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(ymd)
            putInt(hms)
            putInt(lonScaled)
            putInt(latScaled)
            putInt(altMm)
            putFloat(vNorth)
            putFloat(vEast)
            putFloat(0f)
            putInt(hAccMm)
            putInt(hAccMm)
            putInt(100)
            putInt(satCount)
        }.array()
        // Only the newest position matters: a fix still queued behind it is replaced, not sent late.
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_GPS_PUSH, CMD_NO_RESPONSE, nextSeq(), payload, replaceable = true)
    }

    /**
     * Called by the ride loop (every [seconds] seconds) to keep the clip timer ticking between status pushes.
     * Updates [state] without notifying: the ride loop publishes its own snapshot right after.
     */
    fun tickOneSecond(seconds: Int = 1) {
        if (isReady && state.recording) {
            state = state.copy(recordingSec = state.recordingSec + seconds)
        }
    }

    private fun updateState(next: DjiCameraState) {
        state = next
        onStateChanged(next)
    }

    private fun nextSeq(): Int {
        seq = (seq + 1) and 0xFFFF
        if (seq == 0) seq = 1
        return seq
    }

    /** Runs [block] on the main thread, and only if [gatt] is still the live connection. */
    private fun onMain(gatt: BluetoothGatt, block: () -> Unit) {
        handler.post { if (link.gattOrNull === gatt) block() }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = onMain(gatt) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                val address = gatt.device.address
                moveTo(Link.Pairing(address, gatt, write = null))
                updateState(state.copy(connected = false, statusText = "Discovering services…"))
                if (!gatt.requestMtu(247)) gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val current = link
                val address = gatt.device.address
                // A link that had been healthy starts its back-off from zero again.
                val attempt = if (current is Link.Connecting) current.attempt else 0
                updateState(state.copy(connected = false, recording = false, statusText = "Disconnected"))
                scheduleRetry(address, attempt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = onMain(gatt) {
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = onMain(gatt) {
            val current = link as? Link.Pairing ?: return@onMain
            if (status != BluetoothGatt.GATT_SUCCESS) return@onMain
            val svc = gatt.getService(UUID_DJI_SERVICE)
            if (svc == null) {
                updateState(state.copy(statusText = "DJI service 0xFFF0 not found"))
                return@onMain
            }
            moveTo(current.copy(write = svc.getCharacteristic(UUID_DJI_WRITE)))
            val cccd = svc.getCharacteristic(UUID_DJI_NOTIFY)?.let { notify ->
                gatt.setCharacteristicNotification(notify, true)
                notify.getDescriptor(UUID_CCCD)
            }
            if (cccd == null) {
                sendPairingRequest()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            onMain(gatt) { if (link is Link.Pairing) sendPairingRequest() }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) = onMain(gatt) {
            handler.removeCallbacks(txWatchdog)
            txInFlight = false
            drainTx()
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value?.copyOf() ?: return
            onMain(gatt) { onNotifyBytes(value) }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) = onMain(gatt) { onNotifyBytes(value) }
    }

    /** Step 1 of official DJI 0019 handshake: initiate protocol pairing request. */
    private fun sendPairingRequest() {
        val code = (1000..9999).random()
        updateState(state.copy(connected = false, statusText = "Confirm code $code on camera…"))
        val payload = ByteBuffer.allocate(33).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(CLIENT_DEVICE_ID)
            put(6.toByte())
            put(byteArrayOf(0x46, 0x4F, 0x52, 0x4D, 0x00, 0x01))
            put(ByteArray(10)) // remaining mac_addr[16]
            putInt(0)          // fw_version
            put(0.toByte())    // conidx
            put(0.toByte())    // verify_mode: 0 = auto check saved bond, show popup if needed
            putShort(code.toShort())
            putInt(0)          // reserved[4]
        }.array()
        sendRSdkFrame(CMD_SET_COMMON, CMD_ID_CONNECTION, CMD_WAIT_RESULT, nextSeq(), payload)
    }

    /** Reassembles potentially fragmented R-SDK packets starting with SOF 0xAA. */
    private fun onNotifyBytes(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        val readyFrames = mutableListOf<ByteArray>()
        rxBuf.write(chunk)
        val bytes = rxBuf.toByteArray()
        var pos = 0

        while (pos < bytes.size) {
            while (pos < bytes.size && bytes[pos] != SOF) pos++
            if (bytes.size - pos < 16) break
            val verLen = (bytes[pos + 1].toInt() and 0xFF) or ((bytes[pos + 2].toInt() and 0xFF) shl 8)
            val totalLen = verLen and 0x03FF
            if (totalLen < 16 || totalLen > 512) {
                pos++
                continue
            }
            if (bytes.size - pos < totalLen) break
            val frame = bytes.copyOfRange(pos, pos + totalLen)
            if (verifyFrameCrcs(frame)) {
                readyFrames += frame
                pos += totalLen
            } else {
                pos++
            }
        }

        rxBuf.reset()
        if (pos < bytes.size) {
            rxBuf.write(bytes, pos, bytes.size - pos)
        }
        readyFrames.forEach { handleRSdkFrame(it) }
    }

    private fun verifyFrameCrcs(frame: ByteArray): Boolean {
        val headerCrc = u16LE(frame, 10)
        if (calculateCrc16(frame, 0, 10) != headerCrc) return false
        val bodyCrc = u32LE(frame, frame.size - 4)
        return calculateCrc32(frame, 0, frame.size - 4) == bodyCrc
    }

    private fun handleRSdkFrame(frame: ByteArray) {
        val cmdType = frame[3].toInt() and 0xFF
        val rxSeq = u16LE(frame, 8)
        val cmdSet = frame[12].toInt() and 0xFF
        val cmdId = frame[13].toInt() and 0xFF
        val data = frame.copyOfRange(14, frame.size - 4)

        // Official Step 3 & Step 4: Camera sends 0019 Command Frame with verify_mode == 2
        if (cmdSet == CMD_SET_COMMON && cmdId == CMD_ID_CONNECTION && (cmdType and 0x20) == 0) {
            if (data.size >= 29) {
                val verifyMode = data[26].toInt() and 0xFF
                val verifyResult = u16LE(data, 27)
                if (verifyMode == 2 && verifyResult == 0) {
                    val ackPayload = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).apply {
                        putInt(CLIENT_DEVICE_ID)
                        put(0.toByte()) // ret_code = 0 (approved)
                        putInt(0)       // single camera index 0
                    }.array()
                    val pairing = link as? Link.Pairing
                    val write = pairing?.write ?: return
                    moveTo(Link.Ready(pairing.address, pairing.gatt, write))
                    sendRSdkFrame(CMD_SET_COMMON, CMD_ID_CONNECTION, ACK_NO_RESPONSE, rxSeq, ackPayload)
                    updateState(state.copy(connected = true, statusText = "Connected"))
                    // Subscribe to periodic + state-change camera status (1D05) at 2 Hz
                    sendRSdkFrame(
                        CMD_SET_CAMERA,
                        CMD_ID_STATUS_SUB,
                        CMD_NO_RESPONSE,
                        nextSeq(),
                        byteArrayOf(0x03, 20, 0x00, 0x00, 0x00, 0x00)
                    )
                } else if (verifyMode == 2) {
                    val address = link.gattOrNull?.device?.address ?: return
                    runCatching { link.gattOrNull?.disconnect() }
                    moveTo(Link.Rejected(address))
                    updateState(
                        state.copy(connected = false, recording = false, statusText = "Pairing rejected on camera")
                    )
                }
            }
            return
        }

        // Official Camera Status Push (1D02)
        // The record timer is the u16 at bytes 5..6, so a status push needs 7 bytes. Checking
        // for 6 read one past the end of a short frame and took the whole app down.
        if (cmdSet == CMD_SET_CAMERA && cmdId == CMD_ID_STATUS_PUSH && data.size >= 7) {
            // A camera that is already pushing status has accepted us, even if its 0019 reply was missed.
            when (val l = link) {
                is Link.Ready -> Unit
                is Link.Pairing -> moveTo(Link.Ready(l.address, l.gatt, l.write ?: return))
                is Link.Off, is Link.Connecting, is Link.WaitingToRetry, is Link.Rejected, is Link.GaveUp -> return
            }
            val camMode = data[0].toInt() and 0xFF
            val camStatus = data[1].toInt() and 0xFF
            val isRec = camStatus == 0x03 || camStatus == 0x05
            val recTimeSec = u16LE(data, 5)
            val powerMode = if (data.size >= 29) (data[28].toInt() and 0xFF) else 0
            val batt = if (data.size >= 38) (data[37].toInt() and 0xFF).takeIf { it in 1..100 } else state.batteryPercent
            val modeLabel = when (camMode) {
                0x00 -> "SLOW-MO"
                0x01 -> "VIDEO"
                0x02 -> "TIMELAPSE"
                0x05 -> "PHOTO"
                0x0A -> "HYPERLAPSE"
                0x1A -> "LIVE"
                0x28 -> "SUPERNIGHT"
                else -> state.mode
            }
            val nextStatus = when {
                powerMode == 3 -> "Sleeping"
                isRec -> "Recording"
                else -> "Ready"
            }
            updateState(
                state.copy(
                    connected = true,
                    recording = isRec,
                    recordingSec = if (isRec) recTimeSec else 0,
                    batteryPercent = batt,
                    mode = modeLabel,
                    statusText = nextStatus
                )
            )
        }
    }

    private fun sendRSdkFrame(
        cmdSet: Int,
        cmdId: Int,
        cmdType: Byte,
        frameSeq: Int,
        payload: ByteArray,
        replaceable: Boolean = false
    ) {
        val totalLen = 18 + payload.size
        val frame = ByteArray(totalLen)
        val verLen = totalLen and 0x03FF
        frame[0] = SOF
        frame[1] = (verLen and 0xFF).toByte()
        frame[2] = ((verLen ushr 8) and 0xFF).toByte()
        frame[3] = cmdType
        frame[4] = 0x00 // ENC = none
        frame[5] = 0x00
        frame[6] = 0x00
        frame[7] = 0x00
        frame[8] = (frameSeq and 0xFF).toByte()
        frame[9] = ((frameSeq ushr 8) and 0xFF).toByte()
        val c16 = calculateCrc16(frame, 0, 10)
        frame[10] = (c16 and 0xFF).toByte()
        frame[11] = ((c16 ushr 8) and 0xFF).toByte()
        frame[12] = cmdSet.toByte()
        frame[13] = cmdId.toByte()
        System.arraycopy(payload, 0, frame, 14, payload.size)
        val c32 = calculateCrc32(frame, 0, totalLen - 4)
        val tail = totalLen - 4
        frame[tail] = (c32 and 0xFF).toByte()
        frame[tail + 1] = ((c32 ushr 8) and 0xFF).toByte()
        frame[tail + 2] = ((c32 ushr 16) and 0xFF).toByte()
        frame[tail + 3] = ((c32 ushr 24) and 0xFF).toByte()

        if (replaceable) txQueue.removeAll { it.replaceable }
        txQueue.addLast(TxFrame(frame, replaceable))
        drainTx()
    }

    /** Sends the next queued frame if the link can take one. Re-entered when a write completes. */
    private fun drainTx() {
        if (txInFlight) return
        val (gatt, ch) = when (val l = link) {
            is Link.Ready -> l.gatt to l.write
            is Link.Pairing -> l.gatt to (l.write ?: return)
            is Link.Off, is Link.Connecting, is Link.WaitingToRetry, is Link.Rejected, is Link.GaveUp -> {
                txQueue.clear()
                return
            }
        }
        val next = txQueue.removeFirstOrNull() ?: return
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val accepted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, next.bytes, writeType) == BluetoothStatusCodes.SUCCESS
            } else {
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                ch.value = next.bytes
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(ch)
            }
        }.getOrDefault(false)
        if (accepted) {
            txInFlight = true
            // If the completion callback never arrives, do not let one lost write jam the queue.
            handler.postDelayed(txWatchdog, 1_000L)
        } else {
            // Stack busy: put it back (a stale position is not worth retrying) and try again shortly.
            if (!next.replaceable) txQueue.addFirst(next)
            handler.removeCallbacks(txWatchdog)
            handler.postDelayed(txWatchdog, 60L)
        }
    }

    private fun u16LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun u32LE(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFFL) or
            ((b[o + 1].toLong() and 0xFFL) shl 8) or
            ((b[o + 2].toLong() and 0xFFL) shl 16) or
            ((b[o + 3].toLong() and 0xFFL) shl 24)

    /** Exact DJI R-SDK CRC-16 (poly 0xA001, init 0x3AA3, no final XOR). */
    private fun calculateCrc16(data: ByteArray, offset: Int, len: Int): Int {
        var crc = 0x3AA3
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else (crc ushr 1)
            }
        }
        return crc and 0xFFFF
    }

    /** Exact DJI R-SDK CRC-32 (poly 0xEDB88320, init 0x00003AA3, no final XOR). */
    private fun calculateCrc32(data: ByteArray, offset: Int, len: Int): Long {
        var crc = 0x00003AA3L
        for (i in offset until offset + len) {
            crc = crc xor (data[i].toLong() and 0xFFL)
            repeat(8) {
                crc = if ((crc and 1L) != 0L) (crc ushr 1) xor 0xEDB88320L else (crc ushr 1)
            }
        }
        return crc and 0xFFFFFFFFL
    }
}
