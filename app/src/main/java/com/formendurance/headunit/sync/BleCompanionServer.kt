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
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.formendurance.headunit.model.AthleteProfile
import com.formendurance.headunit.model.SyncedWorkout
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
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
 *
 * Who may talk: the phone's first message must be CMD "HELLO:<json>" with
 * {type:"HELLO", v:1, phoneId, token, name}. The unit answers with a RESP of
 * {type:"HELLO_OK" | "HELLO_WAIT" | "HELLO_DENIED"}. A phone it has not met waits on the rider's
 * tap on the screen; until a phone is trusted every other message from it is dropped and the
 * status characteristic refuses to be read. See [PhoneLink].
 *
 * The token travels over an unencrypted BLE link. This keeps strangers' phones out; it does not
 * stop someone who is sniffing the radio at the moment a phone connects.
 */
@SuppressLint("MissingPermission")
class BleCompanionServer(
    private val context: Context,
    private val store: LocalStore,
    private val onWorkoutsUpdated: () -> Unit,
    private val onStatusChanged: (String) -> Unit,
    /** Asked before any firmware update: installing one restarts the app and would end the ride. */
    private val isRideInProgress: () -> Boolean = { false },
    private val onTrainerLinkReceived: ((String, String, String) -> Unit)? = null,
    private val onMapDownloadRequested: ((String, String) -> Unit)? = null,
    /**
     * Called on the main thread when a phone that is not on the trusted list asks to connect.
     * Show the name, then call `decide(true)` to allow it or `decide(false)` to refuse it. The
     * default refuses everyone, so a screen that forgets to wire this up locks phones out
     * instead of letting them in.
     */
    private val onPhoneApprovalNeeded: (phoneName: String, decide: (allow: Boolean) -> Unit) -> Unit =
        { _, decide -> decide(false) },
    /** Main thread: the phone being asked about went away, so the question on screen is stale. */
    private val onPhoneApprovalCancelled: () -> Unit = {},
    private val phoneTrust: PhoneTrust = PhoneTrust(context)
) {
    companion object {
        val UUID_SERVICE: UUID = UUID.fromString("f04e0001-7e5c-4b9a-9f12-100000000001")
        val UUID_RX_WRITE: UUID = UUID.fromString("f04e0002-7e5c-4b9a-9f12-100000000001")
        val UUID_TX_NOTIFY: UUID = UUID.fromString("f04e0003-7e5c-4b9a-9f12-100000000001")
        val UUID_STATUS_READ: UUID = UUID.fromString("f04e0004-7e5c-4b9a-9f12-100000000001")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Bluetooth SIG "no company" id, used for the unit id in the scan response. */
        private const val MANUFACTURER_ID = 0xFFFF
        /** "Fm": marks a Form unit's id in the manufacturer data. */
        private val ADV_MAGIC = byteArrayOf(0x46, 0x6D)
        private const val UNIT_PREFS = "form_unit_identity"
        private const val KEY_UNIT_ID = "unitId"

        const val FRAME_START: Byte = 0x01
        const val FRAME_CHUNK: Byte = 0x02
        const val FRAME_END: Byte = 0x03
        const val FRAME_CMD: Byte = 0x10
        const val FRAME_RESP: Byte = 0x11
        const val FRAME_EVENT: Byte = 0x12 // Head Unit -> Phone async events (MEDIA, LIVE_START/TICK/END)

        private const val DEFAULT_MTU = 185
        // Upper bounds on what a peer may ask this device to buffer or write.
        private const val MAX_SYNC_BYTES = 8 * 1024 * 1024
        private const val MAX_OTA_BYTES = 96 * 1024 * 1024
        private const val HELLO_VERSION = 1
        private const val LEGACY_PHONE_NAME = "Older Form app"
        private const val MAX_PHONE_NAME = 40
    }

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var gattServer: BluetoothGattServer? = null
    @Volatile private var txChar: BluetoothGattCharacteristic? = null

    /**
     * The one peer that has used this service (subscribed to TX or written to RX), and how far
     * it has got with proving it is an allowed phone. A GATT server is told about EVERY Bluetooth
     * LE connection the device makes, including the ones this app opens to heart-rate straps,
     * power meters and the camera, so "something connected" is not evidence of a phone. Only
     * [PhoneLink.Trusted] may read rides, status or live data or send commands.
     *
     * Changed only by [transition]; everything else is derived from it.
     */
    private sealed class PhoneLink {
        object None : PhoneLink()
        /** Used the service but has not said who it is yet. */
        class Unidentified(val device: BluetoothDevice) : PhoneLink()
        /**
         * Waiting for the rider's tap. [hello] is null for an older Form app that sends no HELLO:
         * it has no identity to store, so one yes lets older apps in from then on (see
         * [PhoneTrust.olderAppsAllowed]). [heldCommand] is that older app's first command,
         * replayed once it is allowed so it is not lost.
         */
        class AwaitingApproval(
            val device: BluetoothDevice,
            val hello: PhoneHello?,
            val name: String,
            val heldCommand: ByteArray?
        ) : PhoneLink()
        /** [phoneId] is null for an older app, which has no identity. */
        class Trusted(val device: BluetoothDevice, val phoneId: String?) : PhoneLink()

        val deviceOrNull: BluetoothDevice?
            get() = when (this) {
                is None -> null
                is Unidentified -> device
                is AwaitingApproval -> device
                is Trusted -> device
            }
    }

    private class PhoneHello(val phoneId: String, val token: String, val name: String)

    /** What a phone's first message turned out to be. */
    private sealed class FirstMessage {
        class Hello(val hello: PhoneHello) : FirstMessage()
        object MalformedHello : FirstMessage()
        object NotHello : FirstMessage()
    }

    private sealed class LinkEvent {
        class PeerSubscribed(val device: BluetoothDevice) : LinkEvent()
        class Message(val device: BluetoothDevice, val first: FirstMessage, val frame: ByteArray) : LinkEvent()
        /** A phone that has not said who it is asked for the status. */
        class StatusReadByStranger(val device: BluetoothDevice) : LinkEvent()
        class Decision(val pending: PhoneLink.AwaitingApproval, val allow: Boolean) : LinkEvent()
        class PeerGone(val device: BluetoothDevice) : LinkEvent()
        object Reset : LinkEvent()
    }

    @Volatile private var link: PhoneLink = PhoneLink.None // written only inside transition()
    private val linkedDevice: BluetoothDevice? get() = link.deviceOrNull
    /** The phone, only once it is allowed. Live data and commands never go to anyone else. */
    private val connectedPhone: BluetoothDevice? get() = (link as? PhoneLink.Trusted)?.device

    /** Six random bytes made once per install: how a phone recognises this unit among others. */
    private val unitIdBytes: ByteArray by lazy {
        val prefs = context.applicationContext.getSharedPreferences(UNIT_PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_UNIT_ID, null)?.takeIf { it.matches(Regex("[0-9a-f]{12}")) }
        val hex = saved ?: ByteArray(6).also { java.security.SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
            .also { prefs.edit().putString(KEY_UNIT_ID, it).apply() }
        ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
    private val unitId: String get() = unitIdBytes.joinToString("") { "%02x".format(it) }
    /** MTU per peer address; sensors negotiate theirs through the same callback as the phone. */
    private val mtuByAddress = ConcurrentHashMap<String, Int>()
    private val phoneMtu: Int
        get() = linkedDevice?.address?.let { mtuByAddress[it] } ?: DEFAULT_MTU

    private val notifyLock = Object()
    private val txExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    @Volatile private var notifyPending = false
    @Volatile private var lastNotifyStatus = BluetoothGatt.GATT_SUCCESS
    private val streamGeneration = AtomicInteger(0)

    /**
     * Phone -> Head Unit transfer in progress, as one value. What a START, CHUNK or END frame
     * means depends only on this, and each state owns the buffer or file it is filling.
     */
    private sealed class Inbound {
        object Idle : Inbound()
        /** OTA_PREP accepted: the next START begins a firmware APK instead of a sync payload. */
        class OtaArmed(val expectedSha256: String?) : Inbound()
        class ReceivingSync(
            val expectedLen: Int,
            val expectedCrc: Long,
            val buffer: ByteArrayOutputStream
        ) : Inbound()
        class ReceivingOta(
            val expectedLen: Int,
            val expectedSha256: String?,
            val file: File,
            val out: FileOutputStream
        ) : Inbound() {
            var written = 0L
            var lastReportedPct = 0
        }
    }

    private val rxLock = Any()
    private var inbound: Inbound = Inbound.Idle // guarded by rxLock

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
                forgetPhone()
                mtuByAddress.clear()
                onStatusChanged("BT Off")
            }
        }
    }

    private val installFailedHook: (String) -> Unit = { reason -> onStatusChanged("Update failed · $reason") }

    fun start() {
        OtaUpdater.onInstallFailed = installFailedHook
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
        // Only take down our own hook: a rebuilt screen's server starts before this one stops.
        if (OtaUpdater.onInstallFailed === installFailedHook) OtaUpdater.onInstallFailed = null
        if (btReceiverRegistered) {
            runCatching { context.unregisterReceiver(btStateReceiver) }
            btReceiverRegistered = false
        }
        stopAdvertising()
        runCatching { gattServer?.close() }
        gattServer = null
        forgetPhone()
        mtuByAddress.clear()
    }

    val isPhoneConnected: Boolean get() = connectedPhone != null

    /** Phones the rider has allowed, for a settings screen. */
    fun trustedPhones(): List<PhoneTrust.TrustedPhone> = phoneTrust.list()

    /** Forgets every allowed phone and drops the current one; each must be approved again. */
    fun forgetTrustedPhones() {
        phoneTrust.forgetAll()
        forgetPhone()
    }

    /** Drops the phone and everything that only made sense while it was linked. */
    private fun forgetPhone() {
        transition(LinkEvent.Reset)
    }

    /**
     * Sole place [link] changes. Decides, for each thing that can happen to the phone link, what
     * the link becomes and what has to be said or shown because of it.
     */
    private fun transition(event: LinkEvent): Unit = synchronized<Unit>(rxLock) {
        val before = link
        when (event) {
            is LinkEvent.PeerSubscribed -> {
                val other = before.deviceOrNull
                when {
                    before is PhoneLink.None || before is PhoneLink.Unidentified ->
                        if (other?.address != event.device.address) {
                            endLink()
                            link = PhoneLink.Unidentified(event.device)
                        }
                    other?.address != event.device.address -> refuseStranger(event.device)
                    else -> Unit
                }
            }

            is LinkEvent.Message -> {
                val device = event.device
                val other = before.deviceOrNull
                if (other != null && other.address != device.address &&
                    before !is PhoneLink.Unidentified
                ) {
                    refuseStranger(device)
                    return@synchronized
                }
                val first = event.first
                when {
                    first is FirstMessage.Hello && before is PhoneLink.Trusted &&
                        before.phoneId == first.hello.phoneId && before.device.address == device.address ->
                        sendHelloReply(device, "HELLO_OK")
                    first is FirstMessage.Hello && before is PhoneLink.AwaitingApproval &&
                        before.hello?.phoneId == first.hello.phoneId && before.device.address == device.address ->
                        sendHelloReply(device, "HELLO_WAIT")
                    first is FirstMessage.MalformedHello -> {
                        endLink()
                        denyAndDisconnect(device)
                    }
                    first is FirstMessage.Hello -> {
                        endLink()
                        val hello = first.hello
                        if (phoneTrust.isTrusted(hello.phoneId, hello.token)) {
                            link = PhoneLink.Trusted(device, hello.phoneId)
                            sendHelloReply(device, "HELLO_OK")
                            onStatusChanged("Phone Connected")
                        } else {
                            val pending = PhoneLink.AwaitingApproval(device, hello, hello.name, null)
                            link = pending
                            sendHelloReply(device, "HELLO_WAIT")
                            askRider(pending)
                        }
                    }
                    // Older phone app: no HELLO, so it cannot be recognised, only asked about.
                    before is PhoneLink.None || before is PhoneLink.Unidentified -> {
                        endLink()
                        if (phoneTrust.olderAppsAllowed) {
                            // The rider already said yes to an older app: carry on as it always did.
                            link = PhoneLink.Trusted(device, null)
                            onStatusChanged("Phone Connected")
                            handleRxFrame(device, event.frame)
                        } else {
                            val held = event.frame.takeIf { it[0] == FRAME_CMD }
                            val pending = PhoneLink.AwaitingApproval(device, null, LEGACY_PHONE_NAME, held)
                            link = pending
                            askRider(pending)
                        }
                    }
                    // Anything else from a phone that is still waiting for the rider is dropped.
                    else -> Unit
                }
            }

            // An older app reads the status before it writes anything, so the read is its first sign.
            is LinkEvent.StatusReadByStranger -> {
                val device = event.device
                val mine = before is PhoneLink.None ||
                    (before is PhoneLink.Unidentified && before.device.address == device.address)
                if (mine) {
                    endLink()
                    if (phoneTrust.olderAppsAllowed) {
                        link = PhoneLink.Trusted(device, null)
                        onStatusChanged("Phone Connected")
                    } else {
                        val pending = PhoneLink.AwaitingApproval(device, null, LEGACY_PHONE_NAME, null)
                        link = pending
                        askRider(pending)
                    }
                }
            }

            is LinkEvent.Decision -> {
                val pending = event.pending
                if (before !== pending) return@synchronized // answered twice, or the phone left
                if (!event.allow) {
                    endLink()
                    if (pending.hello != null) denyAndDisconnect(pending.device) else refuseStranger(pending.device)
                    onStatusChanged("BLE Ready")
                    return@synchronized
                }
                link = PhoneLink.Trusted(pending.device, pending.hello?.phoneId)
                if (pending.hello != null) {
                    phoneTrust.trust(pending.hello.phoneId, pending.name, pending.hello.token)
                    sendHelloReply(pending.device, "HELLO_OK")
                } else {
                    // One yes covers the older app from now on; it has no identity to remember.
                    phoneTrust.olderAppsAllowed = true
                }
                onStatusChanged("Phone Connected")
                pending.heldCommand?.let { handleRxFrame(pending.device, it) }
            }

            is LinkEvent.PeerGone -> {
                if (before.deviceOrNull?.address == event.device.address) endLink()
            }

            is LinkEvent.Reset -> endLink()
        }
        // While the rider's phone is linked nothing else needs to find this unit, so it stops
        // advertising, and starts again the moment the phone goes.
        val trustedNow = link is PhoneLink.Trusted
        if (trustedNow != (before is PhoneLink.Trusted)) {
            handler.post {
                if (trustedNow) {
                    stopAdvertising()
                    onPhoneLinked?.invoke()
                } else if (gattServer != null) {
                    startAdvertising()
                }
            }
        }
    }

    /** Leaves the link empty; closes whatever the previous phone had open. Only [transition] calls it. */
    private fun endLink() {
        val old = link
        link = PhoneLink.None
        if (old is PhoneLink.AwaitingApproval) handler.post { onPhoneApprovalCancelled() }
        synchronized(notifyLock) {
            streamGeneration.incrementAndGet()
            notifyPending = false
            notifyLock.notifyAll()
        }
        // A half-received sync or firmware image must not be completed by the next connection.
        setInbound(Inbound.Idle)
    }

    private fun askRider(pending: PhoneLink.AwaitingApproval) {
        onStatusChanged("Waiting for approval")
        handler.post {
            onPhoneApprovalNeeded(pending.name) { allow -> transition(LinkEvent.Decision(pending, allow)) }
        }
    }

    private fun sendHelloReply(device: BluetoothDevice, type: String) {
        sendResp(device, JSONObject().put("type", type).put("v", HELLO_VERSION))
    }

    /** Tells the phone no, then hangs up once the answer has had time to leave. */
    private fun denyAndDisconnect(device: BluetoothDevice) {
        val gen = streamGeneration.get()
        val body = JSONObject().put("type", "HELLO_DENIED").put("v", HELLO_VERSION)
            .toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + body.size)
        packet[0] = FRAME_RESP
        System.arraycopy(body, 0, packet, 1, body.size)
        txExecutor.execute {
            notifyPhonePaced(device, packet, gen, mustBeLinked = false)
            runCatching { Thread.sleep(150L) }
            runCatching { gattServer?.cancelConnection(device) }
        }
    }

    /** A second peer while one is already being dealt with: hang up on it without a word. */
    private fun refuseStranger(device: BluetoothDevice) {
        runCatching { gattServer?.cancelConnection(device) }
    }

    /** Reads the phone's first message. Never throws: anything odd is just "not a HELLO". */
    private fun classifyFirstMessage(frame: ByteArray): FirstMessage {
        if (frame.isEmpty() || frame[0] != FRAME_CMD) return FirstMessage.NotHello
        val text = String(frame, 1, frame.size - 1, Charsets.UTF_8)
        if (!text.startsWith("HELLO:")) return FirstMessage.NotHello
        return runCatching {
            val o = JSONObject(text.removePrefix("HELLO:"))
            val phoneId = o.getString("phoneId")
            val token = o.getString("token")
            val name = o.optString("name", "").filter { !it.isISOControl() }.trim().take(MAX_PHONE_NAME)
            val wellFormed = o.optString("type") == "HELLO" &&
                phoneId.length in 16..64 && phoneId.all { it.isLetterOrDigit() || it == '-' } &&
                token.length in 32..128 && token.all { it.isLetterOrDigit() }
            if (wellFormed) FirstMessage.Hello(PhoneHello(phoneId, token, name.ifEmpty { "Unknown phone" }))
            else FirstMessage.MalformedHello
        }.getOrDefault(FirstMessage.MalformedHello)
    }

    /** Sole place [inbound] changes. Closes and removes a partly written firmware file. */
    private fun setInbound(next: Inbound) {
        val old = inbound
        if (old is Inbound.ReceivingOta && old !== next) {
            runCatching { old.out.close() }
        }
        inbound = next
    }

    /** Sends a remote media command (PLAY_PAUSE | NEXT | PREV) to form-mobile in your jersey pocket. */
    fun sendMediaCommand(cmd: String) {
        val dev = connectedPhone ?: return
        val json = JSONObject().put("type", "MEDIA").put("cmd", cmd)
        sendEvent(dev, json)
    }

    /**
     * Sends a Live Track lifecycle or 5-second telemetry packet to form-mobile for /api/v1/live relay.
     * Returns false when no phone is linked, so callers (the crash SOS) know nothing was sent.
     */
    /**
     * Tells the linked phone a ride was just saved, so it can fetch it straight away. Call it
     * after the ride's file is on disk. Nothing happens when no phone is linked: the phone
     * picks the ride up from the pending count the next time it connects.
     */
    /**
     * Asks the linked phone whether a trainer ride is open on the web. The phone has the
     * sign-in; it answers with TRAINER_LINK (the remote opens) or TRAINER_NONE. False when no
     * phone is linked, so the caller can say so instead of waiting.
     */
    fun requestTrainerLookup(): Boolean {
        val dev = connectedPhone ?: return false
        sendEvent(dev, JSONObject().put("type", "TRAINER_LOOKUP"))
        return true
    }

    /** The phone said no trainer ride is open on the web. */
    @Volatile var onTrainerNone: (() -> Unit)? = null

    /** The rider's phone just linked (or re-linked) and may be asked things. */
    @Volatile var onPhoneLinked: (() -> Unit)? = null

    fun notifyRideSaved(): Boolean {
        val dev = connectedPhone ?: return false
        sendEvent(dev, JSONObject().put("type", "RIDE_SAVED").put("pendingRides", store.listPendingFits().size))
        return true
    }

    fun sendLiveTrackEvent(event: JSONObject): Boolean {
        val dev = connectedPhone ?: return false
        sendEvent(dev, event)
        return true
    }

    private fun sendEvent(device: BluetoothDevice, json: JSONObject) {
        val body = json.toString().toByteArray(Charsets.UTF_8)
        val packet = ByteArray(1 + body.size)
        packet[0] = FRAME_EVENT
        System.arraycopy(body, 0, packet, 1, body.size)
        notifyPhone(device, packet)
    }

    private fun startAdvertising() {
        if (link is PhoneLink.Trusted) return
        val adv = adapter?.bluetoothLeAdvertiser ?: run {
            onStatusChanged("No BLE Adv")
            return
        }
        stopAdvertising()
        val settings = AdvertiseSettings.Builder()
            // About once a second at medium power: the phone's short scan still finds it within
            // a couple of seconds, and the radio sleeps four times as long as at "balanced".
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()
        // Keep primary advertisement <= 31 bytes (flags 3B + 128-bit UUID 18B = 21B).
        // Including device name in primary data causes ADVERTISE_FAILED_DATA_TOO_LARGE (err 1) on Android!
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(UUID_SERVICE))
            .build()
        // The phone finds *this* unit by its fixed id: the Bluetooth address itself changes every
        // few minutes (Android's address privacy), so it cannot be remembered.
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(MANUFACTURER_ID, ADV_MAGIC + unitIdBytes)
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
            // Fires for sensors and the camera too. A connection alone is not a phone (see
            // [connectedPhone]), and a sensor dropping out must not cancel a transfer to the phone.
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mtuByAddress.remove(device.address)
                if (linkedDevice?.address == device.address) {
                    transition(LinkEvent.PeerGone(device))
                    onStatusChanged("BLE Ready")
                }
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
            mtuByAddress[device.address] = mtu.coerceIn(23, 517)
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            // The status (firmware, pending rides, Wi-Fi) is only for an allowed phone.
            if ((link as? PhoneLink.Trusted)?.device?.address != device.address &&
                characteristic.uuid == UUID_STATUS_READ
            ) transition(LinkEvent.StatusReadByStranger(device))
            val allowed = (link as? PhoneLink.Trusted)?.device?.address == device.address
            if (characteristic.uuid == UUID_STATUS_READ && allowed) {
                val appVersion = runCatching {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0.0"
                val wifi = WifiController.getStatus(context)
                val json = JSONObject().apply {
                    put("pendingRides", store.listPendingFits().size)
                    put("unitId", unitId)
                    // The phone leaves a riding unit alone and syncs when the ride is saved.
                    put("riding", isRideInProgress())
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
            if (descriptor.uuid == UUID_CCCD && descriptor.characteristic?.uuid == UUID_TX_NOTIFY) {
                transition(LinkEvent.PeerSubscribed(device))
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
                synchronized(rxLock) { handleRxFrame(device, bytes) }
            }
        }
    }

    /**
     * Every phone message passes through here. Only a trusted phone's messages reach the handlers
     * below; for anyone else the message is at most a HELLO (or the first sign of an older app).
     */
    private fun handleRxFrame(device: BluetoothDevice, frame: ByteArray) {
        val current = link
        val isTrustedPeer = current is PhoneLink.Trusted && current.device.address == device.address
        if (!isTrustedPeer) {
            transition(LinkEvent.Message(device, classifyFirstMessage(frame), frame))
            return
        }
        if (classifyFirstMessage(frame) !is FirstMessage.NotHello) {
            transition(LinkEvent.Message(device, classifyFirstMessage(frame), frame))
            return
        }
        when (frame[0]) {
            FRAME_CMD -> {
                val cmd = String(frame, 1, frame.size - 1, Charsets.UTF_8)
                handleCommand(device, cmd)
            }
            FRAME_START -> onStartFrame(device, frame)
            FRAME_CHUNK -> onChunkFrame(frame)
            FRAME_END -> onEndFrame(device)
        }
    }

    private fun onStartFrame(device: BluetoothDevice, frame: ByteArray) {
        if (frame.size < 9) return
        val expectedLen = readIntLE(frame, 1)
        val expectedCrc = readIntLE(frame, 5).toLong() and 0xFFFFFFFFL
        val armed = inbound as? Inbound.OtaArmed
        setInbound(Inbound.Idle) // abandons whatever transfer was half done

        if (armed != null) {
            if (expectedLen <= 0 || expectedLen > MAX_OTA_BYTES) {
                sendResp(device, JSONObject().put("ok", false).put("error", "ota_bad_size_$expectedLen"))
                onStatusChanged("OTA Failed (size)")
                return
            }
            val file = File(context.cacheDir, "ota_update.apk")
            val out = runCatching { FileOutputStream(file) }.getOrNull()
            if (out == null) {
                sendResp(device, JSONObject().put("ok", false).put("error", "ota_open_failed"))
                onStatusChanged("OTA Failed (storage)")
                return
            }
            val rx = Inbound.ReceivingOta(expectedLen, armed.expectedSha256, file, out)
            setInbound(rx)
            writeOtaBytes(rx, frame, 9)
            onStatusChanged("OTA Updating 0%")
        } else {
            if (expectedLen <= 0 || expectedLen > MAX_SYNC_BYTES) {
                sendRespReliable(device, JSONObject().put("ok", false).put("error", "payload_too_large"))
                onStatusChanged("Sync Error (size)")
                return
            }
            val buffer = ByteArrayOutputStream(expectedLen.coerceIn(64, 1024 * 1024))
            if (frame.size > 9) buffer.write(frame, 9, frame.size - 9)
            setInbound(Inbound.ReceivingSync(expectedLen, expectedCrc, buffer))
            onStatusChanged("Syncing workouts…")
        }
    }

    private fun onChunkFrame(frame: ByteArray) {
        if (frame.size <= 3) return
        when (val rx = inbound) {
            // Stop buffering once more has arrived than was announced; END then reports the mismatch.
            is Inbound.ReceivingSync -> if (rx.buffer.size() <= rx.expectedLen) {
                rx.buffer.write(frame, 3, frame.size - 3)
            }
            is Inbound.ReceivingOta -> {
                writeOtaBytes(rx, frame, 3)
                val pct = ((rx.written * 100) / rx.expectedLen).toInt().coerceIn(0, 100)
                if (pct >= rx.lastReportedPct + 10) {
                    rx.lastReportedPct = pct - (pct % 10)
                    onStatusChanged("OTA Updating ${rx.lastReportedPct}%")
                }
            }
            is Inbound.Idle, is Inbound.OtaArmed -> Unit // CHUNK with no START: nothing to add it to
        }
    }

    private fun writeOtaBytes(rx: Inbound.ReceivingOta, frame: ByteArray, from: Int) {
        if (frame.size <= from || rx.written > rx.expectedLen) return
        runCatching { rx.out.write(frame, from, frame.size - from) }
        rx.written += (frame.size - from)
    }

    private fun onEndFrame(device: BluetoothDevice) {
        val rx = inbound
        setInbound(Inbound.Idle)
        when (rx) {
            is Inbound.Idle, is Inbound.OtaArmed -> Unit // END with no START
            is Inbound.ReceivingOta -> {
                if (rx.written != rx.expectedLen.toLong()) {
                    runCatching { rx.file.delete() }
                    sendResp(
                        device,
                        JSONObject()
                            .put("ok", false)
                            .put("error", "ota_size_mismatch_${rx.written}_vs_${rx.expectedLen}")
                    )
                    onStatusChanged("OTA Failed (${rx.written}/${rx.expectedLen})")
                    return
                }
                if (isRideInProgress()) {
                    runCatching { rx.file.delete() }
                    sendResp(device, JSONObject().put("ok", false).put("error", "ride_in_progress"))
                    onStatusChanged("Update waits for ride end")
                    return
                }
                onStatusChanged("Installing OTA…")
                Thread {
                    val err = OtaUpdater.installApkSilently(context, rx.file, rx.expectedSha256)
                    if (err == null) {
                        sendResp(device, JSONObject().put("ok", true).put("installing", true))
                    } else {
                        sendResp(device, JSONObject().put("ok", false).put("error", err))
                        onStatusChanged("OTA Err: $err")
                    }
                }.start()
            }
            is Inbound.ReceivingSync -> {
                val payload = rx.buffer.toByteArray()
                val crc = CRC32().apply { update(payload) }.value
                if (payload.size == rx.expectedLen && crc == rx.expectedCrc) {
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
            val maxNotify = (phoneMtu - 6).coerceAtLeast(18)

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
                if (isRideInProgress()) {
                    sendResp(device, JSONObject().put("ok", false).put("error", "ride_in_progress"))
                    return
                }
                val sha = cmd.removePrefix("OTA_PREP:").trim().takeIf { it.isNotEmpty() }
                setInbound(Inbound.OtaArmed(sha))
                sendResp(device, JSONObject().put("ok", true).put("otaReady", true))
            }
            cmd.startsWith("OTA_URL:") -> {
                // Format: OTA_URL:<https-url>|<optional-sha256>
                val parts = cmd.removePrefix("OTA_URL:").split("|")
                val url = parts.getOrNull(0)?.trim().orEmpty()
                val sha = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                // https only: over plain http anyone on the network path could swap the APK.
                if (!url.startsWith("https://")) {
                    sendResp(device, JSONObject().put("ok", false).put("error", "bad_ota_url"))
                    return
                }
                if (isRideInProgress()) {
                    sendResp(device, JSONObject().put("ok", false).put("error", "ride_in_progress"))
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
                        // On failure, put Wi-Fi back the way it was found. On success the flag stays
                        // set and is consumed when the new build starts, or by the install
                        // result if Android then rejects the APK.
                        onFinished = { ok -> if (!ok) WifiController.consumeAutoOffAfterOta(context) }
                    )
                }.start()
            }
            cmd == "TRAINER_NONE" -> {
                // The answer to TRAINER_LOOKUP when no trainer ride is open on the web.
                sendResp(device, JSONObject().put("ok", true))
                handler.post { onTrainerNone?.invoke() }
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
        notifyPhonePaced(device, packet, streamGeneration.get())
    }

    private fun streamBytesToPhone(device: BluetoothDevice, bytes: ByteArray) {
        val chunkMax = (phoneMtu - 6).coerceIn(20, 480)
        val crc = CRC32().apply { update(bytes) }.value
        val startHeader = ByteArray(9).apply {
            this[0] = FRAME_START
            writeIntLE(this, 1, bytes.size)
            writeIntLE(this, 5, crc.toInt())
        }
        val gen = streamGeneration.incrementAndGet()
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

    /**
     * [mustBeLinked] is false only for the "not allowed" answer, which goes out after the link
     * has already been cleared.
     */
    private fun notifyPhonePaced(
        device: BluetoothDevice,
        packet: ByteArray,
        generation: Int,
        mustBeLinked: Boolean = true
    ): Boolean {
        val ch = txChar ?: return false
        if ((mustBeLinked && linkedDevice?.address != device.address) || streamGeneration.get() != generation) return false
        val server = gattServer ?: return false

        for (attempt in 0 until 3) {
            if ((mustBeLinked && linkedDevice?.address != device.address) || streamGeneration.get() != generation) return false
            synchronized(notifyLock) {
                notifyPending = true
                lastNotifyStatus = BluetoothGatt.GATT_SUCCESS
                val dispatched = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        server.notifyCharacteristicChanged(device, ch, false, packet) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = packet
                        @Suppress("DEPRECATION")
                        server.notifyCharacteristicChanged(device, ch, false)
                    }
                }.getOrDefault(false)
                if (dispatched) {
                    val deadline = System.currentTimeMillis() + 400L
                    while (notifyPending && streamGeneration.get() == generation) {
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining <= 0L) break
                        runCatching { notifyLock.wait(remaining) }
                    }
                    notifyPending = false
                    return streamGeneration.get() == generation && lastNotifyStatus == BluetoothGatt.GATT_SUCCESS
                }
                notifyPending = false
            }
            runCatching { Thread.sleep(25L) }
        }
        return false
    }

    /**
     * Queues one packet behind whatever is already being sent. Every notification leaves through
     * the single paced sender: an unqueued send from another thread used to race a running
     * transfer, replacing or duplicating one of its chunks and failing the phone's CRC check.
     */
    private fun notifyPhone(device: BluetoothDevice, packet: ByteArray) {
        txExecutor.execute { notifyPhonePaced(device, packet, streamGeneration.get()) }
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
