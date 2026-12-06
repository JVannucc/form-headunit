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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.formendurance.headunit.model.RadarTarget
import com.formendurance.headunit.model.SensorRole
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ScannedBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val kind: String // "HR", "PWR", "CSC", "RADAR", "DJI", "BLE"
)

/**
 * Simultaneous BLE Central manager for cycling sensors:
 * - Heart Rate (0x180D / 0x2A37)
 * - Cycling Power (0x1818 / 0x2A63, including crank cadence + L/R balance)
 * - Cycling Speed & Cadence (0x1816 / 0x2A5B)
 * - Rear Radar (Garmin Varia / Magene / Coospo TR70 compatible target alerts)
 */
@SuppressLint("MissingPermission")
class BleSensorManager(private val context: Context) {

    companion object {
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Standard Bluetooth SIG cycling services
        val UUID_HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val UUID_HR_MEAS: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")

        val UUID_PWR_SERVICE: UUID = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
        val UUID_PWR_MEAS: UUID = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")

        val UUID_CSC_SERVICE: UUID = UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
        val UUID_CSC_MEAS: UUID = UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")

        val UUID_BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val UUID_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        // De-facto Bike Radar BLE service (Garmin Varia RTL515, Magene L508, Bryton, etc.)
        val UUID_VARIA_SERVICE: UUID = UUID.fromString("6a4e3200-667b-11e3-949a-0800200c9a66")
        val UUID_VARIA_RADAR_MEAS: UUID = UUID.fromString("6a4e3203-667b-11e3-949a-0800200c9a66")

        // DJI Osmo Action 4 / 5 Pro BLE service & manufacturer ID (0x08AA = SZ DJI Technology)
        val UUID_DJI_SERVICE: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        const val DJI_MANUFACTURER_ID = 0x08AA

        private const val SCAN_TIMEOUT_MS = 40_000L

        // Give up on a saved sensor that has never linked this session after this many failed
        // attempts (about 5 minutes at the 30 s back-off). It is retried again on the next
        // connectSensor() call: ride start, wake from standby, or the rider tapping it.
        private const val MAX_RETRIES_NEVER_SEEN = 12
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val gatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val desiredDevices = ConcurrentHashMap<String, Pair<String, String>>()
    private val activeConnectedKeys = ConcurrentHashMap.newKeySet<String>()
    private val retryCounts = ConcurrentHashMap<String, Int>()
    private val pendingRetries = ConcurrentHashMap<String, Runnable>()
    // Sensors that actually linked since the last disconnectAll(): these keep retrying all ride.
    private val seenKeys = ConcurrentHashMap.newKeySet<String>()

    @Volatile var heartRateBpm: Int? = null; private set
    @Volatile var powerWatts: Int? = null; private set
    @Volatile var leftBalancePct: Int? = null; private set
    @Volatile var cadenceRpm: Int? = null; private set
    @Volatile var radarTargets: List<RadarTarget> = emptyList(); private set
    @Volatile var lastRadarPacketHex: String? = null; private set

    // Written on Bluetooth binder threads, read by the 1 Hz ride loop on the main thread.
    @Volatile private var lastHrAtMs = 0L
    @Volatile private var lastPwrAtMs = 0L
    @Volatile private var lastCadAtMs = 0L
    @Volatile private var lastRadarAtMs = 0L

    /** Crank revolution state of one sensor: the last event counters and the cadence worked out from them. */
    private class CrankState {
        var revs: Int? = null
        var time1024: Int? = null
        /** When this sensor last reported a NEW crank revolution (not merely a repeat of the last one). */
        var lastMoveAtMs = 0L
        var cadenceRpm: Int? = null
        var cadenceAtMs = 0L
    }

    // One state per sensor ("pwr:<address>" or "csc:<address>"), so two power meters (a crank
    // meter and a smart trainer) or a power meter and a CSC sensor never overwrite each other's
    // counters. A state exists only once that sensor has sent crank data, and is dropped when
    // the sensor disconnects.
    private val crankStates = ConcurrentHashMap<String, CrankState>()
    private val crankLock = Any()

    val isHrConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("hr:") } && (System.currentTimeMillis() - lastHrAtMs) < 10_000L
    val isPowerConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("pwr:") } && (System.currentTimeMillis() - lastPwrAtMs) < 10_000L
    /** A connected sensor is sending crank data (a CSC cadence sensor, or a power meter with cranks). */
    val isCadenceConnected: Boolean
        get() = activeConnectedKeys.any { key ->
            val address = key.substringAfter(':')
            crankStates.containsKey("pwr:$address") || crankStates.containsKey("csc:$address")
        }
    val isRadarConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("radar:") }

    /** Addresses of the sensors linked right now, so the Sensors screen can mark the exact device. */
    val connectedAddresses: Set<String>
        get() = activeConnectedKeys.map { it.substringAfter(':') }.toSet()

    // Battery percent per link ("pwr:<address>"), written on Bluetooth threads (D13). Only links
    // whose sensor has the Battery service ever get an entry (D5); a link's entry goes when it drops (D7).
    private val batteryByKey = ConcurrentHashMap<String, Int>()

    /** Battery per sensor role, the lowest when two sensors of one role are linked (D8). */
    val batteryLevels: Map<SensorRole, Int>
        get() {
            val out = HashMap<SensorRole, Int>()
            for ((key, pct) in batteryByKey) {
                val role = SensorRole.fromKey(key.substringBefore(':')) ?: continue
                val cur = out[role]
                if (cur == null || pct < cur) out[role] = pct
            }
            return out
        }

    fun activeHeartRate(): Int? =if (System.currentTimeMillis() - lastHrAtMs < 6_000L) heartRateBpm else null
    fun activePower(): Int? = if (System.currentTimeMillis() - lastPwrAtMs < 4_000L) powerWatts else null
    fun activeCadence(): Int? = if (System.currentTimeMillis() - lastCadAtMs < 4_000L) cadenceRpm else null
    fun activeRadarTargets(): List<RadarTarget> =
        if (System.currentTimeMillis() - lastRadarAtMs < 3_000L) radarTargets else emptyList()

    private var scanCallback: ScanCallback? = null
    private var resolveScanCallback: ScanCallback? = null
    private val stopResolveScanRunnable = Runnable { stopResolveScan() }
    private var scanFinishedCallback: (() -> Unit)? = null
    private val scanTimeoutRunnable = Runnable {
        val finished = scanFinishedCallback
        stopScan()
        finished?.invoke()
    }

    /**
     * Discovery scan for the Sensors tab. It stops by itself after [SCAN_TIMEOUT_MS] so a rider
     * who walks away from the screen does not leave the radio scanning; [onFinished] is then
     * called on the main thread so the screen can drop its "scanning" state.
     */
    fun startScan(onFound: (List<ScannedBleDevice>) -> Unit, onFinished: () -> Unit = {}) {
        stopScan()
        val scanner = adapter?.bluetoothLeScanner ?: return
        val found = linkedMapOf<String, ScannedBleDevice>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val scanRec = result.scanRecord
                val rawName = scanRec?.deviceName ?: dev.name
                val uuids = scanRec?.serviceUuids?.map { it.uuid } ?: emptyList()
                val djiMfg = scanRec?.getManufacturerSpecificData(DJI_MANUFACTURER_ID)
                val isDjiMfg = djiMfg != null && djiMfg.size >= 3 && (djiMfg[2].toInt() and 0xFF) == 0xFA
                val isDji = isDjiMfg || UUID_DJI_SERVICE in uuids ||
                    (rawName != null && (rawName.contains("Osmo", true) || rawName.contains("Action", true) ||
                        rawName.contains("DJI", true) || rawName.contains("OA4", true) || rawName.contains("OA5", true)))
                val name = rawName?.takeIf { it.isNotBlank() }
                    ?: if (isDji) "DJI Osmo Action" else return
                val kind = when {
                    UUID_PWR_SERVICE in uuids -> "PWR"
                    UUID_HR_SERVICE in uuids -> "HR"
                    UUID_CSC_SERVICE in uuids -> "CSC"
                    UUID_VARIA_SERVICE in uuids || name.contains("TR70", true) || name.contains("Radar", true) || name.contains("Varia", true) -> "RADAR"
                    isDji -> "DJI"
                    else -> "BLE"
                }
                found[dev.address] = ScannedBleDevice(dev.address, name, result.rssi, kind)
                mainHandler.post { onFound(found.values.sortedByDescending { it.rssi }) }
            }
        }
        scanCallback = cb
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .build()
        scanFinishedCallback = onFinished
        runCatching { scanner.startScan(null, settings, cb) }
        mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
    }

    fun stopScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        scanFinishedCallback = null
        val cb = scanCallback ?: return
        scanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    fun connectSensor(role: String, address: String, immediate: Boolean = false) =
        connect(role, address, immediate, fromRetry = false)

    private fun connect(role: String, address: String, immediate: Boolean, fromRetry: Boolean) {
        // getRemoteDevice throws on anything that is not a MAC address (e.g. an iOS peripheral
        // UUID from device sync); at boot that would be a crash loop.
        if (!BluetoothAdapter.checkBluetoothAddress(address)) return
        val dev = adapter?.getRemoteDevice(address) ?: return
        val key = "$role:$address"
        desiredDevices[key] = role to address
        pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
        if (gatts.containsKey(key)) return
        // An outside call (ride start, wake, rider tap) starts the failure count afresh.
        if (!fromRetry) retryCounts.remove(key)
        runCatching {
            gatts[key] = dev.connectGatt(
                context,
                !immediate,
                createCallback(role, key, address, immediate),
                BluetoothDevice.TRANSPORT_LE
            )
        }
    }

    /** Connects to every saved device for a role (e.g. multiple power meters across multiple bikes). */
    fun connectAllForRole(role: String, addresses: List<String>) {
        addresses.distinct().forEach { addr -> connectSensor(role, addr) }
    }

    /**
     * Resolves iOS-synced sensors (which have a phone-local UUID instead of a MAC address)
     * by matching advertised BLE name on a short scan and invoking onResolved(role, name, mac).
     */
    fun resolveByNameIfNeeded(
        unresolved: List<Pair<String, String>>, // (role, name)
        onResolved: (role: String, name: String, mac: String) -> Unit
    ) {
        if (unresolved.isEmpty()) return
        val scanner = adapter?.bluetoothLeScanner ?: return
        stopResolveScan()
        val remaining = unresolved.toMutableList()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                // A result can still be in flight after the scan was stopped (standby): ignore it,
                // or it would open a sensor link while the device is meant to be asleep.
                if (resolveScanCallback !== this) return
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName ?: dev.name ?: return
                val match = remaining.firstOrNull { it.second.equals(name, ignoreCase = true) } ?: return
                remaining.remove(match)
                onResolved(match.first, match.second, dev.address)
                connectSensor(match.first, dev.address)
                if (remaining.isEmpty()) stopResolveScan()
            }
        }
        resolveScanCallback = cb
        runCatching { scanner.startScan(cb) }
        mainHandler.postDelayed(stopResolveScanRunnable, 12_000L)
    }

    private fun stopResolveScan() {
        mainHandler.removeCallbacks(stopResolveScanRunnable)
        val cb = resolveScanCallback ?: return
        resolveScanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    fun disconnectAll() {
        stopScan()
        stopResolveScan()
        desiredDevices.clear()
        pendingRetries.values.forEach { mainHandler.removeCallbacks(it) }
        pendingRetries.clear()
        retryCounts.clear()
        seenKeys.clear()
        gatts.values.forEach { runCatching { it.close() } }
        gatts.clear()
        activeConnectedKeys.clear()
        batteryByKey.clear()
        synchronized(crankLock) {
            crankStates.clear()
            recomputeCadence(System.currentTimeMillis())
        }
    }

    private fun scheduleReconnect(role: String, key: String, address: String) {
        val target = desiredDevices[key] ?: return
        pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
        val attempt = retryCounts[key] ?: 0
        if (attempt >= MAX_RETRIES_NEVER_SEEN && key !in seenKeys) {
            // Probably left at home: stop waking the radio for it until the next connectSensor().
            retryCounts.remove(key)
            return
        }
        val delayMs = when {
            attempt <= 0 -> 2_000L
            attempt == 1 -> 4_000L
            attempt == 2 -> 8_000L
            attempt == 3 -> 15_000L
            else -> 30_000L
        }
        retryCounts[key] = attempt + 1
        val r = Runnable {
            pendingRetries.remove(key)
            if (desiredDevices.containsKey(key) && !gatts.containsKey(key)) {
                connect(target.first, target.second, immediate = false, fromRetry = true)
            }
        }
        pendingRetries[key] = r
        mainHandler.postDelayed(r, delayMs)
    }

    /** One GATT request on a link. Android drops a second request made before the first is answered. */
    private sealed class GattOp {
        /** Turn on notifications: answered by onDescriptorWrite. */
        data class Subscribe(val ch: BluetoothGattCharacteristic) : GattOp()
        /** Read once: answered by onCharacteristicRead. */
        data class Read(val ch: BluetoothGattCharacteristic) : GattOp()
    }

    private fun createCallback(role: String, key: String, address: String, immediate: Boolean) = object : BluetoothGattCallback() {
        private val opQueue = ArrayDeque<GattOp>()

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                activeConnectedKeys += key
                seenKeys += key
                retryCounts.remove(key)
                pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                activeConnectedKeys -= key
                batteryByKey.remove(key) // D7: a level from a link that is gone is not this ride's
                // Keep the crank counters while another link to the same device is still up.
                if (activeConnectedKeys.none { it.substringAfter(':') == address }) clearCrankState(address)
                if (status != BluetoothGatt.GATT_SUCCESS || immediate) {
                    runCatching { gatt.close() }
                    gatts.remove(key)
                    if (desiredDevices.containsKey(key)) {
                        scheduleReconnect(role, key, address)
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            opQueue.clear()

            gatt.getService(UUID_HR_SERVICE)?.getCharacteristic(UUID_HR_MEAS)?.let { opQueue += GattOp.Subscribe(it) }
            gatt.getService(UUID_PWR_SERVICE)?.getCharacteristic(UUID_PWR_MEAS)?.let { opQueue += GattOp.Subscribe(it) }
            gatt.getService(UUID_CSC_SERVICE)?.getCharacteristic(UUID_CSC_MEAS)?.let { opQueue += GattOp.Subscribe(it) }
            gatt.getService(UUID_VARIA_SERVICE)?.getCharacteristic(UUID_VARIA_RADAR_MEAS)?.let { opQueue += GattOp.Subscribe(it) }

            // If this is a Coospo TR70 or vendor-specific radar without standard Varia UUID, subscribe to its notify char.
            if (role == "radar" && opQueue.isEmpty()) {
                for (svc in gatt.services) {
                    val s = svc.uuid.toString().lowercase()
                    if (s.startsWith("00001800") || s.startsWith("00001801") || s.startsWith("0000180a")) continue
                    for (ch in svc.characteristics) {
                        if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                            opQueue += GattOp.Subscribe(ch)
                            break
                        }
                    }
                    if (opQueue.isNotEmpty()) break
                }
            }

            // Battery last (D4): the ride's data comes first. Only HR, power and speed/cadence
            // sensors (D12), and only when the sensor has the Battery service (D5).
            if (SensorRole.fromKey(role) != null) {
                gatt.getService(UUID_BATTERY_SERVICE)?.getCharacteristic(UUID_BATTERY_LEVEL)?.let { ch ->
                    if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) opQueue += GattOp.Subscribe(ch)
                    if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) opQueue += GattOp.Read(ch)
                }
            }
            runNextOp(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            runNextOp(gatt)
        }

        @Deprecated("API < 33 callback")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val value: ByteArray? = characteristic.value
            if (status == BluetoothGatt.GATT_SUCCESS && value != null) handlePacket(role, address, characteristic.uuid, value)
            runNextOp(gatt)
        }

        // D14: Android 13 and later call this one. Its default passes on to the one above; overriding
        // it without calling super means each read is handled once.
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) handlePacket(role, address, characteristic.uuid, value)
            runNextOp(gatt)
        }

        @Deprecated("API < 33 callback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handlePacket(role, address, characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handlePacket(role, address, characteristic.uuid, value)
        }

        /**
         * HR, power and cadence data arrives at 1-4 Hz, so the default 30-50 ms connection interval
         * keeps the radio busy for nothing. Asked only after the last CCCD write has been answered,
         * because some stacks drop GATT operations that are queued during a parameter update.
         * The radar keeps the default: its threat reports are time-critical.
         */
        private fun slowDownLink(gatt: BluetoothGatt) {
            if (role == "radar") return
            runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER) }
        }

        /**
         * Starts the next queued request, called again from that request's answer, so one is in
         * flight at a time (D1). A request Android refuses to start gets no answer, so the queue
         * moves straight on (D2). With nothing left the link is slowed down, once (D3).
         */
        private fun runNextOp(gatt: BluetoothGatt) {
            while (true) {
                val op = opQueue.removeFirstOrNull()
                if (op == null) {
                    slowDownLink(gatt)
                    return
                }
                val started = when (op) {
                    is GattOp.Subscribe -> {
                        gatt.setCharacteristicNotification(op.ch, true)
                        val cccd = op.ch.getDescriptor(UUID_CCCD)
                        if (cccd != null) writeEnableNotify(gatt, cccd) else false
                    }
                    is GattOp.Read -> runCatching { gatt.readCharacteristic(op.ch) }.getOrDefault(false)
                }
                if (started) return
            }
        }

        @Suppress("DEPRECATION")
        private fun writeEnableNotify(gatt: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean {
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            return runCatching { gatt.writeDescriptor(cccd) }.getOrDefault(false)
        }
    }

    private fun handlePacket(role: String, address: String, uuid: UUID, data: ByteArray) {
        val now = System.currentTimeMillis()
        when (uuid) {
            UUID_HR_MEAS -> parseHeartRate(data, now)
            UUID_PWR_MEAS -> parseCyclingPower(address, data, now)
            UUID_CSC_MEAS -> parseCsc(address, data, now)
            UUID_VARIA_RADAR_MEAS -> parseVariaRadar(data, now)
            UUID_BATTERY_LEVEL -> {
                val pct = data.firstOrNull()?.toInt()?.and(0xFF)
                // D6: anything outside 0-100 is not a level. D12: only the roles that are read.
                if (pct != null && pct in 0..100 && SensorRole.fromKey(role) != null) batteryByKey["$role:$address"] = pct
            }
            else -> if (role == "radar") {
                lastRadarPacketHex = data.joinToString(" ") { "%02X".format(it) }
                // Attempt Varia-style 3-byte-per-target fallback if packet matches length 1 + 3*N
                if (data.size >= 4 && (data.size - 1) % 3 == 0) {
                    parseVariaRadar(data, now)
                }
            }
        }
    }

    private fun parseHeartRate(data: ByteArray, now: Long) {
        if (data.size < 2) return
        val flags = data[0].toInt() and 0xFF
        val hr = if ((flags and 0x01) != 0 && data.size >= 3) {
            (data[1].toInt() and 0xFF) or ((data[2].toInt() and 0xFF) shl 8)
        } else {
            data[1].toInt() and 0xFF
        }
        if (hr in 30..240) {
            heartRateBpm = hr
            lastHrAtMs = now
        }
    }

    private fun parseCyclingPower(address: String, data: ByteArray, now: Long) {
        if (data.size < 4) return
        val flags = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val watts = (data[2].toInt() and 0xFF) or (data[3].toInt() shl 8) // signed SINT16
        powerWatts = watts.coerceIn(0, 2500)
        lastPwrAtMs = now

        var offset = 4
        // Pedal Power Balance Present (bit 0)
        if ((flags and 0x01) != 0 && data.size > offset) {
            // Cycling Power Service: flags bit 1 = "Pedal Power Balance Reference", 1 = Left.
            // With the bit set the value already IS the left-pedal share; this used to subtract
            // it from 100, which swapped left and right for every meter that names its reference.
            // With the bit clear the reference is unknown and the value is shown as received.
            leftBalancePct = ((data[offset].toInt() and 0xFF) / 2).coerceIn(0, 100)
            offset += 1
        }
        // Accumulated Torque Present (bit 2)
        if ((flags and 0x04) != 0) offset += 2
        // Wheel Revolution Data Present (bit 4)
        if ((flags and 0x10) != 0) offset += 6
        // Crank Revolution Data Present (bit 5)
        if ((flags and 0x20) != 0 && data.size >= offset + 4) {
            val revs = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            val time = (data[offset + 2].toInt() and 0xFF) or ((data[offset + 3].toInt() and 0xFF) shl 8)
            updateCrankCadence("pwr:$address", revs = revs, time1024 = time, now = now)
        }
    }

    private fun parseCsc(address: String, data: ByteArray, now: Long) {
        if (data.size < 5) return
        val flags = data[0].toInt() and 0xFF
        var offset = 1
        if ((flags and 0x01) != 0) offset += 6 // wheel data
        if ((flags and 0x02) != 0 && data.size >= offset + 4) {
            val revs = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            val time = (data[offset + 2].toInt() and 0xFF) or ((data[offset + 3].toInt() and 0xFF) shl 8)
            updateCrankCadence("csc:$address", revs = revs, time1024 = time, now = now)
        }
    }

    private fun updateCrankCadence(stateKey: String, revs: Int, time1024: Int, now: Long) {
        synchronized(crankLock) { updateCrankCadenceLocked(stateKey, revs, time1024, now) }
    }

    private fun updateCrankCadenceLocked(stateKey: String, revs: Int, time1024: Int, now: Long) {
        val st = crankStates.getOrPut(stateKey) { CrankState() }
        val prevRevs = st.revs
        val prevTime = st.time1024
        st.revs = revs
        st.time1024 = time1024
        if (prevRevs == null || prevTime == null) return
        val dRevs = (revs - prevRevs) and 0xFFFF
        val dTime = (time1024 - prevTime) and 0xFFFF
        var computed: Int? = null
        if (dRevs == 0) {
            // Sensors notify faster than the cranks turn, so most packets repeat the previous
            // crank event. That is "no news", not "stopped": hold the last cadence until no new
            // revolution has arrived for 2.5 s (i.e. below ~24 rpm), then call it zero. Treating
            // every repeat as 0 made cadence flicker to 0 and dragged the ride average down.
            computed = if (now - st.lastMoveAtMs > 2_500L) 0 else st.cadenceRpm
        } else if (dTime > 0) {
            val rpm = ((dRevs.toDouble() / (dTime / 1024.0)) * 60.0).toInt()
            if (rpm in 0..220) {
                computed = rpm
                st.lastMoveAtMs = now
            }
        }
        if (computed == null) return
        st.cadenceRpm = computed
        st.cadenceAtMs = now
        recomputeCadence(now)
    }

    private fun clearCrankState(address: String) = synchronized(crankLock) {
        crankStates.keys.removeAll { it.endsWith(":$address") }
        recomputeCadence(System.currentTimeMillis())
    }

    /**
     * The one cadence the ride uses. A power meter's cranks win over a CSC sensor, as before;
     * among several fresh sources the lowest key wins so the value does not jump between
     * two devices. With nothing fresh, the most recent value is kept until it goes stale.
     */
    private fun recomputeCadence(now: Long) {
        fun fresh(prefix: String) = crankStates.entries
            .filter { it.key.startsWith(prefix) && it.value.cadenceRpm != null && now - it.value.cadenceAtMs < 4_000L }
            .minByOrNull { it.key }?.value
        val pick = fresh("pwr:") ?: fresh("csc:")
            ?: crankStates.values.filter { it.cadenceRpm != null }.maxByOrNull { it.cadenceAtMs }
        cadenceRpm = pick?.cadenceRpm
        lastCadAtMs = pick?.cadenceAtMs ?: 0L
    }

    /**
     * Garmin Varia / compatible BLE radar notification:
     * Byte 0: packet type (0x30)
     * Repeating 3-byte chunks per approaching vehicle: [targetId, distanceM, speedMps]
     */
    private fun parseVariaRadar(data: ByteArray, now: Long) {
        lastRadarPacketHex = data.joinToString(" ") { "%02X".format(it) }
        val targets = mutableListOf<RadarTarget>()
        var i = 1
        while (i + 2 < data.size) {
            val distM = data[i + 1].toInt() and 0xFF
            val speedKmh = ((data[i + 2].toInt() and 0xFF) * 3.6).toInt()
            if (distM in 1..160) {
                val threat = if (speedKmh >= 55 || distM <= 25) 2 else 1
                targets += RadarTarget(distM, speedKmh, threat)
            }
            i += 3
        }
        radarTargets = targets.sortedBy { it.distanceMeters }
        lastRadarAtMs = now
    }
}
