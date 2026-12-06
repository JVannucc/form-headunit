package com.formendurance.headunit.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.formendurance.headunit.model.AthleteProfile
import com.formendurance.headunit.model.SyncedWorkout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.CRC32

/**
 * BLE GATT Server (Peripheral) that lets form-mobile pair and sync directly over Bluetooth —
 * just like a Garmin Edge or Wahoo ELEMNT.
 *
 * Protocol (chunked framing over MTU-sized writes/notifications):
 *  - Packet byte 0: frame type:
 *      0x01 = START  [0x01][totalLen:4LE][crc32:4LE][payload...]
 *      0x02 = CHUNK  [0x02][seq:2LE][payload...]
 *      0x03 = END    [0x03]
 *      0x10 = CMD    [0x10][utf8 command: "LIST_RIDES" | "GET_RIDE:<id>" | "ACK_RIDE:<id>"]
 *      0x11 = RESP   [0x11][utf8 JSON response]
 */
@SuppressLint("MissingPermission")
class BleCompanionServer(
    private val context: Context,
    private val store: LocalStore,
    private val onWorkoutsUpdated: () -> Unit,
    private val onStatusChanged: (String) -> Unit,
    private val onTrainerLinkReceived: ((String, String, String) -> Unit)? = null,
    private val onMapDownloadRequested: ((String, String) -> Unit)? = null
) {
    companion object {
        val UUID_SERVICE: UUID = UUID.fromString("f04e0001-7e5c-4b9a-9f12-100000000001")
        val UUID_RX_WRITE: UUID = UUID.fromString("f04e0002-7e5c-4b9a-9f12-100000000001")
        val UUID_TX_NOTIFY: UUID = UUID.fromString("f04e0003-7e5c-4b9a-9f12-100000000001")
        val UUID_STATUS_READ: UUID = UUID.fromString("f04e0004-7e5c-4b9a-9f12-100000000001")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val FRAME_START: Byte = 0x01
        const val FRAME_CHUNK: Byte = 0x02
        const val FRAME_END: Byte = 0x03
        const val FRAME_CMD: Byte = 0x10
        const val FRAME_RESP: Byte = 0x11
        const val FRAME_EVENT: Byte = 0x12 // Head Unit -> Phone async events (MEDIA, LIVE_START/TICK/END)
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    private var gattServer: BluetoothGattServer? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var connectedPhone: BluetoothDevice? = null
    private var negotiatedMtu = 185
    private val notifyLock = Object()
    private val txExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var notifyPending = false
    @Volatile private var lastNotifyStatus = BluetoothGatt.GATT_SUCCESS
    @Volatile private var streamGeneration = 0

    // Inbound reassembly buffer (Phone -> Head Unit)
    private var rxBuffer = ByteArrayOutputStream()
    private var rxExpectedLen = 0
    private var rxExpectedCrc = 0L

    // Inbound OTA firmware APK streaming state
    private var otaMode = false
    private var otaExpectedSha256: String? = null
    private var otaFile: java.io.File? = null
    private var otaOut: java.io.FileOutputStream? = null
    private var otaBytesWritten = 0L

    private var advertiseCallback: AdvertiseCallback? = null
    private var btReceiverRegistered = false
    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON) {
                handler.postDelayed({ start() }, 500L)
            } else if (state == BluetoothAdapter.STATE_OFF) {
                advertiseCallback = null
                gattServer = null
                connectedPhone = null
                onStatusChanged("BT Off")
            }
        }
    }

    fun start() {
        if (!btReceiverRegistered) {
            runCatching {
                context.registerReceiver(btStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                btReceiverRegistered = true
            }
        }
        val bt = adapter ?: run {
            onStatusChanged("No BT")
            return
        }
        if (!bt.isEnabled) {
            onStatusChanged("BT Off")
            return
        }
        if (gattServer != null && advertiseCallback != null) return

        if (gattServer == null) {
            val server = runCatching { btManager.openGattServer(context, serverCallback) }.getOrNull() ?: return
            gattServer = server

            val service = BluetoothGattService(UUID_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val rx = BluetoothGattCharacteristic(
                UUID_RX_WRITE,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val tx = BluetoothGattCharacteristic(
                UUID_TX_NOTIFY,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            ).apply {
                addDescriptor(
                    BluetoothGattDescriptor(
                        UUID_CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    )
                )
            }
            val status = BluetoothGattCharacteristic(
                UUID_STATUS_READ,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )

            txChar = tx
            service.addCharacteristic(rx)
            service.addCharacteristic(tx)
            service.addCharacteristic(status)
            server.addService(service)
        }

        startAdvertising()
    }

    fun stop() {
        if (btReceiverRegistered) {
            runCatching { context.unregisterReceiver(btStateReceiver) }
            btReceiverRegistered = false
        }
        stopAdvertising()
        runCatching { gattServer?.close() }
        gattServer = null
        connectedPhone = null
    }

    val isPhoneConnected: Boolean get() = connectedPhone != null

    /** Sends a remote media command (PLAY_PAUSE | NEXT | PREV) to form-mobile in your jersey pocket. */
    fun sendMediaCommand(cmd: String) {
        val dev = connectedPhone ?: return
        val json = JSONObject().put("type", "MEDIA").put("cmd", cmd)
        sendEvent(dev, json)
    }

    /** Sends a Live Track lifecycle or 5-second telemetry packet to form-mobile for /api/v1/live relay. */
    fun sendLiveTrackEvent(event: JSONObject) {
        val dev = connectedPhone ?: return
        sendEvent(dev, event)
    }

    private fun sendEvent(device: BluetoothDevice, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + body.size)
        packet[0] = FRAME_EVENT
        System.arraycopy(body, 0, packet, 1, body.size)
        notifyPhone(device, packet)
    }

    private fun startAdvertising() {
        val adv = adapter?.bluetoothLeAdvertiser ?: run {
            onStatusChanged("No BLE Adv")
            return
        }
        stopAdvertising()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .build()
        // Keep primary advertisement <= 31 bytes (flags 3B + 128-bit UUID 18B = 21B).
        // Including device name in primary data causes ADVERTISE_FAILED_DATA_TOO_LARGE (err 1) on Android!
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(UUID_SERVICE))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                onStatusChanged("BLE Ready")
            }
            override fun onStartFailure(errorCode: Int) {
                advertiseCallback = null
                onStatusChanged("BLE Adv Err $errorCode")
            }
        }
        advertiseCallback = cb
        runCatching { adv.startAdvertising(settings, data, scanResponse, cb) }.onFailure {
            advertiseCallback = null
            onStatusChanged("BLE Perm Err")
        }
    }

    private fun stopAdvertising() {
        val cb = advertiseCallback ?: return
        advertiseCallback = null
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(cb) }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedPhone = device
                negotiatedMtu = 185
                onStatusChanged("Phone Connected")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (connectedPhone?.address == device.address) connectedPhone = null
                synchronized(notifyLock) {
                    streamGeneration++
                    notifyPending = false
                    notifyLock.notifyAll()
                }
                onStatusChanged("BLE Ready")
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(notifyLock) {
                lastNotifyStatus = status
                notifyPending = false
                notifyLock.notifyAll()
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            negotiatedMtu = mtu.coerceIn(23, 512)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == UUID_STATUS_READ) {
                val appVersion = runCatching {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0.0"
                val wifi = WifiController.getStatus(context)
                val json = JSONObject().apply {
                    put("pendingRides", store.listPendingFits().size)
                    put("version", appVersion)
                    put("wifi", wifi.hasInternet)
                    put("wifiOn", wifi.enabled)
                    put("autoWifiOta", true)
                }.toString().toByteArray(Charsets.UTF_8)
                val slice = if (offset >= json.size) ByteArray(0) else json.copyOfRange(offset, json.size)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            } else {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            val bytes = value ?: return
            if (characteristic.uuid == UUID_RX_WRITE && bytes.isNotEmpty()) {
                handleRxFrame(device, bytes)
            }
        }
    }

    private fun handleRxFrame(device: BluetoothDevice, frame: ByteArray) {
        when (frame[0]) {
            FRAME_CMD -> {
                val cmd = String(frame, 1, frame.size - 1, Charsets.UTF_8)
                handleCommand(device, cmd)
            }
            FRAME_START -> {
                if (frame.size < 9) return
                rxExpectedLen = readIntLE(frame, 1)
                rxExpectedCrc = readIntLE(frame, 5).toLong() and 0xFFFFFFFFL
                if (otaMode) {
                    val f = java.io.File(context.cacheDir, "ota_update.apk")
                    otaFile = f
                    otaOut = java.io.FileOutputStream(f)
                    otaBytesWritten = 0L
                    if (frame.size > 9) {
                        otaOut?.write(frame, 9, frame.size - 9)
                        otaBytesWritten += (frame.size - 9)
                    }
                    onStatusChanged("OTA Updating 0%")
                } else {
                    rxBuffer = ByteArrayOutputStream(rxExpectedLen.coerceIn(64, 1024 * 1024))
                    if (frame.size > 9) rxBuffer.write(frame, 9, frame.size - 9)
                    onStatusChanged("Syncing workouts…")
                }
            }
            FRAME_CHUNK -> {
                if (frame.size > 3) {
                    if (otaMode) {
                        otaOut?.write(frame, 3, frame.size - 3)
                        otaBytesWritten += (frame.size - 3)
                        val pct = ((otaBytesWritten * 100) / rxExpectedLen.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                        if (pct % 10 == 0) onStatusChanged("OTA Updating $pct%")
                    } else {
                        rxBuffer.write(frame, 3, frame.size - 3)
                    }
                }
            }
            FRAME_END -> {
                if (otaMode) {
                    otaMode = false
                    runCatching { otaOut?.flush(); otaOut?.close() }
                    otaOut = null
                    val f = otaFile
                    val sha = otaExpectedSha256
                    otaExpectedSha256 = null
                    if (f == null || otaBytesWritten != rxExpectedLen.toLong()) {
                        sendResp(
                            device,
                            JSONObject()
                                .put("ok", false)
                                .put("error", "ota_size_mismatch_${otaBytesWritten}_vs_$rxExpectedLen")
                        )
                        onStatusChanged("OTA Failed ($otaBytesWritten/$rxExpectedLen)")
                        return
                    }
                    onStatusChanged("Installing OTA…")
                    Thread {
                        val err = OtaUpdater.installApkSilently(context, f, sha)
                        if (err == null) {
                            sendResp(device, JSONObject().put("ok", true).put("installing", true))
                        } else {
                            sendResp(device, JSONObject().put("ok", false).put("error", err))
                            onStatusChanged("OTA Err: $err")
                        }
                    }.start()
                    return
                }
                val payload = rxBuffer.toByteArray()
                val crc = CRC32().apply { update(payload) }.value
                if (payload.size == rxExpectedLen && crc == rxExpectedCrc) {
                    txExecutor.execute {
                        runCatching { Thread.sleep(25L) }
                        applySyncedPayload(device, payload)
                    }
                } else {
                    sendRespReliable(device, JSONObject().put("ok", false).put("error", "crc_mismatch"))
                    onStatusChanged("Sync CRC Error")
                }
            }
        }
    }

    private fun applySyncedPayload(device: BluetoothDevice, payload: ByteArray) {
        runCatching {
            val root = JSONObject(String(payload, Charsets.UTF_8))
            root.optJSONObject("profile")?.let { p ->
                store.saveProfile(AthleteProfile.fromJson(p).copy(syncedAtMs = System.currentTimeMillis()))
            }
            root.optJSONArray("workouts")?.let { arr ->
                val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { obj -> SyncedWorkout.fromJson(obj) } }
                store.saveWorkouts(list)
            }
            root.optJSONArray("devices")?.let { arr ->
                val incoming = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> SavedBleDevice.fromJson(o) } }
                store.mergeDevices(incoming)
            }
            root.optJSONArray("courses")?.let { arr ->
                val list = (0 until arr.length()).mapNotNull {
                    arr.optJSONObject(it)?.let { o -> com.formendurance.headunit.model.SyncedCourse.fromJson(o) }
                }
                store.saveCourses(list)
            }
            root.optJSONArray("computerProfiles")?.let { arr ->
                val list = (0 until arr.length()).mapNotNull {
                    arr.optJSONObject(it)?.let { o -> com.formendurance.headunit.model.SyncedComputerProfile.fromJson(o) }
                }
                store.mergeComputerProfiles(list)
            }
            root.optJSONArray("activities")?.let { arr ->
                val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                store.mergeCloudRideHistory(list)
            }
            root.optJSONObject("activityDetails")?.let { detailsMap ->
                val ascentById = LinkedHashMap<String, Int>()
                val keys = detailsMap.keys()
                while (keys.hasNext()) {
                    val actId = keys.next()
                    val detailObj = detailsMap.optJSONObject(actId) ?: continue
                    store.saveActivityDetail(actId, detailObj)
                    val ascent = detailObj.optInt("ascentM", 0)
                    if (ascent > 0) ascentById[actId] = ascent
                }
                if (ascentById.isNotEmpty()) {
                    store.backfillRideHistoryAscents(ascentById)
                }
            }
            handler.post { onWorkoutsUpdated() }
            val mergedArr = JSONArray().apply { store.loadSavedDevices().forEach { put(it.toJson()) } }
            val profilesArr = JSONArray().apply { store.loadComputerProfiles().forEach { put(it.toJson()) } }
            val maxNotify = (negotiatedMtu - 6).coerceAtLeast(18)

            val fullResp = JSONObject()
                .put("ok", true)
                .put("synced", true)
                .put("devices", mergedArr)
                .put("computerProfiles", profilesArr)
            val devicesInlineResp = JSONObject()
                .put("ok", true)
                .put("synced", true)
                .put("devices", mergedArr)
                .put("computerProfilesChunked", true)
            val compactResp = JSONObject()
                .put("ok", true)
                .put("synced", true)
                .put("devicesChunked", true)
                .put("computerProfilesChunked", true)

            val chosen = when {
                fullResp.toString().toByteArray(Charsets.UTF_8).size <= maxNotify -> fullResp
                devicesInlineResp.toString().toByteArray(Charsets.UTF_8).size <= maxNotify -> devicesInlineResp
                else -> compactResp
            }
            sendRespReliableNow(device, chosen)
            store.hasLocalProfileEdits = false
            onStatusChanged("Synced")
        }.onFailure {
            sendRespReliableNow(device, JSONObject().put("ok", false).put("error", it.message ?: "parse_error"))
        }
    }

    private fun handleCommand(device: BluetoothDevice, cmd: String) {
        when {
            cmd == "LIST_RIDES" -> {
                val rides = JSONArray()
                store.listPendingFits().forEach { f ->
                    val id = f.nameWithoutExtension
                    rides.put(
                        JSONObject()
                            .put("id", id)
                            .put("bytes", f.length())
                            .apply {
                                if (store.loadPendingRideMeta(id) != null) put("hasMeta", true)
                            }
                    )
                }
                sendRespReliable(device, JSONObject().put("ok", true).put("rides", rides))
            }
            cmd == "GET_DEVICES" -> {
                val mergedArr = JSONArray().apply { store.loadSavedDevices().forEach { put(it.toJson()) } }
                streamBytesToPhone(device, mergedArr.toString().toByteArray(Charsets.UTF_8))
            }
            cmd == "GET_PROFILES" -> {
                val profilesArr = JSONArray().apply { store.loadComputerProfiles().forEach { put(it.toJson()) } }
                streamBytesToPhone(device, profilesArr.toString().toByteArray(Charsets.UTF_8))
            }
            cmd.startsWith("GET_RIDE_META:") -> {
                val id = cmd.removePrefix("GET_RIDE_META:").trim()
                val meta = store.loadPendingRideMeta(id) ?: JSONObject()
                streamBytesToPhone(device, meta.toString().toByteArray(Charsets.UTF_8))
            }
            cmd.startsWith("GET_RIDE:") -> {
                val id = cmd.removePrefix("GET_RIDE:").trim()
                val file = store.listPendingFits().firstOrNull { it.nameWithoutExtension == id }
                if (file == null) {
                    sendResp(device, JSONObject().put("ok", false).put("error", "not_found"))
                } else {
                    streamBytesToPhone(device, file.readBytes())
                }
            }
            cmd.startsWith("ACK_RIDE:") -> {
                val id = cmd.removePrefix("ACK_RIDE:").trim()
                val deleted = store.deletePendingFit(id)
                sendResp(device, JSONObject().put("ok", deleted).put("deleted", id))
                onStatusChanged("Ride Synced")
                handler.post { onWorkoutsUpdated() }
            }
            cmd.startsWith("OTA_PREP:") -> {
                // Format: OTA_PREP:<expectedSha256>
                otaExpectedSha256 = cmd.removePrefix("OTA_PREP:").trim().takeIf { it.isNotEmpty() }
                otaMode = true
                sendResp(device, JSONObject().put("ok", true).put("otaReady", true))
            }
            cmd.startsWith("OTA_URL:") -> {
                // Format: OTA_URL:<https-url>|<optional-sha256>
                val parts = cmd.removePrefix("OTA_URL:").split("|")
                val url = parts.getOrNull(0)?.trim().orEmpty()
                val sha = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                if (!url.startsWith("http")) {
                    sendResp(device, JSONObject().put("ok", false).put("error", "bad_ota_url"))
                    return
                }
                Thread {
                    val alreadyOnline = WifiController.hasInternet(context)
                    val wifiWasEnabled = WifiController.isWifiEnabled(context)
                    if (!alreadyOnline) {
                        if (!wifiWasEnabled) {
                            onStatusChanged("Waking Wi-Fi for OTA…")
                            WifiController.setWifiEnabled(context, true)
                        }
                        if (!WifiController.waitForInternet(context, 12_000L)) {
                            if (!wifiWasEnabled) {
                                WifiController.setWifiEnabled(context, false)
                            }
                            onStatusChanged("No Wi-Fi · BLE Ready")
                            sendResp(device, JSONObject().put("ok", false).put("error", "no_wifi"))
                            return@Thread
                        }
                    }
                    val autoTurnOff = !wifiWasEnabled
                    if (autoTurnOff) {
                        WifiController.setAutoOffPending(context, true)
                    }
                    sendResp(
                        device,
                        JSONObject()
                            .put("ok", true)
                            .put("otaUrlStarted", true)
                            .put("wokeWifi", autoTurnOff)
                    )
                    OtaUpdater.downloadAndInstallFromUrl(
                        context = context,
                        urlString = url,
                        expectedSha256 = sha,
                        onStatus = { s -> onStatusChanged(s) },
                        onFinished = { ok ->
                            if (!ok && autoTurnOff) {
                                WifiController.setAutoOffPending(context, false)
                                WifiController.setWifiEnabled(context, false)
                            }
                        }
                    )
                }.start()
            }
            cmd.startsWith("TRAINER_LINK:") -> {
                // Format: TRAINER_LINK:<origin>|<code>|<secret>
                val parts = cmd.removePrefix("TRAINER_LINK:").split("|")
                if (parts.size == 3) {
                    store.saveTrainerLink(parts[0], parts[1], parts[2])
                    sendResp(device, JSONObject().put("ok", true).put("trainerLinked", true))
                    handler.post { onTrainerLinkReceived?.invoke(parts[0], parts[1], parts[2]) }
                } else {
                    sendResp(device, JSONObject().put("ok", false).put("error", "bad_trainer_link"))
                }
            }
            cmd.startsWith("MAP_DOWNLOAD:") -> {
                // Format: MAP_DOWNLOAD:<regionId>|<mbtilesUrl>
                val parts = cmd.removePrefix("MAP_DOWNLOAD:").split("|", limit = 2)
                if (parts.size == 2) {
                    sendResp(device, JSONObject().put("ok", true).put("downloading", parts[0]))
                    handler.post { onMapDownloadRequested?.invoke(parts[0], parts[1]) }
                } else {
                    sendResp(device, JSONObject().put("ok", false).put("error", "bad_map_cmd"))
                }
            }
        }
    }

    private fun sendResp(device: BluetoothDevice, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + body.size)
        packet[0] = FRAME_RESP
        System.arraycopy(body, 0, packet, 1, body.size)
        notifyPhone(device, packet)
    }

    private fun sendRespReliable(device: BluetoothDevice, json: JSONObject) {
        txExecutor.execute { sendRespReliableNow(device, json) }
    }

    private fun sendRespReliableNow(device: BluetoothDevice, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + body.size)
        packet[0] = FRAME_RESP
        System.arraycopy(body, 0, packet, 1, body.size)
        notifyPhonePaced(device, packet, streamGeneration)
    }

    private fun streamBytesToPhone(device: BluetoothDevice, bytes: ByteArray) {
        val chunkMax = (negotiatedMtu - 6).coerceIn(20, 480)
        val crc = CRC32().apply { update(bytes) }.value
        val startHeader = ByteArray(9).apply {
            this[0] = FRAME_START
            writeIntLE(this, 1, bytes.size)
            writeIntLE(this, 5, crc.toInt())
        }
        val gen = ++streamGeneration
        txExecutor.execute {
            if (!notifyPhonePaced(device, startHeader, gen)) return@execute
            var offset = 0
            var seq = 0
            while (offset < bytes.size) {
                val take = minOf(chunkMax, bytes.size - offset)
                val packet = ByteArray(3 + take)
                packet[0] = FRAME_CHUNK
                packet[1] = (seq and 0xFF).toByte()
                packet[2] = ((seq shr 8) and 0xFF).toByte()
                System.arraycopy(bytes, offset, packet, 3, take)
                if (!notifyPhonePaced(device, packet, gen)) return@execute
                offset += take
                seq++
            }
            notifyPhonePaced(device, byteArrayOf(FRAME_END), gen)
        }
    }

    private fun notifyPhonePaced(device: BluetoothDevice, packet: ByteArray, generation: Int): Boolean {
        val ch = txChar ?: return false
        if (connectedPhone?.address != device.address || streamGeneration != generation) return false
        val server = gattServer ?: return false

        for (attempt in 0 until 3) {
            if (connectedPhone?.address != device.address || streamGeneration != generation) return false
            synchronized(notifyLock) {
                notifyPending = true
                lastNotifyStatus = BluetoothGatt.GATT_SUCCESS
                @Suppress("DEPRECATION")
                ch.value = packet
                @Suppress("DEPRECATION")
                val dispatched = server.notifyCharacteristicChanged(device, ch, false)
                if (dispatched) {
                    val deadline = System.currentTimeMillis() + 400L
                    while (notifyPending && streamGeneration == generation) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0L) break
                        runCatching { notifyLock.wait(remaining) }
                    }
                    notifyPending = false
                    return streamGeneration == generation && lastNotifyStatus == BluetoothGatt.GATT_SUCCESS
                }
                notifyPending = false
            }
            runCatching { Thread.sleep(25L) }
        }
        return false
    }

    private fun notifyPhone(device: BluetoothDevice, packet: ByteArray) {
        val ch = txChar ?: return
        @Suppress("DEPRECATION")
        ch.value = packet
        @Suppress("DEPRECATION")
        gattServer?.notifyCharacteristicChanged(device, ch, false)
    }

    private fun readIntLE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun writeIntLE(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v shr 8) and 0xFF).toByte()
        b[o + 2] = ((v shr 16) and 0xFF).toByte()
        b[o + 3] = ((v shr 24) and 0xFF).toByte()
    }
}
