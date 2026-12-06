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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ScannedBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val kind: String // "HR", "PWR", "CSC", "RADAR", "DJI", "BLE"
)

enum class RadarLightMode(val label: String, val opcode: Byte) {
    DAY_FLASH("DAY", 0x03),
    PELOTON("PEL", 0x02),
    SOLID("SOLID", 0x01),
    OFF("OFF", 0x00);

    fun next(): RadarLightMode = values()[(ordinal + 1) % values().size]
}

/**
 * Simultaneous BLE Central manager for cycling sensors:
 * - Heart Rate (0x180D / 0x2A37)
 * - Cycling Power (0x1818 / 0x2A63, including crank cadence + L/R balance)
 * - Cycling Speed & Cadence (0x1816 / 0x2A5B)
 * - Rear Radar (Garmin Varia / Magene / Coospo TR70 compatible + light mode control + GATT inspector)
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

        // De-facto Bike Radar BLE service (Garmin Varia RTL515, Magene L508, Bryton, etc.)
        val UUID_VARIA_SERVICE: UUID = UUID.fromString("6a4e3200-667b-11e3-949a-0800200c9a66")
        val UUID_VARIA_RADAR_MEAS: UUID = UUID.fromString("6a4e3203-667b-11e3-949a-0800200c9a66")

        // DJI Osmo Action 4 / 5 Pro BLE service & manufacturer ID (0x08AA = SZ DJI Technology)
        val UUID_DJI_SERVICE: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        const val DJI_MANUFACTURER_ID = 0x08AA
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private val gatts = ConcurrentHashMap<String, BluetoothGatt>()
    private val desiredDevices = ConcurrentHashMap<String, Pair<String, String>>()
    private val activeConnectedKeys = ConcurrentHashMap.newKeySet<String>()
    private val retryCounts = ConcurrentHashMap<String, Int>()
    private val pendingRetries = ConcurrentHashMap<String, Runnable>()

    @Volatile var heartRateBpm: Int? = null; private set
    @Volatile var powerWatts: Int? = null; private set
    @Volatile var leftBalancePct: Int? = null; private set
    @Volatile var cadenceRpm: Int? = null; private set
    @Volatile var radarTargets: List<RadarTarget> = emptyList(); private set
    @Volatile var lastRadarPacketHex: String? = null; private set
    @Volatile var radarLightMode: RadarLightMode = RadarLightMode.DAY_FLASH; private set
    private var radarWriteChar: BluetoothGattCharacteristic? = null

    private var lastHrAtMs = 0L
    private var lastPwrAtMs = 0L
    private var lastCadAtMs = 0L
    private var lastPwrCadAtMs = 0L
    private var lastCscCadAtMs = 0L
    private var lastRadarAtMs = 0L

    // Separate crank revolution state per source so power meter + CSC cadence never overwrite each other
    private var pwrLastCrankRevs: Int? = null
    private var pwrLastCrankTime1024: Int? = null
    private var cscLastCrankRevs: Int? = null
    private var cscLastCrankTime1024: Int? = null
    private var pwrCadenceRpm: Int? = null
    private var cscCadenceRpm: Int? = null

    val isHrConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("hr:") } && (System.currentTimeMillis() - lastHrAtMs) < 10_000L
    val isPowerConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("pwr:") } && (System.currentTimeMillis() - lastPwrAtMs) < 10_000L
    val isRadarConnected: Boolean
        get() = activeConnectedKeys.any { it.startsWith("radar:") }

    fun activeHeartRate(): Int? = if (System.currentTimeMillis() - lastHrAtMs < 6_000L) heartRateBpm else null
    fun activePower(): Int? = if (System.currentTimeMillis() - lastPwrAtMs < 4_000L) powerWatts else null
    fun activeCadence(): Int? = if (System.currentTimeMillis() - lastCadAtMs < 4_000L) cadenceRpm else null
    fun activeRadarTargets(): List<RadarTarget> =
        if (System.currentTimeMillis() - lastRadarAtMs < 3_000L) radarTargets else emptyList()

    private var scanCallback: ScanCallback? = null

    fun startScan(onFound: (List<ScannedBleDevice>) -> Unit) {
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
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, cb) }
    }

    fun stopScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    fun connectSensor(role: String, address: String, immediate: Boolean = false) {
        val dev = adapter?.getRemoteDevice(address) ?: return
        val key = "$role:$address"
        desiredDevices[key] = role to address
        pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
        if (gatts.containsKey(key)) return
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
        val remaining = unresolved.toMutableList()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = result.scanRecord?.deviceName ?: dev.name ?: return
                val match = remaining.firstOrNull { it.second.equals(name, ignoreCase = true) } ?: return
                remaining.remove(match)
                onResolved(match.first, match.second, dev.address)
                connectSensor(match.first, dev.address)
                if (remaining.isEmpty()) runCatching { scanner.stopScan(this) }
            }
        }
        runCatching {
            scanner.startScan(cb)
            mainHandler.postDelayed({ runCatching { scanner.stopScan(cb) } }, 12_000L)
        }
    }

    fun disconnectAll() {
        stopScan()
        desiredDevices.clear()
        pendingRetries.values.forEach { mainHandler.removeCallbacks(it) }
        pendingRetries.clear()
        retryCounts.clear()
        gatts.values.forEach { runCatching { it.close() } }
        gatts.clear()
        activeConnectedKeys.clear()
        radarWriteChar = null
    }

    /** Cycles the Coospo TR70 / Varia tail light mode (Day Flash -> Peloton -> Solid -> Off). */
    fun cycleRadarLightMode(): RadarLightMode {
        val next = radarLightMode.next()
        setRadarLightMode(next)
        return next
    }

    fun setRadarLightMode(mode: RadarLightMode) {
        radarLightMode = mode
        val gatt = gatts.entries.firstOrNull { it.key.startsWith("radar:") }?.value ?: return
        val ch = radarWriteChar ?: return
        // Standard radar light mode payload: [0x01 = light control, modeOpcode]
        val payload = byteArrayOf(0x01, mode.opcode)
        ch.writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        @Suppress("DEPRECATION")
        ch.value = payload
        @Suppress("DEPRECATION")
        gatt.writeCharacteristic(ch)
    }

    private fun scheduleReconnect(role: String, key: String, address: String) {
        val target = desiredDevices[key] ?: return
        pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
        val attempt = retryCounts[key] ?: 0
        val delayMs = when {
            attempt <= 0 -> 2_000L
            attempt == 1 -> 4_000L
            attempt == 2 -> 8_000L
            attempt == 3 -> 15_000L
            else -> 30_000L
        }
        retryCounts[key] = (attempt + 1).coerceAtMost(5)
        val r = Runnable {
            pendingRetries.remove(key)
            if (desiredDevices.containsKey(key) && !gatts.containsKey(key)) {
                connectSensor(target.first, target.second, immediate = false)
            }
        }
        pendingRetries[key] = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun createCallback(role: String, key: String, address: String, immediate: Boolean) = object : BluetoothGattCallback() {
        private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                activeConnectedKeys += key
                retryCounts.remove(key)
                pendingRetries.remove(key)?.let { mainHandler.removeCallbacks(it) }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                activeConnectedKeys -= key
                if (role == "radar") radarWriteChar = null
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
            notifyQueue.clear()

            gatt.getService(UUID_HR_SERVICE)?.getCharacteristic(UUID_HR_MEAS)?.let { notifyQueue += it }
            gatt.getService(UUID_PWR_SERVICE)?.getCharacteristic(UUID_PWR_MEAS)?.let { notifyQueue += it }
            gatt.getService(UUID_CSC_SERVICE)?.getCharacteristic(UUID_CSC_MEAS)?.let { notifyQueue += it }
            gatt.getService(UUID_VARIA_SERVICE)?.getCharacteristic(UUID_VARIA_RADAR_MEAS)?.let { notifyQueue += it }

            // If this is a Coospo TR70 or vendor-specific radar, capture both its notify
            // characteristic (for vehicle targets) and its writable characteristic (for light modes).
            if (role == "radar") {
                for (svc in gatt.services) {
                    val s = svc.uuid.toString().lowercase()
                    if (s.startsWith("00001800") || s.startsWith("00001801") || s.startsWith("0000180a")) continue
                    for (ch in svc.characteristics) {
                        if (notifyQueue.isEmpty() && (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                            notifyQueue += ch
                        }
                        if (radarWriteChar == null &&
                            ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                                (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                        ) {
                            radarWriteChar = ch
                        }
                    }
                }
            }
            enableNextNotification(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            enableNextNotification(gatt)
        }

        @Deprecated("API < 33 callback")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handlePacket(role, characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handlePacket(role, characteristic.uuid, value)
        }

        private fun enableNextNotification(gatt: BluetoothGatt) {
            val ch = notifyQueue.removeFirstOrNull() ?: return
            gatt.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(UUID_CCCD)
            if (cccd != null) {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            } else {
                enableNextNotification(gatt)
            }
        }
    }

    private fun handlePacket(role: String, uuid: UUID, data: ByteArray) {
        val now = System.currentTimeMillis()
        when (uuid) {
            UUID_HR_MEAS -> parseHeartRate(data, now)
            UUID_PWR_MEAS -> parseCyclingPower(data, now)
            UUID_CSC_MEAS -> parseCsc(data, now)
            UUID_VARIA_RADAR_MEAS -> parseVariaRadar(data, now)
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

    private fun parseCyclingPower(data: ByteArray, now: Long) {
        if (data.size < 4) return
        val flags = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val watts = (data[2].toInt() and 0xFF) or (data[3].toInt() shl 8) // signed SINT16
        powerWatts = watts.coerceIn(0, 2500)
        lastPwrAtMs = now

        var offset = 4
        // Pedal Power Balance Present (bit 0)
        if ((flags and 0x01) != 0 && data.size > offset) {
            val rawPct = (data[offset].toInt() and 0xFF) / 2
            val isReferenceRight = (flags and 0x02) != 0
            leftBalancePct = if (isReferenceRight) (100 - rawPct) else rawPct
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
            updateCrankCadence(fromPower = true, revs = revs, time1024 = time, now = now)
        }
    }

    private fun parseCsc(data: ByteArray, now: Long) {
        if (data.size < 5) return
        val flags = data[0].toInt() and 0xFF
        var offset = 1
        if ((flags and 0x01) != 0) offset += 6 // wheel data
        if ((flags and 0x02) != 0 && data.size >= offset + 4) {
            val revs = (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
            val time = (data[offset + 2].toInt() and 0xFF) or ((data[offset + 3].toInt() and 0xFF) shl 8)
            updateCrankCadence(fromPower = false, revs = revs, time1024 = time, now = now)
        }
    }

    private fun updateCrankCadence(fromPower: Boolean, revs: Int, time1024: Int, now: Long) {
        val prevRevs: Int?
        val prevTime: Int?
        if (fromPower) {
            prevRevs = pwrLastCrankRevs
            prevTime = pwrLastCrankTime1024
            pwrLastCrankRevs = revs
            pwrLastCrankTime1024 = time1024
        } else {
            prevRevs = cscLastCrankRevs
            prevTime = cscLastCrankTime1024
            cscLastCrankRevs = revs
            cscLastCrankTime1024 = time1024
        }
        if (prevRevs == null || prevTime == null) return
        val dRevs = (revs - prevRevs) and 0xFFFF
        val dTime = (time1024 - prevTime) and 0xFFFF
        var computed: Int? = null
        if (dRevs == 0) {
            computed = 0
        } else if (dTime > 0) {
            val rpm = ((dRevs.toDouble() / (dTime / 1024.0)) * 60.0).toInt()
            if (rpm in 0..220) computed = rpm
        }
        if (computed == null) return
        if (fromPower) {
            pwrCadenceRpm = computed
            lastPwrCadAtMs = now
        } else {
            cscCadenceRpm = computed
            lastCscCadAtMs = now
        }
        val usePower = (now - lastPwrCadAtMs) < 4_000L && pwrCadenceRpm != null
        cadenceRpm = if (usePower) pwrCadenceRpm else cscCadenceRpm
        lastCadAtMs = if (usePower) lastPwrCadAtMs else lastCscCadAtMs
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
